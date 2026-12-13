package com.osrsmcp.assistant.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * A small MCP client for the Streamable HTTP transport: initialize, list tools, call a tool.
 *
 * <p>It speaks only what the osrs-mcp server needs: JSON-RPC requests over POST, answered either
 * as one JSON body or as a server-sent event stream. It doesn't open the optional GET stream for
 * server-initiated messages, and it advertises no client capabilities.
 */
public class McpClient
{
	public static final String PROTOCOL_VERSION = "2025-11-25";
	private static final MediaType JSON = MediaType.get("application/json");
	private static final String SESSION_HEADER = "Mcp-Session-Id";

	private final OkHttpClient http;
	private final ObjectMapper mapper;
	private final String url;
	private final String token;
	private final AtomicLong nextId = new AtomicLong(1);

	private volatile String sessionId;
	private volatile String negotiatedVersion;
	private volatile String instructions;

	public McpClient(OkHttpClient http, ObjectMapper mapper, String url, String token)
	{
		this.http = http;
		this.mapper = mapper;
		this.url = url;
		this.token = token;
	}

	/** Runs the initialize handshake. Safe to call again; it starts a new session. */
	public synchronized void initialize() throws IOException
	{
		sessionId = null;
		negotiatedVersion = null;
		ObjectNode params = mapper.createObjectNode();
		params.put("protocolVersion", PROTOCOL_VERSION);
		params.putObject("capabilities");
		ObjectNode info = params.putObject("clientInfo");
		info.put("name", "runelite-osrs-assistant");
		info.put("version", "0.1.0");

		JsonNode result = request("initialize", params, true);
		negotiatedVersion = result.path("protocolVersion").asText(PROTOCOL_VERSION);
		instructions = result.path("instructions").isTextual() ? result.get("instructions").asText() : null;
		notify("notifications/initialized");
	}

	/** The server's own usage notes from initialize, if it sent any. */
	public String getInstructions()
	{
		return instructions;
	}

	public List<McpTool> listTools() throws IOException
	{
		List<McpTool> tools = new ArrayList<>();
		String cursor = null;
		do
		{
			ObjectNode params = mapper.createObjectNode();
			if (cursor != null)
			{
				params.put("cursor", cursor);
			}
			JsonNode result = requestWithSession("tools/list", params);
			for (JsonNode tool : result.path("tools"))
			{
				tools.add(new McpTool(
					tool.path("name").asText(),
					tool.path("description").asText(""),
					tool.path("inputSchema")));
			}
			cursor = result.path("nextCursor").isTextual() ? result.get("nextCursor").asText() : null;
		}
		while (cursor != null && !cursor.isEmpty());
		return Collections.unmodifiableList(tools);
	}

	public McpToolResult callTool(String name, JsonNode arguments) throws IOException
	{
		ObjectNode params = mapper.createObjectNode();
		params.put("name", name);
		params.set("arguments", arguments == null || arguments.isNull() ? mapper.createObjectNode() : arguments);
		JsonNode result = requestWithSession("tools/call", params);

		StringBuilder text = new StringBuilder();
		for (JsonNode block : result.path("content"))
		{
			if ("text".equals(block.path("type").asText()))
			{
				if (text.length() > 0)
				{
					text.append('\n');
				}
				text.append(block.path("text").asText());
			}
		}
		// FastMCP mirrors structured output into a text block; fall back to it if there is none.
		if (text.length() == 0 && result.has("structuredContent"))
		{
			text.append(mapper.writeValueAsString(result.get("structuredContent")));
		}
		return new McpToolResult(text.toString(), result.path("isError").asBoolean(false));
	}

	/** Sends a request in the current session, re-initializing once if the server dropped it. */
	private JsonNode requestWithSession(String method, JsonNode params) throws IOException
	{
		if (negotiatedVersion == null)
		{
			initialize();
		}
		try
		{
			return request(method, params, false);
		}
		catch (SessionExpiredException e)
		{
			initialize();
			return request(method, params, false);
		}
	}

	private JsonNode request(String method, JsonNode params, boolean initializing) throws IOException
	{
		long id = nextId.getAndIncrement();
		ObjectNode body = mapper.createObjectNode();
		body.put("jsonrpc", "2.0");
		body.put("id", id);
		body.put("method", method);
		body.set("params", params);

		try (Response response = http.newCall(post(body, initializing)).execute())
		{
			checkStatus(response);
			if (initializing)
			{
				sessionId = response.header(SESSION_HEADER);
			}
			ResponseBody responseBody = response.body();
			if (responseBody == null)
			{
				throw new McpException("Empty response to " + method);
			}
			String contentType = response.header("Content-Type", "");
			String raw = responseBody.string();
			JsonNode message = contentType.startsWith("text/event-stream")
				? findInEventStream(raw, id)
				: mapper.readTree(raw);
			if (message == null)
			{
				throw new McpException("No response to " + method + " in the server's event stream");
			}
			if (message.has("error"))
			{
				JsonNode error = message.get("error");
				throw new McpException("MCP error " + error.path("code").asInt() + ": " + error.path("message").asText());
			}
			return message.path("result");
		}
	}

	private void notify(String method) throws IOException
	{
		ObjectNode body = mapper.createObjectNode();
		body.put("jsonrpc", "2.0");
		body.put("method", method);
		try (Response response = http.newCall(post(body, false)).execute())
		{
			checkStatus(response);
		}
	}

	private Request post(JsonNode body, boolean initializing) throws IOException
	{
		Request.Builder builder = new Request.Builder()
			.url(url)
			.header("Accept", "application/json, text/event-stream")
			.post(RequestBody.create(mapper.writeValueAsBytes(body), JSON));
		if (token != null && !token.isEmpty())
		{
			builder.header("Authorization", "Bearer " + token);
		}
		if (!initializing)
		{
			if (sessionId != null)
			{
				builder.header(SESSION_HEADER, sessionId);
			}
			if (negotiatedVersion != null)
			{
				builder.header("MCP-Protocol-Version", negotiatedVersion);
			}
		}
		return builder.build();
	}

	private void checkStatus(Response response) throws IOException
	{
		int code = response.code();
		if (code == 401 || code == 403)
		{
			throw new McpException("The MCP server rejected the bearer token (HTTP " + code + "). Check the plugin's token setting.");
		}
		if (code == 404 && sessionId != null)
		{
			throw new SessionExpiredException();
		}
		if (code >= 400)
		{
			throw new McpException("The MCP server returned HTTP " + code + " from " + url);
		}
	}

	/** Returns the JSON-RPC response with the given id from a server-sent event stream body. */
	JsonNode findInEventStream(String raw, long id) throws IOException
	{
		BufferedReader reader = new BufferedReader(new StringReader(raw));
		StringBuilder data = new StringBuilder();
		String line;
		while (true)
		{
			line = reader.readLine();
			if (line == null || line.isEmpty())
			{
				// End of an event: parse whatever data it carried.
				if (data.length() > 0)
				{
					JsonNode message = mapper.readTree(data.toString());
					if (message.path("id").asLong(-1) == id && (message.has("result") || message.has("error")))
					{
						return message;
					}
					data.setLength(0);
				}
				if (line == null)
				{
					return null;
				}
			}
			else if (line.startsWith("data:"))
			{
				if (data.length() > 0)
				{
					data.append('\n');
				}
				data.append(line.startsWith("data: ") ? line.substring(6) : line.substring(5));
			}
		}
	}

	public static class McpException extends IOException
	{
		public McpException(String message)
		{
			super(message);
		}
	}

	private static class SessionExpiredException extends McpException
	{
		SessionExpiredException()
		{
			super("MCP session expired");
		}
	}
}
