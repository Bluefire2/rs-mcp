package com.osrsmcp.assistant;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;

@ConfigGroup(OsrsAssistantConfig.GROUP)
public interface OsrsAssistantConfig extends Config
{
	String GROUP = "osrsassistant";

	enum Effort
	{
		LOW, MEDIUM, HIGH
	}

	@ConfigSection(
		name = "Claude",
		description = "Which Claude model answers, and how to reach it",
		position = 0
	)
	String claudeSection = "claude";

	@ConfigSection(
		name = "OSRS MCP server",
		description = "The osrs-mcp public server that provides hiscores, quests, prices and the wiki",
		position = 1
	)
	String mcpSection = "mcp";

	@ConfigItem(
		keyName = "apiKey",
		name = "Anthropic API key",
		description = "Leave blank to use ANTHROPIC_API_KEY or an `ant auth login` profile from the environment RuneLite runs in",
		secret = true,
		section = claudeSection,
		position = 0
	)
	default String apiKey()
	{
		return "";
	}

	@ConfigItem(
		keyName = "model",
		name = "Model",
		description = "Claude model ID",
		section = claudeSection,
		position = 1
	)
	default String model()
	{
		return "claude-opus-5-5";
	}

	@ConfigItem(
		keyName = "effort",
		name = "Effort",
		description = "How hard Claude thinks before answering. Higher is slower and costs more",
		section = claudeSection,
		position = 2
	)
	default Effort effort()
	{
		return Effort.MEDIUM;
	}

	@ConfigItem(
		keyName = "showThinking",
		name = "Show thinking summaries",
		description = "Show a short summary of Claude's reasoning above each answer",
		section = claudeSection,
		position = 3
	)
	default boolean showThinking()
	{
		return false;
	}

	@ConfigItem(
		keyName = "mcpUrl",
		name = "Server URL",
		description = "The public MCP endpoint, for example https://<host>/public/mcp or http://localhost:8000/public/mcp",
		section = mcpSection,
		position = 0
	)
	default String mcpUrl()
	{
		return "http://localhost:8000/public/mcp";
	}

	@ConfigItem(
		keyName = "mcpToken",
		name = "Bearer token",
		description = "One of the server's PUBLIC_API_TOKENS",
		secret = true,
		section = mcpSection,
		position = 1
	)
	default String mcpToken()
	{
		return "";
	}

	@ConfigItem(
		keyName = "liveTools",
		name = "Share live game state",
		description = "Let Claude read your location, levels, inventory, gear and (once opened) bank from the client",
		position = 2
	)
	default boolean liveTools()
	{
		return true;
	}
}
