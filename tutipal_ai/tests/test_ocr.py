"""/v1/ocr (docs/AI_WORKFLOW_CONTRACT.md 3.2): auth, input checks, model routing, loop cleanup, failures, one at a time."""
import asyncio
import base64
import json

import httpx
import pytest

from app.clients import ollama_client
from app.clients.ollama_client import ModelUnavailable
from app.core.settings import ModelSettings, load_ocr_settings
from app.main import app
from app.services import ocr_service

pytestmark = pytest.mark.anyio
AUTH = {"X-Internal-Key": "pt26-test-key"}
PNG = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"\x00" * 32).decode()


async def post(body, headers=AUTH):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        return await client.post("/v1/ocr", json=body, headers=headers)


@pytest.fixture
def vision(monkeypatch):
    calls = []

    def install(result=("본문", False), error=None):
        async def fake(settings, model, prompt, image, options):
            calls.append({"model": model, "prompt": prompt, "image": image, "options": options})
            if error:
                raise error
            return result
        monkeypatch.setattr(ocr_service.ollama_client, "vision_once", fake)
        return calls
    return install


@pytest.mark.parametrize("key", [None, "wrong"])
async def test_internal_key_required(vision, key):
    calls = vision()
    response = await post({"image": PNG}, headers={} if key is None else {"X-Internal-Key": key})
    assert response.status_code == 401
    assert calls == []


@pytest.mark.parametrize("image", ["not base64!!", base64.b64encode(b"GIF89a....").decode(), ""])
async def test_rejects_non_png_jpeg_and_does_not_echo_it(vision, image):
    calls = vision()
    response = await post({"image": image})
    assert response.status_code == 422
    assert image not in response.text or image == ""
    assert calls == []


async def test_rejects_extra_fields(vision):
    vision()
    assert (await post({"image": PNG, "model": "other"})).status_code == 422


async def test_reads_with_chat_model_without_num_ctx(vision, monkeypatch):
    monkeypatch.setenv("MODEL_NAME", "qwen3.5:4b")
    calls = vision(("1. 신경망\n입력층", False))
    response = await post({"image": PNG})
    assert response.status_code == 200
    assert response.json() == {"model": "ollama:qwen3.5:4b", "text": "1. 신경망\n입력층", "truncated": False}
    assert calls[0]["model"] == "qwen3.5:4b"
    assert calls[0]["image"] == PNG
    assert "num_ctx" not in calls[0]["options"]
    assert calls[0]["options"]["temperature"] == 0
    assert calls[0]["options"]["num_predict"] == 1200
    assert calls[0]["options"]["repeat_penalty"] > 1


async def test_ocr_model_setting_overrides_chat_model(vision, monkeypatch):
    monkeypatch.setenv("MODEL_NAME", "qwen3.5:4b")
    monkeypatch.setenv("OCR_MODEL", "gemma3:4b")
    calls = vision()
    assert (await post({"image": PNG})).json()["model"] == "ollama:gemma3:4b"
    assert calls[0]["model"] == "gemma3:4b"


async def test_repeated_lines_are_collapsed_and_cutoff_reported(vision):
    vision(("제목\n" + "Qₒ\n" * 300 + "끝", True))
    body = (await post({"image": PNG})).json()
    assert body["text"] == "제목\nQₒ\nQₒ\n끝"
    assert body["truncated"] is True


def test_clean_text_caps_length_and_keeps_blank_lines():
    text, truncated = ocr_service.clean_text("a\n\n\n\nb")
    assert (text, truncated) == ("a\n\n\n\nb", False)
    long, cut = ocr_service.clean_text("가" * (ocr_service.MAX_TEXT_CHARS + 5))
    assert len(long) == ocr_service.MAX_TEXT_CHARS and cut


@pytest.mark.parametrize("error", [ModelUnavailable("x"), httpx.ConnectError("x"), TimeoutError()])
async def test_model_failure_is_503_without_details(vision, error):
    vision(error=error)
    response = await post({"image": PNG})
    assert response.status_code == 503
    assert response.json() == {"detail": "ocr unavailable"}


@pytest.mark.parametrize("provider", ["cloud", "openai"])
async def test_cloud_provider_never_receives_slides(vision, monkeypatch, provider):
    monkeypatch.setenv("MODEL_PROVIDER", provider)
    monkeypatch.setenv("OPENAI_API_KEY", "test-only")
    monkeypatch.setenv("ANTHROPIC_API_KEY", "test-only")
    calls = vision()
    assert (await post({"image": PNG})).status_code == 503
    assert calls == []


async def test_one_page_at_a_time_and_busy_after_queue_timeout(monkeypatch):
    monkeypatch.setenv("OCR_QUEUE_TIMEOUT_SECONDS", "1")
    release = asyncio.Event()
    running = 0
    peak = 0

    async def slow(settings, model, prompt, image, options):
        nonlocal running, peak
        running += 1
        peak = max(peak, running)
        await release.wait()
        running -= 1
        return "본문", False

    monkeypatch.setattr(ocr_service.ollama_client, "vision_once", slow)
    first = asyncio.create_task(post({"image": PNG}))
    await asyncio.sleep(0.1)
    second = await post({"image": PNG})          # waits 1 s behind the first, then gives up
    assert second.status_code == 503
    assert second.json() == {"detail": "ocr busy"}
    release.set()
    assert (await first).status_code == 200
    assert peak == 1


def test_invalid_numbers_fall_back_to_defaults(monkeypatch):
    monkeypatch.setenv("OCR_NUM_PREDICT", "999999")
    monkeypatch.setenv("OCR_TIMEOUT_SECONDS", "abc")
    settings = load_ocr_settings()
    assert settings.num_predict == 1200 and settings.timeout_seconds == 120


# ---- Ollama call itself ----

@pytest.fixture
def transport(monkeypatch):
    original = httpx.AsyncClient
    requests = []

    def install(response):
        def handler(request):
            requests.append(request)
            return response
        mock = httpx.MockTransport(handler)
        monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: original(**{**kwargs, "transport": mock}))
        return requests
    return install


async def test_vision_once_sends_image_with_think_off_and_no_num_ctx(transport):
    requests = transport(httpx.Response(200, json={"message": {"content": "본문"}, "done": True, "done_reason": "stop"}))
    text, cut = await ollama_client.vision_once(ModelSettings(), "qwen3.5:4b", "읽어라", PNG, {"temperature": 0})
    assert (text, cut) == ("본문", False)
    sent = json.loads(requests[0].content)
    assert requests[0].url.path == "/api/chat"
    assert sent["think"] is False and sent["stream"] is False
    assert "num_ctx" not in sent["options"]
    assert sent["messages"] == [{"role": "user", "content": "읽어라", "images": [PNG]}]


async def test_vision_once_reports_length_cutoff(transport):
    transport(httpx.Response(200, json={"message": {"content": "a"}, "done": True, "done_reason": "length"}))
    assert (await ollama_client.vision_once(ModelSettings(), "m", "p", PNG, {}))[1] is True


@pytest.mark.parametrize("response", [
    httpx.Response(500, text="boom"),
    httpx.Response(200, text="not json"),
    httpx.Response(200, json={"message": {}, "done": True}),
    httpx.Response(200, json={"message": {"content": "일부"}}),
    httpx.Response(200, json={"message": {"content": "일부"}, "done": False}),
    httpx.Response(200, json=["not", "an", "object"]),
    httpx.Response(200, content=b"x" * (ollama_client.VISION_RESPONSE_LIMIT + 1)),
])
async def test_vision_once_rejects_bad_responses(transport, response):
    transport(response)
    with pytest.raises(ModelUnavailable):
        await ollama_client.vision_once(ModelSettings(), "m", "p", PNG, {})
