"""모델 서버와의 HTTP 통신만 담당한다. DB나 원본 자료는 접근하지 않는다."""

import asyncio
import errno
import json
import math
import time
from collections.abc import AsyncIterator
from urllib.parse import urlsplit

import httpx

from app.core.settings import ModelSettings

TIMEOUT = httpx.Timeout(connect=5.0, read=180.0, write=10.0, pool=5.0)
_models_cache: dict[str, tuple[float, set[str]]] = {}


class ModelUnavailable(Exception):
    pass


class EmbeddingTemporarilyUnavailable(ModelUnavailable):
    pass


def confirmed_embedding_outage(error: Exception) -> bool:
    if isinstance(error, (EmbeddingTemporarilyUnavailable, httpx.TimeoutException, TimeoutError)):
        return True
    if isinstance(error, httpx.HTTPStatusError):
        return error.response.status_code in {502, 504}
    if isinstance(error, httpx.NetworkError):
        cause = error.__cause__
        while cause is not None:
            if isinstance(cause, OSError) and cause.errno in {
                errno.ECONNREFUSED, errno.ECONNRESET, errno.ECONNABORTED,
            }:
                return True
            cause = cause.__cause__
    return False


def _base_url(settings: ModelSettings) -> str:
    parsed = urlsplit(settings.base_url)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ModelUnavailable("invalid model URL")
    return settings.base_url


# PT-88: the grading model was trained and measured with thinking off, greedy decoding (eval seed 0) and the
# eval --grade-num-predict 512 output cap.
# num_ctx is left to the grading Modelfile (4096, the training condition); MODEL_NUM_CTX never applies to grading.
GRADE_OPTIONS = {"temperature": 0, "seed": 0, "num_predict": 512}


THINK_REJECTION_LIMIT = 4096


async def _rejects_think(response: httpx.Response) -> bool:
    """True when Ollama refused the request because of the `think` field (400 "... does not support thinking")."""
    if response.status_code != 400:
        return False
    raw = bytearray()
    async for part in response.aiter_bytes():
        raw.extend(part)
        if len(raw) > THINK_REJECTION_LIMIT:
            return False
    return b"think" in raw.lower()


async def chat_stream(settings: ModelSettings, messages: list[dict], json_mode: bool, *,
                      grading: bool = False) -> AsyncIterator[str]:
    payload = {"model": settings.grade_model if grading else settings.name, "messages": messages, "stream": True}
    if json_mode or grading:
        payload["format"] = "json"
    if grading:
        payload["think"] = False
        payload["options"] = dict(GRADE_OPTIONS)
    else:
        # Ollama turns thinking on by default for thinking-capable models (qwen3.5 etc.) when `think` is absent, and
        # the hidden thinking can use the whole context before any answer text. Always send it explicitly.
        payload["think"] = settings.think
        if settings.num_ctx is not None:
            payload["options"] = {"num_ctx": settings.num_ctx}
    output_size = 0
    # 한 번의 모델 호출은 최대 5분. 클라이언트 중단 시 HTTP 스트림도 닫힌다.
    async with asyncio.timeout(300), httpx.AsyncClient(timeout=TIMEOUT, trust_env=False) as client:
        for attempt in range(2):
            async with client.stream("POST", f"{_base_url(settings)}/api/chat", json=payload) as response:
                if response.status_code != 200:
                    # A model without thinking support refuses think=true with 400: retry once without the field.
                    # Never for think=false (grading, MODEL_THINK=false): dropping it would turn thinking back on.
                    if attempt == 0 and payload.get("think") is True and await _rejects_think(response):
                        payload = {key: value for key, value in payload.items() if key != "think"}
                        continue
                    raise ModelUnavailable("model rejected request")
                async for line in response.aiter_lines():
                    if not line.strip():
                        continue
                    if len(line) > 1_000_000:
                        raise ModelUnavailable("model response too large")
                    try:
                        event = json.loads(line)
                    except (ValueError, TypeError) as error:
                        raise ModelUnavailable("invalid model response") from error
                    if not isinstance(event, dict) or event.get("error"):
                        raise ModelUnavailable("invalid model response")
                    message = event.get("message") or {}
                    if not isinstance(message, dict):
                        raise ModelUnavailable("invalid model message")
                    # Only `content` is answer text. `message.thinking` (sent when thinking is on) is never forwarded.
                    delta = message.get("content") or ""
                    if not isinstance(delta, str):
                        raise ModelUnavailable("invalid model delta")
                    output_size += len(delta)
                    if output_size > 1_000_000:
                        raise ModelUnavailable("model response too large")
                    if delta:
                        yield delta
                    if event.get("done"):
                        return
                raise ModelUnavailable("model stream ended before completion")


async def embed_texts(settings: ModelSettings, texts: list[str]) -> list[list[float]]:
    async with asyncio.timeout(125), httpx.AsyncClient(timeout=httpx.Timeout(120.0, connect=5.0), trust_env=False) as client:
        async with client.stream("POST", f"{_base_url(settings)}/api/embed", json={"model": settings.embedding_model, "input": texts}) as response:
            if response.status_code != 200:
                if response.status_code in {502, 504}:
                    raise EmbeddingTemporarilyUnavailable("embedding gateway unavailable")
                raise ModelUnavailable("embedding unavailable")
            raw = bytearray()
            async for part in response.aiter_bytes():
                raw.extend(part)
                if len(raw) > 12_000_000:
                    raise ModelUnavailable("embedding response too large")
    try:
        payload = json.loads(raw)
        vectors = payload.get("embeddings") if isinstance(payload, dict) else None
        if not isinstance(vectors, list) or len(vectors) != len(texts):
            raise ValueError("vector count mismatch")
        dimension = len(vectors[0]) if isinstance(vectors[0], list) else 0
        if dimension != settings.embedding_dimensions:
            raise ValueError("invalid vector dimension")
        for vector in vectors:
            if not isinstance(vector, list) or len(vector) != dimension:
                raise ValueError("vector dimension mismatch")
            if any(isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) for value in vector):
                raise ValueError("invalid vector value")
        return vectors
    except (ValueError, TypeError, OverflowError) as error:
        raise ModelUnavailable("invalid embedding response") from error


async def available_models(settings: ModelSettings, *, report_embedding_outage: bool = False) -> set[str]:
    cached = _models_cache.get(settings.base_url)
    if cached and cached[0] > time.monotonic():
        return cached[1]
    try:
        async with httpx.AsyncClient(timeout=1.5, trust_env=False) as client:
            response = await client.get(f"{_base_url(settings)}/api/tags")
            response.raise_for_status()
        payload = response.json()
        models = payload.get("models", []) if isinstance(payload, dict) else []
        names = {model.get("name") for model in models if isinstance(model, dict)}
        names = {name for name in names if isinstance(name, str)}
        # 한 프로세스에서 동일 모델 목록 조회를 짧게 공유한다. 실패는 오래 캐시하지 않는다.
        if len(_models_cache) >= 32:
            _models_cache.clear()
        _models_cache[settings.base_url] = (time.monotonic() + 3, names)
        return names
    except (httpx.HTTPError, ModelUnavailable, ValueError, TypeError) as error:
        if report_embedding_outage and confirmed_embedding_outage(error):
            raise EmbeddingTemporarilyUnavailable("embedding model discovery unavailable") from error
        return set()


def model_present(names: set[str], name: str) -> bool:
    return name in names or f"{name}:latest" in names


# Agent router (contract 7.8): a JSON object of two fields, so 64 KB is far beyond any real reply.
JSON_RESPONSE_LIMIT = 65_536


async def chat_json_once(settings: ModelSettings, messages: list[dict], schema: dict, options: dict,
                         *, client: httpx.AsyncClient | None = None) -> dict:
    """One non-streaming Ollama call on MODEL_NAME whose reply must be a JSON object matching `schema`.

    think is always false and num_ctx = MODEL_NUM_CTX when set (the same value chat sends, so the shared model
    is not reloaded). Any non-200, unfinished, oversized or non-object reply raises ModelUnavailable.
    """
    if settings.num_ctx is not None:
        options = {**options, "num_ctx": settings.num_ctx}
    payload = {"model": settings.name, "stream": False, "think": False, "format": schema, "options": options,
               "messages": messages}
    owned = client is None
    client = client or httpx.AsyncClient(timeout=TIMEOUT, trust_env=False)
    try:
        async with client.stream("POST", f"{_base_url(settings)}/api/chat", json=payload) as response:
            if response.status_code != 200:
                raise ModelUnavailable("model rejected request")
            raw = bytearray()
            async for part in response.aiter_bytes():
                raw.extend(part)
                if len(raw) > JSON_RESPONSE_LIMIT:
                    raise ModelUnavailable("model response too large")
    finally:
        if owned:
            await client.aclose()
    try:
        body = json.loads(raw)
        if not isinstance(body, dict) or body.get("done") is not True:
            raise ValueError("unfinished response")
        message = body.get("message")
        content = message.get("content") if isinstance(message, dict) else None
        out = json.loads(content) if isinstance(content, str) else None
        if not isinstance(out, dict):
            raise ValueError("not a JSON object")
    except (ValueError, TypeError) as error:
        raise ModelUnavailable("invalid model response") from error
    return out


# /v1/ocr: one non-streaming vision call. The answer is one page of text, so 2 MB is far beyond any real reply.
VISION_RESPONSE_LIMIT = 2_000_000


async def vision_once(settings: ModelSettings, model: str, prompt: str, image: str,
                      options: dict) -> tuple[str, bool]:
    """Returns (text, cut_off). cut_off is True when the model stopped at num_predict instead of finishing.

    num_ctx = MODEL_NUM_CTX when set, the same value chat sends, so Ollama does not reload the shared model.
    think is always false (a hidden thinking pass would spend the output budget before any text).
    """
    if settings.num_ctx is not None:
        options = {**options, "num_ctx": settings.num_ctx}
    payload = {"model": model, "stream": False, "think": False, "options": options,
               "messages": [{"role": "user", "content": prompt, "images": [image]}]}
    async with httpx.AsyncClient(timeout=TIMEOUT, trust_env=False) as client:
        async with client.stream("POST", f"{_base_url(settings)}/api/chat", json=payload) as response:
            if response.status_code != 200:
                raise ModelUnavailable("model rejected request")
            raw = bytearray()
            async for part in response.aiter_bytes():
                raw.extend(part)
                if len(raw) > VISION_RESPONSE_LIMIT:
                    raise ModelUnavailable("model response too large")
    try:
        body = json.loads(raw)
        if not isinstance(body, dict) or body.get("done") is not True:
            # A reply that never finished (no done, or done false) may hold only part of the page.
            raise ValueError("unfinished response")
        message = body.get("message")
        text = message.get("content") if isinstance(message, dict) else None
        if not isinstance(text, str):
            raise ValueError("missing content")
    except (ValueError, TypeError) as error:
        raise ModelUnavailable("invalid model response") from error
    return text, body.get("done_reason") == "length"
