package com.osrsmcp.assistant.tools;

import lombok.Value;

/** What a tool call sends back to Claude. */
@Value
public class ToolOutput
{
	String text;
	boolean error;

	public static ToolOutput ok(String text)
	{
		return new ToolOutput(text, false);
	}

	public static ToolOutput error(String text)
	{
		return new ToolOutput(text, true);
	}
}
