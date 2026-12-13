package com.osrsmcp.assistant;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup(OsrsAssistantConfig.GROUP)
public interface OsrsAssistantConfig extends Config
{
	String GROUP = "osrsassistant";

	@ConfigItem(
		keyName = "askUrl",
		name = "Server URL",
		description = "The osrs-mcp server's chat endpoint, https://<host>/public/api/ask. The default was set when "
			+ "the plugin was built",
		position = 0
	)
	default String askUrl()
	{
		return BuildDefaults.ASK_URL;
	}

	@ConfigItem(
		keyName = "mcpToken",
		name = "Token",
		description = "One of the server's PUBLIC_API_TOKENS, from whoever runs the server",
		secret = true,
		position = 1
	)
	default String token()
	{
		return "";
	}

	@ConfigItem(
		keyName = "liveTools",
		name = "Share live game state",
		description = "Send your location, levels, inventory, gear and (once opened) bank with each question",
		position = 2
	)
	default boolean liveTools()
	{
		return true;
	}
}
