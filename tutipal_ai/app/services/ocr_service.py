"""Material page OCR with the local vision model (docs/AI_WORKFLOW_CONTRACT.md 3.2, docs/RAG_PDF_PREPROCESS_FINDINGS.md 6).

- Ollama only. There is no cloud fallback (MODEL_PROVIDER=cloud/openai -> 503): lecture slides must not leave the AI node.
- Same model as chat by default (OCR_MODEL, else MODEL_NAME) and no num_ctx, so Ollama never reloads the shared model.
  Spring renders pages 1400 px wide, which keeps a qwen3.5 image near 1.1-1.5k tokens inside the default context.
- think off, greedy, an output cap and a repeat penalty: a 4B vision model can otherwise loop on one line for hundreds
  of lines. Any run of identical lines left over is collapsed here.
- One page at a time (Semaphore 1): OCR shares the GPU with chat and embeddings.
- The image and the text are never logged.
"""
import asyncio
import logging

import anyio
import httpx
from fastapi import HTTPException

from app.clients import ollama_client
from app.clients.ollama_client import ModelUnavailable
from app.core.settings import load_model_settings, load_ocr_settings
from app.models.ocr import OcrRequest

log = logging.getLogger(__name__)

PROMPT = ("이 슬라이드 이미지에 보이는 글자를 위에서 아래로 빠짐없이 그대로 옮겨 적어라. "
          "코드는 줄바꿈을 지켜 그대로 적는다. 설명·요약·번역을 덧붙이지 말고 보이는 글자만 출력한다.")
# Identical consecutive lines kept at most this many times (a real slide rarely repeats a line).
MAX_SAME_LINE = 2
# Spring stores page text in material chunks; keep one page well under the chunk pipeline's comfort zone.
MAX_TEXT_CHARS = 8000

_gate: anyio.Semaphore | None = None
_gate_loop: object | None = None


def _gate_for_running_loop() -> anyio.Semaphore:
    # anyio.Semaphore is bound to the loop that first used it; tests create new loops, so make one per loop.
    global _gate, _gate_loop
    loop = asyncio.get_running_loop()
    if _gate is None or _gate_loop is not loop:
        _gate = anyio.Semaphore(1)
        _gate_loop = loop
    return _gate


def clean_text(text: str) -> tuple[str, bool]:
    """Collapses runs of identical lines, trims blank edges, caps the length. Returns (text, truncated)."""
    out: list[str] = []
    run = 0
    for line in text.replace("\r\n", "\n").split("\n"):
        line = line.rstrip()
        if out and line == out[-1] and line:
            run += 1
            if run >= MAX_SAME_LINE:
                continue
        else:
            run = 0
        out.append(line)
    cleaned = "\n".join(out).strip()
    if len(cleaned) > MAX_TEXT_CHARS:
        return cleaned[:MAX_TEXT_CHARS], True
    return cleaned, False


def _unavailable() -> HTTPException:
    return HTTPException(status_code=503, detail="ocr unavailable")


async def ocr(request: OcrRequest) -> dict:
    settings = load_model_settings()
    ocr_settings = load_ocr_settings()
    if settings.provider == "cloud":
        raise _unavailable()
    model = ocr_settings.model or settings.name
    options = {"temperature": 0, "num_predict": ocr_settings.num_predict, "repeat_penalty": 1.15}
    gate = _gate_for_running_loop()
    try:
        with anyio.fail_after(ocr_settings.queue_timeout_seconds):
            await gate.acquire()
    except TimeoutError:
        log.warning("ocr busy: queue wait over %d s", ocr_settings.queue_timeout_seconds)
        raise HTTPException(status_code=503, detail="ocr busy") from None
    try:
        async with asyncio.timeout(ocr_settings.timeout_seconds):
            raw, cut_off = await ollama_client.vision_once(settings, model, PROMPT, request.image, options)
    except (ModelUnavailable, httpx.HTTPError, TimeoutError) as error:
        log.warning("ocr unavailable: %s", type(error).__name__)
        raise _unavailable() from error
    finally:
        gate.release()
    text, truncated = clean_text(raw)
    return {"model": f"ollama:{model}", "text": text, "truncated": truncated or cut_off}
