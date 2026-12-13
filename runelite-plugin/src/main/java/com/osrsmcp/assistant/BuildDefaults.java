package com.osrsmcp.assistant;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/** Defaults chosen when the plugin was built, read from the build.properties Gradle writes. */
public final class BuildDefaults
{
	static final String LOCAL_ASK_URL = "http://localhost:8000/public/api/ask";

	/** The Server URL setting's default: the build's defaultAskUrl, or a local server. */
	public static final String ASK_URL = load("defaultAskUrl", LOCAL_ASK_URL);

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
