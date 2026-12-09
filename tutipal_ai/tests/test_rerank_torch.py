"""PT-86 35: RERANK_BACKEND=torch (CUDA fp16 bge-reranker-v2-m3-ko) selection, batching and the no-CUDA path.

No torch, transformers or GPU is needed: the scorer gets fake tokenizer/model parts, and the CUDA check sees a fake
torch module. A missing CUDA must end in 503, never in a CPU run.
"""
import contextlib
import logging
import sys
import types

import httpx
import pytest

from app.core.settings import DEFAULT_TORCH_RERANK_MODEL, load_rerank_settings
from app.main import app
from app.services import rerank_service

pytestmark = pytest.mark.anyio
AUTH = {"X-Internal-Key": "pt26-test-key"}
BODY = {"query": "정렬", "documents": ["버블 정렬", "선택 정렬"]}


class FakeTensor:
    def __init__(self, values):
        self.values = list(values)

    def view(self, *shape):
        assert shape == (-1,)
        return self

    def float(self):
        return self

    def cpu(self):
        return self

    def tolist(self):
        return list(self.values)


class FakeEncoding(dict):
    def __init__(self, pairs, log):
        super().__init__(pairs=pairs)
        self._log = log

    def to(self, device):
        self._log.append(("to", device))
        return self


class FakeTokenizer:
    def __init__(self):
        self.calls = []
        self.devices = []

    def __call__(self, pairs, **kwargs):
        self.calls.append((pairs, kwargs))
        return FakeEncoding(pairs, self.devices)


class FakeModel:
    """logit = length of the document, so the restored order is easy to check."""

    def __init__(self, short_by=0):
        self.batches = []
        self._short_by = short_by

    def __call__(self, pairs):
        self.batches.append([document for _, document in pairs])
        values = [float(len(document)) for _, document in pairs]
        return types.SimpleNamespace(logits=FakeTensor(values[:len(values) - self._short_by]))


def make_scorer(batch_size=16, max_length=1024, model=None, events=None):
    events = [] if events is None else events
    tokenizer = FakeTokenizer()

    @contextlib.contextmanager
    def inference_mode():
        events.append("enter")
        yield
        events.append("exit")

    scorer = rerank_service.TorchCrossEncoder(
        tokenizer, model or FakeModel(), model_name=DEFAULT_TORCH_RERANK_MODEL, max_length=max_length,
        batch_size=batch_size, device="cuda", inference_mode=inference_mode,
        empty_cache=lambda: events.append("empty_cache"))
    return scorer, tokenizer, events


@pytest.fixture(autouse=True)
def rerank_env(monkeypatch):
    for name in ("RERANK_ENABLED", "RERANK_BACKEND", "RERANK_MODEL_DIR", "RERANK_MODEL_NAME", "RERANK_MAX_LENGTH",
                 "RERANK_THREADS", "RERANK_QUEUE_TIMEOUT_MS", "RERANK_TORCH_MODEL_DIR", "RERANK_TORCH_MODEL_NAME",
                 "RERANK_TORCH_MAX_LENGTH", "RERANK_TORCH_BATCH_SIZE"):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("RERANK_ENABLED", "true")
    rerank_service.set_scorer(None)
    yield
    rerank_service.set_scorer(None)


@pytest.fixture
def torch_model_dir(tmp_path, monkeypatch):
    for name in rerank_service.TORCH_REQUIRED_FILES:
        (tmp_path / name).write_text("{}", encoding="utf-8")
    monkeypatch.setenv("RERANK_BACKEND", "torch")
    monkeypatch.setenv("RERANK_TORCH_MODEL_DIR", str(tmp_path))
    return tmp_path


def fake_torch(cuda: bool) -> types.ModuleType:
    module = types.ModuleType("torch")
    module.cuda = types.SimpleNamespace(is_available=lambda: cuda, empty_cache=lambda: None)
    return module


async def post(body):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        return await client.post("/v1/rerank", json=body, headers=AUTH)


# ---- batching ----

def test_scores_come_back_in_request_order_across_batches():
    documents = [f"d{i}" + "x" * ((i * 7) % 23) for i in range(40)]
    scorer, tokenizer, events = make_scorer(batch_size=16)

    scores = scorer.score("질문", documents)

    assert scores == [float(len(document)) for document in documents]
    assert [len(pairs) for pairs, _ in tokenizer.calls] == [16, 16, 8]
    assert events[0] == "enter" and events[-2:] == ["exit", "empty_cache"]


def test_batches_are_sorted_by_length_and_use_eval_tokenizer_arguments():
    documents = ["a", "aaaa", "aa", "aaa"]
    model = FakeModel()
    scorer, tokenizer, _ = make_scorer(batch_size=2, max_length=1024, model=model)

    scorer.score("q", documents)

    assert model.batches == [["aaaa", "aaa"], ["aa", "a"]]
    for pairs, kwargs in tokenizer.calls:
        assert all(query == "q" for query, _ in pairs)
        assert kwargs == {"padding": True, "truncation": True, "max_length": 1024, "return_tensors": "pt"}
    assert tokenizer.devices == [("to", "cuda"), ("to", "cuda")]


@pytest.mark.parametrize("count,batch_size,expected", [(1, 16, [1]), (16, 16, [16]), (17, 16, [16, 1]),
                                                       (64, 16, [16, 16, 16, 16]), (40, 64, [40]), (5, 1, [1] * 5)])
def test_batch_sizes(count, batch_size, expected):
    model = FakeModel()
    scorer, _, _ = make_scorer(batch_size=batch_size, model=model)

    assert len(scorer.score("q", ["doc"] * count)) == count
    assert [len(batch) for batch in model.batches] == expected


def test_wrong_output_length_raises_and_still_frees_cache():
    scorer, _, events = make_scorer(model=FakeModel(short_by=1))

    with pytest.raises(ValueError):
        scorer.score("q", ["a", "b"])
    assert events[-1] == "empty_cache"


# ---- settings ----

def test_torch_settings_defaults_do_not_take_onnx_values(monkeypatch):
    monkeypatch.setenv("RERANK_BACKEND", "torch")
    # what the Docker image / compose already set for the ONNX backend
    monkeypatch.setenv("RERANK_MODEL_DIR", "/models/reranker")
    monkeypatch.setenv("RERANK_MODEL_NAME", "cross-encoder/mmarco-mMiniLMv2-L12-H384-v1")
    monkeypatch.setenv("RERANK_MAX_LENGTH", "256")

    settings = load_rerank_settings()

    assert settings.enabled and settings.backend == "torch"
    assert settings.model_dir == "/models/reranker-torch"
    assert settings.model_name == "dragonkue/bge-reranker-v2-m3-ko"
    assert (settings.max_length, settings.batch_size, settings.queue_timeout_ms) == (1024, 16, 1000)


def test_onnx_stays_the_default_backend():
    settings = load_rerank_settings()
    assert (settings.backend, settings.max_length) == ("onnx", 256)


@pytest.mark.parametrize("name,value", [("RERANK_BACKEND", "cpu"), ("RERANK_TORCH_BATCH_SIZE", "0"),
                                        ("RERANK_TORCH_BATCH_SIZE", "65"), ("RERANK_TORCH_MAX_LENGTH", "x")])
def test_bad_torch_settings_disable_rerank(monkeypatch, caplog, name, value):
    monkeypatch.setenv("RERANK_BACKEND", "torch")
    monkeypatch.setenv(name, value)
    caplog.set_level(logging.WARNING)

    assert load_rerank_settings().enabled is False
    assert name in caplog.text


# ---- selection and the CUDA-missing path ----

async def test_torch_backend_uses_the_torch_loader(monkeypatch, torch_model_dir):
    seen = []

    def loader(settings):
        seen.append(settings)
        scorer, _, _ = make_scorer(batch_size=settings.batch_size, max_length=settings.max_length)
        return scorer

    monkeypatch.setattr(rerank_service, "torch_loader", loader)
    async with app.router.lifespan_context(app):
        response = await post(BODY)

    assert [s.model_dir for s in seen] == [str(torch_model_dir)]
    assert response.status_code == 200
    assert response.json() == {"model": "dragonkue/bge-reranker-v2-m3-ko", "scores": [5.0, 5.0]}


async def test_onnx_backend_never_calls_the_torch_loader(monkeypatch, tmp_path):
    monkeypatch.setenv("RERANK_MODEL_DIR", str(tmp_path))  # no ONNX files -> 503

    def loader(settings):
        raise AssertionError("torch loader must not run for the onnx backend")

    monkeypatch.setattr(rerank_service, "torch_loader", loader)
    async with app.router.lifespan_context(app):
        assert (await post(BODY)).status_code == 503


async def test_no_cuda_is_503_and_never_loads_the_model(monkeypatch, caplog, torch_model_dir):
    monkeypatch.setitem(sys.modules, "torch", fake_torch(cuda=False))
    # transformers must not even be imported when CUDA is missing
    monkeypatch.setitem(sys.modules, "transformers", None)
    caplog.set_level(logging.INFO)

    async with app.router.lifespan_context(app):
        assert rerank_service.get_scorer() is None
        response = await post(BODY)

    assert response.status_code == 503
    assert "CUDA unavailable" in caplog.text


def test_load_torch_cross_encoder_raises_without_cuda(monkeypatch, torch_model_dir):
    monkeypatch.setitem(sys.modules, "torch", fake_torch(cuda=False))

    with pytest.raises(rerank_service.CudaUnavailable):
        rerank_service.load_torch_cross_encoder(load_rerank_settings())


async def test_image_without_torch_is_503(monkeypatch, caplog, torch_model_dir):
    monkeypatch.setitem(sys.modules, "torch", None)  # import torch -> ImportError
    caplog.set_level(logging.WARNING)

    async with app.router.lifespan_context(app):
        assert (await post(BODY)).status_code == 503
    assert "not installed" in caplog.text


async def test_missing_torch_model_files_are_503(monkeypatch, tmp_path):
    monkeypatch.setenv("RERANK_BACKEND", "torch")
    monkeypatch.setenv("RERANK_TORCH_MODEL_DIR", str(tmp_path / "missing"))

    def loader(settings):
        raise AssertionError("must not load without model files")

    monkeypatch.setattr(rerank_service, "torch_loader", loader)
    async with app.router.lifespan_context(app):
        assert (await post(BODY)).status_code == 503


async def test_torch_load_failure_is_503(monkeypatch, caplog, torch_model_dir):
    def loader(settings):
        raise RuntimeError("CUDA out of memory PRIVATE")

    monkeypatch.setattr(rerank_service, "torch_loader", loader)
    caplog.set_level(logging.WARNING)
    async with app.router.lifespan_context(app):
        assert (await post(BODY)).status_code == 503
    assert "RuntimeError" in caplog.text and "PRIVATE" not in caplog.text


async def test_cuda_error_during_scoring_is_500(monkeypatch):
    class OomModel(FakeModel):
        def __call__(self, pairs):
            raise RuntimeError("CUDA out of memory")

    scorer, _, events = make_scorer(model=OomModel())
    rerank_service.set_scorer(scorer)

    assert (await post(BODY)).status_code == 500
    assert events[-1] == "empty_cache"
