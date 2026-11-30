"""PT-153 explicit summary: no hidden transcript fitting; existing automatic mode stays unchanged."""
import json
import httpx
import pytest
from agent_support import AUTH, FakeLLM
from app.main import app
from app.models.summary import SummarizeRequest
from app.services import summary_service

pytestmark = pytest.mark.anyio

def body(**changes):
    return {"scope": {"kind": "personal"}, "messages": [
        {"role": "user", "content": "q"}, {"role": "assistant", "content": "a"}],
        "requested": True, **changes}

async def post(payload, headers=AUTH):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        return await client.post("/v1/agent/summarize", json=payload, headers=headers)

async def test_explicit_preserves_12000_characters_even_with_json_escaping(monkeypatch):
    fake = FakeLLM("요약")
    monkeypatch.setattr(summary_service, "stream_chat", fake)
    messages = [{"role": "user", "content": '\\"' * 4000},
                {"role": "assistant", "content": "한" * 4000}]
    response = await post(body(messages=messages))
    assert response.status_code == 200
    sent = fake.calls[0]
    decoded = json.loads("".join(m.content for m in sent.messages))
    assert [m["text"] for m in decoded] == [m["content"] for m in messages]
    assert all(len(m.content) <= 8000 for m in sent.messages)
    assert "1000" in sent.system

async def test_output_is_at_most_1000(monkeypatch):
    monkeypatch.setattr(summary_service, "stream_chat", FakeLLM("한" * 1001))
    response = await post(body())
    assert response.status_code == 200
    assert len(response.json()["summary"]) == 1000

@pytest.mark.parametrize("changes", [
    {"messages": [{"role": "user", "content": "q"}]},
    {"previousSummary": "automatic summary must not be included"},
    {"messages": [{"role": "user", "content": "q" * 6000},
                  {"role": "assistant", "content": "a" * 6001}]},
    {"requested": "true"},
    {"messages": [{"role": "assistant", "content": "a"}, {"role": "user", "content": "q"}]},
])
async def test_invalid_requested_input_never_calls_model(monkeypatch, changes):
    fake = FakeLLM("unexpected")
    monkeypatch.setattr(summary_service, "stream_chat", fake)
    assert (await post(body(**changes))).status_code == 422
    assert not fake.calls

async def test_internal_key_still_required(monkeypatch):
    fake = FakeLLM("unexpected")
    monkeypatch.setattr(summary_service, "stream_chat", fake)
    assert (await post(body(), headers={})).status_code == 401
    assert not fake.calls

async def test_automatic_mode_default_keeps_its_existing_fitter():
    request = SummarizeRequest(**body(requested=False, messages=[
        {"role": "user", "content": "한" * 8000}]))
    encoded = "".join(m.content for m in summary_service._data_messages(request))
    assert len(encoded) < 8000
