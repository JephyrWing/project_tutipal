"""PT-88 follow-up: only grading requests (/v1/chat purpose="grade") use GRADE_MODEL_NAME."""
import json
import logging

import httpx
import pytest

from app.core.settings import load_model_settings
from app.main import app
from app.models.inference import ChatRequest
from app.services import inference_service as service

pytestmark = pytest.mark.anyio
AUTH = {"X-Internal-Key": "pt26-test-key"}
GRADER = "tutipal-grader-v4lt129"
BASE = "gemma3:12b"


@pytest.fixture
def ollama_wire(monkeypatch):
    """Captures what is sent to Ollama /api/chat (and answers /api/tags with the given installed models)."""
    original = httpx.AsyncClient
    sent = []
    installed = set()

    def handler(request):
        if request.url.path == "/api/tags":
            return httpx.Response(200, json={"models": [{"name": name} for name in installed]})
        body = json.loads(request.content)
        sent.append(body)
        if body["model"] not in installed:
            return httpx.Response(404, json={"error": "model not found"})
        return httpx.Response(200, content=(json.dumps({"message": {"content": "{}"}, "done": True}) + "\n").encode())

    mock = httpx.MockTransport(handler)
    # Clients that bring their own transport (the ASGI test client) are left alone.
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: original(**{"transport": mock, **kwargs}))
    return sent, installed


def grade_body(**extra):
    return {"system": "grading rules", "messages": [{"role": "user", "content": "<question>q</question>"}],
            "json_mode": True, "purpose": "grade", **extra}


async def collect(body):
    return [json.loads(line) async for line in service.stream_chat(ChatRequest(**body))]


def test_grade_model_setting_falls_back_to_model_name(monkeypatch):
    monkeypatch.setenv("MODEL_NAME", BASE)
    assert load_model_settings().grade_model == BASE
    monkeypatch.setenv("GRADE_MODEL_NAME", "  ")
    assert load_model_settings().grade_model == BASE
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    settings = load_model_settings()
    assert settings.grade_model == GRADER
    assert settings.name == BASE


def test_purpose_defaults_to_chat_and_rejects_anything_else(chat_body):
    assert ChatRequest(**chat_body).purpose == "chat"
    for value in (GRADER, "GRADE", "", None):
        with pytest.raises(ValueError):
            ChatRequest(**chat_body, purpose=value)


async def test_grade_uses_grade_model_with_training_conditions(monkeypatch, ollama_wire):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_NAME", BASE)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.update({BASE, GRADER})
    # json_mode=false from a caller still grades in JSON: the model was trained on format=json only.
    assert await collect(grade_body(json_mode=False)) == [{"delta": "{}"}]
    assert sent[0]["model"] == GRADER
    assert sent[0]["format"] == "json"
    assert sent[0]["think"] is False
    assert sent[0]["options"] == {"temperature": 0, "seed": 0, "num_predict": 512}


async def test_grade_without_grade_model_uses_model_name(monkeypatch, ollama_wire):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_NAME", BASE)
    installed.add(BASE)
    assert await collect(grade_body()) == [{"delta": "{}"}]
    assert sent[0]["model"] == BASE
    assert sent[0]["think"] is False


async def test_chat_keeps_model_name_and_payload(monkeypatch, ollama_wire, chat_body):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_PROVIDER", "auto")
    monkeypatch.setenv("MODEL_NAME", BASE)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.update({BASE, GRADER})
    assert await collect(chat_body) == [{"delta": "{}"}]
    assert sent == [{"model": BASE, "messages": [{"role": "system", "content": chat_body["system"]},
                                                 {"role": "user", "content": "질문"}], "stream": True,
                     "think": False}]


@pytest.fixture
def no_cloud(monkeypatch):
    """Both cloud keys are set, but grading must never reach a cloud client (student answers stay local)."""
    monkeypatch.setenv("OPENAI_API_KEY", "PRIVATE-KEY")
    monkeypatch.setenv("ANTHROPIC_API_KEY", "PRIVATE-KEY")
    calls = []

    async def remote(*args):
        calls.append(True)
        yield "remote"

    async def remote_embed(*args):
        calls.append(True)

    monkeypatch.setattr(service.anthropic_client, "chat_stream", remote)
    monkeypatch.setattr(service.openai_client, "embed_texts", remote_embed)
    return calls


async def test_missing_grade_model_never_goes_to_cloud(monkeypatch, ollama_wire, no_cloud, caplog):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_PROVIDER", "auto")
    monkeypatch.setenv("MODEL_NAME", BASE)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.add(BASE)   # only the base model is installed
    with caplog.at_level(logging.INFO, logger=service.__name__):
        assert await collect(grade_body(json_mode=False)) == [{"error": "llm_unavailable"}]
    assert sent == []                 # never silently graded by the untuned base model
    assert no_cloud == []
    assert f"grade unavailable on local model={GRADER}; not sent to an external model" in caplog.text
    assert "PRIVATE" not in caplog.text


@pytest.mark.parametrize("provider", ["auto", "ollama"])
@pytest.mark.parametrize("emitted", [False, True], ids=["before-output", "mid-stream"])
async def test_local_grade_failure_never_goes_to_cloud(monkeypatch, ollama_wire, no_cloud, provider, emitted):
    _, installed = ollama_wire
    monkeypatch.setenv("MODEL_PROVIDER", provider)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.add(GRADER)

    async def local(settings, messages, json_mode, grading=False):
        assert grading is True
        if emitted:
            yield '{"score"'
        raise httpx.ReadTimeout("PRIVATE-ANSWER")

    monkeypatch.setattr(service.ollama_client, "chat_stream", local)
    expected = ([{"delta": '{"score"'}] if emitted else []) + [{"error": "llm_unavailable"}]
    assert await collect(grade_body()) == expected
    assert no_cloud == []


@pytest.mark.parametrize("provider", ["cloud", "openai"])
async def test_cloud_provider_never_grades(monkeypatch, ollama_wire, no_cloud, provider):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_PROVIDER", provider)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.add(GRADER)
    assert await collect(grade_body()) == [{"error": "llm_unavailable"}]
    assert sent == []
    assert no_cloud == []


@pytest.mark.parametrize("provider", ["cloud", "openai", "auto"])
async def test_grade_failure_over_http_is_200_not_422(monkeypatch, ollama_wire, no_cloud, provider):
    # Spring's AiClient.completeGrade retries without purpose only on 422; a grade failure must stay an error line.
    monkeypatch.setenv("MODEL_PROVIDER", provider)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/v1/chat", json=grade_body(), headers=AUTH)
    assert response.status_code == 200
    assert response.text.strip() == json.dumps({"error": "llm_unavailable"})
    assert no_cloud == []


async def test_missing_grade_model_without_fallback_is_unavailable(monkeypatch, ollama_wire):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_PROVIDER", "auto")
    monkeypatch.setenv("MODEL_NAME", BASE)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.add(BASE)
    assert await collect(grade_body()) == [{"error": "llm_unavailable"}]
    assert sent == []


async def test_missing_grade_model_explicit_ollama_errors_without_cloud(monkeypatch, ollama_wire, no_cloud):
    sent, installed = ollama_wire
    monkeypatch.setenv("MODEL_PROVIDER", "ollama")
    monkeypatch.setenv("MODEL_NAME", BASE)
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.add(BASE)
    assert await collect(grade_body()) == [{"error": "llm_unavailable"}]
    assert [body["model"] for body in sent] == [GRADER]   # Ollama 404, no other model tried
    assert no_cloud == []


async def test_grade_request_over_http(monkeypatch, ollama_wire):
    sent, installed = ollama_wire
    monkeypatch.setenv("GRADE_MODEL_NAME", GRADER)
    installed.add(GRADER)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/v1/chat", json=grade_body(), headers=AUTH)
        rejected = await client.post("/v1/chat", json=grade_body(purpose=GRADER), headers=AUTH)
    assert response.status_code == 200
    assert response.text.strip() == json.dumps({"delta": "{}"})
    assert sent[0]["model"] == GRADER
    assert rejected.status_code == 422


@pytest.mark.parametrize("grade_name,installed_models,dedicated,ready", [
    (GRADER, {BASE}, True, False),
    (GRADER, {BASE, GRADER}, True, True),
    ("", {BASE}, False, True),
])
async def test_health_reports_grade_model(monkeypatch, ollama_wire, grade_name, installed_models, dedicated, ready):
    _, installed = ollama_wire
    monkeypatch.setenv("MODEL_NAME", BASE)
    monkeypatch.setenv("EMBEDDING_MODEL", "bge-m3")
    if grade_name:
        monkeypatch.setenv("GRADE_MODEL_NAME", grade_name)
    installed.update(installed_models | {"bge-m3"})
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        body = (await client.get("/health")).json()
    assert body["grade_model_dedicated"] is dedicated
    assert body["local_grade_ready"] is ready
    assert body["model_ready"] is True   # chat + embedding readiness keeps its meaning
    assert GRADER not in json.dumps(body)
