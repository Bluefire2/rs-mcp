# OSRS Wiki: Ask (browser extension)

A Chrome side panel for the [OSRS Wiki](https://oldschool.runescape.wiki). Ask about the page
you're reading and the answer streams in next to it. Answers come from your osrs-mcp server's
`POST /api/ask`, which uses Gemini with the server's tools, so it can read the wiki and check your
own levels, quests, bank and gear.

Also works in Edge and Brave (any Chromium browser, version 116 or later).

## Set up the server

In the server's `.env`, set `ASK_TOKEN`, `GEMINI_API_KEY` and `ASK_MODEL` (see
[Browser extension](../../README.md#browser-extension) in the main README), then restart it.

## Install

1. Open `chrome://extensions` and turn on **Developer mode**.
2. **Load unpacked** and pick this folder (`clients/wiki-extension`).
3. Pin **OSRS Wiki: Ask** to the toolbar if you like.
4. Click its button to open the side panel. Settings (⚙) opens on first use:
   - **Server URL**: the server's `PUBLIC_BASE_URL`, for example `http://localhost:8000` or your
     Cloud Run address. Chrome asks to let the extension reach that site; allow it.
   - **Ask token**: the server's `ASK_TOKEN`.

After pulling changes, press the reload button on the extension's card in `chrome://extensions`.

## Use

On a wiki page, open the panel and type a question (Enter sends, Shift+Enter adds a line). To ask
about one part of the page, select it first. Each question carries:

- the page title and address;
- the section you're on, for example `Drops > 100%`: the one your selection starts in, or with
  nothing selected, the one at the top of the screen;
- the selected text, up to 5,000 characters.

Lines like "Reading the wiki: Vorkath › Drops" show which tools were used. **Ask** becomes
**Stop** while an answer is coming. Follow-up questions continue the same conversation, even on
another page; **New** starts over. The conversation survives closing the panel, until the browser
closes.

## Permissions

- `sidePanel`, `storage`: the panel, and your settings and conversation.
- `scripting` with access to `oldschool.runescape.wiki`: to read the page's title, section and
  selection when you ask. Nothing runs on the wiki otherwise.
- Your server's address, granted when you save settings.

The token is stored in the browser's extension storage, readable only by this extension.

## Files

| File | |
|---|---|
| `manifest.json` | Manifest V3 |
| `background.js` | Opens the panel when the toolbar button is clicked |
| `sidepanel.html`, `.css`, `.js` | The panel: reads the page, calls `/api/ask`, streams the answer |
| `markdown.js` | Renders answers. Escapes all HTML first; only `http(s)` links become links |
