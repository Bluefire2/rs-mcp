package com.osrsmcp.assistant.ask;

/** What one question produces, as the server streams it. Called on the thread running the ask. */
public interface AskListener
{
	/** A piece of the answer. */
	void onText(String text);

	/** The model is calling one of the server's tools. */
	void onTool(String name);

	/** The answer is complete and the conversation now includes it. */
	void onDone();

	/** The question failed and the conversation is as it was before it. */
	void onError(String message);
}
