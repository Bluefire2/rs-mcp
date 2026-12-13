# OSRS Assistant (RuneLite plugin)

A RuneLite side panel for asking questions about your account in game. The plugin is a thin
client: the osrs-mcp server runs the chat harness (Gemini plus the server's tools, in
`src/osrs_mcp/ask.py`), the same one the browser extension uses. The plugin sends each question
to `POST <PUBLIC_BASE_URL>/public/api/ask` with:

- **Who is asking**: the logged-in character's name and hiscores account type. The server fills
  them into tool calls that leave them out, so "my stats" just works.
- **A live snapshot of the client** (unless you turn it off): location, world, every skill's
  real and boosted level and XP, run energy, spec, weight, inventory, worn gear, and your bank
  once you've opened it since logging in. The server offers it to the model as `get_live_*` tools
  for that question only.

The answer streams back into the panel. The server keeps nothing: each answer comes with the
whole conversation, which the plugin sends back with your next question.

```
RuneLite panel ── question + player + live snapshot ──> osrs-mcp /public/api/ask ──> Gemini
       ▲                                                   │   ▲
       └──────────── answer (Server-Sent Events) ──────────┘   └── server tools: hiscores, quests,
                                                                   prices, wiki, get_live_*
```

## What you need

1. **An osrs-mcp server with the public chat route on**: `PUBLIC_API_TOKENS` and
   `GEMINI_API_KEY` set (see the main [README](../README.md#chat-harness-apiask)). Give the plugin
   its own token so you can revoke it alone.
2. **JDK 21 is optional.** Gradle downloads one the first time if it can't find one.

No AI key is needed in the plugin: the server's Gemini key pays for every answer.

## Run it

From this directory:

```bash
./gradlew run
```

This builds the plugin jar and starts a RuneLite client in developer mode with the plugin loaded.
To log in with a Jagex Account, use the Jagex Accounts panel in the sidebar: **Add Jagex Account**,
sign in, pick your character, then **Play Now**
([RuneLite's guide](https://github.com/runelite/runelite/wiki/Using-Jagex-Accounts)).

Click the orange speech bubble in the sidebar, and open the plugin's settings (the wrench icon in
the plugin list) to set:

| Setting | Default | |
|---|---|---|
| Server URL | set at build time | Your deployment's `<PUBLIC_BASE_URL>/public/api/ask`. See below |
| Token | blank | One of the server's `PUBLIC_API_TOKENS` |
| Share live game state | on | Sends the live snapshot with each question |

Changing a setting starts a new conversation on your next message. **New chat** clears it at any
time, and **Stop** cancels an answer in progress.

### Building for your own server

The Server URL setting's default is set when the plugin is built, so your deployment's address
never has to be committed. Put it in `local.properties` in this directory, which git ignores:

```properties
defaultAskUrl=https://<your PUBLIC_BASE_URL>/public/api/ask
```

or pass `-PdefaultAskUrl=...` to Gradle. Without either, the default is
`http://localhost:8000/public/api/ask`. Anyone you give the jar to then only needs a token from
you. Keep the token out of the build: a jar is a zip file, so a built-in token is readable by
anyone who has it. RuneLite keeps a value someone typed into the setting, so a new default only
reaches people who never changed it.

The owner's route, `<PUBLIC_BASE_URL>/api/ask` with `ASK_TOKEN`, works too. It answers with your
own account's tools, the bank and gear your Group Ironmen Tracker plugin pushes included.

### Sideloading

`./gradlew jar` writes `build/libs/osrs-assistant-0.1.0.jar`. It has no dependencies of its own:
it uses RuneLite's OkHttp and Gson. RuneLite loads jars from
`%USERPROFILE%\.runelite\sideloaded-plugins` (or `~/.runelite/sideloaded-plugins`), but only in
developer mode, which a client started from a launcher never has. To share the plugin with people
who play normally, see the Plugin Hub section below.

## Sharing it: the Plugin Hub

The normal RuneLite client (started from the Jagex Launcher or RuneLite's launcher) only loads
Plugin Hub plugins: it ignores `sideloaded-plugins` unless it runs in developer mode, and it turns
developer mode off whenever a launcher started it. So the way to give the plugin to people who
play normally is the Hub. Anyone can install it from there, but it does nothing without a token
from you, so the server's tokens decide who can use it.

This directory is laid out as the Hub expects a plugin repository to be:
`runelite-plugin.properties` (the manifest, with `build=standard`), `icon.png` (48x48), `LICENSE`
(BSD 2-Clause) and a Gradle build. The plugin uses nothing but RuneLite's own libraries, so the
standard build applies: the Hub replaces `build.gradle` and `settings.gradle` with its own. In that
build `build.properties` isn't filled in, so the Server URL setting starts blank and people paste
in your server's URL along with their token.

The Hub needs the plugin at the root of its own public repository. That repository is
[Bluefire2/osrs-assistant-plugin](https://github.com/Bluefire2/osrs-assistant-plugin); its `master`
is this directory's history, split out with the command in step 1. To publish an update, rerun
steps 1 and 2 (the push fast-forwards), then step 4. The first-time steps were:

1. Copy this directory, with its history, onto a branch of its own:
   `git subtree split --prefix=runelite-plugin -b osrs-assistant-hub` (from the repository root).
2. Create an empty public GitHub repository and push that branch to its `master`.
3. Fork [runelite/plugin-hub](https://github.com/runelite/plugin-hub) and add `plugins/osrs-assistant`:

   ```properties
   repository=https://github.com/<you>/<repo>.git
   commit=<full 40-character commit hash>
   ```

4. Open a pull request to `runelite/plugin-hub` and fix whatever its checks ask for. To update the
   plugin later, push to your repository and change `commit=` in the same file.

The Hub reviews each plugin to make sure it isn't malicious and follows Jagex's third-party client
rules, and it won't merge one whose compliance is hard to verify. Say plainly in the pull request
what goes to your server: questions, the character's name, and the live snapshot when that
setting is on.

## Privacy and security

- Your questions, your character's name and account type, and (unless you turn it off) the live
  snapshot go to the osrs-mcp server, which sends them to Google's Gemini API along with the tool
  results. On Gemini's free tier, Google may use them to improve its products.
- The token is stored in RuneLite's config like any other setting: in plain text under
  `~/.runelite`, and synced to your RuneLite account if you're signed in to one. Use a token that
  can be revoked on its own.
- The plugin never asks for or handles Jagex credentials, and the server's prompt tells the model
  never to ask for passwords, bank PINs or authenticator codes.

## Tests

```bash
./gradlew test
```

- `AskClientTest` runs the client against a stand-in server (the JDK's own HTTP server, so the
  Hub's standard build can run it too) speaking the real SSE format:
  streaming, the history round trip, error events, a stream cut short, HTTP errors, Stop, and New
  chat.
- The harness itself is tested on the server side, in `tests/test_ask.py` and
  `tests/test_public_ask.py`.
