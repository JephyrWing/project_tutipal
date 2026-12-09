"""Unauthenticated /v1/ requests are refused from the header alone, before any body byte is read (Codex r1 P2).

Before: InferenceBodyLimit buffered up to 4.5 MB before internal_only ran, so a big unauthenticated body got 413 and a
slow one was read pre-auth.
"""
import json

import httpx
import pytest

from app.core.security import InternalKeyPrecheck
from app.main import app

pytestmark = pytest.mark.anyio
AUTH = {"X-Internal-Key": "pt26-test-key"}
PATHS = ["/v1/tokenize", "/v1/rerank", "/v1/chat", "/v1/embed", "/v1/agent/chat", "/v1/focus/predict",
         "/v1/insights/cluster", "/v1/ocr"]


async def run_middleware(headers, path="/v1/tokenize"):
    reads = 0
    calls = 0
    sent = []

    async def receive():
        nonlocal reads
        reads += 1
        raise AssertionError("body must not be read")

    async def send(message):
        sent.append(message)

    async def downstream(scope, receive, send):
        nonlocal calls
        calls += 1
        await send({"type": "http.response.start", "status": 204, "headers": []})
        await send({"type": "http.response.body", "body": b""})

    scope = {"type": "http", "path": path, "method": "POST", "headers": headers}
    await InternalKeyPrecheck(downstream)(scope, receive, send)
    status = next(m["status"] for m in sent if m["type"] == "http.response.start")
    body = b"".join(m.get("body", b"") for m in sent if m["type"] == "http.response.body")
    return status, body, reads, calls


@pytest.mark.parametrize("headers", [[], [(b"x-internal-key", b"wrong")], [(b"x-internal-key", b"")],
                                     [(b"x-other", b"pt26-test-key")]])
async def test_bad_or_missing_key_is_401_without_reading_the_body(headers):
    status, body, reads, calls = await run_middleware(headers)

    assert (status, reads, calls) == (401, 0, 0)
    assert json.loads(body) == {"detail": "internal authentication required"}


async def test_right_key_passes_through_without_reading():
    status, _, reads, calls = await run_middleware([(b"x-internal-key", b"pt26-test-key")])
    assert (status, reads, calls) == (204, 0, 1)


async def test_empty_server_key_refuses_everything(monkeypatch):
    monkeypatch.delenv("AI_INTERNAL_KEY")
    status, _, _, calls = await run_middleware([(b"x-internal-key", b"")])
    assert (status, calls) == (401, 0)


@pytest.mark.parametrize("path", ["/health", "/internal/ai/health"])
async def test_health_is_not_checked(path):
    status, _, _, calls = await run_middleware([], path=path)
    assert (status, calls) == (204, 1)


@pytest.mark.parametrize("path", PATHS)
async def test_big_unauthenticated_body_is_401_not_413(path):
    async def chunks():
        for _ in range(4):
            yield b"x" * 2_300_000

    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post(path, content=chunks())

    assert response.status_code == 401
    assert response.json() == {"detail": "internal authentication required"}


async def test_big_authenticated_body_is_still_413():
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/v1/tokenize", content=b"x" * 4_600_000, headers=AUTH)
    assert response.status_code == 413
