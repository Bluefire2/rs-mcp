package com.osrsmcp.assistant.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Value;

/** A tool the MCP server offers, as tools/list describes it. */
@Value
public class McpTool
{
	String name;
	String description;
	JsonNode inputSchema;
}
