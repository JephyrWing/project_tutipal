"""Claude chat fallback (app/clients/anthropic_client.py) through the real anthropic SDK with a mocked httpx2 transport."""
import base64
import json

import httpx2
import pytest

from app.clients import anthropic_client
from app.clients.ollama_client import ModelUnavailable
from app.core.settings import ModelSettings, load_model_settings
from claude_support import install, message_end, message_start, reply, sse, text_events

pytestmark = pytest.mark.anyio
SETTINGS = ModelSettings(anthropic_api_key="PRIVATE-KEY")
PNG = base64.b64encode(b"\x89PNG\r\n\x1a\n").decode()
JPEG = base64.b64encode(b"\xff\xd8\xff\xe0").decode()


async def collect(messages, json_mode=False, settings=SETTINGS):
    return [part async for part in anthropic_client.chat_stream(settings, messages, json_mode)]


@pytest.fixture
def no_retry(monkeypatch):
    monkeypatch.setattr(anthropic_client, "MAX_RETRIES", 0)


async def test_payload_maps_system_images_and_json_mode(monkeypatch):
    requests = install(monkeypatch, lambda request: reply("안", "녕", thinking=True))
    messages = [{"role": "system", "content": "rules"},
                {"role": "user", "content": "first", "images": [PNG]},
                {"role": "assistant", "content": "answer"},
                {"role": "user", "content": "second", "images": [JPEG]}]
    assert await collect(messages, json_mode=True) == ["안", "녕"]   # thinking text is never an answer
    request = requests[0]
    assert request.url.path == "/v1/messages"
    # Default model Claude Haiku 5.5 has no server-side refusal fallback: neither the beta nor `fallbacks` is sent.
    assert "server-side-fallback" not in request.headers.get("anthropic-beta", "")
    body = json.loads(request.content)
    assert body["model"] == "claude-haiku-5-5"
    assert body["max_tokens"] == 16000
    assert body["stream"] is True
    assert "fallbacks" not in body
    assert body["system"] == "rules\nReturn one valid JSON object only."
    assert "thinking" not in body
    assert [m["role"] for m in body["messages"]] == ["user", "assistant", "user"]   # no prefill, no system role
    first, _, last = body["messages"]
    assert first["content"] == [
        {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": PNG}},
        {"type": "text", "text": "first"}]
    assert last["content"][0]["source"]["media_type"] == "image/jpeg"
    assert body["messages"][1]["content"] == "answer"


async def test_plain_text_without_json_mode_or_system(monkeypatch):
    requests = install(monkeypatch, lambda request: reply("ok"))
    settings = ModelSettings(anthropic_api_key="k", anthropic_model="claude-sonnet-5-5", anthropic_max_tokens=2048)
    assert await collect([{"role": "system", "content": ""}, {"role": "user", "content": "q"}], settings=settings) == ["ok"]
    body = json.loads(requests[0].content)
    assert "system" not in body
    assert body["messages"] == [{"role": "user", "content": "q"}]
    assert (body["model"], body["max_tokens"]) == ("claude-sonnet-5-5", 2048)


async def test_missing_key_fails_before_http(monkeypatch):
    requests = install(monkeypatch, lambda request: reply("never"))
    with pytest.raises(ModelUnavailable, match="Claude key not configured"):
        await collect([{"role": "user", "content": "q"}], settings=ModelSettings())
    assert requests == []


@pytest.mark.parametrize("stop_reason", ["refusal", "max_tokens", "pause_turn", "tool_use"])
async def test_refusal_or_incomplete_output_is_unavailable(monkeypatch, stop_reason):
    install(monkeypatch, lambda request: reply("partial", stop_reason=stop_reason))
    with pytest.raises(ModelUnavailable, match="refusal" if stop_reason == "refusal" else "incomplete"):
        await collect([{"role": "user", "content": "q"}])


@pytest.mark.parametrize("body", [
    sse(message_start(), *text_events("partial")),                       # cut before message_delta/stop
    sse(message_start(), *text_events("partial"), *message_end()[:1]),   # no message_stop
    sse(*text_events("x"), *message_end()),                              # no message_start
    b"", b"data: broken\n\n",
], ids=["no-delta", "no-stop", "no-start", "empty", "broken"])
async def test_broken_or_cut_stream_is_unavailable(monkeypatch, body):
    install(monkeypatch, lambda request: httpx2.Response(200, headers={"content-type": "text/event-stream"}, content=body))
    with pytest.raises(ModelUnavailable, match="incomplete"):
        await collect([{"role": "user", "content": "q"}])


@pytest.mark.parametrize("status", [400, 401, 403, 404, 413])
async def test_sdk_status_errors_are_unavailable_and_sanitized(monkeypatch, status):
    error = {"type": "error", "error": {"type": "invalid_request_error", "message": "PRIVATE-ERROR"}}
    install(monkeypatch, lambda request: httpx2.Response(status, json=error))
    with pytest.raises(ModelUnavailable) as raised:
        await collect([{"role": "user", "content": "PRIVATE-QUESTION"}])
    assert "PRIVATE" not in str(raised.value)
    assert raised.value.__cause__ is None and raised.value.__suppress_context__


async def test_error_event_mid_stream_is_unavailable(monkeypatch):
    body = sse(message_start(), *text_events("partial"),
               {"type": "error", "error": {"type": "overloaded_error", "message": "PRIVATE-ERROR"}})
    install(monkeypatch, lambda request: httpx2.Response(200, headers={"content-type": "text/event-stream"}, content=body))
    with pytest.raises(ModelUnavailable) as raised:
        await collect([{"role": "user", "content": "q"}])
    assert "PRIVATE" not in str(raised.value)


async def test_connection_and_server_errors_are_unavailable(monkeypatch, no_retry):
    def respond(request):
        raise httpx2.ConnectError("PRIVATE-KEY unreachable")
    install(monkeypatch, respond)
    with pytest.raises(ModelUnavailable) as raised:
        await collect([{"role": "user", "content": "q"}])
    assert "PRIVATE" not in str(raised.value)
    install(monkeypatch, lambda request: httpx2.Response(529, json={"type": "error", "error": {"type": "overloaded_error"}}))
    with pytest.raises(ModelUnavailable):
        await collect([{"role": "user", "content": "q"}])


async def test_output_cap(monkeypatch):
    monkeypatch.setattr(anthropic_client, "OUTPUT_LIMIT", 5)
    install(monkeypatch, lambda request: reply("1234", "5678"))
    with pytest.raises(ModelUnavailable, match="too large"):
        await collect([{"role": "user", "content": "q"}])


async def test_invalid_image_is_unavailable_before_http(monkeypatch):
    requests = install(monkeypatch, lambda request: reply("never"))
    with pytest.raises(ModelUnavailable):
        await collect([{"role": "user", "content": "q", "images": ["not base64!"]}])
    assert requests == []


async def test_claude_settings(monkeypatch):
    settings = load_model_settings()
    assert (settings.anthropic_model, settings.anthropic_max_tokens, settings.anthropic_api_key) == ("claude-haiku-5-5", 16000, "")
    monkeypatch.setenv("ANTHROPIC_API_KEY", "PRIVATE-KEY")
    monkeypatch.setenv("ANTHROPIC_MODEL", "claude-sonnet-5-5")
    monkeypatch.setenv("ANTHROPIC_MAX_TOKENS", "32000")
    settings = load_model_settings()
    assert (settings.anthropic_model, settings.anthropic_max_tokens) == ("claude-sonnet-5-5", 32000)
    assert "PRIVATE-KEY" not in repr(settings)
    for value in ("1023", "128001", "abc"):
        monkeypatch.setenv("ANTHROPIC_MAX_TOKENS", value)
        with pytest.raises(ValueError):
            load_model_settings()


@pytest.mark.parametrize("raw,expected", [("openai", "cloud"), ("OpenAI", "cloud"), ("cloud", "cloud"),
                                          ("auto", "auto"), ("ollama", "ollama")])
async def test_openai_provider_is_alias_of_cloud(monkeypatch, raw, expected):
    monkeypatch.setenv("MODEL_PROVIDER", raw)
    assert load_model_settings().provider == expected


async def test_server_side_fallback_only_for_models_that_support_it(monkeypatch):
    requests = install(monkeypatch, lambda request: reply("ok"))
    opus = ModelSettings(anthropic_api_key="PRIVATE-KEY", anthropic_model="claude-opus-5-5")
    assert await collect([{"role": "user", "content": "hi"}], settings=opus) == ["ok"]
    assert "server-side-fallback-2026-07-01" in requests[0].headers["anthropic-beta"]
    assert json.loads(requests[0].content)["fallbacks"] == "default"
