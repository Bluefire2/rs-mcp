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
		String url = BuildDefaults.MCP_URL;
		assertFalse("the build.properties template wasn't expanded", url.contains("${"));
		assertTrue(url, url.startsWith("http://") || url.startsWith("https://"));
		assertTrue(url, url.endsWith("/public/mcp"));
		String expected = System.getProperty("expectedDefaultMcpUrl", "");
		if (!expected.isEmpty())
		{
			assertEquals(expected, url);
		}
	}
}
