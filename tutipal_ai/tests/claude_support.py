"""Claude (anthropic SDK) wire helpers for tests. Plain module (not collected).

The real SDK runs; only httpx2's transport is replaced (conftest blocks it by default), so no network is used.
"""
import asyncio
import json

import httpx2


def sse(*events: dict) -> bytes:
    return "".join(f"event: {event['type']}\ndata: {json.dumps(event, ensure_ascii=False)}\n\n" for event in events).encode()


def message_start(model: str = "claude-haiku-5-5") -> dict:
    return {"type": "message_start", "message": {
        "id": "msg_test", "type": "message", "role": "assistant", "model": model, "content": [],
        "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": 1, "output_tokens": 1}}}


def text_events(*texts: str, index: int = 0) -> list[dict]:
    events = [{"type": "content_block_start", "index": index, "content_block": {"type": "text", "text": ""}}]
    events += [{"type": "content_block_delta", "index": index, "delta": {"type": "text_delta", "text": text}}
               for text in texts]
    return events + [{"type": "content_block_stop", "index": index}]


def thinking_events(index: int = 0) -> list[dict]:
    return [{"type": "content_block_start", "index": index,
             "content_block": {"type": "thinking", "thinking": "", "signature": ""}},
            {"type": "content_block_delta", "index": index, "delta": {"type": "thinking_delta", "thinking": "SECRET-THOUGHT"}},
            {"type": "content_block_delta", "index": index, "delta": {"type": "signature_delta", "signature": "sig"}},
            {"type": "content_block_stop", "index": index}]


def message_end(stop_reason: str = "end_turn") -> list[dict]:
    return [{"type": "message_delta", "delta": {"stop_reason": stop_reason, "stop_sequence": None},
             "usage": {"output_tokens": 5}},
            {"type": "message_stop"}]


def reply(*texts: str, stop_reason: str = "end_turn", thinking: bool = False) -> httpx2.Response:
    """A complete streamed Messages API answer."""
    events = [message_start()]
    if thinking:
        events += thinking_events(0)
    events += text_events(*texts, index=1 if thinking else 0)
    events += message_end(stop_reason)
    return httpx2.Response(200, headers={"content-type": "text/event-stream"}, content=sse(*events))


def pending_response(opened, closed, first_text: str | None = None) -> httpx2.Response:
    """A Claude stream that sends at most one text delta and then waits forever (for disconnect tests)."""
    class PendingStream(httpx2.AsyncByteStream):
        async def __aiter__(self):
            opened.set()
            if first_text is not None:
                yield sse(message_start(), *text_events(first_text)[:2])
            await asyncio.Event().wait()

        async def aclose(self):
            closed.set()

    return httpx2.Response(200, headers={"content-type": "text/event-stream"}, stream=PendingStream())


def install(monkeypatch, respond) -> list[httpx2.Request]:
    """Route every anthropic SDK request to respond(request) -> httpx2.Response; returns the captured requests."""
    requests = []

    async def handle(self, request):
        await request.aread()
        requests.append(request)
        return respond(request)

    monkeypatch.setattr(httpx2.AsyncHTTPTransport, "handle_async_request", handle)
    return requests
