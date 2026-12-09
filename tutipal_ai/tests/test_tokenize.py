"""PT-86 35: POST /v1/tokenize = the lecture-v4 eval tokenizer behind the internal key (docs/AI_WORKFLOW_CONTRACT.md 3.3).

The golden fixture is the eval tool's own output (feature/rag-wiki-corpus-v2:tutipal_back/src/ragEval/tools/kiwi_tokens.py,
sha256 bcd8d53b...) on synthetic sentences; the real Kiwi (pinned in requirements.lock.txt) must reproduce it exactly.
Other tests inject a fake tokenizer through tokenize_service.set_tokenizer().
"""
import asyncio
import json
import logging
import threading
import time
from pathlib import Path

import httpx
import pytest

from app.core.settings import load_tokenize_settings
from app.main import app
from app.services import tokenize_service

pytestmark = pytest.mark.anyio
AUTH = {"X-Internal-Key": "pt26-test-key"}
PRIVATE = "PRIVATE-TEXT 버블 정렬은 인접한 원소를 비교한다"
GOLDEN = json.loads((Path(__file__).parent / "fixtures" / "kiwi_tokens_golden.json").read_text(encoding="utf-8"))
EVAL_TOOL_SHA256 = "bcd8d53bfbfe419df90c0300119e2eeb950725e759d284c553e2bee4a70cf72d"


class FakeTokenizer:
    def __init__(self, delay: float = 0.0, error: Exception | None = None, result=None) -> None:
        self.calls = []
        self.threads = []
        self.active = 0
        self.max_active = 0
        self._lock = threading.Lock()
        self._delay = delay
        self._error = error
        self._result = result

    def tokenize(self, texts):
        with self._lock:
            self.active += 1
            self.max_active = max(self.max_active, self.active)
        try:
            self.calls.append(list(texts))
            self.threads.append(threading.get_ident())
            if self._delay:
                time.sleep(self._delay)
            if self._error is not None:
                raise self._error
            if self._result is not None:
                return self._result
            return [text.split() for text in texts]
        finally:
            with self._lock:
                self.active -= 1


@pytest.fixture(autouse=True)
def tokenize_env(monkeypatch):
    for name in ("TOKENIZE_ENABLED", "TOKENIZE_CONCURRENCY", "TOKENIZE_QUEUE_TIMEOUT_MS"):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("TOKENIZE_ENABLED", "true")
    tokenize_service.set_tokenizer(None)
    yield
    tokenize_service.set_tokenizer(None)


@pytest.fixture
def fake():
    tokenizer = FakeTokenizer()
    tokenize_service.set_tokenizer(tokenizer)
    return tokenizer


@pytest.fixture(scope="module")
def kiwi():
    return tokenize_service.make_kiwi()


async def post(body, headers=AUTH, raw: bytes | None = None):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        if raw is not None:
            return await client.post("/v1/tokenize", content=raw,
                                     headers={**headers, "Content-Type": "application/json"})
        return await client.post("/v1/tokenize", json=body, headers=headers)


# ---- the rule = the eval tool ----

def test_golden_fixture_comes_from_the_registered_eval_tool():
    assert GOLDEN["tool_sha256"] == EVAL_TOOL_SHA256
    assert (GOLDEN["kiwipiepy"], GOLDEN["kiwipiepy_model"]) == (tokenize_service.KIWIPIEPY_VERSION,
                                                                tokenize_service.KIWIPIEPY_MODEL_VERSION)


def test_rule_constants_match_the_eval_tool():
    assert list(tokenize_service.KEEP_TAGS) == GOLDEN["tags"]
    assert list(tokenize_service.STEM_TAGS) == GOLDEN["stem_tags"]
    assert list(tokenize_service.STOPWORDS) == GOLDEN["stopwords"]


def test_tokenizer_id_names_the_versions_and_rule_revision():
    assert tokenize_service.TOKENIZER_ID == "kiwi-0.25.1-m0.25.0-r1"


@pytest.mark.parametrize("case", GOLDEN["cases"], ids=[case["id"] for case in GOLDEN["cases"]])
def test_real_kiwi_matches_eval_tool_output(kiwi, case):
    assert tokenize_service.tokenize_text(kiwi, case["text"]) == case["tokens"]


async def test_endpoint_returns_eval_tool_tokens_in_order(monkeypatch):
    tokenize_service.set_tokenizer(tokenize_service.load_tokenizer(load_tokenize_settings()))
    cases = GOLDEN["cases"]
    response = await post({"texts": [case["text"] for case in cases]})

    assert response.status_code == 200
    assert response.json() == {"tokenizer": "kiwi-0.25.1-m0.25.0-r1", "tokens": [case["tokens"] for case in cases]}


@pytest.mark.parametrize("morphs,expected", [
    ([("걷", "VV-R"), ("어서", "EC")], ["걷다"]),
    ([("춥", "VA-I"), ("어서", "EC")], ["춥다"]),
    ([("Python", "SL"), ("의", "JKG")], ["python"]),
    ([("것", "NNG"), ("수", "NNB"), ("하", "VV"), ("있", "VA")], []),
    ([("큐", "NNG"), ("힙", "NNG")], ["큐", "힙"]),
    ([("깨끗", "XR"), ("하", "XSA"), ("다", "EF")], ["깨끗"]),
    ([("3", "SN"), ("漢字", "SH"), ("https://a.b", "W_URL"), (".", "SF")], ["3", "漢字"]),
    ([(" ", "NNG"), ("", "NNP")], []),
    ([("정렬", "NNG"), ("정렬", "NNG")], ["정렬", "정렬"]),
])
def test_filter_rule_on_tagged_morphs(morphs, expected):
    assert tokenize_service.filter_morphs(morphs) == expected


# ---- contract ----

async def test_same_order_and_length_as_texts(fake):
    texts = ["a b", "", "c", "d e f"]
    response = await post({"texts": texts})

    assert response.status_code == 200
    assert response.json() == {"tokenizer": tokenize_service.TOKENIZER_ID, "tokens": [["a", "b"], [], ["c"],
                                                                                     ["d", "e", "f"]]}
    assert fake.calls == [texts]


async def test_upper_bounds_are_inclusive(fake):
    response = await post({"texts": ["가" * 4000] * 64})

    assert response.status_code == 200
    assert len(response.json()["tokens"]) == 64


async def test_runs_off_the_event_loop_thread(fake):
    loop_thread = threading.get_ident()
    assert (await post({"texts": ["x"]})).status_code == 200
    assert fake.threads and all(thread != loop_thread for thread in fake.threads)


async def test_concurrency_is_bounded(monkeypatch):
    monkeypatch.setenv("TOKENIZE_CONCURRENCY", "2")
    monkeypatch.setenv("TOKENIZE_QUEUE_TIMEOUT_MS", "5000")
    tokenizer = FakeTokenizer(delay=0.05)
    tokenize_service.set_tokenizer(tokenizer)

    responses = await asyncio.gather(*(post({"texts": ["x"]}) for _ in range(5)))

    assert [r.status_code for r in responses] == [200] * 5
    assert tokenizer.max_active == 2


async def test_queue_wait_over_limit_is_503_busy(monkeypatch):
    monkeypatch.setenv("TOKENIZE_CONCURRENCY", "1")
    monkeypatch.setenv("TOKENIZE_QUEUE_TIMEOUT_MS", "100")
    tokenizer = FakeTokenizer(delay=0.5)
    tokenize_service.set_tokenizer(tokenizer)

    responses = await asyncio.gather(post({"texts": ["x"]}), post({"texts": ["y"]}))

    assert sorted(r.status_code for r in responses) == [200, 503]
    assert [r.json() for r in responses if r.status_code == 503] == [{"detail": "tokenize busy"}]
    assert len(tokenizer.calls) == 1


# ---- auth ----

@pytest.mark.parametrize("key", [None, "wrong", ""])
async def test_internal_key_required(fake, key):
    response = await post({"texts": ["x"]}, {} if key is None else {"X-Internal-Key": key})

    assert response.status_code == 401
    assert fake.calls == []


async def test_auth_checked_before_body():
    assert (await post(None, {}, raw=b"not json")).status_code == 401


# ---- 400 on limits and bad bodies (never 422, never echoing input) ----

@pytest.mark.parametrize("payload", [
    {"texts": []},
    {"texts": ["x"] * 65},
    {"texts": ["가" * 4001]},
    {"texts": [PRIVATE, "x" * 4001]},
    {"texts": "not a list"},
    {"texts": [1, 2]},
    {"texts": [None]},
    {"texts": None},
    {},
    {"texts": ["x"], "extra": PRIVATE},
    [PRIVATE],
])
async def test_bad_bodies_are_400_without_echo(fake, payload):
    response = await post(payload)

    assert response.status_code == 400
    assert response.json() == {"detail": "invalid tokenize request"}
    assert fake.calls == []


@pytest.mark.parametrize("raw", [b"", b"not json", b'{"texts": ["x"', b'{"texts": ["\xff\xfe"]}',
                                 b'{"texts": ["\\ud800"]}'])
async def test_unparsable_bodies_are_400(fake, raw):
    response = await post(None, raw=raw)

    assert response.status_code == 400
    assert fake.calls == []


async def test_bad_body_is_400_even_when_disabled(monkeypatch):
    monkeypatch.setenv("TOKENIZE_ENABLED", "false")
    assert (await post({"texts": []})).status_code == 400


# ---- 503 ----

async def test_503_when_no_tokenizer_loaded():
    response = await post({"texts": [PRIVATE]})

    assert response.status_code == 503
    assert response.json() == {"detail": "tokenize unavailable"}


async def test_503_when_disabled_even_with_tokenizer(monkeypatch, fake):
    monkeypatch.setenv("TOKENIZE_ENABLED", "false")

    assert (await post({"texts": ["x"]})).status_code == 503
    assert fake.calls == []


async def test_app_starts_disabled_and_returns_503(monkeypatch):
    monkeypatch.setenv("TOKENIZE_ENABLED", "false")
    async with app.router.lifespan_context(app):
        assert tokenize_service.get_tokenizer() is None
        assert (await post({"texts": ["x"]})).status_code == 503


async def test_lifespan_loads_kiwi_once_when_enabled():
    async with app.router.lifespan_context(app):
        assert isinstance(tokenize_service.get_tokenizer(), tokenize_service.KiwiTokenizer)
        response = await post({"texts": ["큐와 스택"]})
    assert response.json()["tokens"] == [["큐", "스택"]]
    assert tokenize_service.get_tokenizer() is None


def test_version_mismatch_refuses_to_load(caplog):
    def wrong_version():
        raise tokenize_service.VersionMismatch("kiwipiepy 0.26.0 / model 0.26.0, pinned 0.25.1 / 0.25.0")

    caplog.set_level(logging.INFO)
    assert tokenize_service.load_tokenizer(load_tokenize_settings(), wrong_version) is None
    assert "refused" in caplog.text


def test_make_kiwi_checks_both_versions(monkeypatch):
    import kiwipiepy
    import kiwipiepy_model

    monkeypatch.setattr(kiwipiepy_model, "__version__", "0.24.0")
    with pytest.raises(tokenize_service.VersionMismatch):
        tokenize_service.make_kiwi()
    monkeypatch.setattr(kiwipiepy_model, "__version__", "0.25.0")
    monkeypatch.setattr(kiwipiepy, "__version__", "0.25.2")
    with pytest.raises(tokenize_service.VersionMismatch):
        tokenize_service.make_kiwi()


def test_missing_package_or_load_failure_is_unavailable():
    def missing():
        raise ImportError("kiwipiepy")

    def broken():
        raise RuntimeError("model file corrupt")

    settings = load_tokenize_settings()
    assert tokenize_service.load_tokenizer(settings, missing) is None
    assert tokenize_service.load_tokenizer(settings, broken) is None


@pytest.mark.parametrize("name,value", [("TOKENIZE_CONCURRENCY", "0"), ("TOKENIZE_CONCURRENCY", "x"),
                                        ("TOKENIZE_QUEUE_TIMEOUT_MS", "-1")])
async def test_bad_setting_disables_tokenize_only(monkeypatch, caplog, name, value):
    monkeypatch.setenv(name, value)
    caplog.set_level(logging.WARNING)

    async with app.router.lifespan_context(app):
        assert tokenize_service.get_tokenizer() is None
        assert (await post({"texts": ["x"]})).status_code == 503
    assert name in caplog.text


def test_defaults():
    settings = load_tokenize_settings()
    assert (settings.enabled, settings.concurrency, settings.queue_timeout_ms) == (True, 2, 1000)


# ---- failures and logs ----

async def test_tokenizer_failure_is_500_without_echo(caplog):
    caplog.set_level(logging.DEBUG)
    tokenize_service.set_tokenizer(FakeTokenizer(error=RuntimeError(PRIVATE)))
    response = await post({"texts": [PRIVATE]})

    assert response.status_code == 500
    assert "PRIVATE-" not in response.text
    assert "PRIVATE-" not in caplog.text


async def test_wrong_result_count_is_500():
    tokenize_service.set_tokenizer(FakeTokenizer(result=[["a"]]))
    assert (await post({"texts": ["a", "b"]})).status_code == 500


async def test_disconnected_client_is_not_tokenized(fake):
    async def gone() -> bool:
        return True

    request = tokenize_service.parse_request(b'{"texts": ["x"]}')
    with pytest.raises(Exception) as error:
        await tokenize_service.tokenize(request, gone)
    assert getattr(error.value, "status_code", None) == 503
    assert fake.calls == []


async def test_logs_carry_counts_only(caplog):
    caplog.set_level(logging.DEBUG)
    tokenize_service.set_tokenizer(tokenize_service.load_tokenizer(load_tokenize_settings()))
    response = await post({"texts": [PRIVATE, PRIVATE + " 2"]})

    assert response.status_code == 200
    assert "PRIVATE" not in caplog.text and "private" not in caplog.text
    assert "버블" not in caplog.text and "정렬" not in caplog.text
    assert "count=2" in caplog.text
