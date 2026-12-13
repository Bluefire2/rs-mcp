package com.osrsmcp.assistant.ui;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the small subset of Markdown Claude tends to write (paragraphs, bullet and numbered lists,
 * headings, bold, italics, inline code, links) into the HTML 3.2 that Swing's editor pane renders.
 * Everything else is shown as escaped text.
 */
public final class Markdown
{
	private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*");
	private static final Pattern ITALIC = Pattern.compile("(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])");
	private static final Pattern CODE = Pattern.compile("`([^`]+)`");
	private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)");
	private static final Pattern BULLET = Pattern.compile("^\\s*[-*•]\\s+(.*)$");
	private static final Pattern NUMBERED = Pattern.compile("^\\s*(\\d+)[.)]\\s+(.*)$");
	private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.*)$");

	private Markdown()
	{
	}

	public static String toHtml(String markdown)
	{
		StringBuilder html = new StringBuilder();
		String list = null;
		boolean inCode = false;
		StringBuilder paragraph = new StringBuilder();

		for (String line : markdown.replace("\r", "").split("\n", -1))
		{
			if (line.trim().startsWith("```"))
			{
				flush(html, paragraph);
				list = closeList(html, list);
				html.append(inCode ? "</pre>" : "<pre>");
				inCode = !inCode;
				continue;
			}
			if (inCode)
			{
				html.append(escape(line)).append('\n');
				continue;
			}

			Matcher bullet = BULLET.matcher(line);
			Matcher numbered = NUMBERED.matcher(line);
			Matcher heading = HEADING.matcher(line);
			if (bullet.matches())
			{
				flush(html, paragraph);
				list = openList(html, list, "ul");
				html.append("<li>").append(inline(bullet.group(1))).append("</li>");
			}
			else if (numbered.matches())
			{
				flush(html, paragraph);
				list = openList(html, list, "ol");
				html.append("<li>").append(inline(numbered.group(2))).append("</li>");
			}
			else if (heading.matches())
			{
				flush(html, paragraph);
				list = closeList(html, list);
				html.append("<p><b>").append(inline(heading.group(1))).append("</b></p>");
			}
			else if (line.trim().isEmpty())
			{
				flush(html, paragraph);
				list = closeList(html, list);
			}
			else
			{
				list = closeList(html, list);
				if (paragraph.length() > 0)
				{
					paragraph.append("<br>");
				}
				paragraph.append(inline(line.trim()));
			}
		}
		flush(html, paragraph);
		closeList(html, list);
		if (inCode)
		{
			html.append("</pre>");
		}
		return html.toString();
	}

	public static String escape(String text)
	{
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}

	private static String inline(String text)
	{
		String out = escape(text);
		out = CODE.matcher(out).replaceAll("<code>$1</code>");
		out = LINK.matcher(out).replaceAll("<a href=\"$2\">$1</a>");
		out = BOLD.matcher(out).replaceAll("<b>$1</b>");
		out = ITALIC.matcher(out).replaceAll("<i>$1</i>");
		return out;
	}

	private static void flush(StringBuilder html, StringBuilder paragraph)
	{
		if (paragraph.length() > 0)
		{
			html.append("<p>").append(paragraph).append("</p>");
			paragraph.setLength(0);
		}
	}

	private static String openList(StringBuilder html, String current, String tag)
	{
		if (tag.equals(current))
		{
			return current;
		}
		closeList(html, current);
		html.append('<').append(tag).append('>');
		return tag;
	}

	private static String closeList(StringBuilder html, String current)
	{
		if (current != null)
		{
			html.append("</").append(current).append('>');
		}
		return null;
	}
}
