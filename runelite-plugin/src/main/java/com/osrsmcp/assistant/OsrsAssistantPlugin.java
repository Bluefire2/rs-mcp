package com.osrsmcp.assistant;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.inject.Provides;
import com.osrsmcp.assistant.harness.ChatHarness;
import com.osrsmcp.assistant.harness.ChatListener;
import com.osrsmcp.assistant.harness.Settings;
import com.osrsmcp.assistant.mcp.McpClient;
import com.osrsmcp.assistant.mcp.McpTool;
import com.osrsmcp.assistant.tools.AssistantTool;
import com.osrsmcp.assistant.tools.GameStateTools;
import com.osrsmcp.assistant.tools.McpAssistantTool;
import com.osrsmcp.assistant.ui.AssistantPanel;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import okhttp3.OkHttpClient;

@Slf4j
@PluginDescriptor(
	name = "OSRS Assistant",
	description = "Chat with Claude about your account, using the osrs-mcp server and live client data",
	tags = {"ai", "claude", "assistant", "chat", "wiki", "mcp"}
)
public class OsrsAssistantPlugin extends Plugin
{
	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private ClientToolbar clientToolbar;

	@Inject
	private ItemManager itemManager;

	@Inject
	private OsrsAssistantConfig config;

	private final ObjectMapper mapper = new ObjectMapper();
	private AssistantPanel panel;
	private NavigationButton navButton;
	private ExecutorService chatExecutor;
	private ExecutorService toolExecutor;
	private OkHttpClient http;
	private GameStateTools gameState;

	// Written only on chatExecutor; read elsewhere only to cancel.
	private volatile ChatHarness harness;
	private AnthropicClient anthropic;

	@Provides
	OsrsAssistantConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(OsrsAssistantConfig.class);
	}

	@Override
	protected void startUp()
	{
		chatExecutor = Executors.newSingleThreadExecutor(r -> daemon(r, "osrs-assistant-chat"));
		toolExecutor = Executors.newFixedThreadPool(4, r -> daemon(r, "osrs-assistant-tools"));
		http = new OkHttpClient.Builder()
			.callTimeout(60, TimeUnit.SECONDS)
			.build();
		gameState = new GameStateTools(client, clientThread, itemManager, mapper);

		panel = new AssistantPanel();
		panel.setOnSend(this::send);
		panel.setOnStop(this::stop);
		panel.setOnNewChat(this::newChat);
		navButton = NavigationButton.builder()
			.tooltip("OSRS Assistant")
			.icon(icon())
			.priority(8)
			.panel(panel)
			.build();
		clientToolbar.addNavigation(navButton);
	}

	@Override
	protected void shutDown()
	{
		clientToolbar.removeNavigation(navButton);
		ChatHarness running = harness;
		if (running != null)
		{
			running.cancel();
		}
		chatExecutor.submit(this::closeSession);
		chatExecutor.shutdown();
		toolExecutor.shutdownNow();
		http.dispatcher().executorService().shutdown();
		http.connectionPool().evictAll();
		panel.dispose();
		panel = null;
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!OsrsAssistantConfig.GROUP.equals(event.getGroup()))
		{
			return;
		}
		chatExecutor.submit(() -> {
			if (harness != null)
			{
				closeSession();
				panel.addNotice("Settings changed. Your next message starts a new conversation.");
			}
		});
	}

	private void send(String text)
	{
		panel.addUserMessage(text);
		panel.setBusy(true);
		chatExecutor.submit(() -> {
			try
			{
				if (harness == null)
				{
					panel.setStatus("Connecting…");
					harness = openSession();
				}
				harness.send(text, listener());
			}
			catch (Exception e)
			{
				log.warn("Couldn't start the assistant", e);
				closeSession();
				panel.addError(e.getMessage() == null ? e.toString() : e.getMessage());
			}
			finally
			{
				panel.setBusy(false);
			}
		});
	}

	private void stop()
	{
		ChatHarness running = harness;
		if (running != null)
		{
			running.cancel();
		}
	}

	private void newChat()
	{
		stop();
		panel.clear();
		chatExecutor.submit(this::closeSession);
	}

	/** Connects to Claude and the MCP server and gathers the tools. Runs on chatExecutor. */
	private ChatHarness openSession() throws Exception
	{
		String apiKey = config.apiKey().trim();
		try
		{
			anthropic = apiKey.isEmpty()
				? AnthropicOkHttpClient.fromEnv()
				: AnthropicOkHttpClient.builder().apiKey(apiKey).build();
		}
		catch (Exception e)
		{
			throw new IllegalStateException("No Anthropic credentials. Set the API key in the plugin settings, "
				+ "or set ANTHROPIC_API_KEY before starting RuneLite.", e);
		}

		List<AssistantTool> tools = new ArrayList<>();
		if (config.liveTools())
		{
			tools.addAll(gameState.tools());
		}

		String serverInstructions = null;
		String url = config.mcpUrl().trim();
		if (!url.isEmpty())
		{
			try
			{
				McpClient mcp = new McpClient(http, mapper, url, config.mcpToken().trim());
				mcp.initialize();
				for (McpTool tool : mcp.listTools())
				{
					tools.add(new McpAssistantTool(mcp, tool, gameState::playerName));
				}
				serverInstructions = mcp.getInstructions();
			}
			catch (Exception e)
			{
				log.warn("Couldn't connect to the MCP server at {}", url, e);
				panel.addNotice("Couldn't connect to the OSRS MCP server (" + e.getMessage() + "). "
					+ (config.liveTools() ? "Answering with live client data only." : "Answering without tools."));
			}
		}

		Settings settings = new Settings(config.model().trim(), config.effort().name(), config.showThinking());
		ChatHarness created = new ChatHarness(anthropic, mapper, toolExecutor, settings, tools,
			SystemPrompt.build(serverInstructions), gameState::playerSummary);
		log.debug("Assistant session with tools {}", created.toolNames());
		return created;
	}

	private void closeSession()
	{
		harness = null;
		if (anthropic != null)
		{
			try
			{
				anthropic.close();
			}
			catch (Exception e)
			{
				log.debug("Closing the Anthropic client", e);
			}
			anthropic = null;
		}
	}

	private ChatListener listener()
	{
		return new ChatListener()
		{
			@Override
			public void onTextDelta(String text)
			{
				panel.appendAnswer(text);
			}

			@Override
			public void onThinkingDelta(String text)
			{
				panel.appendThinking(text);
			}

			@Override
			public void onToolCall(String toolName)
			{
				panel.breakAnswer();
				panel.setStatus("Using " + toolName + "…");
			}

			@Override
			public void onStatus(String status)
			{
				panel.setStatus(status);
			}

			@Override
			public void onNotice(String notice)
			{
				panel.addNotice(notice);
			}

			@Override
			public void onTurnComplete()
			{
				panel.setStatus(null);
			}

			@Override
			public void onError(String message)
			{
				panel.addError(message);
			}
		};
	}

	private static Thread daemon(Runnable runnable, String name)
	{
		Thread thread = new Thread(runnable, name);
		thread.setDaemon(true);
		return thread;
	}

	/** A small orange speech bubble for the sidebar. */
	private static BufferedImage icon()
	{
		BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = image.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setColor(new Color(0xFF981F));
		g.fillRoundRect(1, 2, 14, 10, 6, 6);
		g.fillPolygon(new int[]{4, 9, 4}, new int[]{10, 10, 15}, 3);
		g.setColor(new Color(0x2B2B2B));
		g.setStroke(new BasicStroke(1.2f));
		g.fillOval(4, 6, 2, 2);
		g.fillOval(7, 6, 2, 2);
		g.fillOval(10, 6, 2, 2);
		g.dispose();
		return image;
	}
}
