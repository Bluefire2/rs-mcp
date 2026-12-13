package com.osrsmcp.assistant.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JEditorPane;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.HyperlinkEvent;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.StyleSheet;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.PluginPanel;
import net.runelite.client.util.LinkBrowser;

/**
 * The side panel: a transcript, a status line, and a box to type in. Every public method may be
 * called from any thread.
 */
public class AssistantPanel extends PluginPanel
{
	private enum Kind
	{
		USER, ASSISTANT, NOTICE, ERROR
	}

	private static final class Entry
	{
		final Kind kind;
		final StringBuilder text = new StringBuilder();
		final StringBuilder thinking = new StringBuilder();

		Entry(Kind kind, String text)
		{
			this.kind = kind;
			this.text.append(text);
		}
	}

	private final List<Entry> entries = new ArrayList<>();
	private final JEditorPane transcript = new JEditorPane();
	private final JScrollPane scroll;
	private final JTextArea input = new JTextArea(3, 10);
	private final JButton sendButton = new JButton("Send");
	private final JLabel status = new JLabel(" ");
	private final Timer renderTimer;
	private boolean dirty;
	private boolean busy;

	private Consumer<String> onSend = text -> { };
	private Runnable onStop = () -> { };
	private Runnable onNewChat = () -> { };

	public AssistantPanel()
	{
		super(false);
		setLayout(new BorderLayout(0, 6));
		setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
		setBackground(ColorScheme.DARK_GRAY_COLOR);

		JPanel header = new JPanel(new BorderLayout());
		header.setBackground(ColorScheme.DARK_GRAY_COLOR);
		JLabel title = new JLabel("OSRS Assistant");
		title.setFont(FontManager.getRunescapeBoldFont());
		title.setForeground(Color.WHITE);
		JButton newChat = new JButton("New chat");
		newChat.setToolTipText("Start a new conversation");
		newChat.addActionListener(e -> {
			onNewChat.run();
			focusInput();
		});
		header.add(title, BorderLayout.WEST);
		header.add(newChat, BorderLayout.EAST);
		add(header, BorderLayout.NORTH);

		HTMLEditorKit kit = new HTMLEditorKit();
		StyleSheet css = kit.getStyleSheet();
		css.addRule("body { font-family: sans-serif; font-size: 10px; color: #dcdcdc; margin: 0; }");
		css.addRule("p { margin-top: 0; margin-bottom: 4px; }");
		css.addRule("ul, ol { margin-top: 0; margin-bottom: 4px; margin-left: 14px; }");
		css.addRule("code, pre { font-family: monospace; color: #e8c37e; }");
		css.addRule("a { color: #7fb4ff; }");
		css.addRule(".user { background-color: #3a3a3a; padding: 4px; margin-bottom: 6px; color: #ffffff; }");
		css.addRule(".assistant { padding: 2px; margin-bottom: 6px; }");
		css.addRule(".thinking { color: #8f8f8f; font-style: italic; margin-bottom: 4px; }");
		css.addRule(".notice { color: #b0b0b0; font-style: italic; margin-bottom: 6px; }");
		css.addRule(".error { color: #ff7b72; margin-bottom: 6px; }");
		css.addRule(".who { color: #ff981f; font-weight: bold; }");
		transcript.setEditorKit(kit);
		transcript.setEditable(false);
		transcript.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		transcript.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
		transcript.addHyperlinkListener(e -> {
			if (e.getEventType() == HyperlinkEvent.EventType.ACTIVATED && e.getURL() != null)
			{
				LinkBrowser.browse(e.getURL().toString());
			}
		});
		scroll = new JScrollPane(transcript);
		scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
		scroll.setBorder(null);
		add(scroll, BorderLayout.CENTER);

		JPanel footer = new JPanel(new BorderLayout(0, 4));
		footer.setBackground(ColorScheme.DARK_GRAY_COLOR);
		status.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
		status.setFont(FontManager.getRunescapeSmallFont());
		footer.add(status, BorderLayout.NORTH);

		input.setLineWrap(true);
		input.setWrapStyleWord(true);
		input.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		input.setForeground(Color.WHITE);
		input.setCaretColor(Color.WHITE);
		input.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
		input.setToolTipText("Enter to send, Shift+Enter for a new line");
		input.addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (e.getKeyCode() == KeyEvent.VK_ENTER && !e.isShiftDown())
				{
					e.consume();
					submit();
				}
			}
		});
		JScrollPane inputScroll = new JScrollPane(input);
		inputScroll.setPreferredSize(new Dimension(0, 64));
		inputScroll.setBorder(null);
		footer.add(inputScroll, BorderLayout.CENTER);

		sendButton.addActionListener(e -> {
			if (busy)
			{
				onStop.run();
			}
			else
			{
				submit();
			}
		});
		footer.add(sendButton, BorderLayout.SOUTH);
		add(footer, BorderLayout.SOUTH);

		renderTimer = new Timer(100, e -> renderIfDirty());
		renderTimer.start();
		addNotice("Ask about your account, quests, gear, prices or anything on the OSRS Wiki.");
	}

	/** Puts the cursor in the input box when the panel is opened, so typing goes straight there. */
	@Override
	public void onActivate()
	{
		focusInput();
	}

	/** Moves keyboard focus to the input box once the panel is laid out. */
	public void focusInput()
	{
		SwingUtilities.invokeLater(input::requestFocusInWindow);
	}

	/** Stops the repaint timer. Call when the plugin shuts down. */
	public void dispose()
	{
		renderTimer.stop();
	}

	public void setOnSend(Consumer<String> onSend)
	{
		this.onSend = onSend;
	}

	public void setOnStop(Runnable onStop)
	{
		this.onStop = onStop;
	}

	public void setOnNewChat(Runnable onNewChat)
	{
		this.onNewChat = onNewChat;
	}

	public void addUserMessage(String text)
	{
		edit(() -> entries.add(new Entry(Kind.USER, text)));
	}

	public void appendAnswer(String delta)
	{
		edit(() -> current().text.append(delta));
	}

	public void appendThinking(String delta)
	{
		edit(() -> current().thinking.append(delta));
	}

	/** Ends the current paragraph of the answer, so text after a tool call starts on its own. */
	public void breakAnswer()
	{
		edit(() -> {
			Entry entry = lastAssistant();
			if (entry != null && entry.text.length() > 0 && !endsWithBlankLine(entry.text))
			{
				entry.text.append("\n\n");
			}
		});
	}

	public void addNotice(String text)
	{
		edit(() -> entries.add(new Entry(Kind.NOTICE, text)));
	}

	public void addError(String text)
	{
		edit(() -> {
			// A failed turn is dropped from the conversation, so drop its partial answer too.
			Entry last = entries.isEmpty() ? null : entries.get(entries.size() - 1);
			if (last != null && last.kind == Kind.ASSISTANT)
			{
				entries.remove(entries.size() - 1);
			}
			entries.add(new Entry(Kind.ERROR, text));
		});
	}

	public void clear()
	{
		edit(entries::clear);
	}

	public void setStatus(String text)
	{
		SwingUtilities.invokeLater(() -> status.setText(text == null || text.isEmpty() ? " " : text));
	}

	public void setBusy(boolean busy)
	{
		SwingUtilities.invokeLater(() -> {
			this.busy = busy;
			sendButton.setText(busy ? "Stop" : "Send");
			if (!busy)
			{
				status.setText(" ");
				input.requestFocusInWindow();
			}
		});
	}

	private void submit()
	{
		String text = input.getText().trim();
		if (text.isEmpty() || busy)
		{
			return;
		}
		input.setText("");
		onSend.accept(text);
	}

	/** Runs a change to the transcript on the Swing thread; the timer repaints it. */
	private void edit(Runnable change)
	{
		SwingUtilities.invokeLater(() -> {
			change.run();
			dirty = true;
		});
	}

	/** The assistant entry being written, starting one if the last entry is something else. */
	private Entry current()
	{
		Entry last = entries.isEmpty() ? null : entries.get(entries.size() - 1);
		if (last == null || last.kind != Kind.ASSISTANT)
		{
			last = new Entry(Kind.ASSISTANT, "");
			entries.add(last);
		}
		return last;
	}

	private Entry lastAssistant()
	{
		Entry last = entries.isEmpty() ? null : entries.get(entries.size() - 1);
		return last != null && last.kind == Kind.ASSISTANT ? last : null;
	}

	private static boolean endsWithBlankLine(StringBuilder text)
	{
		int n = text.length();
		return n >= 2 && text.charAt(n - 1) == '\n' && text.charAt(n - 2) == '\n';
	}

	private void renderIfDirty()
	{
		if (!dirty)
		{
			return;
		}
		dirty = false;
		JScrollBar bar = scroll.getVerticalScrollBar();
		boolean atBottom = bar.getValue() + bar.getVisibleAmount() >= bar.getMaximum() - 24;

		StringBuilder html = new StringBuilder("<html><body>");
		for (Entry entry : entries)
		{
			switch (entry.kind)
			{
				case USER:
					html.append("<div class='user'><span class='who'>You</span><br>")
						.append(Markdown.escape(entry.text.toString()).replace("\n", "<br>"))
						.append("</div>");
					break;
				case ASSISTANT:
					html.append("<div class='assistant'>");
					if (entry.thinking.length() > 0)
					{
						html.append("<div class='thinking'>")
							.append(Markdown.escape(entry.thinking.toString().trim()).replace("\n", "<br>"))
							.append("</div>");
					}
					html.append(Markdown.toHtml(entry.text.toString())).append("</div>");
					break;
				case NOTICE:
					html.append("<div class='notice'>").append(Markdown.escape(entry.text.toString())).append("</div>");
					break;
				case ERROR:
					html.append("<div class='error'>").append(Markdown.escape(entry.text.toString())).append("</div>");
					break;
			}
		}
		html.append("</body></html>");
		transcript.setText(html.toString());

		if (atBottom)
		{
			SwingUtilities.invokeLater(() -> bar.setValue(bar.getMaximum()));
		}
	}
}
