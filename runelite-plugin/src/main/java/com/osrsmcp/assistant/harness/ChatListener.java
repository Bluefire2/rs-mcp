package com.osrsmcp.assistant.harness;

/** What the harness reports while a turn runs. Called from the harness's worker thread. */
public interface ChatListener
{
	/** A piece of Claude's answer, in order. */
	void onTextDelta(String text);

	/** A piece of Claude's summarized reasoning, when thinking summaries are on. */
	void onThinkingDelta(String text);

	/** Claude called a tool. */
	void onToolCall(String toolName);

	/** What the harness is doing now, for a status line. */
	void onStatus(String status);

	/** Something the user should know about the answer, such as truncation. */
	void onNotice(String notice);

	/** The turn finished and the answer is complete. */
	void onTurnComplete();

	/** The turn failed or was stopped, and was dropped from the conversation. */
	void onError(String message);
}
