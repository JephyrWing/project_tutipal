"""Kiwi morpheme tokens for the Spring BM25 index (docs/AI_WORKFLOW_CONTRACT.md 3.3, docs/PT-86_RAG_EVAL.md 34-35).

The rule is exactly the lecture-v4 eval tool (feature/rag-wiki-corpus-v2:tutipal_back/src/ragEval/tools/kiwi_tokens.py,
sha256 bcd8d53b...): Kiwi top-1 analysis with default options; keep NNG, NNP, NR, SL, SH, SN, XR and the stems of VV / VA
in dictionary form (stem + "다"); lowercase SL; drop STOPWORDS; keep single-character nouns. Documents and queries use
the same rule, so Spring must tokenize both through this endpoint. tests/fixtures/kiwi_tokens_golden.json holds the
eval tool's own output on fixed sentences.

- kiwipiepy and its model are pinned (requirements.txt) and their versions are checked once at startup, as the eval
  tool did; a mismatch, a missing package or a load failure leaves the app running and only /v1/tokenize answers 503.
- Kiwi is loaded once in lifespan. Analysis runs in worker threads (never on the event loop), at most
  TOKENIZE_CONCURRENCY requests at once; a request that waits longer than TOKENIZE_QUEUE_TIMEOUT_MS gets 503.
- Logs carry counts and ms only, never text or tokens.
"""
import asyncio
import logging
import time
from collections.abc import Awaitable, Callable, Iterable
from typing import Any

import anyio
from fastapi import HTTPException
from pydantic import ValidationError

from app.core.settings import TokenizeSettings, load_tokenize_settings
from app.models.tokenize import TokenizeRequest
from app.views.tokenize_view import TokenizeView

log = logging.getLogger(__name__)

KIWIPIEPY_VERSION = "0.25.1"
KIWIPIEPY_MODEL_VERSION = "0.25.0"
# r1 = the rule revision below. Spring stores it next to the tokens; any change to the rule or versions must change it.
TOKENIZER_ID = f"kiwi-{KIWIPIEPY_VERSION}-m{KIWIPIEPY_MODEL_VERSION}-r1"

NOUN_TAGS = ("NNG", "NNP", "NR", "SL", "SH", "SN", "XR")
STEM_TAGS = ("VV", "VA")
KEEP_TAGS = NOUN_TAGS + STEM_TAGS
STOPWORDS = (
    "것", "수", "등", "때", "경우", "중", "위",
    "하다", "되다", "있다", "없다", "같다", "보다", "주다",
)
_STOP = frozenset(STOPWORDS)

BAD_REQUEST_DETAIL = "invalid tokenize request"
UNAVAILABLE_DETAIL = "tokenize unavailable"


def base_tag(tag: str) -> str:
    """VV-R / VA-I -> VV / VA; other tags unchanged."""
    return tag.split("-", 1)[0]


def filter_morphs(morphs: Iterable[tuple[str, str]]) -> list[str]:
    """The token rule on (form, tag) pairs of one top-1 analysis, in order (duplicates kept for BM25 tf)."""
    out = []
    for form, tag in morphs:
        tag = base_tag(tag)
        if tag not in KEEP_TAGS or not form or not form.strip():
            continue
        if tag in STEM_TAGS:
            token = form + "다"
        elif tag == "SL":
            token = form.lower()
        else:
            token = form
        if token in _STOP:
            continue
        out.append(token)
    return out


def tokenize_text(kiwi: Any, text: str) -> list[str]:
    analyses = kiwi.analyze(text, top_n=1)
    if not analyses:
        return []
    return filter_morphs((t.form, t.tag) for t in analyses[0][0])


class KiwiTokenizer:
    """One Kiwi instance shared by the worker threads (Kiwi analysis is thread-safe)."""

    def __init__(self, kiwi: Any) -> None:
        self._kiwi = kiwi

    def tokenize(self, texts: list[str]) -> list[list[str]]:
        return [tokenize_text(self._kiwi, text) for text in texts]


class VersionMismatch(Exception):
    pass


def make_kiwi() -> Any:
    """Import and version check exactly as the eval tool's make_kiwi(), then the default Kiwi()."""
    import kiwipiepy
    import kiwipiepy_model

    if kiwipiepy.__version__ != KIWIPIEPY_VERSION or kiwipiepy_model.__version__ != KIWIPIEPY_MODEL_VERSION:
        raise VersionMismatch(f"kiwipiepy {kiwipiepy.__version__} / model {kiwipiepy_model.__version__}, "
                              f"pinned {KIWIPIEPY_VERSION} / {KIWIPIEPY_MODEL_VERSION}")
    return kiwipiepy.Kiwi()


_tokenizer: KiwiTokenizer | None = None
_gate: anyio.Semaphore | None = None
_gate_loop: asyncio.AbstractEventLoop | None = None
_gate_size = 0


def set_tokenizer(tokenizer: KiwiTokenizer | None) -> None:
    global _tokenizer
    _tokenizer = tokenizer


def get_tokenizer() -> KiwiTokenizer | None:
    return _tokenizer


def _gate_for_running_loop(size: int) -> anyio.Semaphore:
    # anyio.Semaphore is bound to the loop that first used it; tests create a new loop per test.
    global _gate, _gate_loop, _gate_size
    loop = asyncio.get_running_loop()
    if _gate is None or _gate_loop is not loop or _gate_size != size:
        _gate = anyio.Semaphore(size)
        _gate_loop = loop
        _gate_size = size
    return _gate


def load_tokenizer(settings: TokenizeSettings, factory: Callable[[], Any] = make_kiwi) -> KiwiTokenizer | None:
    """Once at startup. Off, missing package, wrong version or a failed load: None (the app still starts)."""
    if not settings.enabled:
        log.info("tokenize disabled")
        return None
    started = time.perf_counter()
    try:
        kiwi = factory()
        tokenizer = KiwiTokenizer(kiwi)
        # Kiwi finishes loading lazily on the first analysis (measured 4.6s); do it here, not in the first chat query
        # (Spring waits 1s on the chat path).
        tokenizer.tokenize(["형태소 분석 준비"])
    except VersionMismatch as error:
        log.error("tokenize refused: %s; /v1/tokenize returns 503", error)
        return None
    except ImportError:
        log.warning("tokenize unavailable: kiwipiepy not installed; /v1/tokenize returns 503")
        return None
    except Exception as error:  # noqa: BLE001 - any failure only turns this endpoint off
        log.warning("tokenize load failed: %s", type(error).__name__)
        return None
    log.info("tokenize ready: tokenizer=%s ms=%d", TOKENIZER_ID, (time.perf_counter() - started) * 1000)
    return tokenizer


async def startup() -> None:
    set_tokenizer(await anyio.to_thread.run_sync(load_tokenizer, load_tokenize_settings()))


def shutdown() -> None:
    set_tokenizer(None)


def parse_request(raw: bytes) -> TokenizeRequest:
    """400 (not 422) for any bad body: broken JSON or UTF-8, lone surrogates, missing/extra fields, wrong types,
    0 or more than 64 texts, a text over 4000 characters. The detail is fixed and never echoes the input."""
    try:
        return TokenizeRequest.model_validate_json(raw)
    except ValidationError:
        raise HTTPException(status_code=400, detail=BAD_REQUEST_DETAIL) from None


def _check_encodable(texts: list[str]) -> None:
    # A lone surrogate cannot be encoded as UTF-8 and Kiwi would fail on it; reject it as a bad body.
    for text in texts:
        try:
            text.encode("utf-8")
        except UnicodeEncodeError:
            raise HTTPException(status_code=400, detail=BAD_REQUEST_DETAIL) from None


async def tokenize(request: TokenizeRequest,
                   is_disconnected: Callable[[], Awaitable[bool]] | None = None) -> TokenizeView:
    settings = load_tokenize_settings()
    tokenizer = _tokenizer
    if not settings.enabled or tokenizer is None:
        raise HTTPException(status_code=503, detail=UNAVAILABLE_DETAIL)
    texts = list(request.texts)
    _check_encodable(texts)
    started = time.perf_counter()
    gate = _gate_for_running_loop(settings.concurrency)
    try:
        with anyio.fail_after(settings.queue_timeout_ms / 1000):
            await gate.acquire()
    except TimeoutError:
        log.warning("tokenize busy: queue wait over %d ms count=%d", settings.queue_timeout_ms, len(texts))
        raise HTTPException(status_code=503, detail="tokenize busy") from None
    try:
        if is_disconnected is not None and await is_disconnected():
            log.info("tokenize skipped: client disconnected count=%d", len(texts))
            raise HTTPException(status_code=503, detail=UNAVAILABLE_DETAIL)
        try:
            tokens = await anyio.to_thread.run_sync(tokenizer.tokenize, texts)
        except Exception as error:  # noqa: BLE001 - the message may quote the input; log the type only
            log.warning("tokenize failed: %s count=%d", type(error).__name__, len(texts))
            raise HTTPException(status_code=500, detail="tokenize failed") from None
    finally:
        gate.release()
    if len(tokens) != len(texts):
        log.warning("tokenize failed: result count mismatch count=%d", len(texts))
        raise HTTPException(status_code=500, detail="tokenize failed")
    log.info("tokenize count=%d tokens=%d ms=%d", len(texts), sum(len(t) for t in tokens),
             (time.perf_counter() - started) * 1000)
    return TokenizeView(tokenizer=TOKENIZER_ID, tokens=tokens)
