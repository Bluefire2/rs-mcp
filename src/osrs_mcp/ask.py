"""``POST /api/ask``: answer a question with Gemini, using this server's own tools. For the browser
extension in ``clients/wiki-extension``, which shows the answer next to the OSRS Wiki page being
read.

The extension can't do the Google sign-in the MCP endpoint needs, so like the ingest routes this
is a ``custom_route`` (outside FastMCP's OAuth middleware) behind its own secret, ``ASK_TOKEN``,
sent as ``Authorization: Bearer <token>``. Whoever holds it can read the owner's bank and gear
through the model, so it is as sensitive as the Google sign-in. The route is off (404) until
ASK_TOKEN is set.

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
from typing import Any

from fastmcp import FastMCP
from fastmcp.exceptions import FastMCPError
from fastmcp.tools import Tool
from google import genai
from google.genai import errors, types
from pydantic import BaseModel, ConfigDict, Field
from pydantic import ValidationError as PydanticValidationError
from starlette.requests import Request
from starlette.responses import JSONResponse, Response, StreamingResponse

from osrs_mcp.config import Settings, get_settings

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
You answer questions about Old School RuneScape in a narrow side panel next to the OSRS Wiki \
page the user is reading. Each question says which page and section they are on, and may quote \
text they selected.

When the question is about the page, read it with get_wiki_page before answering (the section \
they are on, or the intro), rather than answering from memory. When the answer depends on the \
user's own account (levels, quests, diaries, bank, gear, kill counts), check it with the tools \
instead of asking; the tools default to the user's own account.

Answer directly and briefly: the panel is about 400 pixels wide. Prefer short paragraphs and \
bullet lists, use bold for the key fact, and use a table only when comparing a few items. Say \
how fresh account data is when it matters. If the page or the tools don't settle the question, \
say so."""


class PageContext(BaseModel):
    model_config = ConfigDict(extra="ignore")

    title: str = Field(default="", max_length=300)
    url: str = Field(default="", max_length=2000)
    section: str = Field(default="", max_length=500)
    selection: str = Field(default="", max_length=6000)


class AskRequest(BaseModel):
    model_config = ConfigDict(extra="ignore")

    question: str = Field(min_length=1, max_length=4000)
    page: PageContext | None = None
    # The `history` from the previous answer's `done` event, unchanged.
    history: list[types.Content] = Field(default_factory=list, max_length=MAX_HISTORY)


class AskError(Exception):
    """A failure with a message for the user."""


def user_message(req: AskRequest) -> str:
    """The question, with the page it is about. The selection is wiki text, so it is quoted."""
    lines = []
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


def declaration(tool: Tool) -> types.FunctionDeclaration:
    return types.FunctionDeclaration(
        name=tool.name, description=tool.description or "", parameters_json_schema=tool.parameters
    )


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

    async def call_tool(self, call: types.FunctionCall) -> types.Part:
        name = call.name or ""

        def respond(response: dict[str, Any]) -> types.Part:
            return types.Part(
                function_response=types.FunctionResponse(id=call.id, name=name, response=response)
            )

        if name not in self._tool_names:
            return respond({"error": f"No tool named {name!r}."})
        try:
            result = await self.mcp.call_tool(name, dict(call.args or {}))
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
            config = await self.config()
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
                responses = await asyncio.gather(*(self.call_tool(c) for c in calls))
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


def register(mcp: FastMCP, settings: Settings, client: genai.Client | None = None) -> None:
    """Add POST /api/ask. ``client`` replaces the Gemini client (tests)."""
    asker = Asker(mcp, settings, client)
    expected = settings.ask_token.strip().encode()

    @mcp.custom_route(ASK_PATH, methods=["POST"], include_in_schema=False)
    async def ask(request: Request) -> Response:
        if not expected:
            return JSONResponse({"error": "not enabled"}, status_code=404)
        if not hmac.compare_digest(bearer_token(request).encode(), expected):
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
