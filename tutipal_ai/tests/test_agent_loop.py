"""PT-85 tool loop (contract 7.8): agent <-> tools, the graph pausing in tools while Spring searches.

Spring is played by the test: it takes need_search, attaches new materials and calls again with round + 1 and
the returned state. The models are fakes (router.ask_router, action.ask_action); nothing reaches the network.
"""
import asyncio
import logging

import pytest

from agent_support import kinds, meta_of, personal_body, run, student_body
from app.services.agent import action, graph, router, service

pytestmark = pytest.mark.anyio

SECRET = "PRIVATE-MATERIAL-TEXT"
NEW_MATERIALS = [{"id": "m9", "source": "4주차_재귀.pdf", "page": 3,
                  "content": f"{SECRET} 재귀 함수는 자기 자신을 호출하고 종료 조건이 있어야 한다."}]


class FakeAction:
    """Stands in for action.ask_action: returns the scripted decisions in order and records each input."""

    def __init__(self, *decisions):
        self.decisions = list(decisions)
        self.inputs = []

    async def __call__(self, content):
        self.inputs.append(content)
        decision = self.decisions.pop(0) if self.decisions else ("answer", "")
        if isinstance(decision, BaseException) or (isinstance(decision, type) and issubclass(decision, BaseException)):
            raise decision
        if decision == "hang":
            await asyncio.Event().wait()
        return decision


async def _route(question):
    return "concept"


@pytest.fixture
def models(monkeypatch):
    """LLM mode with a counting fake router and a scripted agent decision."""
    calls = {"router": 0}

    async def fake_router(question):
        calls["router"] += 1
        return "concept"

    def install(*decisions):
        fake = FakeAction(*decisions)
        monkeypatch.setenv("AGENT_ROUTER", "llm")
        monkeypatch.setattr(router, "ask_router", fake_router)
        monkeypatch.setattr(action, "ask_action", fake)
        return fake, calls
    return install


async def _spring_round(body, previous_events, monkeypatch, materials=NEW_MATERIALS):
    """What Spring does after need_search: same request, round + 1, returned state, new materials."""
    line = previous_events[-1]
    assert line["status"] == "need_search"
    search = {"round": body["search"]["round"] + 1, "state": line["state"]}
    nxt = {**body, "search": search, "materials": materials}
    events, llm, _ = await run(nxt, monkeypatch)
    return nxt, events, llm


async def test_rules_loop_pauses_in_tools_and_resumes_the_same_thread(monkeypatch):
    body = student_body(materials=[])
    first, llm, _ = await run(body, monkeypatch)
    assert kinds(first) == ["status"] and llm.calls == []
    state = first[-1]["state"]
    assert set(state) == {"v", "queries", "thread"} and graph.paused_count() == 1
    _, second, llm = await _spring_round(body, first, monkeypatch)
    meta = meta_of(second)
    assert meta["resumed"] is True and meta["searchBy"] == "rules"
    assert meta["nodes"] == ["classify", "agent", "tools", "agent", "hint", "compose", "respond"]
    assert len(llm.calls) == 1 and graph.paused_count() == 0


async def test_model_decides_to_search_despite_materials_and_writes_the_query(monkeypatch, models):
    fake, calls = models(("search", "재귀 함수 종료 조건"), ("answer", ""))
    body = student_body()  # two materials attached, off the point in the model's view
    first, _, _ = await run(body, monkeypatch)
    assert first[-1]["query"] == "재귀 함수 종료 조건"
    _, second, llm = await _spring_round(body, first, monkeypatch)
    meta = meta_of(second)
    assert meta["nodes"] == ["classify", "router", "agent", "tools", "agent", "hint", "compose", "respond"]
    assert (meta["searchBy"], meta["resumed"], meta["router"]) == ("llm", True, "llm")
    assert calls["router"] == 1  # the resumed round does not route again
    assert SECRET in fake.inputs[1] and SECRET not in fake.inputs[0]  # the second decision sees Spring's results
    assert len(llm.calls) == 1


async def test_two_searches_then_the_loop_must_answer(monkeypatch, models):
    fake, _ = models(("search", "재귀 기초"), ("search", "재귀 예제 코드"))
    body = student_body(materials=[])
    first, _, _ = await run(body, monkeypatch)
    body1, second, _ = await _spring_round(body, first, monkeypatch, materials=[])
    assert second[-1]["query"] == "재귀 예제 코드" and second[-1]["state"]["queries"] == ["재귀 기초", "재귀 예제 코드"]
    _, third, llm = await _spring_round(body1, second, monkeypatch, materials=[])
    meta = meta_of(third)
    assert meta["nodes"] == ["classify", "router", "agent", "tools", "agent", "tools", "agent", "hint", "compose",
                             "respond"]
    assert len(fake.inputs) == 2  # no model call once no search is left
    assert meta["searchBy"] == "llm" and meta["searchRound"] == 2 and len(llm.calls) == 1


async def test_a_model_query_that_repeats_the_question_takes_the_rule_query(monkeypatch, models):
    body = student_body(materials=[])
    models(("search", body["question"]))
    first, _, _ = await run(body, monkeypatch)
    assert first[-1]["query"] == "파이썬 반복문 " + body["question"]


@pytest.mark.parametrize("failure", [ValueError("bad"), TimeoutError()], ids=["invalid", "timeout"])
async def test_model_failure_falls_back_to_the_rule(monkeypatch, models, failure):
    models(failure)
    events, _, _ = await run(student_body(), monkeypatch)  # materials attached -> rule answers
    assert meta_of(events)["searchBy"] == "rules_fallback"
    models(failure)
    events, _, _ = await run(student_body(materials=[]), monkeypatch)  # none -> rule searches
    assert events[-1]["status"] == "need_search"


async def test_slow_decision_is_cut_by_the_router_timeout(monkeypatch, models):
    models("hang")
    monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", "0.05")
    events, _, _ = await run(student_body(), monkeypatch)
    assert meta_of(events)["searchBy"] == "rules_fallback"


async def test_personal_and_cloud_turns_never_ask_the_model(monkeypatch, models):
    fake, _ = models(("search", "x"))
    events, _, _ = await run(personal_body(), monkeypatch)
    assert meta_of(events)["nodes"] == ["classify", "router", "agent", "compose", "respond"]
    monkeypatch.setenv("MODEL_PROVIDER", "cloud")
    events, _, _ = await run(student_body(), monkeypatch)
    assert meta_of(events)["searchBy"] == "rules"
    assert fake.inputs == []


async def test_unknown_thread_restarts_from_the_beginning(monkeypatch, caplog):
    body = student_body(materials=[], search={"round": 1, "state": {"v": 1, "queries": ["파이썬 반복문 x"],
                                                                     "thread": "0" * 32}})
    with caplog.at_level(logging.INFO, logger="app.services.agent.service"):
        events, _, _ = await run(body, monkeypatch)
    assert "agent thread restart round=1" in caplog.text
    assert events[-1]["status"] == "need_search" and events[-1]["state"]["thread"] != "0" * 32


async def test_a_thread_never_resumes_for_a_different_question(monkeypatch):
    body = student_body(materials=[])
    first, _, _ = await run(body, monkeypatch)
    old = first[-1]["state"]["thread"]
    other = {**body, "question": "while문은요?", "search": {"round": 1, "state": first[-1]["state"]},
             "materials": NEW_MATERIALS}
    events, _, _ = await run(other, monkeypatch)
    assert meta_of(events)["resumed"] is False
    assert old not in graph._paused


async def test_abandoned_pauses_expire(monkeypatch):
    first, _, _ = await run(student_body(materials=[]), monkeypatch)
    thread = first[-1]["state"]["thread"]
    graph._prune(asyncio.get_running_loop().time() + graph.THREAD_TTL_SECONDS + 1)
    assert graph.paused_count() == 0
    assert await graph.claim_paused(thread) is None


async def test_a_pause_expires_without_new_requests(monkeypatch):
    monkeypatch.setattr(graph, "THREAD_TTL_SECONDS", 0.05)
    monkeypatch.setattr(graph, "SWEEP_SECONDS", 0.05)
    await run(student_body(materials=[]), monkeypatch)
    assert graph.paused_count() == 1
    await asyncio.sleep(0.3)
    assert graph.paused_count() == 0 and not graph.SAVER.storage


async def test_an_expired_pause_is_not_resumed(monkeypatch):
    body = student_body(materials=[])
    first, _, _ = await run(body, monkeypatch)
    thread = first[-1]["state"]["thread"]
    graph._paused[thread] -= graph.THREAD_TTL_SECONDS + 1  # paused long ago, timer not fired yet
    _, second, _ = await _spring_round(body, first, monkeypatch)
    assert meta_of(second)["resumed"] is False


async def test_concurrent_resumes_of_one_thread_resume_it_once(monkeypatch):
    body = student_body(materials=[])
    first, _, _ = await run(body, monkeypatch)
    nxt = {**body, "search": {"round": 1, "state": first[-1]["state"]}, "materials": NEW_MATERIALS}
    (a, _, _), (b, _, _) = await asyncio.gather(run(nxt, monkeypatch), run(nxt, monkeypatch))
    assert sorted([meta_of(a)["resumed"], meta_of(b)["resumed"]]) == [False, True]
    assert graph.paused_count() == 0


async def test_a_changed_message_window_does_not_resume(monkeypatch):
    body = student_body(materials=[])
    first, _, _ = await run(body, monkeypatch)
    context = {**body["context"], "messages": [{"role": "user", "content": "다른 대화예요"}]}
    nxt = {**body, "context": context, "search": {"round": 1, "state": first[-1]["state"]},
           "materials": NEW_MATERIALS}
    events, _, _ = await run(nxt, monkeypatch)
    assert meta_of(events)["resumed"] is False


async def test_paused_threads_are_capped(monkeypatch):
    monkeypatch.setattr(graph, "MAX_PAUSED_THREADS", 2)
    for i in range(3):
        await run(student_body(materials=[], question=f"질문 {i}번"), monkeypatch)
    assert graph.paused_count() == 2


async def test_slow_decision_pings_before_need_search(monkeypatch, models):
    async def slow(content):
        await asyncio.sleep(0.2)
        return "search", "재귀"

    models()
    monkeypatch.setattr(action, "ask_action", slow)
    monkeypatch.setattr(service, "PING_INTERVAL_SECONDS", 0.05)
    events, _, _ = await run(student_body(), monkeypatch)
    assert {"ping": True} in events and events[-1]["status"] == "need_search"


async def test_decision_past_the_deadline_is_agent_timeout(monkeypatch, models):
    async def slow(content):
        await asyncio.sleep(1)
        return "answer", ""

    models()
    monkeypatch.setattr(action, "ask_action", slow)
    monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", "5")
    monkeypatch.setenv("AGENT_DEADLINE_SECONDS", "0.1")
    events, llm, _ = await run(student_body(), monkeypatch)
    assert events[-1] == {"error": "agent_timeout"} and llm.calls == []
    assert graph.paused_count() == 0


def _decision_after(seconds, decision):
    async def slow(content):
        await asyncio.sleep(seconds)
        return decision
    return slow


async def test_answer_decision_inside_the_deadline_slack_is_agent_timeout(monkeypatch, models):
    # asyncio may wake the clipped decision timer up to the clock resolution early; a wide slack makes it certain.
    models()
    monkeypatch.setattr(action, "ask_action", _decision_after(0.3, ("answer", "")))
    monkeypatch.setattr(service, "DEADLINE_SLACK_SECONDS", 0.5)
    monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", "5")
    monkeypatch.setenv("AGENT_DEADLINE_SECONDS", "0.6")
    events, llm, _ = await run(student_body(), monkeypatch)
    assert events[-1] == {"error": "agent_timeout"} and llm.calls == []
    assert graph.paused_count() == 0


async def test_search_decision_inside_the_deadline_slack_still_asks_spring(monkeypatch, models):
    models()
    monkeypatch.setattr(action, "ask_action", _decision_after(0.3, ("search", "재귀 종료 조건")))
    monkeypatch.setattr(service, "DEADLINE_SLACK_SECONDS", 0.5)
    monkeypatch.setenv("AGENT_ROUTER_TIMEOUT_SECONDS", "5")
    monkeypatch.setenv("AGENT_DEADLINE_SECONDS", "0.6")
    events, llm, _ = await run(student_body(), monkeypatch)
    assert events[-1]["status"] == "need_search" and events[-1]["query"] == "재귀 종료 조건"
    assert llm.calls == [] and graph.paused_count() == 1


async def test_logs_carry_loop_fields_without_text(monkeypatch, models, caplog):
    models(("search", "재귀 함수 종료 조건"), ("answer", ""))
    body = student_body()
    with caplog.at_level(logging.INFO, logger="app.services.agent.service"):
        first, _, _ = await run(body, monkeypatch)
        await _spring_round(body, first, monkeypatch)
    decided = [r.getMessage() for r in caplog.records if r.getMessage().startswith("agent decided")]
    assert "action=need_search" in decided[0] and "searchBy=llm" in decided[0] and "resumed=False" in decided[0]
    assert "resumed=True" in decided[1]
    assert SECRET not in caplog.text and "재귀 함수 종료 조건" not in caplog.text


async def test_graph_has_the_agent_tools_cycle():
    drawn = graph.shared_graph().get_graph()
    edges = {(e.source, e.target) for e in drawn.edges}
    assert ("agent", "tools") in edges and ("tools", "agent") in edges
    assert graph.shared_graph().checkpointer is graph.SAVER
