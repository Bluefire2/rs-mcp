package com.osrsmcp.assistant.ui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MarkdownTest
{
	@Test
	public void paragraphsAndInlineStyles()
	{
		assertEquals("<p><b>Bold</b> and <i>italic</i> and <code>code</code></p>",
			Markdown.toHtml("**Bold** and *italic* and `code`"));
	}

	@Test
	public void listsOpenAndClose()
	{
		assertEquals("<p>Need:</p><ul><li>70 Attack</li><li>Whip</li></ul><ol><li>Go</li></ol>",
			Markdown.toHtml("Need:\n\n- 70 Attack\n- Whip\n1. Go"));
	}

	@Test
	public void escapesHtmlAndKeepsLinks()
	{
		assertEquals("<p>&lt;b&gt; <a href=\"https://oldschool.runescape.wiki/w/Abyssal_whip\">Abyssal whip</a></p>",
			Markdown.toHtml("<b> [Abyssal whip](https://oldschool.runescape.wiki/w/Abyssal_whip)"));
	}

	@Test
	public void headingsBecomeBoldLines()
	{
		assertEquals("<p><b>Requirements</b></p><p>text</p>", Markdown.toHtml("## Requirements\ntext"));
	}

	@Test
	public void multiplicationIsNotItalic()
	{
		assertEquals("<p>2 * 3 * 4</p>", Markdown.toHtml("2 * 3 * 4"));
	}
}
