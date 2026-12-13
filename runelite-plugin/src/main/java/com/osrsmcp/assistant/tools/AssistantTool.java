package com.osrsmcp.assistant.tools;

import com.fasterxml.jackson.databind.JsonNode;

/** A tool Claude can call: either one from the MCP server or one that reads the game client. */
public interface AssistantTool
{
	String name();

	String description();

	/** JSON Schema for the input, an object schema. */
	JsonNode inputSchema();

	ToolOutput run(JsonNode input) throws Exception;
}
