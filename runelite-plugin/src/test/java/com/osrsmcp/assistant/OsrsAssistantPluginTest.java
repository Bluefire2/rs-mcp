package com.osrsmcp.assistant;

import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;

/** Starts RuneLite with the plugin loaded: `gradlew run`. */
public class OsrsAssistantPluginTest
{
	public static void main(String[] args) throws Exception
	{
		ExternalPluginManager.loadBuiltin(OsrsAssistantPlugin.class);
		RuneLite.main(args);
	}
}
