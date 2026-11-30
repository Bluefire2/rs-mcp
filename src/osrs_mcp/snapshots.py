"""Snapshots of a player's game state pushed from RuneLite, kept in the key-value store.

One document per (player, kind), so a partial update (the plugin only sends what changed)
replaces just the kinds it carries and leaves the rest as they were. Each document records when
it was last written, which the tools pass on so Claude can say how stale an answer is.
"""

from datetime import UTC, datetime
from typing import Any

from key_value.aio.protocols.key_value import AsyncKeyValue
from pydantic import BaseModel

from osrs_mcp.game import normalize_rsn

COLLECTION = "snapshots"
# Snapshots pushed by linked users (see links.py), keyed by Discord user and then player.
LINKED_COLLECTION = "linked_snapshots"


def pairs(flat: list[int]) -> list[tuple[int, int]]:
    """[id, qty, id, qty, ...] (the plugin's item container format) as (id, qty) tuples."""
    return list(zip(flat[::2], flat[1::2], strict=True))


class Snapshot(BaseModel):
    rsn: str  # the name as the plugin last reported it, for display
    kind: str
    updated_at: datetime
    data: Any


class SnapshotStore:
    def __init__(
        self, store: AsyncKeyValue, collection: str = COLLECTION, prefix: str = ""
    ) -> None:
        self._store = store
        self._collection = collection
        self._prefix = prefix

    def for_user(self, discord_id: str) -> SnapshotStore:
        """The snapshots of one linked Discord user: a separate collection, and keys that start
        with their ID, so a name pushed by one user never meets the same name pushed by another
        or the owner's."""
        return SnapshotStore(self._store, LINKED_COLLECTION, f"{discord_id}/")

    def _key(self, rsn: str, kind: str) -> str:
        return f"{self._prefix}{normalize_rsn(rsn)}/{kind}"

    async def get(self, rsn: str, kind: str) -> Snapshot | None:
        raw = await self._store.get(self._key(rsn, kind), collection=self._collection)
        return Snapshot.model_validate(raw) if raw is not None else None

    async def put(self, rsn: str, kind: str, data: Any, at: datetime | None = None) -> Snapshot:
        snapshot = Snapshot(rsn=rsn, kind=kind, updated_at=at or datetime.now(UTC), data=data)
        await self._store.put(
            self._key(rsn, kind), snapshot.model_dump(mode="json"), collection=self._collection
        )
        return snapshot

    async def delete(self, rsn: str, kind: str) -> None:
        await self._store.delete(self._key(rsn, kind), collection=self._collection)
