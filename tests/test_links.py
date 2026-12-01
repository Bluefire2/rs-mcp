"""Linked users: a bot links a Discord user to their own RuneLite client, the plugin pushes with
that user's token, and the bot reads back only that user's bank and gear. What matters here is
the separation: between users, from the owner's data, and from the other endpoints' tokens."""

import asyncio
import copy

import httpx
import pytest
from key_value.aio.stores.memory import MemoryStore
from starlette.testclient import TestClient

from osrs_mcp.config import Settings
from osrs_mcp.http import HttpClient
from osrs_mcp.ingest import gim
from osrs_mcp.links import CACHE_SECONDS, LINKS, MAX_RSNS, TOKENS, LinkStore, hash_token
from osrs_mcp.server import MCP_PATH, create_app
from osrs_mcp.snapshots import LINKED_COLLECTION, SnapshotStore
from osrs_mcp.sources import Sources
from tests.test_auth import INIT, MCP_HEADERS, auth_settings
from tests.test_ingest import body

BASE = "http://localhost:8000"
GROUP = "gork"
MEMBER = "/api/group/gork/am-i-in-group"
UPDATE = "/api/group/gork/update-group-member"
BOT_TOKEN = "bot-test-token-0123456789abcdefghijklmnop"
BOT = {"authorization": f"Bot {BOT_TOKEN}"}
OWNER_TOKEN = "owner-ingest-token-0123456789abcdefghijkl"
PUBLIC_TOKEN = "public-test-token-0123456789abcdefghijkl"
ALICE = "111111111111111111"
BOB = "222222222222222222"
OWNER = "999999999999999999"


def link_settings(**overrides) -> Settings:
    values = {
        "_env_file": None,
        "auth_mode": "none",
        "store_backend": "memory",
        "default_rsn": "Iron Tester",
        "gim_group": GROUP,
        "bot_api_tokens": BOT_TOKEN,
        "public_base_url": "https://rs.example.com/osrs",
    }
    values.update(overrides)
    return Settings(**values)


@pytest.fixture
def store():
    return MemoryStore()


def make_client(store, **overrides) -> httpx.AsyncClient:
    settings = link_settings(**overrides)
    sources = Sources.create(settings, HttpClient("tests/0.1", backoff_base=0))
    app = create_app(settings, sources, store).http_app(path=MCP_PATH)
    return httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url=BASE)


@pytest.fixture
async def client(store):
    async with make_client(store) as c:
        yield c


async def link(client, discord_id: str) -> str:
    response = await client.post("/bot/link", json={"discord_id": discord_id}, headers=BOT)
    assert response.status_code == 200, response.text
    return response.json()["token"]


def named(update: dict, name: str) -> dict:
    return copy.deepcopy(update) | {"name": name}


async def push(client, token: str, update: dict) -> httpx.Response:
    return await client.post(UPDATE, json=update, headers={"authorization": token})


async def bank_of(client, discord_id: str, **args) -> httpx.Response:
    return await client.post("/bot/bank", json={"discord_id": discord_id, **args}, headers=BOT)


def quantities(response: httpx.Response) -> dict[int, int]:
    return {item["id"]: item["quantity"] for item in response.json()["items"]}


# --- link, push, read back --------------------------------------------------------------------


async def test_link_returns_the_plugin_settings(client, store):
    response = await client.post("/bot/link", json={"discord_id": ALICE}, headers=BOT)
    assert response.status_code == 200
    data = response.json()
    assert data["base_url"] == "https://rs.example.com/osrs"
    assert data["group"] == GROUP
    assert data["replaced"] is False
    assert len(data["token"]) >= 40
    # Only the token's hash is stored.
    assert await store.get(hash_token(data["token"]), collection=TOKENS) == {"discord_id": ALICE}
    assert data["token"] not in str(await store.get(ALICE, collection=LINKS))


async def test_linked_push_is_read_back_by_its_owner_only(client, store, mock_sources):
    token = await link(client, ALICE)
    assert (await push(client, token, body("full"))).status_code == 200

    response = await bank_of(client, ALICE)
    assert response.status_code == 200
    data = response.json()
    assert data["rsn"] == "Iron Tester"  # without RuneLite's non-breaking space
    assert quantities(response)[4151] == 1
    assert quantities(response)[995] == 1234567

    gear = await client.post("/bot/gear", json={"discord_id": ALICE}, headers=BOT)
    assert gear.status_code == 200
    assert gear.json()["inventory"]["items"][0]["id"] == 12924

    # Bob is linked too, but has pushed nothing; someone unlinked has no link at all.
    await link(client, BOB)
    assert (await bank_of(client, BOB)).json()["error"] == "no_snapshot"
    assert (await bank_of(client, "333333333333333333")).json()["error"] == "not_linked"
    # The owner's tools read the owner's collection, which this never touched.
    assert await SnapshotStore(store).get("Iron Tester", "bank") is None


async def test_two_users_pushing_the_same_name_stay_separate(client, mock_sources):
    alice, bob = await link(client, ALICE), await link(client, BOB)
    await push(client, alice, {"name": "Zezima", "bank": [4151, 1]})
    await push(client, bob, {"name": "Zezima", "bank": [995, 7]})
    assert quantities(await bank_of(client, ALICE)) == {4151: 1}
    assert quantities(await bank_of(client, BOB)) == {995: 7}


async def test_only_the_containers_the_bot_reads_are_stored(client, store, tmp_path):
    async with make_client(store, ingest_capture_dir=str(tmp_path)) as capturing:
        token = await link(capturing, ALICE)
        assert (await push(capturing, token, body("full"))).status_code == 200
    snapshots = SnapshotStore(store).for_user(ALICE)
    for kind in gim.LINKED_KINDS:
        assert await snapshots.get("Iron Tester", kind) is not None, kind
    for kind in ("skills", "quests", "diary_vars", "seed_vault", "collection_log"):
        assert await snapshots.get("Iron Tester", kind) is None, kind
    # INGEST_CAPTURE_DIR is for the owner's own updates.
    assert list(tmp_path.iterdir()) == []


async def test_deposit_box_items_are_added_to_a_linked_bank(client, mock_sources):
    token = await link(client, ALICE)
    await push(client, token, body("full"))
    before = quantities(await bank_of(client, ALICE, limit=500))
    await push(client, token, body("deposited"))
    after = quantities(await bank_of(client, ALICE, limit=500))
    assert after[1513] == before.get(1513, 0) + 25


async def test_a_link_takes_a_few_names_and_no_more(client):
    token = await link(client, ALICE)
    names = [f"Alt {i}" for i in range(MAX_RSNS)]
    for name in names:
        assert (await push(client, token, {"name": name, "bank": [995, 1]})).status_code == 200
    extra = await push(client, token, {"name": "One Too Many", "bank": [995, 1]})
    assert extra.status_code == 401
    # A name already recorded still works, in any spelling the game treats as the same.
    assert (await push(client, token, {"name": "alt_0", "bank": [995, 2]})).status_code == 200
    status = await client.post("/bot/status", json={"discord_id": ALICE}, headers=BOT)
    assert [account["rsn"] for account in status.json()["accounts"]] == names


@pytest.mark.parametrize("name", ["", "   ", "A Name Much Too Long For The Game"])
async def test_unusable_names_are_refused(client, name):
    token = await link(client, ALICE)
    assert (await push(client, token, {"name": name, "bank": [995, 1]})).status_code == 401


async def test_rsn_picks_the_account_and_default_is_the_last_one_played(client, mock_sources):
    token = await link(client, ALICE)
    await push(client, token, {"name": "Main", "bank": [4151, 1]})
    await push(client, token, {"name": "Iron Alt", "bank": [995, 5]})
    assert (await bank_of(client, ALICE)).json()["rsn"] == "Iron Alt"
    assert quantities(await bank_of(client, ALICE, rsn="main")) == {4151: 1}
    assert (await bank_of(client, ALICE, rsn="Someone Else")).json()["error"] == "unknown_rsn"


# --- tokens -----------------------------------------------------------------------------------


async def test_linking_again_replaces_the_token_and_keeps_the_data(client, mock_sources):
    old = await link(client, ALICE)
    await push(client, old, {"name": "Main", "bank": [4151, 1]})
    again = await client.post("/bot/link", json={"discord_id": ALICE}, headers=BOT)
    new = again.json()["token"]
    assert again.json()["replaced"] is True
    assert new != old
    assert (await push(client, old, {"name": "Main", "bank": [995, 1]})).status_code == 401
    assert quantities(await bank_of(client, ALICE)) == {4151: 1}
    assert (await push(client, new, {"name": "Main", "bank": [995, 1]})).status_code == 200


async def test_unlink_deletes_the_token_and_everything_pushed(client, store):
    token = await link(client, ALICE)
    await push(client, token, body("full"))
    response = await client.post("/bot/unlink", json={"discord_id": ALICE}, headers=BOT)
    assert response.json() == {"unlinked": True}

    assert (await push(client, token, body("inventory"))).status_code == 401
    assert (await bank_of(client, ALICE)).json()["error"] == "not_linked"
    assert await store.get(ALICE, collection=LINKS) is None
    assert await store.get(hash_token(token), collection=TOKENS) is None
    for kind in gim.LINKED_KINDS:
        key = f"{ALICE}/iron tester/{kind}"
        assert await store.get(key, collection=LINKED_COLLECTION) is None, kind

    again = await client.post("/bot/unlink", json={"discord_id": ALICE}, headers=BOT)
    assert again.json() == {"unlinked": False}


@pytest.mark.parametrize(
    ("path", "header"),
    [
        (UPDATE, None),  # no token
        (UPDATE, "not-a-token"),
        (UPDATE, "Bearer {token}"),
        ("/api/group/other/update-group-member", "{token}"),
    ],
)
async def test_linked_push_rejections(client, store, path, header):
    token = await link(client, ALICE)
    headers = {"authorization": header.format(token=token)} if header else {}
    response = await client.post(path, json={"name": "Main", "bank": [995, 1]}, headers=headers)
    assert response.status_code == 401
    assert await SnapshotStore(store).for_user(ALICE).get("Main", "bank") is None


async def test_member_check_accepts_a_link_token(client):
    token = await link(client, ALICE)
    auth = {"authorization": token}
    assert (
        await client.get(MEMBER, params={"member_name": "Main"}, headers=auth)
    ).status_code == 200
    assert (await client.get(MEMBER, params={"member_name": "Main"})).status_code == 401


async def test_no_token_never_matches_an_unset_ingest_token(client, store):
    # INGEST_TOKEN is unset here (linking only). An empty Authorization must not equal it.
    for headers in ({}, {"authorization": ""}):
        response = await client.post(UPDATE, json=body("inventory"), headers=headers)
        assert response.status_code == 401
    assert await SnapshotStore(store).get("Iron Tester", "inventory") is None


async def test_resolved_tokens_are_cached_briefly(store):
    now = [1000.0]
    links = LinkStore(store, clock=lambda: now[0])
    token, _ = await links.mint(ALICE)
    assert (await links.resolve(token)).discord_id == ALICE

    # Removed behind the cache's back: still resolves until the entry expires.
    await store.delete(hash_token(token), collection=TOKENS)
    assert await links.resolve(token) is not None
    now[0] += CACHE_SECONDS + 1
    assert await links.resolve(token) is None

    # Revoking through the store itself takes effect at once.
    token, _ = await links.mint(BOB)
    assert await links.resolve(token) is not None
    await links.revoke(BOB)
    assert await links.resolve(token) is None
    assert await links.resolve("") is None


class GatedStore(MemoryStore):
    """Holds linked-snapshot writes at a gate, to catch a push in the middle of storing."""

    def __init__(self) -> None:
        super().__init__()
        self.gate: asyncio.Event | None = None
        self.waiting = asyncio.Event()

    async def put(self, key, value, *, collection=None, ttl=None):
        if self.gate is not None and collection == LINKED_COLLECTION:
            self.waiting.set()
            await self.gate.wait()
        await super().put(key, value, collection=collection, ttl=ttl)


async def test_unlink_waits_for_a_push_already_storing():
    store = GatedStore()
    async with make_client(store) as client:
        token = await link(client, ALICE)
        assert (await push(client, token, {"name": "Main", "bank": [995, 1]})).status_code == 200

        store.gate = asyncio.Event()
        pushing = asyncio.create_task(push(client, token, {"name": "Main", "inventory": [995, 2]}))
        await asyncio.wait_for(store.waiting.wait(), 5)
        unlinking = asyncio.create_task(
            client.post("/bot/unlink", json={"discord_id": ALICE}, headers=BOT)
        )
        await asyncio.sleep(0.05)
        assert not unlinking.done()  # held until the push has stored what it was admitted for
        store.gate.set()
        assert (await pushing).status_code == 200
        assert (await unlinking).json() == {"unlinked": True}

    for kind in gim.LINKED_KINDS:
        assert await store.get(f"{ALICE}/main/{kind}", collection=LINKED_COLLECTION) is None, kind


async def test_a_token_resolved_before_a_relink_cannot_save_over_it(store):
    links = LinkStore(store)
    old, _ = await links.mint(ALICE)
    stale = await links.resolve(old)
    new, replaced = await links.mint(ALICE)
    assert replaced

    async with links.session(stale) as current:
        assert current is None
    assert (await links.get(ALICE)).token_hash == hash_token(new)
    assert await links.resolve(new) is not None

    stale = await links.resolve(new)
    await links.revoke(ALICE)
    async with links.session(stale) as current:
        assert current is None
    assert await links.get(ALICE) is None  # not brought back


async def test_names_added_from_separate_copies_of_a_link_are_all_kept(store):
    links = LinkStore(store)
    token, _ = await links.mint(ALICE)
    # Two pushes that each read the link before either saved (two clients, cold cache).
    first, second = await links.resolve(token), (await links.get(ALICE))
    assert first is not second

    async def add(copy, name):
        async with links.session(copy) as current:
            assert await links.add_rsn(current, name)

    await asyncio.gather(add(first, "Main"), add(second, "Alt"))
    assert sorted((await links.get(ALICE)).rsns) == ["Alt", "Main"]


# --- the bot's routes -------------------------------------------------------------------------


@pytest.mark.parametrize(
    "headers",
    [
        {},
        {"authorization": BOT_TOKEN},  # no scheme
        {"authorization": f"Bearer {BOT_TOKEN}"},
        {"authorization": "Bot wrong"},
        {"authorization": f"Bot {PUBLIC_TOKEN}"},
        {"authorization": f"Bot {OWNER_TOKEN}"},
    ],
)
@pytest.mark.parametrize(
    "path", ["/bot/link", "/bot/unlink", "/bot/status", "/bot/bank", "/bot/gear"]
)
async def test_bot_routes_need_a_bot_token(store, path, headers):
    overrides = {"public_api_tokens": PUBLIC_TOKEN, "ingest_token": OWNER_TOKEN}
    async with make_client(store, **overrides) as client:
        response = await client.post(path, json={"discord_id": ALICE}, headers=headers)
    assert response.status_code == 401
    assert await store.get(ALICE, collection=LINKS) is None


@pytest.mark.parametrize("overrides", [{"bot_api_tokens": ""}, {"gim_group": ""}])
async def test_bot_routes_are_absent_unless_linking_is_configured(store, overrides):
    async with make_client(store, **overrides) as client:
        response = await client.post("/bot/link", json={"discord_id": ALICE}, headers=BOT)
    assert response.status_code == 404


@pytest.mark.parametrize(
    "payload",
    [
        {},
        {"discord_id": "not-an-id"},
        {"discord_id": "123"},
        {"discord_id": ALICE, "limit": 0},
        {"discord_id": ALICE, "someone_else": BOB},
    ],
)
async def test_malformed_bodies_are_rejected(client, payload):
    response = await client.post("/bot/bank", json=payload, headers=BOT)
    assert response.status_code == 400
    assert response.json()["error"] == "bad_request"
    # The reply names fields, not the values sent.
    assert "not-an-id" not in response.text


async def test_status(client):
    assert (await client.post("/bot/status", json={"discord_id": ALICE}, headers=BOT)).json() == {
        "linked": False
    }
    token = await link(client, ALICE)
    await push(client, token, {"name": "Main", "inventory": [995, 1]})
    data = (await client.post("/bot/status", json={"discord_id": ALICE}, headers=BOT)).json()
    assert data["linked"] is True and data["owner"] is False
    assert data["accounts"] == [{"rsn": "Main", "bank_updated_at": None}]
    await push(client, token, {"name": "Main", "bank": [995, 1]})
    data = (await client.post("/bot/status", json={"discord_id": ALICE}, headers=BOT)).json()
    assert data["accounts"][0]["bank_updated_at"] is not None


# --- the owner --------------------------------------------------------------------------------


async def test_owner_is_served_from_the_owners_own_snapshots(store, mock_sources):
    overrides = {"ingest_token": OWNER_TOKEN, "owner_discord_id": OWNER}
    async with make_client(store, **overrides) as client:
        # Pushed the way the owner's plugin already does, with INGEST_TOKEN.
        assert (await push(client, OWNER_TOKEN, body("full"))).status_code == 200
        assert quantities(await bank_of(client, OWNER))[4151] == 1
        status = (await client.post("/bot/status", json={"discord_id": OWNER}, headers=BOT)).json()
        assert status["owner"] is True
        assert [account["rsn"] for account in status["accounts"]] == ["Iron Tester"]

        for path in ("/bot/link", "/bot/unlink"):
            refused = await client.post(path, json={"discord_id": OWNER}, headers=BOT)
            assert refused.status_code == 409
            assert refused.json()["error"] == "owner"
        # Nobody else reaches the owner's snapshots, linked or not.
        assert (await bank_of(client, ALICE)).json()["error"] == "not_linked"
        token = await link(client, ALICE)
        await push(client, token, {"name": "Iron Tester", "inventory": [995, 1]})
        assert (await bank_of(client, ALICE)).json()["error"] == "no_snapshot"
        assert (await bank_of(client, ALICE, rsn="Iron Tester")).json()["error"] == "no_snapshot"


async def test_owner_token_still_stores_everything(store):
    async with make_client(store, ingest_token=OWNER_TOKEN) as client:
        assert (await push(client, OWNER_TOKEN, body("full"))).status_code == 200
    snapshots = SnapshotStore(store)
    for kind in ("bank", "skills", "quests", "collection_log"):
        assert await snapshots.get("Iron Tester", kind) is not None, kind


# --- alongside OAuth --------------------------------------------------------------------------


def test_bot_routes_sit_outside_oauth_and_their_token_opens_nothing_else():
    settings = auth_settings(default_rsn="Iron Tester", gim_group=GROUP, bot_api_tokens=BOT_TOKEN)
    app = create_app(settings).http_app(path=MCP_PATH)
    with TestClient(app, base_url=BASE) as client:
        linked = client.post("/bot/link", json={"discord_id": ALICE}, headers=BOT)
        assert linked.status_code == 200
        token = linked.json()["token"]
        assert (
            client.post(
                UPDATE, json=body("inventory"), headers={"authorization": token}
            ).status_code
            == 200
        )
        # Neither the bot's token nor a user's plugin token is an OAuth token.
        for headers in (BOT, {"authorization": f"Bearer {BOT_TOKEN}"}, {"authorization": token}):
            assert (
                client.post(MCP_PATH, json=INIT, headers=MCP_HEADERS | headers).status_code == 401
            )
        # A plugin token can upload, and that is all.
        as_bot = {"authorization": f"Bot {token}"}
        assert (
            client.post("/bot/bank", json={"discord_id": ALICE}, headers=as_bot).status_code == 401
        )
