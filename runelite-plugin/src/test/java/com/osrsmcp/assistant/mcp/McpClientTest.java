package com.osrsmcp.assistant.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class McpClientTest
{
	private final ObjectMapper mapper = new ObjectMapper();
	private MockWebServer server;
	private McpClient client;

	@Before
	public void setUp() throws Exception
	{
		server = new MockWebServer();
		server.start();
		client = new McpClient(new OkHttpClient(), mapper, server.url("/public/mcp").toString(), "secret-token");
	}

	@After
	public void tearDown() throws Exception
	{
		server.shutdown();
	}

	private static MockResponse json(String body)
	{
		return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
	}

	private static MockResponse sse(String... events)
	{
		StringBuilder body = new StringBuilder();
		for (String event : events)
		{
			body.append("event: message\n").append("data: ").append(event).append("\n\n");
		}
		return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body.toString());
	}

	private void enqueueInitialize()
	{
		server.enqueue(sse("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\","
			+ "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"osrs\"},\"instructions\":\"Always pass the name.\"}}")
			.setHeader("Mcp-Session-Id", "session-1"));
		server.enqueue(new MockResponse().setResponseCode(202));
	}

	@Test
	public void initializeSendsTokenAndKeepsSessionAndVersion() throws Exception
	{
		enqueueInitialize();
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":["
			+ "{\"name\":\"get_stats\",\"description\":\"Levels\",\"inputSchema\":{\"type\":\"object\","
			+ "\"properties\":{\"rsn\":{\"type\":\"string\"}},\"required\":[\"rsn\"]}}]}}"));

		client.initialize();
		List<McpTool> tools = client.listTools();

		assertEquals("Always pass the name.", client.getInstructions());
		assertEquals(1, tools.size());
		assertEquals("get_stats", tools.get(0).getName());
		assertEquals("rsn", tools.get(0).getInputSchema().path("required").get(0).asText());

		RecordedRequest init = server.takeRequest();
		assertEquals("Bearer secret-token", init.getHeader("Authorization"));
		assertTrue(init.getHeader("Accept").contains("text/event-stream"));
		JsonNode initBody = mapper.readTree(init.getBody().readUtf8());
		assertEquals("initialize", initBody.path("method").asText());
		assertEquals(McpClient.PROTOCOL_VERSION, initBody.path("params").path("protocolVersion").asText());
		assertNull(init.getHeader("Mcp-Session-Id"));

		RecordedRequest initialized = server.takeRequest();
		JsonNode notification = mapper.readTree(initialized.getBody().readUtf8());
		assertEquals("notifications/initialized", notification.path("method").asText());
		assertFalse(notification.has("id"));
		assertEquals("session-1", initialized.getHeader("Mcp-Session-Id"));

		RecordedRequest list = server.takeRequest();
		assertEquals("session-1", list.getHeader("Mcp-Session-Id"));
		assertEquals("2025-06-18", list.getHeader("MCP-Protocol-Version"));
	}

	@Test
	public void listToolsFollowsCursor() throws Exception
	{
		enqueueInitialize();
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"a\",\"inputSchema\":{}}],\"nextCursor\":\"page2\"}}"));
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"tools\":[{\"name\":\"b\",\"inputSchema\":{}}]}}"));

		List<McpTool> tools = client.listTools();

		assertEquals(2, tools.size());
		assertEquals("b", tools.get(1).getName());
		server.takeRequest();
		server.takeRequest();
		server.takeRequest();
		JsonNode second = mapper.readTree(server.takeRequest().getBody().readUtf8());
		assertEquals("page2", second.path("params").path("cursor").asText());
	}

	@Test
	public void callToolSkipsNotificationsInTheEventStream() throws Exception
	{
		enqueueInitialize();
		server.enqueue(sse(
			"{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":1}}",
			"{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"overall\\\":2277}\"}],"
				+ "\"structuredContent\":{\"overall\":2277},\"isError\":false}}"));

		McpToolResult result = client.callTool("get_stats", mapper.readTree("{\"rsn\":\"Lynx Titan\"}"));

		assertEquals("{\"overall\":2277}", result.getText());
		assertFalse(result.isError());
	}

	@Test
	public void callToolReportsToolErrors() throws Exception
	{
		enqueueInitialize();
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Player not found\"}],\"isError\":true}}"));

		McpToolResult result = client.callTool("get_stats", null);

		assertEquals("Player not found", result.getText());
		assertTrue(result.isError());
	}

	@Test
	public void callToolFallsBackToStructuredContent() throws Exception
	{
		enqueueInitialize();
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[],\"structuredContent\":{\"a\":1}}}"));

		assertEquals("{\"a\":1}", client.callTool("x", null).getText());
	}

	@Test
	public void reinitializesWhenTheSessionExpires() throws Exception
	{
		enqueueInitialize();
		server.enqueue(new MockResponse().setResponseCode(404));
		server.enqueue(sse("{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"protocolVersion\":\"2025-11-25\"}}")
			.setHeader("Mcp-Session-Id", "session-2"));
		server.enqueue(new MockResponse().setResponseCode(202));
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":4,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}"));

		assertEquals("ok", client.callTool("x", null).getText());
		for (int i = 0; i < 5; i++)
		{
			RecordedRequest request = server.takeRequest();
			if (i == 4)
			{
				assertEquals("session-2", request.getHeader("Mcp-Session-Id"));
			}
		}
	}

	@Test
	public void rejectedTokenSaysSo() throws Exception
	{
		server.enqueue(new MockResponse().setResponseCode(401));
		try
		{
			client.initialize();
			fail("expected an exception");
		}
		catch (McpClient.McpException e)
		{
			assertTrue(e.getMessage().contains("rejected the bearer token"));
		}
	}

	@Test
	public void jsonRpcErrorsBecomeExceptions() throws Exception
	{
		enqueueInitialize();
		server.enqueue(json("{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32602,\"message\":\"Unknown tool\"}}"));
		try
		{
			client.callTool("nope", null);
			fail("expected an exception");
		}
		catch (McpClient.McpException e)
		{
			assertEquals("MCP error -32602: Unknown tool", e.getMessage());
		}
	}

	@Test
	public void eventStreamDataCanSpanLines() throws Exception
	{
		String raw = "event: message\ndata: {\"jsonrpc\":\"2.0\",\ndata: \"id\":7,\"result\":{}}\n\n";
		JsonNode message = client.findInEventStream(raw, 7);
		assertEquals(7, message.path("id").asInt());
	}
}
