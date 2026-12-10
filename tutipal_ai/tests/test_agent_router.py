"""PT-85 LLM router (contract 7.8): the local model routes answer turns; rules are the fallback.

The real model is never called: `router.ask_router` is replaced, and the Ollama helper is tested with a
mock transport.
"""
import asyncio
import json
import logging

import httpx
import pytest

from agent_support import FakeVariant, meta_of, personal_body, run, student_body, variant_body
from app.clients import ollama_client
from app.clients.ollama_client import ModelUnavailable
from app.core.settings import ModelSettings
from app.services.agent import action, prompts, router
from app.services.agent.classify import Route
from app.services.agent.graph import build_graph

pytestmark = pytest.mark.anyio

SECRET = "PRIVATE-QUESTION-TEXT"


class FakeRouter:
    """Stands in for router.ask_router: returns a route, raises, or hangs. Records each question."""

    def __init__(self, result="code_debug"):
        self.result = result
        self.questions = []

    async def __call__(self, question):
        self.questions.append(question)
        if self.result == "hang":
            await asyncio.Event().wait()
        if isinstance(self.result, BaseException) or (isinstance(self.result, type)
                                                      and issubclass(self.result, BaseException)):
            raise self.result
        return self.result


async def _answer_action(content):
    return "answer", ""


@pytest.fixture
def llm_router(monkeypatch):
    def install(result="code_debug"):
        fake = FakeRouter(result)
        monkeypatch.setenv("AGENT_ROUTER", "llm")
        monkeypatch.setattr(router, "ask_router", fake)
        # The agent loop's model decision (test_agent_loop.py covers it): answer with the attached materials.
        monkeypatch.setattr(action, "ask_action", _answer_action)
        return fake
    return install


def _history(*turns):
    out = []
    for text in turns:
        out += [{"role": "user", "content": text}, {"role": "assistant", "content": "힌트예요"}]
    return out


def _with_messages(body, messages):
    return {**body, "context": {**body["context"], "messages": messages}}


async def test_router_route_drives_meta_and_prompt(monkeypatch, llm_router):
    fake = llm_router("code_debug")
    body = student_body(question=f"{SECRET} 이 값이 이상해요", materials=student_body()["materials"])
    events, llm, _ = await run(body, monkeypatch)
    meta = meta_of(events)
    assert meta["route"] == "code_debug"
    assert meta["router"] == "llm"
    assert meta["nodes"] == ["classify", "router", "agent", "hint", "compose", "respond"]
    assert meta["llmCalls"] == 1  # router calls are not answer calls
    assert prompts.CODE_DEBUG_RULE in llm.systems[0]
    assert fake.questions == [body["question"]]


async def test_router_sees_only_the_current_question(monkeypatch, llm_router):
    fake = llm_router("concept")
    body = _with_messages(student_body(question="재귀가 뭐예요?"), _history("HISTORY-TEXT 모르겠어요"))
    body["context"]["memories"] = []
    await run(body, monkeypatch)
    assert fake.questions == ["재귀가 뭐예요?"]
    assert all("HISTORY-TEXT" not in q and "range(n)" not in q for q in fake.questions)


async def test_long_question_reaches_router_as_the_answer_sees_it(monkeypatch, llm_router):
    fake = llm_router("concept")
    question = "가" * 8000
    await run(student_body(question=question), monkeypatch)
    assert len(fake.questions) == 1 and len(fake.questions[0]) < len(question)


@pytest.mark.parametrize("failure", [ModelUnavailable, httpx.ConnectError("down"), ValueError("bad output")],
                         ids=["model_unavailable", "connect_error", "invalid_output"])
async def test_router_failure_falls_back_to_rules(monkeypatch, llm_router, failure):
    llm_router(failure)
    events, llm, _ = await run(student_body(question="정답 좀"), monkeypatch)
    meta = meta_of(events)
    assert (meta["route"], meta["router"]) == ("answer_request", "rules_fallback")
    assert meta["hintLevel"] == 1 and len(llm.calls) == 1


async def test_router_timeout_falls_back_and_still_answers(monkeypatch, llm_router):
    llm_router("hang")
    monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", "0.05")
    events, llm, _ = await run(student_body(question="그냥 코드 줘"), monkeypatch)
    meta = meta_of(events)
    assert (meta["route"], meta["router"]) == ("answer_request", "rules_fallback")
    assert "delta" in [next(iter(e)) for e in events]


async def test_router_never_waits_past_the_deadline(monkeypatch, llm_router):
    llm_router("hang")
    monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", "5")
    route = await router.route_question("student", "질문", "concept", False,
                                        deadline_at=asyncio.get_running_loop().time() + 0.05)
    assert route == ("concept", False, "rules_fallback")


async def test_cloud_provider_never_calls_the_router(monkeypatch, llm_router):
    fake = llm_router("code_debug")
    monkeypatch.setenv("MODEL_PROVIDER", "cloud")
    assert await router.route_question("student", "정답 좀", "answer_request", True, deadline_at=None) == \
        ("answer_request", True, "rules")
    assert fake.questions == []


async def test_personal_is_routed_but_never_stuck_or_hinted(monkeypatch, llm_router):
    llm_router("answer_request")
    events, _, _ = await run(personal_body(question="모르겠어요 답 줘"), monkeypatch)
    meta = meta_of(events)
    assert meta["nodes"] == ["classify", "router", "agent", "compose", "respond"]
    assert (meta["route"], meta["hintLevel"], meta["suggestHelp"], meta["router"]) == \
        ("answer_request", None, False, "llm")


async def test_student_stuck_comes_from_rule_words_or_answer_request(monkeypatch, llm_router):
    llm_router("answer_request")
    assert await router.route_question("student", "이 문제 풀이 부탁", "concept", False, deadline_at=None) == \
        ("answer_request", True, "llm")
    llm_router("concept")
    assert await router.route_question("student", "재귀 모르겠어요", "concept", True, deadline_at=None) == \
        ("concept", True, "llm")
    assert await router.route_question("student", "재귀가 뭐예요", "concept", False, deadline_at=None) == \
        ("concept", False, "llm")


async def test_variant_turns_never_call_the_router(monkeypatch, llm_router):
    # Search turns call it once before the loop; test_agent_loop.py checks a resumed round does not repeat it.
    fake = llm_router("code_debug")
    events, _, _ = await run(variant_body(), monkeypatch)
    assert meta_of(events)["router"] == "rules"
    failed = FakeVariant({"status": "failed", "attempts": 3, "failure_reasons": ["concept_mismatch"]})
    events, _, _ = await run(variant_body(), monkeypatch, variant=failed)
    assert meta_of(events)["router"] == "rules"
    assert fake.questions == []


async def test_history_streak_uses_rules_with_one_router_call(monkeypatch, llm_router):
    fake = llm_router("concept")
    body = _with_messages(student_body(question="그래도 모르겠어요"), _history("모르겠어요", "정답 좀"))
    meta = meta_of((await run(body, monkeypatch))[0])
    assert len(fake.questions) == 1
    assert (meta["hintLevel"], meta["suggestHelp"]) == (3, True)


async def test_rules_mode_matches_the_previous_graph(monkeypatch, llm_router):
    fake = llm_router("code_debug")
    monkeypatch.setenv("AGENT_ROUTER", "rules")
    meta = meta_of((await run(student_body(question="정답 좀"), monkeypatch))[0])
    assert meta["nodes"] == ["classify", "agent", "hint", "compose", "respond"]
    assert (meta["route"], meta["router"]) == ("answer_request", "rules")
    assert fake.questions == []


@pytest.mark.parametrize("raw,mode", [(None, "llm"), ("", "llm"), (" LLM ", "llm"), ("rules", "rules"),
                                      ("hybrid", "rules")])
def test_router_mode(monkeypatch, raw, mode):
    if raw is None:
        monkeypatch.delenv("AGENT_ROUTER", raising=False)
    else:
        monkeypatch.setenv("AGENT_ROUTER", raw)
    assert router.router_mode() == mode


@pytest.mark.parametrize("raw,seconds", [(None, 3.0), ("1.5", 1.5), ("60", 5.0), ("0", 3.0), ("x", 3.0)])
def test_router_timeout_is_capped_below_the_ping_interval(monkeypatch, raw, seconds):
    if raw is not None:
        monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", raw)
    assert router.router_timeout_seconds() == seconds


@pytest.mark.parametrize("out", [None, [], {}, {"route": "variant", "says_stuck": False},
                                 {"route": "concept"}, {"route": "concept", "says_stuck": "true"}])
def test_invalid_router_output_is_rejected(out):
    with pytest.raises(ValueError):
        router.parse_router_output(out)


def test_schema_routes_match_the_contract_routes():
    from typing import get_args
    assert router.ROUTER_SCHEMA["properties"]["route"]["enum"] == list(get_args(Route))


async def test_decision_log_has_router_without_text(monkeypatch, llm_router, caplog):
    llm_router("concept")
    with caplog.at_level(logging.INFO, logger="app.services.agent.service"):
        await run(student_body(question=f"{SECRET} 재귀가 뭐예요"), monkeypatch)
    decided = [r.getMessage() for r in caplog.records if r.getMessage().startswith("agent decided")]
    assert len(decided) == 1 and "router=llm routerMs=" in decided[0]
    assert SECRET not in caplog.text


async def test_graph_routes_through_router_node():
    graph = build_graph()
    assert "router" in graph.get_graph().nodes


# ------------------------------------------------------------ Ollama structured call

def _settings(num_ctx=8192):
    return ModelSettings(provider="ollama", name="qwen3.5:4b", base_url="http://ollama.test", num_ctx=num_ctx)


async def _call(handler, num_ctx=8192):
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        return await ollama_client.chat_json_once(_settings(num_ctx), [{"role": "user", "content": "q"}],
                                                  router.ROUTER_SCHEMA, dict(router.ROUTER_OPTIONS), client=client)


async def test_chat_json_once_payload_and_reply():
    seen = {}

    def handler(request):
        seen.update(json.loads(request.content))
        body = {"done": True, "message": {"content": json.dumps({"route": "concept", "says_stuck": False})}}
        return httpx.Response(200, json=body)

    assert await _call(handler) == {"route": "concept", "says_stuck": False}
    assert seen["model"] == "qwen3.5:4b" and seen["stream"] is False and seen["think"] is False
    assert seen["format"] == router.ROUTER_SCHEMA
    assert seen["options"] == {"temperature": 0, "seed": 0, "num_predict": 40, "num_ctx": 8192}


@pytest.mark.parametrize("response", [
    httpx.Response(500, json={}),
    httpx.Response(200, json={"done": False, "message": {"content": "{}"}}),
    httpx.Response(200, json={"done": True, "message": {"content": "not json"}}),
    httpx.Response(200, json={"done": True, "message": {"content": "[1]"}}),
    httpx.Response(200, content=b"x" * (ollama_client.JSON_RESPONSE_LIMIT + 1)),
], ids=["status", "unfinished", "not_json", "not_object", "too_large"])
async def test_chat_json_once_rejects_bad_replies(response):
    with pytest.raises(ModelUnavailable):
        await _call(lambda request: response)
