"""MODEL_THINK: every non-grading Ollama call sends `think` explicitly; thinking text never reaches the answer.

Ollama enables thinking by default for thinking-capable models (qwen3.5) when `think` is absent. All generation paths
(/v1/chat incl. Spring screen summary and quiz generation, agent answer, PT-84 variants, PT-106 summary) go through
inference_service.stream_chat -> ollama_client.chat_stream, so each path is exercised end to end against a mock wire.
"""
import json

import httpx
import pytest
from agent_support import CHOICE_SOURCE, CHOICE_VARIANT, personal_body

from app.clients import ollama_client
from app.core.settings import load_model_settings, parse_think
from app.main import app, lifespan
from app.models.agent import AgentChatRequest
from app.models.inference import ChatRequest
from app.models.summary import SummarizeRequest
from app.services import inference_service, summary_service
from app.services.agent import service as agent_service
from app.services.question_variant_service import generate_question_variant

pytestmark = pytest.mark.anyio
MODEL = "qwen3.5:4b"
GRADER = "tutipal-grader-v4lt129"
VERIFIED = {"answer_explanation_consistent": True, "same_concept": True, "distinct_application": True}


def _ndjson(*events: dict) -> bytes:
    return "".join(json.dumps(event, ensure_ascii=False) + "\n" for event in events).encode()


@pytest.fixture
def wire(monkeypatch):
    """Mock Ollama: records /api/chat bodies, answers from a queue of replies (default: one short answer)."""
    original = httpx.AsyncClient
    state = {"sent": [], "replies": []}

    def handler(request):
        if request.url.path == "/api/tags":
            return httpx.Response(200, json={"models": [{"name": MODEL}, {"name": GRADER}]})
        body = json.loads(request.content)
        state["sent"].append(body)
        if state["replies"]:
            reply = state["replies"].pop(0)
            return reply(body) if callable(reply) else reply
        return httpx.Response(200, content=_ndjson({"message": {"content": "답변"}, "done": True}))

    mock = httpx.MockTransport(handler)
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: original(**{"transport": mock, **kwargs}))
    monkeypatch.setenv("MODEL_NAME", MODEL)
    return state


async def _chat(**body) -> list[dict]:
    request = ChatRequest(**{"system": "s", "messages": [{"role": "user", "content": "질문"}], **body})
    return [json.loads(line) async for line in inference_service.stream_chat(request)]


async def _agent_turn() -> list[dict]:
    lines = [json.loads(line) async for line in agent_service.run_agent(AgentChatRequest(**personal_body()))]
    return [line for line in lines if "ping" not in line]


async def _variant() -> dict:
    return (await generate_question_variant(CHOICE_SOURCE)).model_dump(exclude_none=True)


async def _summary() -> str:
    request = SummarizeRequest(scope={"kind": "personal"}, messages=[{"role": "user", "content": "for문 질문"}])
    return await summary_service.summarize(request)


# --- setting -------------------------------------------------------------------------------------------------------

def test_model_think_defaults_to_false():
    assert load_model_settings().think is False


@pytest.mark.parametrize(("raw", "expected"), [("true", True), ("false", False), (" TRUE ", True), ("False", False)])
def test_model_think_accepts_only_true_or_false(raw, expected):
    assert parse_think(raw) is expected


@pytest.mark.parametrize("raw", ["1", "0", "yes", "no", "on", "off", "ture", "low", "high"])
def test_model_think_rejects_other_values(monkeypatch, raw):
    with pytest.raises(ValueError, match="MODEL_THINK"):
        parse_think(raw)
    monkeypatch.setenv("MODEL_THINK", raw)
    with pytest.raises(ValueError, match="MODEL_THINK"):
        load_model_settings()


def test_empty_model_think_means_default(monkeypatch):
    monkeypatch.setenv("MODEL_THINK", "  ")
    assert load_model_settings().think is False


async def test_app_refuses_to_start_with_invalid_model_think(monkeypatch):
    monkeypatch.setenv("MODEL_THINK", "yes")
    with pytest.raises(ValueError, match="MODEL_THINK"):
        async with lifespan(app):
            pass


@pytest.mark.parametrize(("name", "value"), [("OPENAI_MAX_COMPLETION_TOKENS", "abc"), ("EMBEDDING_DIMENSIONS", "768")])
async def test_other_invalid_model_settings_do_not_block_startup(monkeypatch, name, value):
    """Only MODEL_THINK is checked at startup; rerank/focus/insights must keep starting (other settings: per request)."""
    monkeypatch.setenv(name, value)
    async with lifespan(app):
        pass
    with pytest.raises(ValueError):
        load_model_settings()


# --- every generation path sends think ----------------------------------------------------------------------------

async def test_chat_sends_think_false_by_default(wire):
    assert await _chat() == [{"delta": "답변"}]
    assert await _chat(json_mode=True) == [{"delta": "답변"}]
    assert [body["think"] for body in wire["sent"]] == [False, False]
    assert wire["sent"][1]["format"] == "json"
    assert all("options" not in body for body in wire["sent"])


async def test_agent_answer_sends_think_false(wire):
    lines = await _agent_turn()
    assert {"delta": "답변"} in lines
    assert len(wire["sent"]) == 1
    assert wire["sent"][0]["think"] is False


async def test_question_variant_calls_send_think_false(wire):
    wire["replies"] = [
        httpx.Response(200, content=_ndjson({"message": {"content": json.dumps(CHOICE_VARIANT)}, "done": True})),
        httpx.Response(200, content=_ndjson({"message": {"content": json.dumps(VERIFIED)}, "done": True})),
    ]
    assert (await _variant())["status"] == "ok"
    assert [(body["think"], body["format"]) for body in wire["sent"]] == [(False, "json"), (False, "json")]


async def test_summary_sends_think_false(wire):
    assert await _summary() == "답변"
    assert [body["think"] for body in wire["sent"]] == [False]


async def test_model_think_true_reaches_every_non_grading_path(monkeypatch, wire):
    monkeypatch.setenv("MODEL_THINK", "true")
    await _chat()
    await _agent_turn()
    await _summary()
    wire["replies"] = [
        httpx.Response(200, content=_ndjson({"message": {"content": json.dumps(CHOICE_VARIANT)}, "done": True})),
        httpx.Response(200, content=_ndjson({"message": {"content": json.dumps(VERIFIED)}, "done": True})),
    ]
    await _variant()
    assert [body["think"] for body in wire["sent"]] == [True] * 5


@pytest.mark.parametrize("think", ["true", "false"])
async def test_grading_keeps_think_false_and_training_options(monkeypatch, wire, think):
    monkeypatch.setenv("MODEL_THINK", think)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    await _chat(purpose="grade")
    assert wire["sent"] == [{
        "model": GRADER, "messages": [{"role": "system", "content": "s"}, {"role": "user", "content": "질문"}],
        "stream": True, "format": "json", "think": False, "options": {"temperature": 0, "seed": 0, "num_predict": 512},
    }]


# --- thinking pieces ------------------------------------------------------------------------------------------------

THINKING_STREAM = _ndjson(
    {"message": {"role": "assistant", "content": "", "thinking": "SECRET-THOUGHT 먼저 생각"}, "done": False},
    {"message": {"role": "assistant", "content": "", "thinking": " 계속 SECRET-THOUGHT"}, "done": False},
    {"message": {"role": "assistant", "content": "본문"}, "done": False},
    {"message": {"role": "assistant", "content": "", "thinking": "SECRET-THOUGHT 뒤"}, "done": False},
    {"message": {"role": "assistant", "content": "입니다"}, "done": True, "done_reason": "stop"},
)


async def test_thinking_pieces_never_reach_chat_output(monkeypatch, wire):
    monkeypatch.setenv("MODEL_THINK", "true")
    wire["replies"] = [httpx.Response(200, content=THINKING_STREAM)]
    assert await _chat() == [{"delta": "본문"}, {"delta": "입니다"}]


async def test_thinking_pieces_never_reach_agent_output(monkeypatch, wire):
    monkeypatch.setenv("MODEL_THINK", "true")
    wire["replies"] = [httpx.Response(200, content=THINKING_STREAM)]
    lines = await _agent_turn()
    assert "SECRET-THOUGHT" not in json.dumps(lines, ensure_ascii=False)
    assert [line["delta"] for line in lines if "delta" in line] == ["본문", "입니다"]


async def test_thinking_only_answer_is_reported_not_returned_as_text(monkeypatch, wire):
    """Thinking that used the whole context (done_reason=length, empty content) is an empty answer, not text."""
    monkeypatch.setenv("MODEL_THINK", "true")
    wire["replies"] = [httpx.Response(200, content=_ndjson(
        {"message": {"content": "", "thinking": "SECRET-THOUGHT"}, "done": False},
        {"message": {"content": ""}, "done": True, "done_reason": "length"},
    ))]
    with pytest.raises(summary_service.EmptySummary):
        await _summary()


# --- models without thinking support ------------------------------------------------------------------------------

def _no_thinking(body):
    if "think" in body:
        return httpx.Response(400, json={"error": f'"{body["model"]}" does not support thinking'})
    return httpx.Response(200, content=_ndjson({"message": {"content": "답변"}, "done": True}))


async def test_think_rejection_retries_once_without_think(monkeypatch, wire):
    monkeypatch.setenv("MODEL_THINK", "true")
    wire["replies"] = [_no_thinking, _no_thinking]
    assert await _chat() == [{"delta": "답변"}]
    assert [("think" in body) for body in wire["sent"]] == [True, False]
    assert wire["sent"][0]["messages"] == wire["sent"][1]["messages"]


async def test_other_400_is_not_retried(wire):
    wire["replies"] = [httpx.Response(400, json={"error": "invalid format"})]
    assert await _chat() == [{"error": "llm_unavailable"}]
    assert len(wire["sent"]) == 1


async def test_think_rejection_is_retried_only_once(monkeypatch, wire):
    monkeypatch.setenv("MODEL_THINK", "true")
    rejection = httpx.Response(400, json={"error": "does not support thinking"})
    wire["replies"] = [rejection, httpx.Response(400, json={"error": "does not support thinking"})]
    assert await _chat() == [{"error": "llm_unavailable"}]
    assert len(wire["sent"]) == 2


async def test_think_false_rejection_is_not_retried(wire):
    """Dropping think=false would let Ollama turn thinking back on, so a refusal of false stays an error."""
    wire["replies"] = [_no_thinking, _no_thinking]
    assert await _chat() == [{"error": "llm_unavailable"}]
    assert len(wire["sent"]) == 1
    assert wire["sent"][0]["think"] is False


@pytest.mark.parametrize("think", ["true", "false"])
async def test_grading_think_rejection_is_not_retried(monkeypatch, wire, think):
    monkeypatch.setenv("MODEL_THINK", think)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    wire["replies"] = [_no_thinking, _no_thinking]
    assert await _chat(purpose="grade") == [{"error": "llm_unavailable"}]
    assert len(wire["sent"]) == 1
    assert wire["sent"][0]["think"] is False


async def test_oversized_400_body_is_not_treated_as_think_rejection(monkeypatch, wire):
    monkeypatch.setenv("MODEL_THINK", "true")
    wire["replies"] = [httpx.Response(400, content=b"x" * (ollama_client.THINK_REJECTION_LIMIT + 1) + b"think")]
    assert await _chat() == [{"error": "llm_unavailable"}]
    assert len(wire["sent"]) == 1


# --- OpenAI fallback is untouched ---------------------------------------------------------------------------------

async def test_openai_payload_has_no_think_field(monkeypatch):
    monkeypatch.setenv("MODEL_PROVIDER", "openai")
    monkeypatch.setenv("OPENAI_API_KEY", "sk-test")
    monkeypatch.setenv("MODEL_THINK", "true")
    sent = []
    original = httpx.AsyncClient

    def handler(request):
        sent.append(json.loads(request.content))
        chunk = {"choices": [{"delta": {"content": "답변"}, "finish_reason": "stop"}]}
        return httpx.Response(200, content=f"data: {json.dumps(chunk)}\n\ndata: [DONE]\n\n".encode())

    mock = httpx.MockTransport(handler)
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: original(**{"transport": mock, **kwargs}))
    assert await _chat() == [{"delta": "답변"}]
    assert "think" not in sent[0]
    assert set(sent[0]) == {"model", "messages", "stream", "max_completion_tokens", "store"}
