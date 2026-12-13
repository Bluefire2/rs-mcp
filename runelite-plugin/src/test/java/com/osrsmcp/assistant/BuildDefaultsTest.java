package com.osrsmcp.assistant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BuildDefaultsTest
{
	@Test
	public void theServerUrlIsFilledInByTheBuild()
	{
		String url = BuildDefaults.ASK_URL;
		assertFalse("an unexpanded template leaked through", url.contains("${"));
		// Set by this project's build.gradle; absent in a Plugin Hub build, where the default is blank.
		String expected = System.getProperty("expectedDefaultAskUrl", "");
		assertEquals(expected, url);
		if (!url.isEmpty())
		{
			assertTrue(url, url.startsWith("http://") || url.startsWith("https://"));
			assertTrue(url, url.endsWith("/api/ask"));
		}
	}
}
