package com.osrsmcp.assistant.harness;

import lombok.Value;

/** The per-conversation choices that shape each request. */
@Value
public class Settings
{
	String model;
	/** LOW, MEDIUM or HIGH. */
	String effort;
	boolean showThinking;
}
