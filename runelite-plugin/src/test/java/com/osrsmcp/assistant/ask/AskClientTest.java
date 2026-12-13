package com.osrsmcp.assistant.ask;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The client against a stand-in for POST /api/ask, in the server's own SSE format. */
public class AskClientTest
{
	private final Gson gson = new Gson();
	private MockWebServer server;
	private AskClient client;

	@Before
	public void setUp() throws Exception
	{
		server = new MockWebServer();
		server.start();
		client = new AskClient(new OkHttpClient(), gson, server.url("/public/api/ask").toString(), "tok");
	}

	@After
	public void tearDown() throws Exception
	{
		server.shutdown();
	}

	private static String event(String name, String json)
	{
		return "event: " + name + "\ndata: " + json + "\n\n";
	}

	private static MockResponse stream(String body)
	{
		return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
	}

	private static String doneWith(int messages)
	{
		StringBuilder history = new StringBuilder("[");
		for (int i = 0; i < messages; i++)
		{
			history.append(i == 0 ? "" : ",").append("{\"role\":\"").append(i % 2 == 0 ? "user" : "model")
				.append("\",\"parts\":[{\"text\":\"m").append(i).append("\"}]}");
		}
		return event("done", "{\"history\":" + history + "],\"finish_reason\":\"STOP\"}");
	}

	private Recorder ask(String question, JsonObject player, JsonObject live)
	{
		Recorder recorder = new Recorder();
		client.ask(question, player, live, recorder);
		return recorder;
	}

	@Test
	public void streamsAnAnswerAndCarriesTheHistoryIntoTheNextQuestion() throws Exception
	{
		server.enqueue(stream(event("tool", "{\"name\":\"get_live_bank\",\"args\":{}}")
			+ event("text", "{\"text\":\"You have \"}")
			+ event("text", "{\"text\":\"**3** whips.\"}")
			+ doneWith(4)));
		server.enqueue(stream(event("text", "{\"text\":\"Yes.\"}") + doneWith(6)));

		JsonObject player = new JsonObject();
		player.addProperty("name", "Lynx Titan");
		player.addProperty("account_type", "ironman");
		JsonObject live = new JsonObject();
		live.add("bank", gson.toJsonTree(new Object[0]));

		Recorder first = ask("How many whips?", player, live);
		assertEquals("[tool get_live_bank, text You have , text **3** whips., done]", first.events.toString());
		assertEquals(4, client.historySize());

		RecordedRequest sent = server.takeRequest(1, TimeUnit.SECONDS);
		assertEquals("POST", sent.getMethod());
		assertEquals("/public/api/ask", sent.getPath());
		assertEquals("Bearer tok", sent.getHeader("Authorization"));
		JsonObject body = gson.fromJson(sent.getBody().readUtf8(), JsonObject.class);
		assertEquals("How many whips?", body.get("question").getAsString());
		assertEquals(0, body.getAsJsonArray("history").size());
		assertEquals("Lynx Titan", body.getAsJsonObject("player").get("name").getAsString());
		assertTrue(body.getAsJsonObject("live").has("bank"));

		Recorder second = ask("Sure?", null, null);
		assertEquals("[text Yes., done]", second.events.toString());
		JsonObject next = gson.fromJson(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8(), JsonObject.class);
		assertEquals(4, next.getAsJsonArray("history").size());
		assertEquals("m3", next.getAsJsonArray("history").get(3).getAsJsonObject()
			.getAsJsonArray("parts").get(0).getAsJsonObject().get("text").getAsString());
		assertFalse(next.has("player"));
		assertFalse(next.has("live"));
		assertEquals(6, client.historySize());
	}

	@Test
	public void anErrorEventLeavesTheConversationAsItWas()
	{
		server.enqueue(stream(doneWith(2)));
		server.enqueue(stream(event("text", "{\"text\":\"Partial\"}")
			+ event("error", "{\"message\":\"Gemini API error (429): Resource exhausted.\"}")));

		ask("one", null, null);
		Recorder failed = ask("two", null, null);

		assertEquals("[text Partial, error Gemini API error (429): Resource exhausted.]", failed.events.toString());
		assertEquals(2, client.historySize());
	}

	@Test
	public void aStreamThatEndsEarlyIsAnError()
	{
		server.enqueue(stream(event("text", "{\"text\":\"Half an ans\"}")));

		Recorder recorder = ask("q", null, null);

		assertEquals("[text Half an ans, error The connection closed before the answer was finished.]",
			recorder.events.toString());
		assertEquals(0, client.historySize());
	}

	@Test
	public void httpErrorsAreExplained()
	{
		server.enqueue(new MockResponse().setResponseCode(401).setBody("{\"error\":\"unauthorized\"}"));
		server.enqueue(new MockResponse().setResponseCode(404).setBody("{\"error\":\"not enabled\"}"));
		server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"invalid request: question\"}"));

		assertTrue(ask("q", null, null).events.get(0).contains("rejected the token"));
		assertTrue(ask("q", null, null).events.get(0).contains("GEMINI_API_KEY"));
		assertEquals("error The server answered 400: invalid request: question", ask("q", null, null).events.get(0));
	}

	@Test
	public void stoppingMidAnswerSaysSo() throws Exception
	{
		server.enqueue(stream(event("text", "{\"text\":\"Starting\"}") + doneWith(2))
			.throttleBody(16, 1, TimeUnit.SECONDS));

		Thread stopper = new Thread(() -> {
			try
			{
				Thread.sleep(300);
			}
			catch (InterruptedException e)
			{
				return;
			}
			client.cancel();
		});
		stopper.start();
		Recorder recorder = ask("q", null, null);
		stopper.join();

		List<String> events = recorder.events;
		assertEquals("error Stopped.", events.get(events.size() - 1));
		assertEquals(0, client.historySize());
	}

	@Test
	public void resetForgetsTheConversation()
	{
		server.enqueue(stream(doneWith(2)));
		ask("q", null, null);
		assertEquals(2, client.historySize());

		client.reset();

		assertEquals(0, client.historySize());
	}

	@Test
	public void aBadUrlIsReportedNotThrown()
	{
		AskClient broken = new AskClient(new OkHttpClient(), gson, "not a url", "tok");
		Recorder recorder = new Recorder();

		broken.ask("q", null, null, recorder);

		assertEquals("[error The server URL in the plugin settings isn't a valid URL.]", recorder.events.toString());
	}

	private static class Recorder implements AskListener
	{
		final List<String> events = new ArrayList<>();

		@Override
		public void onText(String text)
		{
			events.add("text " + text);
		}

		@Override
		public void onTool(String name)
		{
			events.add("tool " + name);
		}

		@Override
		public void onDone()
		{
			events.add("done");
		}

		@Override
		public void onError(String message)
		{
			events.add("error " + message);
		}
	}
}
