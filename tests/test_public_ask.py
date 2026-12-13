"""POST <PUBLIC_BASE_URL>/public/api/ask: the same Gemini harness as /api/ask, behind the public
tokens, with the public tools, the asking player filled into tool calls, and a live snapshot of
the game client offered as get_live_* tools. Gemini is mocked at the HTTP level as in test_ask."""

import httpx
import pytest
from google import genai
from google.genai import types
from starlette.testclient import TestClient

from osrs_mcp.ask import ASK_PATH
from osrs_mcp.http import HttpClient
from osrs_mcp.server import MCP_PATH, PUBLIC_PATH, create_public_app, http_app
from osrs_mcp.sources import Sources
from tests.conftest import fixture_text
from tests.test_ask import Gemini, chunk, events
from tests.test_public import ORIGIN, OTHER_TOKEN, PUBLIC_TOOLS, TOKEN, public_settings

AUTH = {"authorization": f"Bearer {TOKEN}"}
LIVE_TOOLS = {"get_live_player_state", "get_live_inventory_and_equipment", "get_live_bank"}


def gemini_settings(**overrides):
    values = {"gemini_api_key": "test-key", "ask_model": "test-model", "ask_token": ""}
    return public_settings(**(values | overrides))


def make_test_client(**overrides) -> TestClient:
    settings = gemini_settings(**overrides)
    sources = Sources.create(settings, HttpClient("tests/0.1", backoff_base=0))
    gemini = genai.Client(
        api_key="test-key",
        http_options=types.HttpOptions(httpx_async_client=httpx.AsyncClient()),
    )
    app = create_public_app(settings, sources, gemini_client=gemini).http_app(path=MCP_PATH)
    return TestClient(app)


def ask(client: TestClient, body: dict, headers: dict | None = None) -> httpx.Response:
    return client.post(ASK_PATH, json=body, headers=AUTH if headers is None else headers)


def declared(request: dict) -> dict[str, dict]:
    return {f["name"]: f for f in request["tools"][0]["functionDeclarations"]}


def schema(declaration: dict) -> dict:
    # The SDK sends a JSON schema under the snake_case key, as it came.
    return declaration["parameters_json_schema"]


def function_responses(request: dict) -> list[dict]:
    return [p["functionResponse"] for p in request["contents"][-1]["parts"]]


# --- mounting and auth --------------------------------------------------------------------------


def test_served_under_the_public_mount_with_the_public_tokens():
    with TestClient(http_app(gemini_settings()), base_url=ORIGIN) as client:
        url = f"/osrs{PUBLIC_PATH}{ASK_PATH}"
        assert client.post(url, json={"question": "hi"}).status_code == 401
        bad = {"authorization": "Bearer wrong"}
        assert client.post(url, json={"question": "hi"}, headers=bad).status_code == 401
        other = {"authorization": f"Bearer {OTHER_TOKEN}"}
        # Past auth, an empty question is rejected: the route is there and the token works.
        assert client.post(url, json={"question": ""}, headers=other).status_code == 400


def test_off_without_a_gemini_key():
    with make_test_client(gemini_api_key="") as client:
        assert ask(client, {"question": "hi"}).status_code == 404


def test_the_owner_ask_token_is_not_a_public_token():
    with make_test_client(ask_token="owner-ask-token") as client:
        headers = {"authorization": "Bearer owner-ask-token"}
        assert ask(client, {"question": "hi"}, headers=headers).status_code == 401


# --- tools ---------------------------------------------------------------------------------------


def test_offers_only_the_public_tools_without_a_snapshot(mock_sources):
    gemini = Gemini(mock_sources, [chunk([{"text": "Hi."}], finish="STOP")])
    with make_test_client() as client:
        got = events(ask(client, {"question": "hi"}))

    assert [e for e, _ in got] == ["text", "done"]
    tools = declared(gemini.requests[0])
    assert set(tools) == PUBLIC_TOOLS
    # The public tools require rsn; the model may leave it out for the player asking.
    stats = schema(tools["get_stats"])
    assert "rsn" not in stats.get("required", [])
    assert "player asking" in stats["properties"]["rsn"]["description"]


def test_fills_in_the_asking_player(mock_sources):
    gemini = Gemini(
        mock_sources,
        [chunk([{"functionCall": {"name": "get_stats", "args": {}}}], finish="STOP")],
        [chunk([{"text": "You're maxed."}], finish="STOP")],
    )
    ironman = mock_sources.get(
        url__regex=r"https://secure\.runescape\.com/m=hiscore_oldschool_ironman/.*"
    ).respond(200, text=fixture_text("hiscores_lynx_titan.json"))
    body = {"question": "my stats?", "player": {"name": "Lynx Titan", "account_type": "ironman"}}
    with make_test_client() as client:
        got = events(ask(client, body))

    assert [e for e, _ in got] == ["tool", "text", "done"]
    question = gemini.requests[0]["contents"][-1]["parts"][0]["text"]
    assert question.startswith(
        "I'm playing as Lynx Titan (ironman account) in the RuneLite client."
    )
    assert question.endswith("my stats?")
    # The name and the ironman hiscores were used, though the model passed neither.
    assert ironman.called
    assert "player=Lynx+Titan" in str(ironman.calls.last.request.url)
    response = function_responses(gemini.requests[1])[0]
    assert "Lynx Titan" in response["response"]["output"]


def test_without_a_player_a_missing_name_goes_back_as_an_error(mock_sources):
    gemini = Gemini(
        mock_sources,
        [chunk([{"functionCall": {"name": "get_stats", "args": {}}}], finish="STOP")],
        [chunk([{"text": "Who are you?"}], finish="STOP")],
    )
    body = {"question": "my stats?", "player": {"name": "  ", "account_type": "nonsense"}}
    with make_test_client() as client:
        events(ask(client, body))

    assert "playing as" not in gemini.requests[0]["contents"][-1]["parts"][0]["text"]
    response = function_responses(gemini.requests[1])[0]
    assert "rsn" in response["response"]["error"]


LIVE = {
    "player": {"name": "Lynx Titan", "world": 302, "location": {"x": 3213, "y": 3424}},
    "inventory": [{"id": 4151, "name": "Abyssal whip", "quantity": 1, "ge_price": 1500000}],
    "equipment": [{"slot": "head", "name": "Helm of neitiznot", "quantity": 1}],
    "bank": [
        {"id": 995, "name": "Coins", "quantity": 2000000, "ge_price": 1},
        {"id": 11832, "name": "Bandos chestplate", "quantity": 1, "ge_price": 14000000},
        {"id": 2434, "name": "Prayer potion(4)", "quantity": 300, "ge_price": 9000},
        {"id": 2436, "name": "Super attack(4)", "quantity": 10, "ge_price": 1000},
    ],
}


def test_a_snapshot_is_offered_as_live_tools(mock_sources):
    gemini = Gemini(
        mock_sources,
        [
            chunk(
                [
                    {"functionCall": {"name": "get_live_player_state", "args": {}}},
                    {"functionCall": {"name": "get_live_inventory_and_equipment", "args": {}}},
                    {"functionCall": {"name": "get_live_bank", "args": {"query": "(4)"}}},
                    {"functionCall": {"name": "get_live_bank", "args": {"min_value": 2000000}}},
                ],
                finish="STOP",
            )
        ],
        [chunk([{"text": "Done."}], finish="STOP")],
    )
    with make_test_client() as client:
        got = events(ask(client, {"question": "what have I got?", "live": LIVE}))

    assert [e for e, _ in got] == ["tool"] * 4 + ["text", "done"]
    assert set(declared(gemini.requests[0])) == PUBLIC_TOOLS | LIVE_TOOLS
    state, carried, potions, valuable = (
        r["response"]["output"] for r in function_responses(gemini.requests[1])
    )
    assert '"world":302' in state
    assert "Abyssal whip" in carried and "Helm of neitiznot" in carried
    assert "Prayer potion(4)" in potions and "Super attack(4)" in potions
    assert "Bandos" not in potions and '"matching":2' in potions
    # Most valuable first; coins worth exactly the minimum are kept, cheaper stacks are not.
    assert valuable.index("Bandos") < valuable.index("Prayer potion") < valuable.index("Coins")
    assert "Super attack" not in valuable
    assert '"total_value":18710000' in valuable


def test_an_unopened_bank_says_so(mock_sources):
    gemini = Gemini(
        mock_sources,
        [chunk([{"functionCall": {"name": "get_live_bank", "args": {}}}], finish="STOP")],
        [chunk([{"text": "Open your bank."}], finish="STOP")],
    )
    live = {k: v for k, v in LIVE.items() if k != "bank"}
    with make_test_client() as client:
        events(ask(client, {"question": "bank?", "live": live}))

    error = function_responses(gemini.requests[1])[0]["response"]["error"]
    assert "open their bank" in error


@pytest.mark.parametrize("args", [{"limit": "many"}, {"min_value": [1]}])
def test_bad_bank_arguments_go_back_as_errors(mock_sources, args):
    gemini = Gemini(
        mock_sources,
        [chunk([{"functionCall": {"name": "get_live_bank", "args": args}}], finish="STOP")],
        [chunk([{"text": "Sorry."}], finish="STOP")],
    )
    with make_test_client() as client:
        events(ask(client, {"question": "bank?", "live": LIVE}))

    assert "whole numbers" in function_responses(gemini.requests[1])[0]["response"]["error"]


def test_live_tools_without_a_snapshot_are_unknown(mock_sources):
    gemini = Gemini(
        mock_sources,
        [chunk([{"functionCall": {"name": "get_live_bank", "args": {}}}], finish="STOP")],
        [chunk([{"text": "Sorry."}], finish="STOP")],
    )
    with make_test_client() as client:
        events(ask(client, {"question": "bank?"}))

    error = function_responses(gemini.requests[1])[0]["response"]["error"]
    assert error == "No tool named 'get_live_bank'."
