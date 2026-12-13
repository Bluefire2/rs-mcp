package com.osrsmcp.assistant;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.inject.Provides;
import com.osrsmcp.assistant.ask.AskClient;
import com.osrsmcp.assistant.ask.AskListener;
import com.osrsmcp.assistant.game.GameSnapshot;
import com.osrsmcp.assistant.ui.AssistantPanel;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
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

/**
 * A chat panel for the osrs-mcp server's assistant. The server runs the model and its tools; the
 * plugin sends each question with the logged-in character and a snapshot of the game, and shows
 * the answer as it streams back.
 */
@Slf4j
@PluginDescriptor(
	name = "OSRS Assistant",
	description = "Chat with an AI assistant about your account, using the osrs-mcp server and live client data",
	tags = {"ai", "assistant", "chat", "wiki", "gemini"}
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
	private OkHttpClient okHttpClient;

	@Inject
	private Gson gson;

	@Inject
	private OsrsAssistantConfig config;

	private AssistantPanel panel;
	private NavigationButton navButton;
	private ExecutorService chatExecutor;
	private OkHttpClient http;
	private GameSnapshot game;

	// Replaced on chatExecutor; read elsewhere only to cancel.
	private volatile AskClient conversation;

	@Provides
	OsrsAssistantConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(OsrsAssistantConfig.class);
	}

	@Override
	protected void startUp()
	{
		chatExecutor = Executors.newSingleThreadExecutor(r -> daemon(r, "osrs-assistant-chat"));
		// An answer streams for as long as the model works; only a long silence is a failure.
		http = okHttpClient.newBuilder()
			.readTimeout(2, TimeUnit.MINUTES)
			.build();
		game = new GameSnapshot(client, clientThread, itemManager);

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
		stop();
		conversation = null;
		chatExecutor.shutdownNow();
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
			if (conversation != null)
			{
				conversation = null;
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
				String url = config.askUrl().trim();
				String token = config.token().trim();
				if (url.isEmpty() || token.isEmpty())
				{
					panel.addError("Set the server URL and token in the plugin settings first. Whoever runs "
						+ "the osrs-mcp server can give you both.");
					return;
				}
				if (conversation == null)
				{
					conversation = new AskClient(http, gson, url, token);
				}
				panel.setStatus("Thinking…");
				JsonObject player = game.player();
				JsonObject live = config.liveTools() ? game.live() : null;
				conversation.ask(text, player, live, listener());
			}
			catch (Exception e)
			{
				log.warn("The assistant failed", e);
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
		AskClient running = conversation;
		if (running != null)
		{
			running.cancel();
		}
	}

	private void newChat()
	{
		AskClient running = conversation;
		if (running != null)
		{
			running.cancel();
			running.reset();
		}
		panel.clear();
	}

	private AskListener listener()
	{
		return new AskListener()
		{
			@Override
			public void onText(String text)
			{
				panel.setStatus(null);
				panel.appendAnswer(text);
			}

			@Override
			public void onTool(String name)
			{
				panel.breakAnswer();
				panel.setStatus(toolStatus(name));
			}

			@Override
			public void onDone()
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

	/** "Checking get_live_bank…" reads badly; say what the tool looks at. */
	static String toolStatus(String name)
	{
		if (name.startsWith("get_live_"))
		{
			return "Checking your game client…";
		}
		if (name.contains("wiki"))
		{
			return "Reading the OSRS Wiki…";
		}
		if (name.contains("price"))
		{
			return "Checking Grand Exchange prices…";
		}
		return "Looking up " + name.replaceFirst("^get_", "").replace('_', ' ') + "…";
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
