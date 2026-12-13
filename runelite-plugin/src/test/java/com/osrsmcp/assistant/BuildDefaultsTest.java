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
		assertFalse("the build.properties template wasn't expanded", url.contains("${"));
		assertTrue(url, url.startsWith("http://") || url.startsWith("https://"));
		assertTrue(url, url.endsWith("/api/ask"));
		String expected = System.getProperty("expectedDefaultAskUrl", "");
		if (!expected.isEmpty())
		{
			assertEquals(expected, url);
		}
	}
}
