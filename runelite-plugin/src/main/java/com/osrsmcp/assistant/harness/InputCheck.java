package com.osrsmcp.assistant.harness;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

/**
 * A shallow check of a tool input against its JSON Schema: required keys, unknown keys when the
 * schema forbids them, and the basic type of each known property. Enough to catch input that was
 * cut off or garbled while streaming; the MCP server still validates fully.
 */
final class InputCheck
{
	private InputCheck()
	{
	}

	/** What's wrong with the input, or null if nothing is. */
	static String problem(JsonNode schema, JsonNode input)
	{
		JsonNode properties = schema.path("properties");
		for (JsonNode required : schema.path("required"))
		{
			JsonNode value = input.get(required.asText());
			if (value == null || value.isNull())
			{
				return "missing required \"" + required.asText() + "\"";
			}
		}
		for (Map.Entry<String, JsonNode> field : input.properties())
		{
			JsonNode property = properties.get(field.getKey());
			if (property == null)
			{
				if (schema.path("additionalProperties").isBoolean() && !schema.get("additionalProperties").asBoolean())
				{
					return "unknown key \"" + field.getKey() + "\"";
				}
				continue;
			}
			if (!matchesType(property, field.getValue()))
			{
				return "\"" + field.getKey() + "\" has the wrong type";
			}
		}
		return null;
	}

	private static boolean matchesType(JsonNode property, JsonNode value)
	{
		// anyOf / oneOf (Pydantic writes Optional[X] this way): fine if any branch matches.
		for (String combiner : new String[]{"anyOf", "oneOf"})
		{
			if (property.has(combiner))
			{
				for (JsonNode branch : property.get(combiner))
				{
					if (matchesType(branch, value))
					{
						return true;
					}
				}
				return false;
			}
		}
		JsonNode type = property.get("type");
		if (type == null)
		{
			return true;
		}
		if (type.isArray())
		{
			for (JsonNode t : type)
			{
				if (matches(t.asText(), value))
				{
					return true;
				}
			}
			return false;
		}
		return matches(type.asText(), value);
	}

	private static boolean matches(String type, JsonNode value)
	{
		switch (type)
		{
			case "string":
				return value.isTextual();
			case "integer":
				return value.isIntegralNumber() || (value.isNumber() && value.asDouble() == Math.rint(value.asDouble()));
			case "number":
				return value.isNumber();
			case "boolean":
				return value.isBoolean();
			case "array":
				return value.isArray();
			case "object":
				return value.isObject();
			case "null":
				return value.isNull();
			default:
				return true;
		}
	}
}
