package com.osrsmcp.assistant.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.stream.Collectors;
import okhttp3.OkHttpClient;
import org.junit.Before;
import org.junit.Test;

/**
 * Talks to a real osrs-mcp public endpoint. Skipped unless run with
 * {@code gradlew test -PmcpUrl=http://localhost:8000/public/mcp -PmcpToken=<token>}.
 */
public class McpServerIntegrationTest
{
	private final ObjectMapper mapper = new ObjectMapper();
	private String url;
	private String token;

	@Before
	public void setUp()
	{
		url = System.getProperty("mcpUrl", "");
		token = System.getProperty("mcpToken", "");
		assumeFalse("no -PmcpUrl given", url.isEmpty());
	}

	private McpClient client(String token)
	{
		return new McpClient(new OkHttpClient(), mapper, url, token);
	}

	@Test
	public void listsThePublicToolsOnly() throws Exception
	{
		McpClient client = client(token);
		client.initialize();
		List<String> names = client.listTools().stream().map(McpTool::getName).collect(Collectors.toList());

		assertTrue(names.toString(), names.contains("get_stats"));
		assertTrue(names.toString(), names.contains("get_item_price"));
		assertTrue(names.toString(), names.contains("get_wiki_page"));
		assertFalse("the public server must not offer the bank", names.contains("get_bank"));
		assertTrue(client.getInstructions(), client.getInstructions().contains("player's name"));
	}

	@Test
	public void callsTools() throws Exception
	{
		McpClient client = client(token);
		McpToolResult price = client.callTool("get_item_price", mapper.readTree("{\"query\":\"Abyssal whip\"}"));
		assertFalse(price.getText(), price.isError());
		assertTrue(price.getText(), price.getText().contains("Abyssal whip"));

		McpToolResult stats = client.callTool("get_stats", mapper.readTree("{\"rsn\":\"Lynx Titan\"}"));
		assertFalse(stats.getText(), stats.isError());
		JsonNode parsed = mapper.readTree(stats.getText());
		assertTrue(stats.getText(), parsed.toString().contains("99"));
	}

	@Test
	public void missingRsnIsAToolError() throws Exception
	{
		McpToolResult result = client(token).callTool("get_stats", mapper.readTree("{}"));
		assertTrue(result.getText(), result.isError());
	}

	@Test
	public void wrongTokenIsRejected() throws Exception
	{
		try
		{
			client("not-the-token").initialize();
			fail("expected the server to refuse the token");
		}
		catch (McpClient.McpException e)
		{
			assertTrue(e.getMessage(), e.getMessage().contains("rejected the bearer token"));
		}
	}
}
