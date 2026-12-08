import asyncio
import json
import logging
from collections.abc import AsyncIterator

import httpx
from fastapi import HTTPException

from app.clients import anthropic_client, ollama_client, openai_client
from app.clients.ollama_client import ModelUnavailable, available_models, confirmed_embedding_outage, model_present
from app.core.settings import load_model_settings
from app.models.inference import ChatRequest, EmbedRequest
from app.views.inference_view import EmbedView

log = logging.getLogger(__name__)


def require_supported_provider() -> None:
    # "openai" is accepted as the old name of "cloud" (load_model_settings maps it).
    if load_model_settings().provider not in {"auto", "ollama", "cloud"}:
        raise HTTPException(status_code=501, detail="supported providers: auto, ollama, cloud (openai = cloud)")


def _fallback(settings, *, embedding: bool) -> str | None:
    """External provider for auto/cloud: chat -> Claude, embeddings -> OpenAI (Claude has no embeddings API)."""
    if embedding:
        return "openai" if settings.openai_api_key else None
    return "anthropic" if settings.anthropic_api_key else None


async def _provider(settings, model_name: str, *, embedding: bool = False) -> str:
    if settings.provider == "ollama":
        return "ollama"
    fallback = _fallback(settings, embedding=embedding)
    if settings.provider != "auto":
        if fallback is None:
            raise ModelUnavailable("cloud provider key not configured")
        return fallback
    if embedding and fallback is None:
        models = await available_models(settings, report_embedding_outage=True)
    else:
        models = await available_models(settings)
    if model_present(models, model_name):
        return "ollama"
    if fallback:
        return fallback
    raise ModelUnavailable("local model and fallback unavailable")


async def _grade_stream(settings, messages: list[dict]) -> AsyncIterator[str]:
    """PT-88: student answers are graded only by the local grading model, never by an external AI.

    A missing model, a cloud provider or a local failure ends as llm_unavailable; Spring then hands the answer
    to the teacher.
    """
    try:
        if settings.provider not in {"auto", "ollama"}:
            raise ModelUnavailable("grading is local only")
        if settings.provider == "auto" and not model_present(await available_models(settings), settings.grade_model):
            raise ModelUnavailable("local grading model missing")
        log.info("grade model=%s dedicated=%s", settings.grade_model, bool(settings.grade_name))
        async for delta in ollama_client.chat_stream(settings, messages, True, grading=True):
            yield delta
    except (ModelUnavailable, httpx.HTTPError, TimeoutError):
        log.warning("grade unavailable on local model=%s; not sent to an external model", settings.grade_model)
        raise


async def stream_chat(request: ChatRequest) -> AsyncIterator[str]:
    settings = load_model_settings()
    grading = request.purpose == "grade"
    json_mode = request.json_mode or grading
    messages = [{"role": "system", "content": request.system}]
    messages.extend(message.model_dump(exclude_none=True) for message in request.messages)
    emitted = False
    try:
        async with asyncio.timeout(300):
            if grading:
                async for delta in _grade_stream(settings, messages):
                    yield json.dumps({"delta": delta}, ensure_ascii=False) + "\n"
                return
            provider = await _provider(settings, settings.name)
            try:
                if provider == "ollama":
                    stream = ollama_client.chat_stream(settings, messages, json_mode)
                else:
                    stream = anthropic_client.chat_stream(settings, messages, json_mode)
                async for delta in stream:
                    emitted = True
                    yield json.dumps({"delta": delta}, ensure_ascii=False) + "\n"
            except (ModelUnavailable, httpx.HTTPError, TimeoutError):
                # 일부 답변을 이미 보낸 뒤에는 다른 모델의 답변을 덧붙이지 않는다.
                if provider != "ollama" or settings.provider != "auto" or not settings.anthropic_api_key or emitted:
                    raise
                async for delta in anthropic_client.chat_stream(settings, messages, json_mode):
                    emitted = True
                    yield json.dumps({"delta": delta}, ensure_ascii=False) + "\n"
    except (ModelUnavailable, httpx.HTTPError, TimeoutError) as error:
        # 입력·답변·이미지·내부 키는 로그에 남기지 않는다.
        log.warning("chat unavailable: %s", type(error).__name__)
        yield json.dumps({"error": "llm_unavailable"}) + "\n"


async def embed(request: EmbedRequest) -> EmbedView:
    settings = load_model_settings()
    try:
        async with asyncio.timeout(125):
            provider = await _provider(settings, settings.embedding_model, embedding=True)
            if provider == "ollama":
                try:
                    vectors = await ollama_client.embed_texts(settings, request.texts)
                    model = settings.embedding_model
                except (ModelUnavailable, httpx.HTTPError, TimeoutError):
                    if settings.provider != "auto" or not settings.openai_api_key:
                        raise
                    provider = "openai"
                    model, vectors = await openai_client.embed_texts(settings, request.texts)
            else:
                model, vectors = await openai_client.embed_texts(settings, request.texts)
    except (ModelUnavailable, httpx.HTTPError, TimeoutError) as error:
        log.warning("embedding unavailable: %s", type(error).__name__)
        headers = {"X-Embedding-Failure": "transient"} if confirmed_embedding_outage(error) else None
        raise HTTPException(status_code=503, detail="embedding unavailable", headers=headers) from error
    return EmbedView(model=f"{provider}:{model}:{settings.embedding_dimensions}", vectors=vectors)
