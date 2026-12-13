package com.osrsmcp.assistant;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Defaults chosen when the plugin was built, read from the build.properties this project's Gradle
 * build writes. The Plugin Hub builds with its own build.gradle, which leaves the file unexpanded,
 * so a Hub build has no default and users enter the server URL themselves.
 */
public final class BuildDefaults
{
	/** The Server URL setting's default: the build's defaultAskUrl, or blank. */
	public static final String ASK_URL = load("defaultAskUrl", "");

	private BuildDefaults()
	{
	}

	private static String load(String key, String fallback)
	{
		try (InputStream in = BuildDefaults.class.getResourceAsStream("build.properties"))
		{
			if (in == null)
			{
				return fallback;
			}
			Properties properties = new Properties();
			properties.load(new InputStreamReader(in, StandardCharsets.UTF_8));
			String value = properties.getProperty(key, "").trim();
			// An unexpanded template means the resource wasn't processed by Gradle.
			return value.isEmpty() || value.startsWith("${") ? fallback : value;
		}
		catch (Exception e)
		{
			return fallback;
		}
	}
}
