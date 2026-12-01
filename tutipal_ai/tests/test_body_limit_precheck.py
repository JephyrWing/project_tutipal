"""Rejected bodies must not be copied into the middleware buffer first."""
import json
import tracemalloc

import pytest

from app.core.body_limit import InferenceBodyLimit

pytestmark = pytest.mark.anyio


async def invoke(chunks, *, path="/v1/chat", expected_body=None):
    incoming = [{"type": "http.request", "body": chunk, "more_body": i < len(chunks) - 1}
                for i, chunk in enumerate(chunks)]
    sent = []
    reads = 0
    calls = 0

    async def receive():
        nonlocal reads
        message = incoming[reads]
        reads += 1
        return message

    async def send(message):
        sent.append(message)

    async def downstream(scope, receive, send):
        nonlocal calls
        calls += 1
        assert await receive() == {"type": "http.request", "body": expected_body, "more_body": False}
        await send({"type": "http.response.start", "status": 204, "headers": []})
        await send({"type": "http.response.body", "body": b""})

    tracemalloc.start()
    try:
        await InferenceBodyLimit(downstream)(
            {"type": "http", "path": path, "method": "POST", "headers": []}, receive, send)
        _, peak = tracemalloc.get_traced_memory()
    finally:
        tracemalloc.stop()
    status = next(message["status"] for message in sent if message["type"] == "http.response.start")
    if status == 413:
        assert json.loads(b"".join(message.get("body", b"") for message in sent)) == {
            "detail": "inference request too large"}
    return status, calls, reads, peak


@pytest.mark.parametrize("size", [4_500_001, 9_000_000])
async def test_rejected_single_chunk_does_not_allocate_a_body_copy(size):
    # The incoming chunk already exists outside tracing; only additional copies are checked.
    status, calls, reads, peak = await invoke([b"x" * size])
    assert (status, calls, reads) == (413, 0, 1)
    assert peak < 64_000


async def test_rejected_chunk_after_prefix_is_not_copied_or_followed_by_more_reads():
    status, calls, reads, peak = await invoke([b"prefix" * 100, b"x" * 9_000_000, b"unread"])
    assert (status, calls, reads) == (413, 0, 2)
    assert peak < 64_000


async def test_exact_default_limit_preserves_split_body():
    body = b"a" * 2_000_000 + b"b" * 2_500_000
    status, calls, reads, _ = await invoke([body[:2_000_000], body[2_000_000:]], expected_body=body)
    assert (status, calls, reads) == (204, 1, 2)


@pytest.mark.parametrize("size,status,calls", [(8192, 204, 1), (8193, 413, 0)])
async def test_focus_path_keeps_its_smaller_limit(size, status, calls):
    body = b"x" * size
    actual, actual_calls, reads, _ = await invoke([body], path="/v1/focus/predict/", expected_body=body)
    assert (actual, actual_calls, reads) == (status, calls, 1)
