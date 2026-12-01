"""HTTP routes for a bot (a Discord bot) acting for its users: link a user's RuneLite client,
and read back that user's own bank and gear.

    POST <PUBLIC_BASE_URL>/bot/link     {discord_id}  -> the plugin settings, with a new token
    POST <PUBLIC_BASE_URL>/bot/unlink   {discord_id}  -> forget the user and what they pushed
    POST <PUBLIC_BASE_URL>/bot/status   {discord_id}
    POST <PUBLIC_BASE_URL>/bot/bank     {discord_id, rsn?, search?, min_value?, sort?, limit?}
    POST <PUBLIC_BASE_URL>/bot/gear     {discord_id, rsn?}

Every route answers for exactly the Discord user named in the body. The bot is trusted to pass
the ID of the person it is talking to (Discord tells it who that is), and must never let anyone,
its language model included, choose the ID. That is why these are plain routes and not MCP
tools: an MCP tool's arguments are written by the model.

Auth is ``Authorization: Bot <token>`` with one of BOT_API_TOKENS. Not "Bearer": these routes
share an app with the owner's MCP endpoint, whose OAuth middleware tries to verify any bearer
token it sees. All routes are 404 unless linking is configured (BOT_API_TOKENS and GIM_GROUP).
The Discord ID travels in the body, never the URL, so it stays out of request logs.
"""

import hmac
import json
import logging
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from typing import Annotated, Literal

from fastmcp import FastMCP
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from starlette.requests import Request
from starlette.responses import JSONResponse, Response

from osrs_mcp.config import Settings
from osrs_mcp.errors import SourceError
from osrs_mcp.game import normalize_rsn
from osrs_mcp.ingest.gim import LINKED_KINDS, read_limited
from osrs_mcp.links import Link, LinkStore, display_rsn
from osrs_mcp.snapshots import SnapshotStore
from osrs_mcp.sources import Sources
from osrs_mcp.tools.bank import (
    Bank,
    EquipmentAndInventory,
    Items,
    build_bank,
    build_equipment_and_inventory,
)

logger = logging.getLogger(__name__)

MAX_BODY_BYTES = 16 * 1024
SCHEME = "bot"

# A Discord snowflake.
DiscordId = Annotated[str, Field(pattern=r"^\d{17,20}$")]


class UserBody(BaseModel):
    model_config = ConfigDict(extra="forbid")

    discord_id: DiscordId


class GearBody(UserBody):
    rsn: Annotated[str | None, Field(max_length=40)] = None


class BankBody(GearBody):
    search: Annotated[str | None, Field(max_length=100)] = None
    min_value: Annotated[int | None, Field(ge=0)] = None
    sort: Literal["value", "quantity", "name"] = "value"
    limit: Annotated[int, Field(ge=1, le=500)] = 50


def error(status: int, code: str, message: str) -> JSONResponse:
    """``error`` is for the bot's code; ``message`` is written to be shown to the user."""
    return JSONResponse({"error": code, "message": message}, status_code=status)


NOT_LINKED = (
    "This Discord user hasn't linked a RuneLite client. They can link one with the bot's link "
    "command."
)
NOTHING_YET = (
    "Linked, but RuneLite hasn't sent this yet. Check the Group Ironmen Tracker plugin's three "
    "settings, log in to the game, and open the bank once."
)
OWNER = (
    "This is the server owner's account. Its data comes from the owner's own plugin token, so "
    "there is nothing to link or unlink."
)


def shown(result: Bank | EquipmentAndInventory) -> JSONResponse:
    """A bank or gear result as JSON, its name without RuneLite's non-breaking spaces."""
    tidy = result.model_copy(update={"rsn": display_rsn(result.rsn)})
    return JSONResponse(json.loads(tidy.model_dump_json()))


def as_utc(at: datetime) -> datetime:
    return at if at.tzinfo else at.replace(tzinfo=UTC)  # snapshots are written in UTC


def register(
    mcp: FastMCP,
    settings: Settings,
    sources: Sources,
    snapshots: SnapshotStore,
    links: LinkStore,
) -> None:
    tokens = [token.encode() for token in settings.bot_tokens]
    owner_id = settings.owner_discord_id.strip()

    def authorized(request: Request) -> bool:
        scheme, _, presented = request.headers.get("authorization", "").partition(" ")
        if scheme.lower() != SCHEME:
            return False
        candidate = presented.strip().encode()
        # Compare against every token, so the time taken doesn't reveal which nearly matched.
        matched = False
        for token in tokens:
            if hmac.compare_digest(candidate, token):
                matched = True
        return matched

    def route[B: UserBody](
        path: str, model: type[B]
    ) -> Callable[[Callable[[B], Awaitable[Response]]], None]:
        """Registers POST <path>: the checks every route shares, then the handler with the
        parsed body."""

        def decorator(handler: Callable[[B], Awaitable[Response]]) -> None:
            @mcp.custom_route(path, methods=["POST"], include_in_schema=False)
            async def endpoint(request: Request) -> Response:
                if not settings.links_enabled:
                    return error(404, "not_configured", "Linking is not configured here.")
                if not authorized(request):
                    logger.warning("Rejected bot request to %s: wrong or missing token", path)
                    return error(401, "unauthorized", "Unauthorized")
                raw = await read_limited(request, MAX_BODY_BYTES)
                if raw is None:
                    return error(413, "too_large", "Request body too large")
                try:
                    body = model.model_validate_json(raw)
                except ValidationError as exc:
                    # Field names and error types only, not the values sent.
                    problems = [
                        f"{'.'.join(str(part) for part in e['loc'])}: {e['type']}"
                        for e in exc.errors(include_input=False)
                    ]
                    return error(400, "bad_request", "; ".join(problems) or "Malformed body")
                try:
                    return await handler(body)
                except SourceError as exc:
                    return error(502, "source_unavailable", str(exc))

            return None

        return decorator

    async def names_of(discord_id: str) -> tuple[SnapshotStore, list[str]] | None:
        """Where a user's snapshots are and which players they cover; None if not linked."""
        if owner_id and discord_id == owner_id:
            names = sorted(settings.ingest_rsns)
            # The default name first, so it wins a tie.
            default = normalize_rsn(settings.default_rsn)
            names.sort(key=lambda name: name != default)
            return snapshots, names
        link = await links.get(discord_id)
        if link is None:
            return None
        return snapshots.for_user(discord_id), list(link.rsns)

    async def newest(store: SnapshotStore, names: list[str], kinds: tuple[str, ...]) -> str | None:
        """The name with the most recent snapshot of any of ``kinds``: the account last played."""
        best: tuple[datetime, str] | None = None
        for name in names:
            for kind in kinds:
                snapshot = await store.get(name, kind)
                if snapshot is None:
                    continue
                at = as_utc(snapshot.updated_at)
                if best is None or at > best[0]:
                    best = (at, name)
        return best[1] if best else None

    async def account(
        body: GearBody, kinds: tuple[str, ...]
    ) -> tuple[SnapshotStore, str] | JSONResponse:
        """The store and player a read is for, or the error to return."""
        found = await names_of(body.discord_id)
        if found is None:
            return error(404, "not_linked", NOT_LINKED)
        store, names = found
        if body.rsn:
            wanted = normalize_rsn(body.rsn)
            names = [name for name in names if normalize_rsn(name) == wanted]
            if not names:
                return error(
                    404,
                    "unknown_rsn",
                    "That isn't one of the accounts this user's RuneLite client has sent data for.",
                )
        name = await newest(store, names, kinds)
        if name is None:
            return error(404, "no_snapshot", NOTHING_YET)
        return store, name

    async def items() -> Items:
        return Items(await sources.prices.mapping(), await sources.prices.latest())

    @route("/bot/link", UserBody)
    async def link(body: UserBody) -> Response:
        if owner_id and body.discord_id == owner_id:
            return error(409, "owner", OWNER)
        token, replaced = await links.mint(body.discord_id)
        logger.info("Linked Discord user %s (replaced a token: %s)", body.discord_id, replaced)
        return JSONResponse(
            {
                "base_url": settings.public_base_url,
                "group": settings.gim_group.strip(),
                "token": token,
                "replaced": replaced,
            }
        )

    @route("/bot/unlink", UserBody)
    async def unlink(body: UserBody) -> Response:
        if owner_id and body.discord_id == owner_id:
            return error(409, "owner", OWNER)
        store = snapshots.for_user(body.discord_id)

        async def delete_snapshots(removed: Link) -> None:
            for name in removed.rsns:
                for kind in LINKED_KINDS:
                    await store.delete(name, kind)

        # Deleted under the link's lock, so a push already admitted finishes first and none
        # can store anything after.
        if await links.revoke(body.discord_id, delete_snapshots) is None:
            return JSONResponse({"unlinked": False})
        logger.info("Unlinked Discord user %s and deleted their snapshots", body.discord_id)
        return JSONResponse({"unlinked": True})

    @route("/bot/status", UserBody)
    async def status(body: UserBody) -> Response:
        found = await names_of(body.discord_id)
        if found is None:
            return JSONResponse({"linked": False})
        store, names = found
        is_owner = bool(owner_id) and body.discord_id == owner_id
        link = None if is_owner else await links.get(body.discord_id)
        accounts = []
        for name in names:
            bank = await store.get(name, "bank")
            if is_owner and bank is None:
                continue  # an allowed name the owner's plugin never pushed for
            accounts.append(
                {
                    "rsn": display_rsn(bank.rsn if is_owner and bank else name),
                    "bank_updated_at": as_utc(bank.updated_at).isoformat() if bank else None,
                }
            )
        return JSONResponse(
            {
                "linked": True,
                "owner": is_owner,
                "created_at": as_utc(link.created_at).isoformat() if link else None,
                "accounts": accounts,
            }
        )

    @route("/bot/bank", BankBody)
    async def bank(body: BankBody) -> Response:
        found = await account(body, ("bank",))
        if isinstance(found, JSONResponse):
            return found
        store, name = found
        snapshot = await store.get(name, "bank")
        if snapshot is None:
            return error(404, "no_snapshot", NOTHING_YET)
        result = build_bank(
            name, snapshot, await items(), body.search, body.min_value, body.sort, body.limit
        )
        return shown(result)

    @route("/bot/gear", GearBody)
    async def gear(body: GearBody) -> Response:
        found = await account(body, ("equipment", "inventory"))
        if isinstance(found, JSONResponse):
            return found
        store, name = found
        result = build_equipment_and_inventory(
            name,
            equipment=await store.get(name, "equipment"),
            inventory=await store.get(name, "inventory"),
            rune_pouch=await store.get(name, "rune_pouch"),
            quiver=await store.get(name, "quiver"),
            items=await items(),
        )
        return shown(result)
