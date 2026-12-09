"""PT-86: Spring이 넘긴 검색 후보를 cross-encoder로 점수화한다 (요청 단위, 무상태).

- 모델은 앱 시작(lifespan) 때 한 번 읽는다. 모델이 없거나 RERANK_ENABLED가 true가 아니면 앱은 뜨고 /v1/rerank만 503.
- RERANK_BACKEND: onnx(기본, CPU ONNX) 또는 torch(CUDA fp16 transformers, docs/PT-86_RAG_EVAL.md 35 채택 모델).
  torch는 CUDA가 없으면 CPU로 돌리지 않고 503이다 (568M 모델을 몰래 CPU에서 돌리지 않음).
- onnxruntime·tokenizers·numpy·torch·transformers는 실제 모델을 읽을 때만 import한다 (테스트·모델 없는 환경에서 앱이 떠야 함).
- 추론은 이벤트 루프 밖 스레드에서, 한 번에 하나씩(Semaphore 1) 실행한다.
- 로그에는 모델 이름·후보 수·소요 ms·예외 종류만 남긴다. 질문과 조각 원문은 남기지 않는다.
"""
import asyncio
import logging
import math
import time
from collections.abc import Awaitable, Callable
from contextlib import AbstractContextManager as ContextManager
from pathlib import Path
from typing import Protocol

import anyio
from fastapi import HTTPException

from app.core.settings import RerankSettings, load_rerank_settings
from app.models.rerank import RerankRequest
from app.views.rerank_view import RerankView

log = logging.getLogger(__name__)

MODEL_FILE = "model.onnx"
TOKENIZER_FILE = "tokenizer.json"


class RerankScorer(Protocol):
    """(질문, 조각) 쌍마다 관련도 점수. 동기 함수이며 워커 스레드에서 호출된다."""

    model_name: str

    def score(self, query: str, documents: list[str]) -> list[float]: ...


_scorer: RerankScorer | None = None
# anyio.Semaphore는 처음 쓴 이벤트 루프에 묶인다. 운영에서는 루프가 하나지만 테스트는 루프를 새로 만들므로 루프마다 만든다.
_gate: anyio.Semaphore | None = None
_gate_loop: asyncio.AbstractEventLoop | None = None


def set_scorer(scorer: RerankScorer | None) -> None:
    global _scorer
    _scorer = scorer


def get_scorer() -> RerankScorer | None:
    return _scorer


def _gate_for_running_loop() -> anyio.Semaphore:
    global _gate, _gate_loop
    loop = asyncio.get_running_loop()
    if _gate is None or _gate_loop is not loop:
        _gate = anyio.Semaphore(1)
        _gate_loop = loop
    return _gate


class OnnxCrossEncoder:
    """ONNX cross-encoder (예: cross-encoder/mmarco-mMiniLMv2-L12-H384-v1 양자화본). 출력 logit 하나를 점수로 쓴다."""

    def __init__(self, model_dir: Path, model_name: str, max_length: int, threads: int) -> None:
        import numpy as np
        import onnxruntime as ort
        from tokenizers import Tokenizer

        options = ort.SessionOptions()
        options.intra_op_num_threads = threads
        options.inter_op_num_threads = 1
        options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        # 2 vCPU(t3.large) 를 Spring·DB와 같이 쓰므로 연산 사이 대기 중 스핀으로 CPU를 태우지 않는다.
        options.add_session_config_entry("session.intra_op.allow_spinning", "0")
        self._np = np
        self._session = ort.InferenceSession(
            str(model_dir / MODEL_FILE), sess_options=options, providers=["CPUExecutionProvider"])
        self._inputs = {item.name for item in self._session.get_inputs()}
        tokenizer = Tokenizer.from_file(str(model_dir / TOKENIZER_FILE))
        # (질문, 조각) 쌍을 함께 잘라 max_length 토큰 안에 넣는다 (긴 쪽부터 자름).
        tokenizer.enable_truncation(max_length=max_length)
        if tokenizer.padding is None:
            pad_token = next((t for t in ("<pad>", "[PAD]") if tokenizer.token_to_id(t) is not None), None)
            if pad_token is None:
                raise ValueError("tokenizer has no pad token")
            tokenizer.enable_padding(pad_id=tokenizer.token_to_id(pad_token), pad_token=pad_token)
        self._tokenizer = tokenizer
        self.model_name = model_name

    def score(self, query: str, documents: list[str]) -> list[float]:
        np = self._np
        encodings = self._tokenizer.encode_batch([(query, document) for document in documents])
        feed = {
            "input_ids": np.array([e.ids for e in encodings], dtype=np.int64),
            "attention_mask": np.array([e.attention_mask for e in encodings], dtype=np.int64),
        }
        if "token_type_ids" in self._inputs:
            feed["token_type_ids"] = np.array([e.type_ids for e in encodings], dtype=np.int64)
        logits = np.asarray(self._session.run(None, feed)[0], dtype=np.float32)
        # 출력이 [n, 1] 또는 [n] 인 모델만 받는다. 순서만 쓰므로 sigmoid는 하지 않는다.
        if logits.ndim == 2 and logits.shape[1] == 1:
            logits = logits[:, 0]
        if logits.ndim != 1 or logits.shape[0] != len(documents):
            raise ValueError("unexpected reranker output shape")
        return [float(value) for value in logits]


TORCH_REQUIRED_FILES = ("config.json", "model.safetensors", "tokenizer.json")


class TorchCrossEncoder:
    """CUDA fp16 transformers cross-encoder (dragonkue/bge-reranker-v2-m3-ko, docs/PT-86_RAG_EVAL.md 35).

    Same scoring as the eval server bge_rerank_server.py: tokenizer([[query, doc], ...], padding=True, truncation=True,
    max_length) -> model(**enc).logits.view(-1) as float. Pairs are sorted by length and scored batch_size at a time
    (less padding, bounded activation memory), then put back in request order. After each request the CUDA cache is
    released so the GPU memory left for Ollama stays the weights plus nothing.

    Built by load_torch_cross_encoder(); tests pass fake tokenizer/model/torch parts directly.
    """

    def __init__(self, tokenizer, model, *, model_name: str, max_length: int, batch_size: int, device: str,
                 inference_mode: Callable[[], ContextManager], empty_cache: Callable[[], None]) -> None:
        self._tokenizer = tokenizer
        self._model = model
        self._max_length = max_length
        self._batch_size = batch_size
        self._device = device
        self._inference_mode = inference_mode
        self._empty_cache = empty_cache
        self.model_name = model_name

    def _forward(self, query: str, documents: list[str]) -> list[float]:
        encoded = self._tokenizer([[query, document] for document in documents], padding=True, truncation=True,
                                  max_length=self._max_length, return_tensors="pt").to(self._device)
        return [float(value) for value in self._model(**encoded).logits.view(-1).float().cpu().tolist()]

    def score(self, query: str, documents: list[str]) -> list[float]:
        order = sorted(range(len(documents)), key=lambda index: len(documents[index]), reverse=True)
        scores: list[float | None] = [None] * len(documents)
        try:
            with self._inference_mode():
                for start in range(0, len(order), self._batch_size):
                    batch = order[start:start + self._batch_size]
                    values = self._forward(query, [documents[index] for index in batch])
                    if len(values) != len(batch):
                        raise ValueError("unexpected reranker output shape")
                    for index, value in zip(batch, values):
                        scores[index] = value
        finally:
            self._empty_cache()
        return [float(value) for value in scores]


class CudaUnavailable(Exception):
    pass


def load_torch_cross_encoder(settings: RerankSettings) -> TorchCrossEncoder:
    """Imports torch/transformers only here. Never falls back to CPU: no CUDA -> CudaUnavailable (then 503)."""
    import torch

    if not torch.cuda.is_available():
        raise CudaUnavailable()
    from transformers import AutoModelForSequenceClassification, AutoTokenizer

    model_dir = str(settings.model_dir)
    # local files only (no hub access at runtime), safetensors only (no pickle), no remote code
    tokenizer = AutoTokenizer.from_pretrained(model_dir, local_files_only=True)
    model = AutoModelForSequenceClassification.from_pretrained(
        model_dir, dtype=torch.float16, local_files_only=True, use_safetensors=True, trust_remote_code=False)
    model = model.to("cuda").eval()
    scorer = TorchCrossEncoder(tokenizer, model, model_name=settings.model_name, max_length=settings.max_length,
                               batch_size=settings.batch_size, device="cuda", inference_mode=torch.inference_mode,
                               empty_cache=torch.cuda.empty_cache)
    # warm-up with one full batch of ~400-token pairs: CUDA context, cuBLAS and the kernels for real shapes are set up
    # here, not in the first request (measured: the first 40-document request took 3.9s without it; Spring waits 3s)
    scorer.score("warm up", ["warm up " * 128] * settings.batch_size)
    return scorer


def _load_onnx(settings: RerankSettings) -> RerankScorer | None:
    model_dir = Path(settings.model_dir)
    if not (model_dir / MODEL_FILE).is_file() or not (model_dir / TOKENIZER_FILE).is_file():
        log.warning("rerank model missing; /v1/rerank returns 503")
        return None
    return OnnxCrossEncoder(model_dir, settings.model_name, settings.max_length, settings.threads)


def _load_torch(settings: RerankSettings) -> RerankScorer | None:
    model_dir = Path(settings.model_dir)
    if not all((model_dir / name).is_file() for name in TORCH_REQUIRED_FILES):
        log.warning("rerank torch model missing; /v1/rerank returns 503")
        return None
    try:
        return torch_loader(settings)
    except CudaUnavailable:
        log.warning("rerank torch backend: CUDA unavailable; /v1/rerank returns 503 (no CPU fallback)")
        return None
    except ImportError:
        log.warning("rerank torch backend: torch/transformers not installed (image built without "
                    "WITH_RERANKER_GPU); /v1/rerank returns 503")
        return None


# replaced in tests by a fake loader
torch_loader: Callable[[RerankSettings], RerankScorer] = load_torch_cross_encoder


def load_scorer(settings: RerankSettings) -> RerankScorer | None:
    """시작할 때 한 번. 꺼져 있거나 모델 파일이 없거나 읽기에 실패하면 None (앱은 계속 뜬다)."""
    if not settings.enabled:
        log.info("rerank disabled")
        return None
    started = time.perf_counter()
    try:
        scorer = _load_torch(settings) if settings.backend == "torch" else _load_onnx(settings)
    except Exception as error:  # noqa: BLE001 - 어떤 실패든 재순위화만 끄고 앱은 계속 뜬다
        log.warning("rerank model load failed: backend=%s %s", settings.backend, type(error).__name__)
        return None
    if scorer is None:
        return None
    log.info("rerank model loaded: backend=%s model=%s ms=%d", settings.backend, settings.model_name,
             (time.perf_counter() - started) * 1000)
    return scorer


async def startup() -> None:
    set_scorer(await anyio.to_thread.run_sync(load_scorer, load_rerank_settings()))


def shutdown() -> None:
    set_scorer(None)


def _unavailable() -> HTTPException:
    return HTTPException(status_code=503, detail="rerank unavailable")


async def rerank(request: RerankRequest,
                 is_disconnected: Callable[[], Awaitable[bool]] | None = None) -> RerankView:
    settings = load_rerank_settings()
    if not settings.enabled:
        raise _unavailable()
    scorer = _scorer
    if scorer is None:
        raise _unavailable()
    documents = list(request.documents)
    started = time.perf_counter()
    gate = _gate_for_running_loop()
    # 앞 요청을 기다리는 시간을 묶는다. Spring은 2s 뒤 포기하고 코사인으로 돌아가므로 그 뒤의 추론은 CPU 낭비다.
    try:
        with anyio.fail_after(settings.queue_timeout_ms / 1000):
            await gate.acquire()
    except TimeoutError:
        log.warning("rerank busy: queue wait over %d ms count=%d", settings.queue_timeout_ms, len(documents))
        raise HTTPException(status_code=503, detail="rerank busy") from None
    try:
        if is_disconnected is not None and await is_disconnected():
            log.info("rerank skipped: client disconnected count=%d", len(documents))
            raise HTTPException(status_code=503, detail="rerank unavailable")
        try:
            raw = await anyio.to_thread.run_sync(scorer.score, request.query, documents)
            scores = [float(value) for value in raw]
        except Exception as error:  # noqa: BLE001 - 예외 메시지에 입력이 들어 있을 수 있어 종류만 남긴다
            log.warning("rerank failed: %s", type(error).__name__)
            raise HTTPException(status_code=500, detail="rerank failed") from None
    finally:
        gate.release()
    if len(scores) != len(documents) or not all(math.isfinite(value) for value in scores):
        log.warning("rerank failed: invalid scores count=%d", len(documents))
        raise HTTPException(status_code=500, detail="rerank failed")
    log.info("rerank model=%s count=%d ms=%d", scorer.model_name, len(documents),
             (time.perf_counter() - started) * 1000)
    return RerankView(model=scorer.model_name, scores=scores)
