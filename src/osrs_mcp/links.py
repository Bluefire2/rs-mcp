"""Links between a Discord user and their own RuneLite client.

A bot (see bot_api.py) asks for a link on a user's behalf and hands them the token, which they
paste into the Group Ironmen Tracker plugin as its Group Token. The plugin then pushes with that
token (ingest/gim.py), and what it sends is stored under the Discord user, not under the
RuneScape name alone, so no user can overwrite or read another's data by reporting their name.

Nobody's game login is involved: the token only lets a client upload. It is kept as a SHA-256
hash, so the store never holds something that could be replayed.

Two documents per link, in the shared key-value store:
- ``link_tokens/<token hash>`` -> the Discord user it belongs to
- ``links/<discord id>`` -> the link itself
"""

import hashlib
import secrets
import time
from collections.abc import Callable
from datetime import UTC, datetime

from key_value.aio.protocols.key_value import AsyncKeyValue
from pydantic import BaseModel

from osrs_mcp.game import normalize_rsn

TOKENS = "link_tokens"
LINKS = "links"

# Accounts one link may push for (a main and a couple of alts). Also bounds what one token can
# make the server store.
MAX_RSNS = 3
MAX_RSN_LENGTH = 12

# The plugin posts about once a second while its player is logged in. Remembering a token that
# resolved saves a store read on each of those.
CACHE_SECONDS = 60


class Link(BaseModel):
    discord_id: str
    token_hash: str
    created_at: datetime
    # Names the plugin has pushed for, as it reported them, oldest first.
    rsns: list[str] = []


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def display_rsn(name: str) -> str:
    """A name as the plugin sent it, minus the non-breaking spaces RuneLite uses."""
    return " ".join(name.split())  # split() also splits on non-breaking spaces


class LinkStore:
    def __init__(self, store: AsyncKeyValue, clock: Callable[[], float] = time.monotonic) -> None:
        self._store = store
        self._clock = clock
        # token hash -> (expiry, link). Only tokens that resolved, so at most one per link.
        self._cache: dict[str, tuple[float, Link]] = {}

    async def get(self, discord_id: str) -> Link | None:
        raw = await self._store.get(discord_id, collection=LINKS)
        return Link.model_validate(raw) if raw is not None else None

    async def _save(self, link: Link) -> None:
        await self._store.put(link.discord_id, link.model_dump(mode="json"), collection=LINKS)

    async def _forget_token(self, token_hash: str) -> None:
        self._cache.pop(token_hash, None)
        await self._store.delete(token_hash, collection=TOKENS)

    async def mint(self, discord_id: str) -> tuple[str, bool]:
        """A new token for this user, and whether it replaced one. The earlier token stops
        working; the names and snapshots it pushed are kept."""
        existing = await self.get(discord_id)
        if existing is not None:
            await self._forget_token(existing.token_hash)
        token = secrets.token_urlsafe(32)
        link = Link(
            discord_id=discord_id,
            token_hash=hash_token(token),
            created_at=datetime.now(UTC),
            rsns=existing.rsns if existing is not None else [],
        )
        await self._save(link)
        await self._store.put(link.token_hash, {"discord_id": discord_id}, collection=TOKENS)
        return token, existing is not None

    async def resolve(self, token: str) -> Link | None:
        """The link a plugin token belongs to, or None."""
        if not token:
            return None
        token_hash = hash_token(token)
        cached = self._cache.get(token_hash)
        if cached is not None and cached[0] > self._clock():
            return cached[1]
        self._cache.pop(token_hash, None)
        raw = await self._store.get(token_hash, collection=TOKENS)
        if raw is None:
            return None
        link = await self.get(str(raw.get("discord_id", "")))
        # The link must still name this token: a re-mint or revoke that failed half-way could
        # leave the token document behind.
        if link is None or link.token_hash != token_hash:
            return None
        self._cache[token_hash] = (self._clock() + CACHE_SECONDS, link)
        return link

    async def add_rsn(self, link: Link, name: str) -> bool:
        """Whether this link may push for ``name``, recording the name if it is new."""
        wanted = normalize_rsn(name)
        if not 1 <= len(wanted) <= MAX_RSN_LENGTH:
            return False
        if any(normalize_rsn(rsn) == wanted for rsn in link.rsns):
            return True
        if len(link.rsns) >= MAX_RSNS:
            return False
        link.rsns.append(display_rsn(name))
        await self._save(link)
        return True

    async def revoke(self, discord_id: str) -> Link | None:
        """Remove the link and its token. Returns the link that was removed, so the caller can
        delete what was stored for its names."""
        link = await self.get(discord_id)
        if link is None:
            return None
        await self._forget_token(link.token_hash)
        await self._store.delete(discord_id, collection=LINKS)
        return link
