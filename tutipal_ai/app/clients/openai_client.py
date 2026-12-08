"""OpenAI Embeddings를 기존 내부 응답 형식으로 바꾼다. 채팅 대체는 anthropic_client(Claude)가 맡는다."""

import asyncio
import json
import math
from urllib.parse import urlsplit

import httpx

from app.clients.ollama_client import EmbeddingTemporarilyUnavailable, ModelUnavailable
from app.core.settings import ModelSettings


def _base_url(settings: ModelSettings) -> str:
    parsed = urlsplit(settings.openai_base_url)
    loopback = parsed.hostname in {"127.0.0.1", "localhost", "::1"}
    if (parsed.scheme != "https" and not (parsed.scheme == "http" and loopback)) or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ModelUnavailable("invalid OpenAI URL")
    if not settings.openai_api_key:
        raise ModelUnavailable("OpenAI key not configured")
    return settings.openai_base_url


async def embed_texts(settings: ModelSettings, texts: list[str]) -> tuple[str, list[list[float]]]:
    payload = {"model": settings.openai_embedding_model, "input": texts,
               "dimensions": settings.embedding_dimensions, "encoding_format": "float"}
    headers = {"Authorization": f"Bearer {settings.openai_api_key}"}
    async with asyncio.timeout(125), httpx.AsyncClient(timeout=httpx.Timeout(120.0, connect=5.0), trust_env=False) as client:
        async with client.stream("POST", f"{_base_url(settings)}/embeddings", headers=headers, json=payload) as response:
            if response.status_code != 200:
                if response.status_code in {502, 504}:
                    raise EmbeddingTemporarilyUnavailable("embedding gateway unavailable")
                raise ModelUnavailable("OpenAI embedding unavailable")
            raw = bytearray()
            async for part in response.aiter_bytes():
                raw.extend(part)
                if len(raw) > 12_000_000:
                    raise ModelUnavailable("OpenAI embedding response too large")
    try:
        result = json.loads(raw)
        rows = result["data"]
        if not isinstance(rows, list) or len(rows) != len(texts):
            raise ValueError("vector count mismatch")
        rows = sorted(rows, key=lambda row: row["index"])
        if [row["index"] for row in rows] != list(range(len(texts))):
            raise ValueError("vector index mismatch")
        vectors = [row["embedding"] for row in rows]
        for vector in vectors:
            if not isinstance(vector, list) or len(vector) != settings.embedding_dimensions:
                raise ValueError("vector dimension mismatch")
            if any(isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) for value in vector):
                raise ValueError("invalid vector value")
        model = result.get("model") or settings.openai_embedding_model
        if not isinstance(model, str) or len(model) > 180:
            raise ValueError("invalid embedding model")
        return model, vectors
    except (ValueError, TypeError, OverflowError, KeyError, AttributeError) as error:
        raise ModelUnavailable("invalid OpenAI embedding response") from error
