package com.osrsmcp.assistant.harness;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

public class InputCheckTest
{
	private final ObjectMapper mapper = new ObjectMapper();

	// The shape FastMCP gives an optional string and a Literal with a default.
	private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{"
		+ "\"item\":{\"type\":\"string\"},"
		+ "\"rsn\":{\"anyOf\":[{\"type\":\"string\"},{\"type\":\"null\"}],\"default\":null},"
		+ "\"limit\":{\"type\":\"integer\"},"
		+ "\"period\":{\"enum\":[\"day\",\"week\"],\"type\":\"string\",\"default\":\"week\"}},"
		+ "\"required\":[\"item\"],\"additionalProperties\":false}";

	private String problem(String input) throws Exception
	{
		return InputCheck.problem(mapper.readTree(SCHEMA), mapper.readTree(input));
	}

	@Test
	public void acceptsValidInput() throws Exception
	{
		assertNull(problem("{\"item\":\"Whip\"}"));
		assertNull(problem("{\"item\":\"Whip\",\"rsn\":null,\"limit\":5,\"period\":\"day\"}"));
		assertNull(problem("{\"item\":\"Whip\",\"limit\":5.0}"));
	}

	@Test
	public void catchesCutOffInput() throws Exception
	{
		assertEquals("missing required \"item\"", problem("{}"));
	}

	@Test
	public void catchesWrongTypesAndUnknownKeys() throws Exception
	{
		assertEquals("\"limit\" has the wrong type", problem("{\"item\":\"Whip\",\"limit\":\"5\"}"));
		assertEquals("\"rsn\" has the wrong type", problem("{\"item\":\"Whip\",\"rsn\":3}"));
		assertEquals("unknown key \"colour\"", problem("{\"item\":\"Whip\",\"colour\":\"red\"}"));
	}

	@Test
	public void schemaWithoutPropertiesAcceptsAnything() throws Exception
	{
		JsonNode schema = mapper.readTree("{\"type\":\"object\"}");
		assertNull(InputCheck.problem(schema, mapper.readTree("{\"x\":1}")));
	}
}
