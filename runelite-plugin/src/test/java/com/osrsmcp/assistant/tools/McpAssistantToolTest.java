package com.osrsmcp.assistant.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osrsmcp.assistant.mcp.McpTool;
import org.junit.Test;

public class McpAssistantToolTest
{
	private final ObjectMapper mapper = new ObjectMapper();

	private McpAssistantTool tool(String schema, String player) throws Exception
	{
		return new McpAssistantTool(null, new McpTool("get_stats", "", mapper.readTree(schema)), () -> player);
	}

	@Test
	public void fillsInTheLoggedInPlayerWhenRsnIsMissing() throws Exception
	{
		McpAssistantTool tool = tool("{\"properties\":{\"rsn\":{\"type\":\"string\"}}}", "Zezima");
		JsonNode out = tool.withDefaultRsn(mapper.readTree("{\"account_type\":\"ironman\"}"));
		assertEquals("Zezima", out.path("rsn").asText());
		assertEquals("ironman", out.path("account_type").asText());
		assertEquals("Zezima", tool.withDefaultRsn(mapper.readTree("{\"rsn\":\"  \"}")).path("rsn").asText());
	}

	@Test
	public void keepsAnRsnClaudeChose() throws Exception
	{
		McpAssistantTool tool = tool("{\"properties\":{\"rsn\":{\"type\":\"string\"}}}", "Zezima");
		JsonNode input = mapper.readTree("{\"rsn\":\"Lynx Titan\"}");
		assertSame(input, tool.withDefaultRsn(input));
	}

	@Test
	public void leavesToolsWithoutRsnAlone() throws Exception
	{
		McpAssistantTool tool = tool("{\"properties\":{\"item\":{\"type\":\"string\"}}}", "Zezima");
		JsonNode input = mapper.readTree("{\"item\":\"Abyssal whip\"}");
		assertSame(input, tool.withDefaultRsn(input));
	}

	@Test
	public void leavesInputAloneWhenNotLoggedIn() throws Exception
	{
		McpAssistantTool tool = tool("{\"properties\":{\"rsn\":{\"type\":\"string\"}}}", null);
		JsonNode input = mapper.readTree("{}");
		assertSame(input, tool.withDefaultRsn(input));
	}

	@Test
	public void rsnIsOptionalInTheSchemaClaudeSees() throws Exception
	{
		McpAssistantTool tool = tool("{\"type\":\"object\",\"properties\":{\"rsn\":{\"type\":\"string\","
			+ "\"description\":\"The player's RuneScape name\"},\"period\":{\"type\":\"string\"}},"
			+ "\"required\":[\"rsn\",\"period\"]}", "Zezima");
		JsonNode schema = tool.inputSchema();
		assertEquals("[\"period\"]", schema.get("required").toString());
		assertEquals("The player's RuneScape name. Omit it for the logged-in player.",
			schema.path("properties").path("rsn").path("description").asText());

		JsonNode onlyRsn = tool("{\"properties\":{\"rsn\":{\"type\":\"string\"}},\"required\":[\"rsn\"]}", "Z").inputSchema();
		assertTrue(onlyRsn.toString(), !onlyRsn.has("required"));
	}
}
