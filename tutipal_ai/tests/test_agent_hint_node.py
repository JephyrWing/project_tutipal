"""PT-85 hint node: hint_level and suggest_help are computed in hint_node, not classify_node.

The move must not change any value Spring sees (contract 7.5 meta): personal turns stay
hintLevel=null / suggestHelp=false, student answer turns keep classify -> hint -> compose, and the
student variant-failure fallback (which skips hint_node) still carries its step hint.
"""
import json
from pathlib import Path

import pytest

from agent_support import FakeVariant, meta_of, personal_body, run, student_body, variant_body
from app.services.agent.classify import HELP_SUGGESTION_MARKER, decide
from app.services.agent.graph import build_graph
from app.services.agent.nodes import classify_node, hint_node

pytestmark = pytest.mark.anyio

DATA = Path(__file__).resolve().parent / "data" / "agent_classify"


def user(text):
    return {"role": "user", "content": text}


def bot(text="다음 힌트를 볼까요?"):
    return {"role": "assistant", "content": text}


STUCK = [user("모르겠어요"), bot(), user("정답 좀"), bot()]
DEBUG = [user("실행하면 오류가 떠요"), bot(), user("NameError 에러가 나요"), bot()]
WINDOWS = {
    "empty": [],
    "plain": [user("range가 뭐예요?"), bot()],
    "stuck": STUCK,
    "debug": DEBUG,
    "suggested": [user("모르겠어요"), bot(), user("정답 알려줘"), bot("힌트예요. " + HELP_SUGGESTION_MARKER)],
}


def _state(agent, question, window, **changes):
    state = {"agent": agent, "question": question, "window": window, "topic": "파이썬",
             "allowed_tools": ["answer_question"], "variant_turn": False, "search_round": 0,
             "material_count": 1, "prefer_materials": False, "previous_queries": [],
             "hint_level": None, "suggest_help": False, "nodes": []}
    state.update(changes)
    return state


def test_classify_node_only_routes():
    out = classify_node(_state("student", "그래도 모르겠어요", STUCK))
    assert out == {"route": "concept", "stuck": True, "nodes": ["classify"]}


def test_hint_node_computes_hint_level_and_help():
    state = _state("student", "그래도 모르겠어요", STUCK)
    state.update(classify_node(state))
    assert hint_node(state) == {"hint_level": 3, "suggest_help": True, "nodes": ["hint"]}


def _questions():
    rows = []
    for split in ("dev", "test"):
        with (DATA / f"classify_{split}.jsonl").open(encoding="utf-8") as f:
            rows += [json.loads(line)["text"] for line in f if line.strip()]
    return rows


@pytest.mark.parametrize("window", list(WINDOWS.values()), ids=list(WINDOWS))
async def test_graph_matches_decide_for_every_eval_question(window):
    # Same values as the single decide() step the graph used before (route, hint, help, stuck).
    graph = build_graph()
    for agent in ("student", "personal"):
        for question in _questions():
            out = await graph.ainvoke(_state(agent, question, window))
            expected = decide(agent, question, window)
            assert (out["route"], out["hint_level"], out["suggest_help"], out["stuck"]) == \
                (expected.route, expected.hint_level, expected.suggest_help, expected.stuck), (agent, question)
            assert out["nodes"] == (["classify", "agent", "hint", "compose"] if agent == "student" else ["classify", "agent", "compose"])


async def test_student_meta_path_and_hint(monkeypatch):
    messages = [{"role": m["role"], "content": m["content"]} for m in STUCK]
    body = student_body(question="그래도 모르겠어요", context={**student_body()["context"], "messages": messages})
    meta = meta_of((await run(body, monkeypatch))[0])
    assert meta["nodes"] == ["classify", "agent", "hint", "compose", "respond"]
    assert (meta["hintLevel"], meta["suggestHelp"]) == (3, True)


async def test_personal_meta_never_gets_a_hint(monkeypatch):
    messages = [{"role": m["role"], "content": m["content"]} for m in STUCK]
    body = personal_body(question="그래도 모르겠어요", context={**personal_body()["context"], "messages": messages})
    meta = meta_of((await run(body, monkeypatch))[0])
    assert meta["nodes"] == ["classify", "agent", "compose", "respond"]
    assert (meta["hintLevel"], meta["suggestHelp"]) == (None, False)


async def test_variant_success_has_no_hint(monkeypatch):
    meta = meta_of((await run(variant_body(), monkeypatch))[0])
    assert meta["nodes"] == ["classify", "variant", "respond"]
    assert (meta["hintLevel"], meta["suggestHelp"]) == (None, False)


@pytest.mark.parametrize("window,level", [([], 1), (STUCK, 3)], ids=["first", "stuck"])
async def test_variant_failure_fallback_keeps_the_student_hint(monkeypatch, window, level):
    failed = FakeVariant({"status": "failed", "attempts": 3, "failure_reasons": ["concept_mismatch"]})
    body = variant_body(context={**student_body()["context"], "messages": window})
    events, llm, _ = await run(body, monkeypatch, variant=failed)
    meta = meta_of(events)
    assert meta["nodes"] == ["classify", "variant", "compose", "respond"]
    assert meta["hintLevel"] == level == decide("student", body["question"], window).hint_level
    assert meta["suggestHelp"] is False
    assert len(llm.calls) == 1
