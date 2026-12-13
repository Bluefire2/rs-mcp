"""``POST /api/ask``: answer a question with Gemini, using this server's own tools. This is the one
chat harness: the browser extension in ``clients/wiki-extension`` shows its answers next to the
OSRS Wiki page being read, and the RuneLite plugin in ``runelite-plugin`` inside the game client.

It is served twice, as a ``custom_route`` outside FastMCP's auth middleware, since neither client
can do the Google sign-in:

- ``<PUBLIC_BASE_URL>/api/ask`` on the owner's app, with the owner's tools (bank and gear
  included), behind ``ASK_TOKEN``. Whoever holds it can read the owner's bank and gear through the
  model, so it is as sensitive as the Google sign-in. Off (404) until ASK_TOKEN is set.
- ``<PUBLIC_BASE_URL>/public/api/ask`` on the public app, with the public tools, behind any of
  ``PUBLIC_API_TOKENS``. It runs on the server's Gemini key for whoever holds a token. Off (404)
  until both PUBLIC_API_TOKENS and GEMINI_API_KEY are set.

Both take ``Authorization: Bearer <token>``. A request may say who is asking (``player``: the
RuneLite plugin sends the logged-in character) and carry a ``live`` snapshot of the game client
(bank, inventory, gear, location, current levels). The snapshot is offered to the model as
``get_live_*`` tools for that request only; it is never stored. When the model leaves ``rsn``
(or ``account_type``) out of a tool call, the asking player's is filled in.

The model calls the tools in-process (``FastMCP.call_tool``): no second HTTP hop, no OAuth. Only
read-only tools are offered; ``refresh_gains_tracking`` writes to Wise Old Man.

The reply is a Server-Sent Events stream:

- ``text``: ``{"text": ...}``, a piece of the answer as it is written;
- ``tool``: ``{"name": ..., "args": {...}}``, when the model calls a tool;
- ``done``: ``{"history": [...], "finish_reason": ..., "usage": {...}}``, last. ``history`` is
  the whole conversation so far, as Gemini ``Content`` objects in JSON; the client sends it back
  unchanged with its next question. It must be unchanged: Gemini's thought signatures in it
  are checked on the next request;
- ``error``: ``{"message": ...}``, instead of ``done`` when the request fails.

The conversation lives in the client, not here: Cloud Run scales to zero and may run several
instances. The client is the owner (it holds ASK_TOKEN), so its history is trusted as much as
its question.

``python -m osrs_mcp.ask --models`` lists the models GEMINI_API_KEY can use.
"""

import asyncio
import hmac
import json
import logging
import sys
from collections.abc import AsyncIterator
from typing import Any, get_args

from fastmcp import FastMCP
from fastmcp.exceptions import FastMCPError
from fastmcp.tools import Tool
from google import genai
from google.genai import errors, types
from pydantic import BaseModel, ConfigDict, Field
from pydantic import ValidationError as PydanticValidationError
from starlette.requests import Request
from starlette.responses import JSONResponse, Response, StreamingResponse

from osrs_mcp.config import AccountType, Settings, get_settings

logger = logging.getLogger(__name__)

ASK_PATH = "/api/ask"

# A long conversation with a few wiki pages in it is a few hundred KB of JSON.
MAX_BODY_BYTES = 2 * 1024 * 1024
MAX_HISTORY = 200
# Rounds of tool calls in one answer. A question about a page needs one to five.
MAX_TOOL_ROUNDS = 12
# Tool results longer than this are cut. get_wiki_page already truncates long sections.
MAX_TOOL_RESULT_CHARS = 60_000
MAX_OUTPUT_TOKENS = 16_000

SYSTEM = """\
You answer questions about Old School RuneScape in a narrow side panel: either next to the OSRS \
Wiki page the user is reading, or inside their RuneLite game client. Each question says where it \
comes from: the wiki page and section (perhaps with text they selected), or the character they \
are playing.

When the question is about a wiki page, read it with get_wiki_page before answering (the section \
they are on, or the intro), rather than answering from memory. Look up any other game fact you \
aren't sure of (drop rates, requirements, quest steps, strategies) on the wiki too. When the \
answer depends on the user's own account (levels, quests, diaries, bank, gear, kill counts), \
check it with the tools instead of asking; the tools default to the user's own account.

When get_live_* tools are offered, they read the game client right now: prefer them for what \
changes as you play (bank, inventory, worn gear, location, current and boosted levels, run \
energy). The hiscores only update when the player logs out or hops.

Answer directly and briefly: the panel is 230 to 400 pixels wide. Prefer short paragraphs and \
bullet lists and use bold for the key fact. Use a table only on the wiki, and only to compare a \
few items. Say how fresh account data is when it matters. If the page or the tools don't settle \
the question, say so. Never ask for passwords, bank PINs or authenticator codes."""

ACCOUNT_TYPES = get_args(AccountType)


class PageContext(BaseModel):
    model_config = ConfigDict(extra="ignore")

    title: str = Field(default="", max_length=300)
    url: str = Field(default="", max_length=2000)
    section: str = Field(default="", max_length=500)
    selection: str = Field(default="", max_length=6000)


class PlayerContext(BaseModel):
    """Who is asking: the character logged in to the RuneLite client."""

    model_config = ConfigDict(extra="ignore")

    name: str = Field(default="", max_length=20)
    # One of ACCOUNT_TYPES; anything else is dropped rather than passed to the hiscores tools.
    account_type: str = Field(default="", max_length=20)


class BankItem(BaseModel):
    model_config = ConfigDict(extra="allow")

    name: str = Field(max_length=200)
    quantity: int = 0
    # Grand Exchange price of one, as the client has it.
    ge_price: int = 0


class LiveState(BaseModel):
    """A snapshot of the game client, taken when the question was sent. Everything but the bank
    is passed to the model as the client sent it."""

    model_config = ConfigDict(extra="ignore")

    player: dict[str, Any] | None = None
    inventory: list[dict[str, Any]] | None = None
    equipment: list[dict[str, Any]] | None = None
    # None when the bank hasn't been opened since login, so the client doesn't know it.
    bank: list[BankItem] | None = Field(default=None, max_length=5000)


class AskRequest(BaseModel):
    model_config = ConfigDict(extra="ignore")

    question: str = Field(min_length=1, max_length=4000)
    page: PageContext | None = None
    player: PlayerContext | None = None
    live: LiveState | None = None
    # The `history` from the previous answer's `done` event, unchanged.
    history: list[types.Content] = Field(default_factory=list, max_length=MAX_HISTORY)


class AskError(Exception):
    """A failure with a message for the user."""


def user_message(req: AskRequest) -> str:
    """The question, with the page it is about. The selection is wiki text, so it is quoted."""
    lines = []
    player = req.player
    if player and player.name.strip():
        kind = f" ({player.account_type} account)" if account_type(req) else ""
        lines.append(f"I'm playing as {player.name.strip()}{kind} in the RuneLite client.")
        lines.append("")
    page = req.page
    if page and page.title:
        where = f" ({page.url})." if page.url else "."
        lines.append(f'I\'m reading the OSRS Wiki page "{page.title}"{where}')
        if page.section:
            lines.append(f'I\'m on the section "{page.section}".')
        if page.selection.strip():
            lines += ["", "The part I selected:", '"""', page.selection.strip(), '"""']
        lines.append("")
    lines.append(req.question.strip())
    return "\n".join(lines)


def sse(event: str, data: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(data, separators=(',', ':'))}\n\n"


def dump(content: types.Content) -> dict[str, Any]:
    return content.model_dump(mode="json", exclude_none=True)


def account_type(req: AskRequest) -> str:
    kind = (req.player.account_type if req.player else "").strip().lower()
    return kind if kind in ACCOUNT_TYPES else ""


def declaration(tool: Tool) -> types.FunctionDeclaration:
    schema = dict(tool.parameters or {})
    required = list(schema.get("required") or [])
    if "rsn" in required:
        # The public tools require a name; the asking player's is filled in when it's left out.
        required.remove("rsn")
        if required:
            schema["required"] = required
        else:
            schema.pop("required")
        properties = dict(schema.get("properties") or {})
        rsn = dict(properties.get("rsn") or {})
        rsn["description"] = (rsn.get("description") or "The player's RuneScape name.").rstrip(
            "."
        ) + ". Omit it for the player asking, when the question says who that is."
        properties["rsn"] = rsn
        schema["properties"] = properties
    return types.FunctionDeclaration(
        name=tool.name, description=tool.description or "", parameters_json_schema=schema
    )


LIVE_DECLARATIONS = [
    types.FunctionDeclaration(
        name="get_live_player_state",
        description=(
            "The logged-in character right now, from the game client: name, account type, world, "
            "location, combat level, run energy, special attack, weight, and every skill's real "
            "level, current (boosted or drained) level and XP."
        ),
        parameters_json_schema={"type": "object", "properties": {}},
    ),
    types.FunctionDeclaration(
        name="get_live_inventory_and_equipment",
        description=(
            "What the character is carrying and wearing right now, from the game client, with "
            "Grand Exchange and high alchemy values."
        ),
        parameters_json_schema={"type": "object", "properties": {}},
    ),
    types.FunctionDeclaration(
        name="get_live_bank",
        description=(
            "The character's bank as the game client last saw it (the bank must have been opened "
            "since logging in), most valuable stacks first, with Grand Exchange values."
        ),
        parameters_json_schema={
            "type": "object",
            "properties": {
                "query": {
                    "type": "string",
                    "description": "Only items whose name contains this, case ignored.",
                },
                "min_value": {
                    "type": "integer",
                    "description": "Only stacks worth at least this many coins in total.",
                },
                "limit": {
                    "type": "integer",
                    "description": "At most this many items (default 100, at most 500).",
                },
            },
        },
    ),
]
LIVE_TOOLS = {d.name for d in LIVE_DECLARATIONS}


def live_tool(name: str, args: dict[str, Any], live: LiveState) -> dict[str, Any]:
    """Answers a get_live_* call from the request's snapshot."""
    if name == "get_live_player_state":
        if live.player is None:
            return {"error": "The client sent no player state; the player may be logged out."}
        return {"output": json.dumps(live.player, ensure_ascii=False, separators=(",", ":"))}
    if name == "get_live_inventory_and_equipment":
        state = {"inventory": live.inventory or [], "equipment": live.equipment or []}
        return {"output": json.dumps(state, ensure_ascii=False, separators=(",", ":"))}
    if live.bank is None:
        return {
            "error": (
                "The client doesn't know the bank yet: the player has to open their bank once "
                "after logging in."
            )
        }
    query = str(args.get("query") or "").strip().lower()
    try:
        min_value = int(args.get("min_value") or 0)
        limit = max(1, min(int(args.get("limit") or 100), 500))
    except TypeError, ValueError:
        return {"error": "min_value and limit must be whole numbers."}
    items = [
        item
        for item in live.bank
        if (not query or query in item.name.lower()) and item.ge_price * item.quantity >= min_value
    ]
    items.sort(key=lambda item: item.ge_price * item.quantity, reverse=True)
    total = sum(item.ge_price * item.quantity for item in live.bank)
    result = {
        "total_value": total,
        "item_count": len(live.bank),
        "matching": len(items),
        "items": [
            item.model_dump(mode="json") | {"stack_value": item.ge_price * item.quantity}
            for item in items[:limit]
        ],
    }
    return {"output": json.dumps(result, ensure_ascii=False, separators=(",", ":"))}


def tool_output(result: Any) -> str:
    if result.structured_content is not None:
        text = json.dumps(result.structured_content, ensure_ascii=False, separators=(",", ":"))
    else:
        text = "\n".join(getattr(block, "text", "") for block in result.content)
    if len(text) > MAX_TOOL_RESULT_CHARS:
        text = text[:MAX_TOOL_RESULT_CHARS] + " [cut: result too long]"
    return text


def merge_parts(parts: list[types.Part]) -> list[types.Part]:
    """Join the text pieces of a streamed turn into whole parts, for a compact history. A part
    with a thought signature, a function call or anything else is kept as it came."""
    merged: list[types.Part] = []
    for part in parts:
        plain = part.text is not None and part.thought_signature is None and not part.function_call
        prev = merged[-1] if merged else None
        if (
            plain
            and prev is not None
            and prev.text is not None
            and prev.thought_signature is None
            and not prev.function_call
            and bool(prev.thought) == bool(part.thought)
        ):
            merged[-1] = prev.model_copy(update={"text": prev.text + part.text})
        else:
            merged.append(part)
    return merged


class Asker:
    """Runs one question: Gemini and the tools, in a loop, streamed as SSE."""

    def __init__(self, mcp: FastMCP, settings: Settings, client: genai.Client | None = None):
        self.mcp = mcp
        self.settings = settings
        self._client = client
        self._config: types.GenerateContentConfig | None = None
        self._tool_names: set[str] = set()
        self._tool_params: dict[str, set[str]] = {}

    @property
    def client(self) -> genai.Client:
        # Created on first use, so a server without a Gemini key still starts.
        if self._client is None:
            if not self.settings.gemini_api_key:
                raise AskError("The server has no GEMINI_API_KEY.")
            self._client = genai.Client(api_key=self.settings.gemini_api_key)
        return self._client

    async def config(self) -> types.GenerateContentConfig:
        if self._config is None:
            listed = await self.mcp.list_tools()
            read_only = sorted(
                (t for t in listed if t.annotations and t.annotations.read_only_hint),
                key=lambda t: t.name,
            )
            self._tool_names = {t.name for t in read_only}
            self._tool_params = {
                t.name: set((t.parameters or {}).get("properties") or {}) for t in read_only
            }
            system = SYSTEM
            if self.mcp.instructions:
                system += "\n\nAbout the tools:\n" + self.mcp.instructions
            self._config = types.GenerateContentConfig(
                system_instruction=system,
                tools=[types.Tool(function_declarations=[declaration(t) for t in read_only])],
                # The loop below runs the tools; the SDK must not try to.
                automatic_function_calling=types.AutomaticFunctionCallingConfig(disable=True),
                max_output_tokens=MAX_OUTPUT_TOKENS,
            )
        return self._config

    async def request_config(self, req: AskRequest) -> types.GenerateContentConfig:
        """The shared config, plus the get_live_* tools when the request carries a snapshot."""
        config = await self.config()
        if req.live is None:
            return config
        declarations = [*(config.tools[0].function_declarations or []), *LIVE_DECLARATIONS]
        return config.model_copy(update={"tools": [types.Tool(function_declarations=declarations)]})

    def filled_args(self, name: str, args: dict[str, Any], req: AskRequest) -> dict[str, Any]:
        """The call's arguments, with the asking player's name and account type where the model
        left them out."""
        params = self._tool_params.get(name, set())
        player = req.player
        name_given = str(args.get("rsn") or "").strip()
        if player and player.name.strip() and "rsn" in params and not name_given:
            args = {**args, "rsn": player.name.strip()}
        kind = account_type(req)
        if kind and "account_type" in params and not args.get("account_type"):
            args = {**args, "account_type": kind}
        return args

    async def call_tool(self, call: types.FunctionCall, req: AskRequest) -> types.Part:
        name = call.name or ""

        def respond(response: dict[str, Any]) -> types.Part:
            return types.Part(
                function_response=types.FunctionResponse(id=call.id, name=name, response=response)
            )

        if name in LIVE_TOOLS and req.live is not None:
            return respond(live_tool(name, dict(call.args or {}), req.live))
        if name not in self._tool_names:
            return respond({"error": f"No tool named {name!r}."})
        try:
            args = self.filled_args(name, dict(call.args or {}), req)
            result = await self.mcp.call_tool(name, args)
        except FastMCPError as e:
            # ToolError (including SourceError) and argument ValidationError messages are written
            # for the model, as on the MCP endpoint.
            return respond({"error": str(e)})
        except Exception:
            logger.exception("ask: tool %s failed", name)
            return respond({"error": f"{name} failed unexpectedly."})
        return respond({"output": tool_output(result)})

    async def run(self, req: AskRequest) -> AsyncIterator[str]:
        history = [
            *req.history,
            types.Content(role="user", parts=[types.Part(text=user_message(req))]),
        ]
        usage = {"prompt_tokens": 0, "output_tokens": 0, "cached_tokens": 0}
        finish_reason: str | None = None
        try:
            if not self.settings.ask_model:
                raise AskError("The server has no ASK_MODEL.")
            config = await self.request_config(req)
            for _ in range(MAX_TOOL_ROUNDS):
                parts: list[types.Part] = []
                last: types.GenerateContentResponse | None = None
                finish_reason = None
                stream = await self.client.aio.models.generate_content_stream(
                    model=self.settings.ask_model, contents=history, config=config
                )
                async for chunk in stream:
                    last = chunk
                    candidate = chunk.candidates[0] if chunk.candidates else None
                    if candidate is None:
                        continue
                    if candidate.finish_reason is not None:
                        finish_reason = candidate.finish_reason.value
                    for part in (candidate.content.parts if candidate.content else None) or []:
                        parts.append(part)
                        if part.text and not part.thought:
                            yield sse("text", {"text": part.text})

                if last is not None and last.usage_metadata is not None:
                    meta = last.usage_metadata
                    usage["prompt_tokens"] += meta.prompt_token_count or 0
                    usage["output_tokens"] += (meta.candidates_token_count or 0) + (
                        meta.thoughts_token_count or 0
                    )
                    usage["cached_tokens"] += meta.cached_content_token_count or 0

                if not parts:
                    feedback = last.prompt_feedback if last is not None else None
                    if feedback is not None and feedback.block_reason is not None:
                        raise AskError(
                            f"Gemini blocked the question ({feedback.block_reason.value})."
                        )
                    raise AskError(
                        f"Gemini returned no answer ({finish_reason or 'no reason given'})."
                    )

                history.append(types.Content(role="model", parts=merge_parts(parts)))
                calls = [p.function_call for p in parts if p.function_call]
                if not calls:
                    break
                if finish_reason == "MAX_TOKENS":
                    raise AskError("The answer was too long and was cut off.")

                for call in calls:
                    yield sse("tool", {"name": call.name, "args": dict(call.args or {})})
                responses = await asyncio.gather(*(self.call_tool(c, req) for c in calls))
                history.append(types.Content(role="user", parts=list(responses)))
            else:
                finish_reason = "TOOL_ROUND_LIMIT"
        except AskError as e:
            yield sse("error", {"message": str(e)})
            return
        except errors.APIError as e:
            logger.warning("ask: Gemini API error %s: %s", e.code, e.message)
            yield sse("error", {"message": f"Gemini API error ({e.code}): {e.message}"})
            return
        except Exception:
            logger.exception("ask: failed")
            yield sse("error", {"message": "Something went wrong on the server."})
            return

        yield sse(
            "done",
            {"history": [dump(c) for c in history], "finish_reason": finish_reason, "usage": usage},
        )


def bearer_token(request: Request) -> str:
    scheme, _, token = request.headers.get("authorization", "").partition(" ")
    return token.strip() if scheme.lower() == "bearer" else ""


def token_matches(presented: str, tokens: list[str]) -> bool:
    """Whether the token is one of ``tokens``, compared against all of them so the time taken
    doesn't reveal which one nearly matched."""
    given = presented.encode()
    matched = False
    for token in tokens:
        if token and hmac.compare_digest(given, token.encode()):
            matched = True
    return matched


def register(mcp: FastMCP, settings: Settings, client: genai.Client | None = None) -> None:
    """Add POST /api/ask to the owner's app, behind ASK_TOKEN. ``client`` replaces the Gemini
    client (tests)."""
    token = settings.ask_token.strip()
    add_route(mcp, Asker(mcp, settings, client), [token] if token else [])


def register_public(mcp: FastMCP, settings: Settings, client: genai.Client | None = None) -> None:
    """Add POST /api/ask to the public app, behind PUBLIC_API_TOKENS, when the server has a
    Gemini key."""
    tokens = settings.public_tokens if settings.gemini_api_key.strip() else []
    add_route(mcp, Asker(mcp, settings, client), tokens)


def add_route(mcp: FastMCP, asker: Asker, tokens: list[str]) -> None:
    @mcp.custom_route(ASK_PATH, methods=["POST"], include_in_schema=False)
    async def ask(request: Request) -> Response:
        if not tokens:
            return JSONResponse({"error": "not enabled"}, status_code=404)
        if not token_matches(bearer_token(request), tokens):
            return JSONResponse({"error": "unauthorized"}, status_code=401)

        declared = request.headers.get("content-length", "")
        if declared.isdigit() and int(declared) > MAX_BODY_BYTES:
            return JSONResponse({"error": "body too large"}, status_code=413)
        body = await request.body()
        if len(body) > MAX_BODY_BYTES:
            return JSONResponse({"error": "body too large"}, status_code=413)
        try:
            req = AskRequest.model_validate_json(body)
        except PydanticValidationError as e:
            fields = sorted({".".join(map(str, err["loc"][:2])) or "body" for err in e.errors()})
            return JSONResponse({"error": f"invalid request: {', '.join(fields)}"}, status_code=400)

        return StreamingResponse(
            asker.run(req),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no"},
        )


async def list_models() -> None:
    """Print the models GEMINI_API_KEY can call generateContent on."""
    settings = get_settings()
    if not settings.gemini_api_key:
        sys.exit("Set GEMINI_API_KEY in .env first.")
    client = genai.Client(api_key=settings.gemini_api_key)
    async for model in await client.aio.models.list():
        actions = model.supported_actions or []
        if "generateContent" in actions:
            print(f"{(model.name or '').removeprefix('models/'):45} {model.display_name or ''}")


if __name__ == "__main__":
    if sys.argv[1:] == ["--models"]:
        asyncio.run(list_models())
    else:
        sys.exit("usage: python -m osrs_mcp.ask --models")
