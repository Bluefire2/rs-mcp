package com.osrsmcp.assistant.harness;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicException;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUnion;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osrsmcp.assistant.tools.AssistantTool;
import com.osrsmcp.assistant.tools.ToolOutput;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * The agent loop: sends the conversation to Claude with every tool attached, runs the tools Claude
 * asks for, sends the results back, and repeats until Claude answers.
 *
 * <p>One instance holds one conversation. {@link #send} blocks, so call it off the Swing and client
 * threads, one call at a time.
 */
@Slf4j
public class ChatHarness
{
	/** Tool round trips allowed in one user turn before the harness stops asking. */
	static final int MAX_STEPS = 20;
	private static final long MAX_TOKENS = 32000L;

	/** Models that accept server-side refusal fallbacks (`fallbacks: "default"`). */
	private static final Set<String> FALLBACK_MODELS = new HashSet<>(Arrays.asList(
		"claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1"));

	private final AnthropicClient anthropic;
	private final ObjectMapper mapper;
	private final ExecutorService toolExecutor;
	private final Settings settings;
	private final Map<String, AssistantTool> tools = new LinkedHashMap<>();
	private final List<BetaToolUnion> toolDefinitions = new ArrayList<>();
	private final String systemPrompt;
	private final Supplier<String> gameContext;
	private final List<BetaMessageParam> history = new ArrayList<>();

	private String lastContext;
	private volatile StreamResponse<BetaRawMessageStreamEvent> activeStream;
	private volatile boolean cancelled;

	public ChatHarness(
		AnthropicClient anthropic,
		ObjectMapper mapper,
		ExecutorService toolExecutor,
		Settings settings,
		List<AssistantTool> tools,
		String systemPrompt,
		Supplier<String> gameContext)
	{
		this.anthropic = anthropic;
		this.mapper = mapper;
		this.toolExecutor = toolExecutor;
		this.settings = settings;
		this.systemPrompt = systemPrompt;
		this.gameContext = gameContext;
		for (AssistantTool tool : tools)
		{
			// First definition of a name wins, so a server tool can't shadow a live one.
			if (this.tools.putIfAbsent(tool.name(), tool) == null)
			{
				toolDefinitions.add(BetaToolUnion.ofBetaTool(toBetaTool(tool)));
			}
		}
	}

	public List<String> toolNames()
	{
		return Collections.unmodifiableList(new ArrayList<>(tools.keySet()));
	}

	/** Stops the turn in progress, if any. The partial turn is dropped from the conversation. */
	public void cancel()
	{
		cancelled = true;
		StreamResponse<BetaRawMessageStreamEvent> stream = activeStream;
		if (stream != null)
		{
			try
			{
				stream.close();
			}
			catch (Exception e)
			{
				log.debug("Closing the stream", e);
			}
		}
	}

	/**
	 * Runs one user turn to completion. On failure or cancellation the whole turn is removed from
	 * the conversation, so the next message starts from a consistent history.
	 */
	public void send(String userText, ChatListener listener)
	{
		cancelled = false;
		int historySize = history.size();
		String previousContext = lastContext;
		try
		{
			history.add(userMessage(userText));
			runTurn(listener);
			listener.onTurnComplete();
		}
		catch (Exception e)
		{
			rollBack(historySize, previousContext);
			if (cancelled)
			{
				listener.onError("Stopped.");
			}
			else
			{
				log.warn("Assistant turn failed", e);
				listener.onError(describe(e));
			}
		}
		finally
		{
			activeStream = null;
		}
	}

	private void runTurn(ChatListener listener) throws Exception
	{
		for (int step = 0; step < MAX_STEPS; step++)
		{
			listener.onStatus(step == 0 ? "Thinking…" : "Reading the results…");
			BetaMessage message = streamOnce(listener);
			history.add(message.toParam());

			BetaStopReason stopReason = message.stopReason().orElse(null);
			if (BetaStopReason.REFUSAL.equals(stopReason))
			{
				throw new TurnException("Claude declined to answer that"
					+ message.stopDetails().flatMap(d -> d.category()).map(c -> " (" + c + ")").orElse("")
					+ ". Try rephrasing the question.");
			}
			if (BetaStopReason.PAUSE_TURN.equals(stopReason))
			{
				continue;
			}
			if (!BetaStopReason.TOOL_USE.equals(stopReason))
			{
				if (BetaStopReason.MAX_TOKENS.equals(stopReason))
				{
					// A tool call cut off mid-way has no result to pair with, and the API rejects that history.
					if (message.content().stream().anyMatch(BetaContentBlock::isToolUse))
					{
						throw new TurnException("The answer hit the length limit in the middle of a tool call. Try a narrower question.");
					}
					listener.onNotice("The answer hit the length limit and was cut off.");
				}
				return;
			}

			List<BetaToolUseBlock> calls = new ArrayList<>();
			for (BetaContentBlock block : message.content())
			{
				block.toolUse().ifPresent(calls::add);
			}
			history.add(BetaMessageParam.ofUserOfContentBlockParams(runTools(calls, listener)));
		}
		throw new TurnException("Stopped after " + MAX_STEPS + " tool calls without an answer. Try a narrower question.");
	}

	private BetaMessage streamOnce(ChatListener listener)
	{
		BetaMessageAccumulator accumulator = BetaMessageAccumulator.create();
		try (StreamResponse<BetaRawMessageStreamEvent> stream = anthropic.beta().messages().createStreaming(buildParams()))
		{
			activeStream = stream;
			if (cancelled)
			{
				throw new TurnException("Stopped.");
			}
			Iterator<BetaRawMessageStreamEvent> events = stream.stream().iterator();
			while (events.hasNext())
			{
				BetaRawMessageStreamEvent event = events.next();
				accumulator.accumulate(event);
				event.contentBlockStart().ifPresent(start ->
					start.contentBlock().toolUse().ifPresent(use -> listener.onStatus("Using " + use.name() + "…")));
				event.contentBlockDelta().ifPresent(delta -> {
					delta.delta().text().ifPresent(text -> listener.onTextDelta(text.text()));
					delta.delta().thinking().ifPresent(thinking -> listener.onThinkingDelta(thinking.thinking()));
				});
			}
		}
		finally
		{
			activeStream = null;
		}
		if (cancelled)
		{
			throw new TurnException("Stopped.");
		}
		return accumulator.message();
	}

	MessageCreateParams buildParams()
	{
		MessageCreateParams.Builder params = MessageCreateParams.builder()
			.model(settings.getModel())
			.maxTokens(MAX_TOKENS)
			.systemOfBetaTextBlockParams(Collections.singletonList(
				BetaTextBlockParam.builder().text(systemPrompt).build()))
			.tools(toolDefinitions)
			.messages(history)
			// Caches tools + system + the conversation so far; each turn only pays for what's new.
			.cacheControl(BetaCacheControlEphemeral.builder().build())
			.outputConfig(BetaOutputConfig.builder().effort(effort(settings.getEffort())).build());
		if (settings.isShowThinking())
		{
			params.thinking(BetaThinkingConfigAdaptive.builder()
				.display(BetaThinkingConfigAdaptive.Display.SUMMARIZED)
				.build());
		}
		if (FALLBACK_MODELS.contains(settings.getModel()))
		{
			// If a safety classifier declines, the API retries on a fallback model in the same call.
			params.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
			params.fallbacksDefault();
		}
		return params.build();
	}

	private List<BetaContentBlockParam> runTools(List<BetaToolUseBlock> calls, ChatListener listener) throws Exception
	{
		List<Future<ToolOutput>> pending = new ArrayList<>();
		for (BetaToolUseBlock call : calls)
		{
			listener.onToolCall(call.name());
			pending.add(toolExecutor.submit(() -> runTool(call)));
		}
		List<BetaContentBlockParam> results = new ArrayList<>();
		for (int i = 0; i < calls.size(); i++)
		{
			if (cancelled)
			{
				throw new TurnException("Stopped.");
			}
			ToolOutput output = pending.get(i).get();
			results.add(BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder()
				.toolUseId(calls.get(i).id())
				.content(output.getText())
				.isError(output.isError())
				.build()));
		}
		return results;
	}

	ToolOutput runTool(BetaToolUseBlock call)
	{
		AssistantTool tool = tools.get(call.name());
		if (tool == null)
		{
			return ToolOutput.error("There is no tool named " + call.name() + ".");
		}
		JsonNode input;
		try
		{
			// Inputs stream in eagerly and the API doesn't validate them; a cut-off stream can even parse as {}.
			input = mapper.valueToTree(call._input().convert(Object.class));
		}
		catch (Exception e)
		{
			input = null;
		}
		String problem = input == null || !input.isObject()
			? "it wasn't a JSON object"
			: InputCheck.problem(tool.inputSchema(), input);
		if (problem != null)
		{
			return ToolOutput.error("INVALID_JSON: the tool input didn't match the schema (" + problem
				+ "). Call the tool again with complete input.");
		}
		try
		{
			return tool.run(input);
		}
		catch (Exception e)
		{
			log.debug("Tool {} failed", call.name(), e);
			return ToolOutput.error(call.name() + " failed: " + Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
		}
	}

	/** The user's text, preceded by the live game context when it changed since the last turn. */
	private BetaMessageParam userMessage(String userText)
	{
		String context = null;
		try
		{
			context = gameContext.get();
		}
		catch (Exception e)
		{
			log.debug("Couldn't read the game context", e);
		}
		String text = userText;
		if (context != null && !context.equals(lastContext))
		{
			text = "<game_context>\n" + context + "\n</game_context>\n\n" + userText;
			lastContext = context;
		}
		return BetaMessageParam.ofUser(text);
	}

	private void rollBack(int historySize, String previousContext)
	{
		while (history.size() > historySize)
		{
			history.remove(history.size() - 1);
		}
		lastContext = previousContext;
	}

	private BetaTool toBetaTool(AssistantTool tool)
	{
		JsonNode schema = tool.inputSchema();
		BetaTool.InputSchema.Builder input = BetaTool.InputSchema.builder();
		if (schema.has("properties"))
		{
			input.properties(JsonValue.from(mapper.convertValue(schema.get("properties"), Object.class)));
		}
		if (schema.has("required"))
		{
			List<String> required = new ArrayList<>();
			schema.get("required").forEach(r -> required.add(r.asText()));
			input.required(required);
		}
		for (Map.Entry<String, JsonNode> field : schema.properties())
		{
			String key = field.getKey();
			if (!key.equals("type") && !key.equals("properties") && !key.equals("required"))
			{
				input.putAdditionalProperty(key, JsonValue.from(mapper.convertValue(field.getValue(), Object.class)));
			}
		}
		return BetaTool.builder()
			.name(tool.name())
			.description(tool.description())
			.inputSchema(input.build())
			.eagerInputStreaming(true)
			.build();
	}

	private static BetaOutputConfig.Effort effort(String effort)
	{
		switch (effort)
		{
			case "LOW":
				return BetaOutputConfig.Effort.LOW;
			case "HIGH":
				return BetaOutputConfig.Effort.HIGH;
			default:
				return BetaOutputConfig.Effort.MEDIUM;
		}
	}

	static String describe(Exception e)
	{
		Throwable cause = e;
		while (cause.getCause() != null && !(cause instanceof AnthropicException) && !(cause instanceof TurnException))
		{
			cause = cause.getCause();
		}
		if (cause instanceof TurnException)
		{
			return cause.getMessage();
		}
		if (cause instanceof com.anthropic.errors.UnauthorizedException)
		{
			return "Anthropic rejected the API key. Check it in the plugin settings.";
		}
		if (cause instanceof com.anthropic.errors.RateLimitException)
		{
			return "Rate limited by the Anthropic API, even after retries. Wait a minute and try again.";
		}
		if (cause instanceof com.anthropic.errors.NotFoundException)
		{
			return "The Anthropic API didn't recognize the request. Check the model name in the plugin settings.";
		}
		if (cause instanceof com.anthropic.errors.BadRequestException)
		{
			return "The Anthropic API refused the request: " + cause.getMessage();
		}
		if (cause instanceof com.anthropic.errors.InternalServerException)
		{
			return "The Anthropic API had a server error. Try again shortly.";
		}
		if (cause instanceof com.anthropic.errors.AnthropicIoException)
		{
			return "Couldn't reach the Anthropic API: " + cause.getMessage();
		}
		return Objects.toString(cause.getMessage(), cause.getClass().getSimpleName());
	}

	/** A turn that ended in a way the user should be told about in plain words. */
	static class TurnException extends RuntimeException
	{
		TurnException(String message)
		{
			super(message);
		}
	}
}
