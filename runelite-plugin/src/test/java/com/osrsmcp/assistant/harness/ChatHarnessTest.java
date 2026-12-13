package com.osrsmcp.assistant.harness;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osrsmcp.assistant.tools.AssistantTool;
import com.osrsmcp.assistant.tools.ToolOutput;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Runs the agent loop against a fake Messages API that streams the same event shapes the real one
 * does, with a fake tool, so the whole request → tool → result → answer cycle is exercised.
 */
public class ChatHarnessTest
{
	private final ObjectMapper mapper = new ObjectMapper();
	private MockWebServer server;
	private AnthropicClient anthropic;
	private ExecutorService executor;
	private final List<JsonNode> toolInputs = new ArrayList<>();

	@Before
	public void setUp() throws Exception
	{
		server = new MockWebServer();
		server.start();
		anthropic = AnthropicOkHttpClient.builder()
			.apiKey("test-key")
			.baseUrl(server.url("/").toString())
			.maxRetries(0)
			.build();
		executor = Executors.newFixedThreadPool(2);
	}

	@After
	public void tearDown() throws Exception
	{
		anthropic.close();
		executor.shutdownNow();
		server.shutdown();
	}

	private ChatHarness harness(String model)
	{
		AssistantTool stats = new AssistantTool()
		{
			@Override
			public String name()
			{
				return "get_stats";
			}

			@Override
			public String description()
			{
				return "Levels";
			}

			@Override
			public JsonNode inputSchema()
			{
				try
				{
					return mapper.readTree("{\"type\":\"object\",\"properties\":{\"rsn\":{\"type\":\"string\"}},"
						+ "\"required\":[\"rsn\"],\"additionalProperties\":false}");
				}
				catch (Exception e)
				{
					throw new IllegalStateException(e);
				}
			}

			@Override
			public ToolOutput run(JsonNode input)
			{
				toolInputs.add(input);
				return ToolOutput.ok("{\"attack\":99}");
			}
		};
		return new ChatHarness(anthropic, mapper, executor, new Settings(model, "MEDIUM", false),
			Collections.singletonList(stats), "You are a test assistant.", () -> "Logged in as Zezima.");
	}

	private static String event(String type, String json)
	{
		return "event: " + type + "\ndata: " + json + "\n\n";
	}

	private static MockResponse stream(String... events)
	{
		return new MockResponse()
			.setHeader("Content-Type", "text/event-stream")
			.setBody(String.join("", events));
	}

	private static String messageStart()
	{
		return event("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
			+ "\"role\":\"assistant\",\"model\":\"claude-opus-5-5\",\"content\":[],\"stop_reason\":null,"
			+ "\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}");
	}

	private static String text(int index, String text)
	{
		return event("content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
			+ ",\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
			+ event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index
			+ ",\"delta\":{\"type\":\"text_delta\",\"text\":\"" + text + "\"}}")
			+ event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}");
	}

	private static String toolUse(int index, String id, String partialJson)
	{
		return event("content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
			+ ",\"content_block\":{\"type\":\"tool_use\",\"id\":\"" + id + "\",\"name\":\"get_stats\",\"input\":{}}}")
			+ event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index
			+ ",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":" + partialJson + "}}")
			+ event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}");
	}

	private static String messageEnd(String stopReason)
	{
		return event("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason
			+ "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":20}}")
			+ event("message_stop", "{\"type\":\"message_stop\"}");
	}

	private static class Recorder implements ChatListener
	{
		final StringBuilder text = new StringBuilder();
		final List<String> tools = new ArrayList<>();
		final List<String> errors = new ArrayList<>();
		boolean completed;

		@Override
		public void onTextDelta(String delta)
		{
			text.append(delta);
		}

		@Override
		public void onThinkingDelta(String delta)
		{
		}

		@Override
		public void onToolCall(String toolName)
		{
			tools.add(toolName);
		}

		@Override
		public void onStatus(String status)
		{
		}

		@Override
		public void onNotice(String notice)
		{
		}

		@Override
		public void onTurnComplete()
		{
			completed = true;
		}

		@Override
		public void onError(String message)
		{
			errors.add(message);
		}
	}

	private JsonNode body(RecordedRequest request) throws Exception
	{
		return mapper.readTree(request.getBody().readUtf8());
	}

	@Test
	public void runsAToolAndAnswers() throws Exception
	{
		server.enqueue(stream(messageStart(), text(0, "Checking."),
			toolUse(1, "toolu_1", "\"{\\\"rsn\\\": \\\"Zezima\\\"}\""), messageEnd("tool_use")));
		server.enqueue(stream(messageStart(), text(0, " You have 99 Attack."), messageEnd("end_turn")));

		Recorder recorder = new Recorder();
		harness("claude-opus-5-5").send("What's my attack?", recorder);

		assertTrue(recorder.errors.toString(), recorder.completed);
		assertEquals("Checking. You have 99 Attack.", recorder.text.toString());
		assertEquals(Collections.singletonList("get_stats"), recorder.tools);
		assertEquals("Zezima", toolInputs.get(0).path("rsn").asText());

		RecordedRequest first = server.takeRequest();
		assertTrue(first.getHeader("anthropic-beta").contains("server-side-fallback-2026-07-01"));
		JsonNode firstBody = body(first);
		assertEquals("claude-opus-5-5", firstBody.path("model").asText());
		assertTrue(firstBody.path("stream").asBoolean());
		assertEquals("default", firstBody.path("fallbacks").asText());
		assertEquals("medium", firstBody.path("output_config").path("effort").asText());
		assertEquals("ephemeral", firstBody.path("cache_control").path("type").asText());
		JsonNode tool = firstBody.path("tools").get(0);
		assertEquals("get_stats", tool.path("name").asText());
		assertTrue(tool.path("eager_input_streaming").asBoolean());
		assertFalse(tool.path("input_schema").path("additionalProperties").asBoolean(true));
		assertEquals("rsn", tool.path("input_schema").path("required").get(0).asText());
		String firstUser = firstBody.path("messages").get(0).path("content").asText();
		assertTrue(firstUser, firstUser.startsWith("<game_context>\nLogged in as Zezima.\n</game_context>"));
		assertTrue(firstUser.endsWith("What's my attack?"));

		JsonNode messages = body(server.takeRequest()).path("messages");
		assertEquals(3, messages.size());
		assertEquals("assistant", messages.get(1).path("role").asText());
		JsonNode result = messages.get(2).path("content").get(0);
		assertEquals("tool_result", result.path("type").asText());
		assertEquals("toolu_1", result.path("tool_use_id").asText());
		assertEquals("{\"attack\":99}", result.path("content").asText());
	}

	@Test
	public void gameContextIsOnlyResentWhenItChanges() throws Exception
	{
		server.enqueue(stream(messageStart(), text(0, "Hi."), messageEnd("end_turn")));
		server.enqueue(stream(messageStart(), text(0, "Again."), messageEnd("end_turn")));
		ChatHarness harness = harness("claude-opus-5-5");

		harness.send("hello", new Recorder());
		harness.send("again", new Recorder());

		server.takeRequest();
		JsonNode messages = body(server.takeRequest()).path("messages");
		assertEquals(3, messages.size());
		assertEquals("again", messages.get(2).path("content").asText());
	}

	@Test
	public void aFailedTurnLeavesNoTrace() throws Exception
	{
		server.enqueue(new MockResponse().setResponseCode(500)
			.setHeader("Content-Type", "application/json")
			.setBody("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"boom\"}}"));
		server.enqueue(stream(messageStart(), text(0, "Fine now."), messageEnd("end_turn")));
		ChatHarness harness = harness("claude-opus-5-5");

		Recorder failed = new Recorder();
		harness.send("first", failed);
		assertFalse(failed.completed);
		assertEquals(1, failed.errors.size());

		harness.send("second", new Recorder());
		server.takeRequest();
		JsonNode messages = body(server.takeRequest()).path("messages");
		assertEquals(1, messages.size());
		// The context wasn't delivered with the failed turn, so it is sent again.
		assertTrue(messages.get(0).path("content").asText().startsWith("<game_context>"));
	}

	@Test
	public void refusalIsReportedAndDropped() throws Exception
	{
		server.enqueue(stream(messageStart(), messageEnd("refusal")));
		Recorder recorder = new Recorder();
		harness("claude-opus-5-5").send("bad", recorder);
		assertFalse(recorder.completed);
		assertTrue(recorder.errors.get(0), recorder.errors.get(0).startsWith("Claude declined"));
	}

	@Test
	public void invalidToolInputIsReturnedAsAnError() throws Exception
	{
		server.enqueue(stream(messageStart(), toolUse(0, "toolu_1", "\"[1, 2]\""), messageEnd("tool_use")));
		server.enqueue(stream(messageStart(), text(0, "Sorry."), messageEnd("end_turn")));

		harness("claude-opus-5-5").send("x", new Recorder());

		server.takeRequest();
		JsonNode result = body(server.takeRequest()).path("messages").get(2).path("content").get(0);
		assertTrue(result.toString(), result.path("is_error").asBoolean());
		assertTrue(result.path("content").asText().startsWith("INVALID_JSON"));
		assertTrue(toolInputs.isEmpty());
	}

	@Test
	public void noFallbacksForModelsWithoutThem() throws Exception
	{
		server.enqueue(stream(messageStart(), text(0, "Hi."), messageEnd("end_turn")));
		harness("claude-haiku-5-5").send("hello", new Recorder());

		RecordedRequest request = server.takeRequest();
		String beta = request.getHeader("anthropic-beta");
		assertFalse(beta != null && beta.contains("server-side-fallback"));
		assertTrue(body(request).path("fallbacks").isMissingNode());
	}

	@Test
	public void aToolCallCutOffByMaxTokensDropsTheTurn() throws Exception
	{
		server.enqueue(stream(messageStart(), toolUse(0, "toolu_1", "\"{\\\"rsn\\\": \\\"Zez\""), messageEnd("max_tokens")));
		server.enqueue(stream(messageStart(), text(0, "Hi."), messageEnd("end_turn")));
		ChatHarness harness = harness("claude-opus-5-5");

		Recorder cut = new Recorder();
		harness.send("first", cut);
		assertFalse(cut.completed);
		assertTrue(cut.errors.get(0), cut.errors.get(0).contains("length limit"));
		assertTrue(toolInputs.isEmpty());

		harness.send("second", new Recorder());
		server.takeRequest();
		assertEquals(1, body(server.takeRequest()).path("messages").size());
	}
}
