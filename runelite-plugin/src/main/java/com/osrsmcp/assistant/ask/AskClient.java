package com.osrsmcp.assistant.ask;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

/**
 * A conversation with the server's chat harness, POST /api/ask. The server runs the model and
 * every tool; this sends the question, who is asking and a live snapshot of the game, then reads
 * the answer as it streams back (Server-Sent Events: {@code text}, {@code tool}, {@code done},
 * {@code error}).
 *
 * <p>The server keeps no conversation: each {@code done} event carries the whole history, which is
 * sent back unchanged with the next question. A question that fails or is stopped leaves the
 * history as it was.
 */
public class AskClient
{
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

	private final OkHttpClient http;
	private final Gson gson;
	private final String url;
	private final String token;

	// Replaced, never changed in place. A reset bumps the generation so an answer still streaming
	// can't bring the old conversation back.
	private volatile JsonArray history = new JsonArray();
	private final AtomicInteger generation = new AtomicInteger();
	private volatile Call active;
	private volatile boolean cancelled;

	public AskClient(OkHttpClient http, Gson gson, String url, String token)
	{
		this.http = http;
		this.gson = gson;
		this.url = url;
		this.token = token;
	}

	/**
	 * Asks one question and blocks until the answer is complete, reporting to {@code listener} as
	 * it streams. {@code player} and {@code live} may be null.
	 */
	public void ask(String question, JsonObject player, JsonObject live, AskListener listener)
	{
		int started = generation.get();
		cancelled = false;
		JsonObject body = new JsonObject();
		body.addProperty("question", question);
		body.add("history", history);
		if (player != null)
		{
			body.add("player", player);
		}
		if (live != null)
		{
			body.add("live", live);
		}

		Request request;
		try
		{
			request = new Request.Builder()
				.url(url)
				.header("Authorization", "Bearer " + token)
				.header("Accept", "text/event-stream")
				.post(RequestBody.create(JSON, gson.toJson(body)))
				.build();
		}
		catch (IllegalArgumentException e)
		{
			listener.onError("The server URL in the plugin settings isn't a valid URL.");
			return;
		}

		Call call = http.newCall(request);
		active = call;
		try (Response response = call.execute())
		{
			if (!response.isSuccessful())
			{
				listener.onError(httpError(response));
				return;
			}
			readEvents(response.body(), started, listener);
		}
		catch (IOException e)
		{
			listener.onError(cancelled ? "Stopped." : "Couldn't reach the server: " + describe(e));
		}
		finally
		{
			active = null;
		}
	}

	/** Stops the question being asked, if any. */
	public void cancel()
	{
		cancelled = true;
		Call call = active;
		if (call != null)
		{
			call.cancel();
		}
	}

	/** Forgets the conversation. */
	public void reset()
	{
		generation.incrementAndGet();
		history = new JsonArray();
	}

	/** How many messages the conversation has, for tests. */
	int historySize()
	{
		return history.size();
	}

	private void readEvents(ResponseBody body, int started, AskListener listener) throws IOException
	{
		BufferedSource source = body.source();
		String event = null;
		StringBuilder data = new StringBuilder();
		String line;
		while ((line = source.readUtf8Line()) != null)
		{
			if (line.isEmpty())
			{
				if (event != null && dispatch(event, data.toString(), started, listener))
				{
					return;
				}
				event = null;
				data.setLength(0);
			}
			else if (line.startsWith("event:"))
			{
				event = line.substring(6).trim();
			}
			else if (line.startsWith("data:"))
			{
				if (data.length() > 0)
				{
					data.append('\n');
				}
				data.append(line.substring(5).trim());
			}
		}
		if (event != null && dispatch(event, data.toString(), started, listener))
		{
			return;
		}
		listener.onError(cancelled ? "Stopped." : "The connection closed before the answer was finished.");
	}

	/** Handles one event; true when it ends the answer. */
	private boolean dispatch(String event, String data, int started, AskListener listener)
	{
		JsonObject payload;
		try
		{
			payload = gson.fromJson(data, JsonObject.class);
		}
		catch (JsonParseException e)
		{
			payload = null;
		}
		if (payload == null)
		{
			payload = new JsonObject();
		}
		switch (event)
		{
			case "text":
				listener.onText(string(payload, "text"));
				return false;
			case "tool":
				listener.onTool(string(payload, "name"));
				return false;
			case "done":
				JsonElement next = payload.get("history");
				if (next != null && next.isJsonArray() && generation.get() == started)
				{
					history = next.getAsJsonArray();
				}
				listener.onDone();
				return true;
			case "error":
				String message = string(payload, "message");
				listener.onError(message.isEmpty() ? "The server couldn't answer." : message);
				return true;
			default:
				return false;
		}
	}

	private String httpError(Response response)
	{
		switch (response.code())
		{
			case 401:
				return "The server rejected the token. Check the token in the plugin settings.";
			case 404:
				return "There's no chat at this server URL. Check the URL in the plugin settings; the server "
					+ "needs PUBLIC_API_TOKENS and GEMINI_API_KEY set.";
			case 413:
				return "This conversation has grown too long for the server. Start a new chat.";
			default:
				String detail = "";
				try
				{
					ResponseBody body = response.body();
					JsonObject error = body == null ? null : gson.fromJson(body.string(), JsonObject.class);
					detail = error == null ? "" : string(error, "error");
				}
				catch (IOException | JsonParseException e)
				{
					// The status alone will do.
				}
				return "The server answered " + response.code() + (detail.isEmpty() ? "." : ": " + detail);
		}
	}

	private static String string(JsonObject object, String key)
	{
		JsonElement value = object.get(key);
		return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
	}

	private static String describe(IOException e)
	{
		return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
	}
}
