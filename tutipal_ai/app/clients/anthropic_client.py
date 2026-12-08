"""Anthropic Claude Messages API(공식 SDK 스트리밍)를 기존 내부 채팅 응답 형식으로 바꾼다.

채팅 대체 전용이다. 주관식 채점(purpose="grade")은 여기로 오지 않고, 임베딩은 openai_client에 남는다.
"""

import asyncio
import base64
import binascii
from collections.abc import AsyncIterator

import anthropic
import httpx2

from app.clients.ollama_client import ModelUnavailable
from app.core.settings import ModelSettings

JSON_INSTRUCTION = "Return one valid JSON object only."
# 정책 거절(refusal) 때 서버가 같은 요청을 거절 분류별 권장 모델로 다시 돌린다.
# 이 기능이 있는 모델에만 보낸다(Claude Haiku 5.5에는 서버 측 대체가 없어 보내지 않는다).
FALLBACK_BETA = "server-side-fallback-2026-07-01"
SERVER_FALLBACK_MODELS = {"claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5"}
OUTPUT_LIMIT = 1_000_000
MAX_RETRIES = 2
COMPLETE_STOP_REASONS = {"end_turn", "stop_sequence"}


def _image(image: str) -> dict:
    try:
        raw = base64.b64decode(image, validate=True)
    except (ValueError, binascii.Error) as error:
        raise ModelUnavailable("invalid image") from error
    media_type = "image/png" if raw.startswith(b"\x89PNG") else "image/jpeg"
    return {"type": "image", "source": {"type": "base64", "media_type": media_type, "data": image}}


def _request(messages: list[dict], json_mode: bool) -> tuple[str, list[dict]]:
    """system 메시지는 최상위 system으로, 나머지는 Claude 메시지로 옮긴다. assistant prefill은 만들지 않는다."""
    system, result = [], []
    for message in messages:
        if message["role"] == "system":
            if message["content"]:
                system.append(message["content"])
            continue
        images = message.get("images") or []
        if images:
            content = [_image(image) for image in images]
            if message["content"]:
                content.append({"type": "text", "text": message["content"]})
        else:
            content = message["content"]
        result.append({"role": message["role"], "content": content})
    if json_mode:
        system.append(JSON_INSTRUCTION)
    return "\n".join(system), result


def _client(settings: ModelSettings) -> anthropic.AsyncAnthropic:
    # 프록시 환경변수를 따르지 않고(trust_env=False), SDK 트레이스로 입력·답변이 나가지 않게 끈다.
    return anthropic.AsyncAnthropic(
        api_key=settings.anthropic_api_key,
        max_retries=MAX_RETRIES,
        timeout=anthropic.Timeout(300.0, connect=5.0),
        http_client=anthropic.DefaultAsyncHttpxClient(trust_env=False),
        open_telemetry=False,
    )


async def chat_stream(settings: ModelSettings, messages: list[dict], json_mode: bool) -> AsyncIterator[str]:
    if not settings.anthropic_api_key:
        raise ModelUnavailable("Claude key not configured")
    system, claude_messages = _request(messages, json_mode)
    params = {"model": settings.anthropic_model, "max_tokens": settings.anthropic_max_tokens,
              "messages": claude_messages}
    if settings.anthropic_model in SERVER_FALLBACK_MODELS:
        params.update(betas=[FALLBACK_BETA], fallbacks="default")
    if system:
        params["system"] = system
    output_size = 0
    started = stopped = False
    stop_reason = None
    try:
        async with asyncio.timeout(300), _client(settings) as client:
            # 원시 이벤트 스트림: 깨진 스트림도 SDK 누적기(assert) 대신 아래 완료 검사로 거절한다.
            # thinking은 보내지 않는다(현재 Claude 모델은 생략하면 adaptive). 생각 블록은 답변으로 내보내지 않는다.
            async with await client.beta.messages.create(**params, stream=True) as stream:
                async for event in stream:
                    if event.type == "message_start":
                        started = True
                    elif event.type == "message_delta":
                        stop_reason = event.delta.stop_reason
                    elif event.type == "message_stop":
                        stopped = True
                    elif event.type == "content_block_delta" and event.delta.type == "text_delta":
                        output_size += len(event.delta.text)
                        if output_size > OUTPUT_LIMIT:
                            raise ModelUnavailable("Claude response too large")
                        if event.delta.text:
                            yield event.delta.text
    except (anthropic.AnthropicError, httpx2.HTTPError) as error:
        # 오류 본문·키는 예외 메시지로 옮기지 않는다.
        raise ModelUnavailable(f"Claude unavailable: {type(error).__name__}") from None
    # 거절(refusal)·잘림(max_tokens 등)·완료 전 종료는 답변으로 믿지 않는다.
    if stop_reason == "refusal":
        raise ModelUnavailable("Claude refusal")
    if not (started and stopped and stop_reason in COMPLETE_STOP_REASONS):
        raise ModelUnavailable("Claude incomplete output")
