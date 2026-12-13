package com.osrsmcp.assistant.mcp;

import lombok.Value;

/** The text a tools/call returned, and whether the server marked it as an error. */
@Value
public class McpToolResult
{
	String text;
	boolean error;
}
