package com.osrsmcp.assistant.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.osrsmcp.assistant.mcp.McpClient;
import com.osrsmcp.assistant.mcp.McpTool;
import com.osrsmcp.assistant.mcp.McpToolResult;
import java.util.function.Supplier;

/**
 * Exposes one MCP server tool to Claude. The public server requires {@code rsn} on every player
 * tool; here it is optional, and a missing one is filled in with the logged-in player's name.
 */
public class McpAssistantTool implements AssistantTool
{
	private final McpClient client;
	private final McpTool tool;
	private final Supplier<String> playerName;
	private final JsonNode schema;

	public McpAssistantTool(McpClient client, McpTool tool, Supplier<String> playerName)
	{
		this.client = client;
		this.tool = tool;
		this.playerName = playerName;
		this.schema = withOptionalRsn(tool.getInputSchema());
	}

	@Override
	public String name()
	{
		return tool.getName();
	}

	@Override
	public String description()
	{
		return tool.getDescription();
	}

	@Override
	public JsonNode inputSchema()
	{
		return schema;
	}

	@Override
	public ToolOutput run(JsonNode input) throws Exception
	{
		JsonNode arguments = withDefaultRsn(input);
		McpToolResult result = client.callTool(tool.getName(), arguments);
		return new ToolOutput(result.getText(), result.isError());
	}

	/** The server's schema with rsn no longer required and described as defaulting to the player. */
	static JsonNode withOptionalRsn(JsonNode original)
	{
		JsonNode rsn = original.path("properties").path("rsn");
		if (!rsn.isObject())
		{
			return original;
		}
		ObjectNode copy = original.deepCopy();
		ObjectNode property = (ObjectNode) copy.get("properties").get("rsn");
		String description = property.path("description").asText("RuneScape name");
		property.put("description", description + ". Omit it for the logged-in player.");
		JsonNode required = copy.get("required");
		if (required != null && required.isArray())
		{
			ArrayNode kept = copy.putArray("required");
			for (JsonNode name : required)
			{
				if (!"rsn".equals(name.asText()))
				{
					kept.add(name);
				}
			}
			if (kept.size() == 0)
			{
				copy.remove("required");
			}
		}
		return copy;
	}

	JsonNode withDefaultRsn(JsonNode input)
	{
		boolean takesRsn = tool.getInputSchema().path("properties").has("rsn");
		JsonNode rsn = input == null ? null : input.get("rsn");
		boolean missing = rsn == null || rsn.isNull() || rsn.asText().trim().isEmpty();
		if (!takesRsn || !missing || !(input == null || input.isObject()))
		{
			return input;
		}
		String name = playerName.get();
		if (name == null)
		{
			return input;
		}
		ObjectNode copy = input == null
			? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
			: ((ObjectNode) input).deepCopy();
		copy.put("rsn", name);
		return copy;
	}
}
