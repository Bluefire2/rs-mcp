/* global renderMarkdown */
// The side panel: reads the current wiki page, sends the question to the osrs-mcp server's
// POST /api/ask, and streams the answer. The server returns the whole conversation (`history`)
// after each answer; it is sent back unchanged with the next question.

const WIKI_ORIGIN = 'https://oldschool.runescape.wiki';
const $ = (id) => document.getElementById(id);

const state = {
  history: [], // Gemini contents, exactly as the server returned them
  transcript: [], // what the panel shows: {question, context, tools, answer, error, usage}
  busy: null, // AbortController of the request in flight
};

// --- the page ---------------------------------------------------------------------------------

// Runs in the wiki tab (chrome.scripting), so it must be self-contained. Same rules as the
// bookmarklet: the section is the one the selection starts in, else the one at the top of the
// screen.
function readPage() {
  const mwc = window.mw && window.mw.config;
  const title = mwc ? mwc.get('wgPageName').replace(/_/g, ' ')
    : document.title.replace(/ - OSRS Wiki$/, '');
  const sel = window.getSelection();
  const anchor = sel.rangeCount && !sel.isCollapsed ? sel.getRangeAt(0).startContainer : null;
  const line = window.innerHeight / 3;
  const isAbove = (h) => anchor
    ? Boolean(h.compareDocumentPosition(anchor) & Node.DOCUMENT_POSITION_FOLLOWING)
    : h.getBoundingClientRect().top <= line;
  const path = [];
  for (const h of document.querySelectorAll('.mw-heading h2, .mw-heading h3, .mw-heading h4')) {
    if (!isAbove(h)) break;
    const level = Number(h.tagName[1]) - 2;
    path.length = level;
    path[level] = h.textContent.trim();
  }
  let selection = String(sel).trim().replace(/\s+\n/g, '\n');
  if (selection.length > 5000) selection = selection.slice(0, 5000) + ' […]';
  return {
    title,
    url: location.href.split('#')[0],
    section: path.filter(Boolean).join(' > '),
    selection,
  };
}

async function activeWikiTab() {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  // tab.url is only visible for sites the extension has access to, i.e. the wiki.
  return tab && tab.url && tab.url.startsWith(WIKI_ORIGIN + '/') ? tab : null;
}

async function currentPage() {
  const tab = await activeWikiTab();
  if (!tab) return null;
  try {
    const [result] = await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: readPage });
    return result && result.result;
  } catch (error) {
    console.warn('Could not read the page', error);
    return { title: tab.title.replace(/ - OSRS Wiki$/, ''), url: tab.url, section: '', selection: '' };
  }
}

async function showPage() {
  const tab = await activeWikiTab();
  $('page').textContent = tab ? tab.title.replace(/ - OSRS Wiki$/, '') : 'No wiki page';
}

// --- settings ---------------------------------------------------------------------------------

async function loadSettings() {
  const { serverUrl = '', token = '' } = await chrome.storage.local.get(['serverUrl', 'token']);
  return { serverUrl, token };
}

async function saveSettings(event) {
  event.preventDefault();
  const status = $('settings-status');
  let url;
  try {
    url = new URL($('server-url').value.trim());
  } catch {
    status.textContent = 'Not a valid URL.';
    return;
  }
  const serverUrl = url.origin + url.pathname.replace(/\/+$/, '');
  // The extension can only call a server the user has allowed. Must run from this click.
  const granted = await chrome.permissions.request({ origins: [url.origin + '/*'] });
  if (!granted) {
    status.textContent = 'Permission to reach the server was refused.';
    return;
  }
  await chrome.storage.local.set({ serverUrl, token: $('token').value.trim() });
  status.textContent = 'Saved.';
  setTimeout(() => toggleSettings(false), 600);
}

function toggleSettings(show) {
  $('settings').hidden = !show;
  $('settings-toggle').setAttribute('aria-expanded', String(show));
  if (show) $('settings-status').textContent = '';
}

// --- the conversation ---------------------------------------------------------------------------

async function saveConversation() {
  // Session storage: kept while the browser is open, so closing the panel loses nothing.
  await chrome.storage.session.set({ history: state.history, transcript: state.transcript });
}

async function loadConversation() {
  const saved = await chrome.storage.session.get(['history', 'transcript']);
  state.history = saved.history || [];
  state.transcript = saved.transcript || [];
}

function toolLabel(name, args) {
  switch (name) {
    case 'get_wiki_page':
      return `Reading the wiki: ${args.title || ''}${args.section ? ' › ' + args.section : ''}`;
    case 'search_wiki': return `Searching the wiki for “${args.query || ''}”`;
    case 'get_stats': return 'Checking your levels';
    case 'get_activity_scores': return 'Checking your kill counts';
    case 'get_quest_progress': return 'Checking your quests';
    case 'get_diary_progress': return 'Checking your diaries';
    case 'get_combat_achievements': return 'Checking your combat achievements';
    case 'get_collection_log': return 'Checking your collection log';
    case 'get_gains': return 'Checking your recent gains';
    case 'get_item_price': return `Checking the GE price of ${args.query || 'an item'}`;
    case 'get_price_history': return 'Checking price history';
    case 'get_bank': return 'Checking your bank';
    case 'get_equipment_and_inventory': return 'Checking your gear and inventory';
    default: return name;
  }
}

function contextLine(page) {
  if (!page) return '';
  let text = page.title + (page.section ? ' › ' + page.section : '');
  if (page.selection) text += ` · selection (${page.selection.length} chars)`;
  return text;
}

function renderTurn(turn) {
  const el = document.createElement('section');
  el.className = 'turn';
  const user = document.createElement('div');
  user.className = 'user';
  user.textContent = turn.question;
  el.append(user);
  if (turn.context) {
    const ctx = document.createElement('div');
    ctx.className = 'context';
    ctx.textContent = turn.context;
    el.append(ctx);
  }
  for (const tool of turn.tools) {
    const t = document.createElement('div');
    t.className = 'tool';
    t.textContent = tool;
    el.append(t);
  }
  if (turn.answer) {
    const answer = document.createElement('div');
    answer.className = 'answer';
    answer.innerHTML = renderMarkdown(turn.answer); // escapes everything; see markdown.js
    el.append(answer);
  }
  if (turn.error) {
    const err = document.createElement('div');
    err.className = 'error';
    err.textContent = turn.error;
    el.append(err);
  }
  if (turn.usage) {
    const usage = document.createElement('div');
    usage.className = 'usage';
    usage.textContent = `${turn.usage.prompt_tokens.toLocaleString()} in · ` +
      `${turn.usage.output_tokens.toLocaleString()} out tokens`;
    el.append(usage);
  }
  return el;
}

function renderTranscript() {
  const main = $('transcript');
  const atBottom = main.scrollHeight - main.scrollTop - main.clientHeight < 40;
  main.replaceChildren(...state.transcript.map(renderTurn));
  if (!state.transcript.length) {
    main.innerHTML = '<p class="muted intro">Ask about the wiki page you\'re reading. Select ' +
      'text on the page first to ask about that part.</p>';
  }
  if (atBottom) main.scrollTop = main.scrollHeight;
}

// Server-Sent Events from a fetch body: yields {event, data}.
async function* readEvents(response) {
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = '';
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += value;
    let end;
    while ((end = buffer.indexOf('\n\n')) !== -1) {
      const block = buffer.slice(0, end);
      buffer = buffer.slice(end + 2);
      let event = 'message';
      let data = '';
      for (const line of block.split('\n')) {
        if (line.startsWith('event: ')) event = line.slice(7);
        else if (line.startsWith('data: ')) data += line.slice(6);
      }
      if (data) yield { event, data: JSON.parse(data) };
    }
  }
}

function httpError(status) {
  if (status === 401) return 'The server refused the token. Check it in settings (⚙).';
  if (status === 404) return 'The server has /api/ask turned off: set ASK_TOKEN in its .env.';
  if (status === 413) return 'This conversation is too long. Start a new one.';
  return `The server answered with HTTP ${status}.`;
}

async function ask(event) {
  event.preventDefault();
  if (state.busy) {
    state.busy.abort();
    return;
  }
  const question = $('question').value.trim();
  if (!question) return;

  const { serverUrl, token } = await loadSettings();
  if (!serverUrl || !token) {
    toggleSettings(true);
    $('settings-status').textContent = 'Set the server URL and token first.';
    return;
  }

  const page = await currentPage();
  const turn = { question, context: contextLine(page), tools: [], answer: '', error: '', usage: null };
  state.transcript.push(turn);
  $('question').value = '';
  renderTranscript();
  $('transcript').scrollTop = $('transcript').scrollHeight;

  state.busy = new AbortController();
  $('send').textContent = 'Stop';
  try {
    const response = await fetch(serverUrl + '/api/ask', {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: 'Bearer ' + token },
      body: JSON.stringify({ question, page, history: state.history }),
      signal: state.busy.signal,
    });
    if (!response.ok) {
      turn.error = httpError(response.status);
    } else {
      for await (const { event: name, data } of readEvents(response)) {
        if (name === 'text') turn.answer += data.text;
        else if (name === 'tool') turn.tools.push(toolLabel(data.name, data.args || {}));
        else if (name === 'error') turn.error = data.message;
        else if (name === 'done') {
          state.history = data.history;
          turn.usage = data.usage;
          if (data.finish_reason && !['STOP', 'TOOL_ROUND_LIMIT'].includes(data.finish_reason)) {
            turn.error = `The answer stopped early (${data.finish_reason}).`;
          }
        }
        renderTranscript();
      }
      if (!turn.answer && !turn.error) turn.error = 'No answer came back.';
    }
  } catch (error) {
    turn.error = error.name === 'AbortError' ? 'Stopped.'
      : `Could not reach the server (${error.message}).`;
  } finally {
    state.busy = null;
    $('send').textContent = 'Ask';
    renderTranscript();
    await saveConversation();
  }
}

async function newChat() {
  if (state.busy) state.busy.abort();
  state.history = [];
  state.transcript = [];
  await saveConversation();
  renderTranscript();
  $('question').focus();
}

// --- wiring -----------------------------------------------------------------------------------

$('ask').addEventListener('submit', ask);
$('question').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    $('ask').requestSubmit();
  }
});
$('new-chat').addEventListener('click', newChat);
$('settings-toggle').addEventListener('click', () => toggleSettings($('settings').hidden));
$('settings').addEventListener('submit', saveSettings);
chrome.tabs.onActivated.addListener(showPage);
chrome.tabs.onUpdated.addListener((_id, change) => { if (change.title || change.url) showPage(); });

(async () => {
  const { serverUrl, token } = await loadSettings();
  $('server-url').value = serverUrl;
  $('token').value = token;
  if (!serverUrl || !token) toggleSettings(true);
  await loadConversation();
  renderTranscript();
  await showPage();
})();
