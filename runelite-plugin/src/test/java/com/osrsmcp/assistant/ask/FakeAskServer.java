package com.osrsmcp.assistant.ask;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A stand-in for the server's POST /api/ask on the JDK's own HTTP server, so the tests need no
 * library the Plugin Hub's standard build doesn't have. Replies are queued; requests are kept.
 */
class FakeAskServer implements AutoCloseable
{
	static class Reply
	{
		final int status;
		final String body;
		// When set, the body is sent up to this point, then the reply stalls.
		final int stallAfter;

		Reply(int status, String body, int stallAfter)
		{
			this.status = status;
			this.body = body;
			this.stallAfter = stallAfter;
		}
	}

	static class Recorded
	{
		final String method;
		final String path;
		final Map<String, List<String>> headers;
		final String body;

		Recorded(String method, String path, Map<String, List<String>> headers, String body)
		{
			this.method = method;
			this.path = path;
			this.headers = headers;
			this.body = body;
		}

		String header(String name)
		{
			List<String> values = headers.get(name);
			return values == null || values.isEmpty() ? null : values.get(0);
		}
	}

	private final HttpServer server;
	private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
	private final BlockingQueue<Recorded> requests = new LinkedBlockingQueue<>();

	FakeAskServer() throws IOException
	{
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", this::handle);
		server.start();
	}

	String url(String path)
	{
		return "http://127.0.0.1:" + server.getAddress().getPort() + path;
	}

	void stream(String events)
	{
		replies.add(new Reply(200, events, -1));
	}

	void streamThenStall(String events, int stallAfter)
	{
		replies.add(new Reply(200, events, stallAfter));
	}

	void status(int status, String json)
	{
		replies.add(new Reply(status, json, -1));
	}

	Recorded take() throws InterruptedException
	{
		return requests.poll(2, TimeUnit.SECONDS);
	}

	private void handle(HttpExchange exchange) throws IOException
	{
		requests.add(new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
			exchange.getRequestHeaders(), read(exchange.getRequestBody())));
		Reply reply = replies.poll();
		if (reply == null)
		{
			reply = new Reply(500, "{\"error\":\"no reply queued\"}", -1);
		}
		byte[] body = reply.body.getBytes(StandardCharsets.UTF_8);
		boolean events = reply.status == 200;
		exchange.getResponseHeaders().set("Content-Type", events ? "text/event-stream" : "application/json");
		try (OutputStream out = exchange.getResponseBody())
		{
			if (reply.stallAfter < 0)
			{
				exchange.sendResponseHeaders(reply.status, body.length);
				out.write(body);
				return;
			}
			// Chunked, so the client sees the first part before the stall.
			exchange.sendResponseHeaders(reply.status, 0);
			out.write(body, 0, reply.stallAfter);
			out.flush();
			Thread.sleep(5_000);
			out.write(body, reply.stallAfter, body.length - reply.stallAfter);
		}
		catch (IOException | InterruptedException e)
		{
			// The client hung up, as a stopped answer does.
		}
		finally
		{
			exchange.close();
		}
	}

	private static String read(InputStream in) throws IOException
	{
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		byte[] chunk = new byte[8192];
		int n;
		while ((n = in.read(chunk)) > 0)
		{
			buffer.write(chunk, 0, n);
		}
		return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
	}

	@Override
	public void close()
	{
		server.stop(0);
	}
}
