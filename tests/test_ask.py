"""POST /api/ask: auth, request checks, and the Gemini tool loop. Gemini's streaming endpoint is
mocked with respx at the HTTP level, in its own wire format (SSE of camelCase
GenerateContentResponse JSON), so the real SDK parses it; the tools run for real against the
fixture-backed sources."""

import json

import httpx
import pytest
from google import genai
from google.genai import types
from starlette.testclient import TestClient

from osrs_mcp.ask import ASK_PATH
from osrs_mcp.config import Settings
from osrs_mcp.http import HttpClient
from osrs_mcp.server import MCP_PATH, create_app
from osrs_mcp.sources import Sources

TOKEN = "test-ask-token"
AUTH = {"authorization": f"Bearer {TOKEN}"}
GEMINI_STREAM = (
    r"https://generativelanguage\.googleapis\.com/.*/models/test-model:streamGenerateContent.*"
)
SIGNATURE = "c2lnbmF0dXJlLTE="  # base64 of "signature-1"


def chunk(parts: list[dict], finish: str | None = None, usage: dict | None = None) -> dict:
    candidate: dict = {"content": {"role": "model", "parts": parts}, "index": 0}
    if finish:
        candidate["finishReason"] = finish
    body: dict = {"candidates": [candidate], "modelVersion": "test-model"}
    if usage:
        body["usageMetadata"] = usage
    return body


def sse_body(chunks: list[dict]) -> str:
    return "".join(f"data: {json.dumps(c)}\r\n\r\n" for c in chunks)


class Gemini:
    """Scripted streamGenerateContent responses; records each request body."""

    def __init__(self, router, *turns: list[dict]) -> None:
        self.turns = list(turns)
        self.requests: list[dict] = []
        router.post(url__regex=GEMINI_STREAM).mock(side_effect=self.respond)

    def respond(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(json.loads(request.content))
        return httpx.Response(
            200, text=sse_body(self.turns.pop(0)), headers={"content-type": "text/event-stream"}
        )


def make_test_client(**overrides) -> TestClient:
    values = {
        "_env_file": None,
        "default_rsn": "Lynx Titan",
        "auth_mode": "none",
        "store_backend": "memory",
        "ask_token": TOKEN,
        "ask_model": "test-model",
        "gemini_api_key": "test-key",
    }
    values.update(overrides)
    settings = Settings(**values)
    sources = Sources.create(settings, HttpClient("tests/0.1", backoff_base=0))
    gemini = genai.Client(
        api_key="test-key",
        http_options=types.HttpOptions(httpx_async_client=httpx.AsyncClient()),
    )
    app = create_app(settings, sources, gemini_client=gemini).http_app(path=MCP_PATH)
    return TestClient(app)


def events(response: httpx.Response) -> list[tuple[str, dict]]:
    out = []
    for block in response.text.strip().split("\n\n"):
        lines = dict(line.split(": ", 1) for line in block.splitlines())
        out.append((lines["event"], json.loads(lines["data"])))
    return out


def ask(client: TestClient, body: dict, headers: dict | None = None) -> httpx.Response:
    return client.post(ASK_PATH, json=body, headers=AUTH if headers is None else headers)


# --- auth and request checks ------------------------------------------------------------------


def test_off_without_ask_token():
    with make_test_client(ask_token="") as client:
        assert ask(client, {"question": "hi"}, headers={}).status_code == 404


@pytest.mark.parametrize(
    "headers",
    [{}, {"authorization": "Bearer wrong"}, {"authorization": TOKEN}, {"authorization": "Basic x"}],
)
def test_needs_the_bearer_token(headers):
    with make_test_client() as client:
        assert ask(client, {"question": "hi"}, headers=headers).status_code == 401


def test_rejects_a_bad_body():
    with make_test_client() as client:
        response = ask(client, {"question": ""})
        assert response.status_code == 400
        assert "question" in response.json()["error"]


def test_rejects_an_oversized_body():
    with make_test_client() as client:
        response = client.post(
            ASK_PATH,
            content=b"x" * (2 * 1024 * 1024 + 1),
            headers=AUTH | {"content-type": "application/json"},
        )
        assert response.status_code == 413


# --- the loop -----------------------------------------------------------------------------------


def test_answer_without_tools(mock_sources):
    gemini = Gemini(
        mock_sources,
        [
            chunk([{"text": "Vorkath drops "}]),
            chunk(
                [{"text": "superior dragon bones.", "thoughtSignature": SIGNATURE}],
                finish="STOP",
                usage={"promptTokenCount": 900, "candidatesTokenCount": 12, "totalTokenCount": 912},
            ),
        ],
    )
    page = {
        "title": "Vorkath",
        "url": "https://oldschool.runescape.wiki/w/Vorkath",
        "section": "Drops > 100%",
        "selection": "Superior dragon bones\t2\tAlways",
    }
    with make_test_client() as client:
        response = ask(client, {"question": "What always drops?", "page": page})

    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/event-stream")
    got = events(response)
    assert [e for e, _ in got] == ["text", "text", "done"]
    assert "".join(d["text"] for e, d in got if e == "text") == (
        "Vorkath drops superior dragon bones."
    )

    sent = gemini.requests[0]
    question = sent["contents"][-1]["parts"][0]["text"]
    assert '"Vorkath" (https://oldschool.runescape.wiki/w/Vorkath)' in question
    assert '"Drops > 100%"' in question
    assert "Superior dragon bones" in question
    assert question.endswith("What always drops?")
    names = {f["name"] for f in sent["tools"][0]["functionDeclarations"]}
    assert "get_wiki_page" in names and "get_bank" in names
    assert "refresh_gains_tracking" not in names  # writes to Wise Old Man
    assert "OSRS Wiki" in sent["systemInstruction"]["parts"][0]["text"]

    done = got[-1][1]
    assert done["finish_reason"] == "STOP"
    assert done["usage"]["prompt_tokens"] == 900
    history = done["history"]
    assert [c["role"] for c in history] == ["user", "model"]
    # Streamed text is joined, but a part carrying a thought signature is kept as it came.
    assert [p.get("text") for p in history[1]["parts"]] == [
        "Vorkath drops ",
        "superior dragon bones.",
    ]
    assert history[1]["parts"][1]["thought_signature"]


def test_tool_round_then_answer(mock_sources):
    gemini = Gemini(
        mock_sources,
        [
            chunk(
                [
                    {
                        "functionCall": {"name": "get_stats", "args": {}},
                        "thoughtSignature": SIGNATURE,
                    }
                ],
                finish="STOP",
            )
        ],
        [chunk([{"text": "You're maxed."}], finish="STOP")],
    )
    with make_test_client() as client:
        got = events(ask(client, {"question": "What's my total level?"}))

    assert [e for e, _ in got] == ["tool", "text", "done"]
    assert got[0][1] == {"name": "get_stats", "args": {}}

    second = gemini.requests[1]["contents"]
    assert [c["role"] for c in second] == ["user", "model", "user"]
    # The function call goes back with its thought signature, byte for byte.
    assert second[1]["parts"][0]["thoughtSignature"] == SIGNATURE
    response = second[2]["parts"][0]["functionResponse"]
    assert response["name"] == "get_stats"
    assert "Lynx Titan" in response["response"]["output"]

    history = got[-1][1]["history"]
    assert [c["role"] for c in history] == ["user", "model", "user", "model"]


def test_history_round_trips_into_the_next_question(mock_sources):
    first = Gemini(
        mock_sources,
        [
            chunk(
                [{"functionCall": {"name": "get_stats", "args": {}}, "thoughtSignature": SIGNATURE}]
            )
        ],
        [chunk([{"text": "Maxed."}], finish="STOP")],
        [chunk([{"text": "Yes."}], finish="STOP")],
    )
    with make_test_client() as client:
        history = events(ask(client, {"question": "Stats?"}))[-1][1]["history"]
        got = events(ask(client, {"question": "Sure?", "history": history}))

    assert [e for e, _ in got] == ["text", "done"]
    third = first.requests[2]["contents"]
    assert [c["role"] for c in third] == ["user", "model", "user", "model", "user"]
    assert third[1]["parts"][0]["thoughtSignature"] == SIGNATURE
    assert third[-1]["parts"][0]["text"] == "Sure?"


def test_unknown_and_failing_tools_go_back_as_errors(mock_sources):
    gemini = Gemini(
        mock_sources,
        [
            chunk(
                [
                    {"functionCall": {"name": "refresh_gains_tracking", "args": {}}},
                    {"functionCall": {"name": "get_wiki_page", "args": {"title": 5}}},
                ]
            )
        ],
        [chunk([{"text": "Sorry."}], finish="STOP")],
    )
    with make_test_client() as client:
        got = events(ask(client, {"question": "?"}))

    assert [e for e, _ in got] == ["tool", "tool", "text", "done"]
    responses = [p["functionResponse"] for p in gemini.requests[1]["contents"][-1]["parts"]]
    assert responses[0]["response"] == {"error": "No tool named 'refresh_gains_tracking'."}
    assert "title" in responses[1]["response"]["error"]


def test_gemini_api_error_becomes_an_error_event(mock_sources):
    mock_sources.post(url__regex=GEMINI_STREAM).respond(
        400,
        json={
            "error": {"code": 400, "message": "API key not valid.", "status": "INVALID_ARGUMENT"}
        },
    )
    with make_test_client() as client:
        got = events(ask(client, {"question": "?"}))
    assert got == [("error", {"message": "Gemini API error (400): API key not valid."})]


def test_missing_model_or_key_is_reported():
    with make_test_client(ask_model="") as client:
        assert events(ask(client, {"question": "?"})) == [
            ("error", {"message": "The server has no ASK_MODEL."})
        ]
