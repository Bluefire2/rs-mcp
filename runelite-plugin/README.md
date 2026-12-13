# OSRS Assistant (RuneLite plugin)

A RuneLite side panel for chatting with Claude about your account. The plugin runs the agent
loop itself. It gives Claude two sets of tools:

- **The osrs-mcp public server** (`/public/mcp`): hiscores, boss KCs, quest / diary / combat
  achievement / collection log progress, Wise Old Man gains, GE prices and price history, and
  OSRS Wiki search and pages.
- **Live tools that read the running client**: `get_live_player_state` (world, tile, every
  skill's boosted and real level and XP, run energy, spec, weight),
  `get_live_inventory_and_equipment`, and `get_live_bank` (works once you've opened your bank
  since logging in). These are exact and current, and they replace the private server's
  bank and gear tools, so the plugin needs no Google sign-in.

The logged-in player's name and account type are added to your first message, and again
whenever they change (for example after a world hop). Server tools get your name automatically
when Claude leaves `rsn` out, so "my stats" just works.

```
RuneLite ── panel ──> ChatHarness ── Messages API (streaming) ──> Claude
                         │  ▲
                 tool calls │  │ results
                         ▼  │
          live client tools  +  McpClient ── Streamable HTTP + bearer token ──> osrs-mcp /public/mcp
```

## What you need

1. **A running osrs-mcp server with the public endpoint on**, so `PUBLIC_API_TOKENS` is set
   (see the main [README](../README.md#public-server-tokens)). The plugin talks to it directly,
   so `http://localhost:8000/public/mcp` works for a local server. Give the plugin its own token
   so you can revoke it alone.
2. **Claude API access.** Either put an API key from the
   [Claude Console](https://platform.claude.com/) in the plugin settings, or leave that blank and
   start RuneLite from a shell where `ANTHROPIC_API_KEY` is set or where you've run
   `ant auth login`.
3. **JDK 21 is optional.** Gradle downloads one the first time if it can't find one.

## Run it

From this directory:

```bash
./gradlew run
```

This builds the plugin jar and starts a RuneLite client with the plugin loaded. Log in, click
the orange speech bubble in the sidebar, and open the plugin's settings (the wrench icon in the
plugin list) to set:

| Setting | Default | |
|---|---|---|
| Anthropic API key | blank | Blank uses `ANTHROPIC_API_KEY` or an `ant auth login` profile |
| Model | `claude-opus-5-5` | Any Claude model ID |
| Effort | Medium | How hard Claude thinks. Higher is slower and costs more |
| Show thinking summaries | off | Shows a short summary of Claude's reasoning above each answer |
| Server URL | set at build time | Your deployment's `<PUBLIC_BASE_URL>/public/mcp`. See below |
| Bearer token | blank | One of the server's `PUBLIC_API_TOKENS` |
| Share live game state | on | Turns the three `get_live_*` tools on or off |

### Building for your own server

The Server URL setting's default is set when the plugin is built, so your deployment's address
never has to be committed. Put it in `local.properties` in this directory, which git ignores:

```properties
defaultMcpUrl=https://<your PUBLIC_BASE_URL>/public/mcp
```

or pass `-PdefaultMcpUrl=...` to Gradle. Without either, the default is
`http://localhost:8000/public/mcp`. Anyone you give the jar to then only needs a token from you.
Keep the token out of the build: a jar is a zip file, so a built-in token is readable by anyone who
has it. RuneLite keeps a value someone typed into the setting, so a new default only reaches people
who never changed it.

Changing a setting starts a new conversation on your next message. **New chat** clears it at any
time, and **Stop** cancels an answer in progress.

### Sideloading into your normal RuneLite

`./gradlew shadowJar` writes `build/libs/osrs-assistant-0.1.0-all.jar`, a single jar with every
dependency. RuneLite loads jars from `%USERPROFILE%\.runelite\sideloaded-plugins` (or
`~/.runelite/sideloaded-plugins`) only when the client runs in developer mode, which the
normal launcher doesn't use. `./gradlew run` is the tested route.

The plugin can't go on the Plugin Hub as it stands. The Hub reviews every dependency, and
this jar bundles the Anthropic Java SDK (about 60 MB with Kotlin and Jackson).

## How the harness works

`ChatHarness` runs a manual tool loop on the Messages API:

- It streams each response, so text appears as it's written and the status line shows which
  tool is running.
- Independent tool calls run in parallel, and every result goes back in one message.
- It stops after 20 tool round trips in one turn.
- A failed or stopped turn is removed from the conversation entirely, so the next message
  starts clean.
- Prompt caching covers the tools, the system prompt and the conversation so far, so each turn
  mostly pays for what's new.
- On models that support it (Opus 5.5 and 5, Sonnet 5.5, Fable 5.2 and 5.1), server-side
  refusal fallbacks are on. If a safety classifier declines, the API retries on a fallback
  model within the same call.
- Tool inputs stream eagerly, and the API doesn't validate them. `InputCheck` checks each one
  against its schema (required keys, unknown keys, basic types) before running it, because a
  cut-off stream can parse as `{}`. Bad input goes back to Claude as an `INVALID_JSON` error
  so it can retry.

`McpClient` is a small Streamable HTTP client that does only what this needs: `initialize`
(keeping the `Mcp-Session-Id`), `tools/list` with paging, and `tools/call`. It reads both JSON
and server-sent-event replies, and re-initializes once if the server drops the session.

### Packaging

RuneLite ships OkHttp 3, and the Anthropic SDK needs OkHttp 4. The shadow jar relocates OkHttp,
Okio, Jackson and the SDK's other bundled libraries under `com.osrsmcp.assistant.shaded`, so
the client's copies and the plugin's never meet. `./gradlew run` loads the plugin from that
same jar, next to the client's own classpath.

## Privacy and security

- Your questions, the tool results and your live game state (location, levels, inventory, gear,
  bank) are sent to the Anthropic API. Turn off **Share live game state** to keep the client
  data out. Your name and account type are still sent so "my stats" works.
- The API key and bearer token are stored in RuneLite's config like any other setting: in plain
  text under `~/.runelite`, and synced to your RuneLite account if you're signed in to one. If
  that matters, leave the API key blank and use the environment instead. Use a public-server
  token you can revoke on its own.
- The plugin never asks for or handles Jagex credentials, and the system prompt tells Claude
  never to ask for passwords, bank PINs or authenticator codes.

## Tests

```bash
./gradlew test
```

- `ChatHarnessTest` runs the whole loop against a fake Messages API that streams real event
  shapes: tool calls and results, the context block, rollback on errors and refusals, input
  validation, and fallbacks only on models that have them.
- `McpClientTest` covers the MCP client against a mock server: JSON and event-stream replies,
  sessions, paging, expiry and auth errors.
- `McpServerIntegrationTest` calls a real server. It skips unless you pass one:

```bash
./gradlew test --tests '*McpServerIntegrationTest*' -PmcpUrl=http://localhost:8000/public/mcp -PmcpToken=<token>
```
