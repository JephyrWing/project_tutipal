"""MODEL_NUM_CTX: one Ollama context size for every call on MODEL_NAME; never for grading (docs/AI_WORKFLOW_CONTRACT.md 10.1).

PT-86 35 sends up to 5 materials (5300 chars, about 4k tokens) on the /v1/chat path; the Ollama default context on the
AI node is 4096, so the prompt start (system + materials) would be cut. All calls on the shared chat model must carry
the same num_ctx, or Ollama reloads the model between chat and OCR.
"""
import base64
import json

import httpx
import pytest
from agent_support import personal_body

from app.clients import ollama_client
from app.core.settings import ModelSettings, load_model_settings, parse_num_ctx
from app.main import app, lifespan
from app.models.agent import AgentChatRequest
from app.models.inference import ChatRequest
from app.services import inference_service
from app.services.agent import service as agent_service

pytestmark = pytest.mark.anyio
MODEL = "qwen3.5:4b"
GRADER = "tutipal-grader-v4lt129"
PNG = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"\x00" * 32).decode()


@pytest.fixture
def wire(monkeypatch):
    original = httpx.AsyncClient
    sent = []

    def handler(request):
        if request.url.path == "/api/tags":
            return httpx.Response(200, json={"models": [{"name": MODEL}, {"name": GRADER}]})
        sent.append(json.loads(request.content))
        if json.loads(request.content).get("stream") is False:
            return httpx.Response(200, json={"message": {"content": "본문"}, "done": True, "done_reason": "stop"})
        return httpx.Response(200, content=b'{"message": {"content": "\\ub2f5"}, "done": true}\n')

    mock = httpx.MockTransport(handler)
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: original(**{"transport": mock, **kwargs}))
    monkeypatch.setenv("MODEL_NAME", MODEL)
    return sent


async def _chat(**body) -> list[dict]:
    request = ChatRequest(**{"system": "s", "messages": [{"role": "user", "content": "질문"}], **body})
    return [json.loads(line) async for line in inference_service.stream_chat(request)]


# ---- setting ----

def test_default_is_not_sent():
    assert load_model_settings().num_ctx is None


@pytest.mark.parametrize(("raw", "expected"), [("", None), ("  ", None), ("8192", 8192), ("2048", 2048),
                                               ("65536", 65536)])
def test_parse(raw, expected):
    assert parse_num_ctx(raw) == expected


@pytest.mark.parametrize("raw", ["abc", "8k", "2047", "65537", "-1", "0"])
def test_invalid_values_are_refused(monkeypatch, raw):
    with pytest.raises(ValueError, match="MODEL_NUM_CTX"):
        parse_num_ctx(raw)
    monkeypatch.setenv("MODEL_NUM_CTX", raw)
    with pytest.raises(ValueError, match="MODEL_NUM_CTX"):
        load_model_settings()


async def test_app_refuses_to_start_with_invalid_num_ctx(monkeypatch):
    monkeypatch.setenv("MODEL_NUM_CTX", "huge")
    with pytest.raises(ValueError, match="MODEL_NUM_CTX"):
        async with lifespan(app):
            pass


# ---- wire ----

async def test_unset_sends_no_options(wire):
    await _chat()
    assert "options" not in wire[0]


async def test_chat_and_agent_send_the_same_num_ctx(monkeypatch, wire):
    monkeypatch.setenv("MODEL_NUM_CTX", "8192")
    await _chat()
    await _chat(json_mode=True)
    [line async for line in agent_service.run_agent(AgentChatRequest(**personal_body()))]

    assert len(wire) == 3
    assert all(body["model"] == MODEL and body["options"] == {"num_ctx": 8192} for body in wire)


async def test_grading_never_sends_num_ctx(monkeypatch, wire):
    monkeypatch.setenv("MODEL_NUM_CTX", "8192")
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    await _chat(purpose="grade")

    assert wire[0]["model"] == GRADER
    assert wire[0]["options"] == {"temperature": 0, "seed": 0, "num_predict": 512}


async def test_ocr_vision_call_sends_the_same_num_ctx(wire):
    settings = ModelSettings(num_ctx=8192)
    await ollama_client.vision_once(settings, MODEL, "읽어라", PNG, {"temperature": 0, "num_predict": 1200})

    assert wire[0]["options"] == {"temperature": 0, "num_predict": 1200, "num_ctx": 8192}


async def test_ocr_options_are_not_modified_in_place(wire):
    options = {"temperature": 0}
    await ollama_client.vision_once(ModelSettings(num_ctx=4096), MODEL, "p", PNG, options)
    assert options == {"temperature": 0}
