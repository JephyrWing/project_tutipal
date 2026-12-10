"""Agent action eval set (tests/data/agent_action) and the decision helpers in app/services/agent/action.py."""
import json
from pathlib import Path

import pytest

from app.models.agent import QUERY_MAX_CHARS
from app.services.agent.action import ACTION_SCHEMA, ACTIONS, action_input, parse_action

DATA = Path(__file__).parent / "data" / "agent_action"
LABEL = {"none_needed": "search", "off_topic": "search", "partial": "search",
         "none_chat": "answer", "covered": "answer", "covered_chat": "answer"}
SIZES = {"dev": 120, "test": 80, "external": 80}
FIELDS = {"id", "topic", "question", "round", "previous_queries", "materials", "action", "category", "note"}


def _rows(split):
    with (DATA / f"action_{split}.jsonl").open(encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


@pytest.mark.parametrize("split", SIZES)
def test_eval_rows_follow_the_guide(split):
    rows = _rows(split)
    assert len(rows) == SIZES[split]
    assert len({r["id"] for r in rows}) == len(rows)
    for r in rows:
        assert set(r) == FIELDS, r["id"]
        assert r["action"] == LABEL[r["category"]], r["id"]
        assert 5 <= len(r["question"]) <= 200, r["id"]
        assert r["round"] in (0, 1) and len(r["previous_queries"]) == r["round"], r["id"]
        assert (not r["materials"]) == r["category"].startswith("none_"), r["id"]
        assert len(r["materials"]) <= 5 and all(80 <= len(m["content"]) <= 400 for m in r["materials"]), r["id"]


def test_splits_do_not_share_questions():
    seen = {}
    for split in SIZES:
        for r in _rows(split):
            assert r["question"] not in seen, (r["id"], seen.get(r["question"]))
            seen[r["question"]] = r["id"]


def test_action_input_lists_materials_and_previous_queries():
    text = action_input(topic="자바 기초", question="for문 질문", previous_queries=["자바 반복문"],
                        materials=[{"source": "3주차.pdf", "page": 4, "content": "반복문 설명"}])
    assert "[이전 검색어] 자바 반복문" in text and "1. (3주차.pdf p.4) 반복문 설명" in text
    assert text.endswith("[학생 질문]\nfor문 질문")
    assert "(없음)" in action_input(topic="t", question="q", materials=[], previous_queries=[])


def test_parse_action_normalises_and_validates():
    assert parse_action({"action": "search", "query": "  재귀   함수 "}) == ("search", "재귀 함수")
    assert parse_action({"action": "answer", "query": "ignored"}) == ("answer", "")


@pytest.mark.parametrize("out", [None, [], {"action": "search"}, {"action": "search", "query": " "},
                                 {"action": "variant", "query": ""}, {"action": "answer", "query": 1},
                                 {"action": "search", "query": "x" * (QUERY_MAX_CHARS + 1)},
                                 {"action": "answer", "query": "", "extra": 1}])
def test_parse_action_rejects_bad_output(out):
    with pytest.raises(ValueError):
        parse_action(out)


def test_schema_matches_actions():
    assert ACTION_SCHEMA["properties"]["action"]["enum"] == list(ACTIONS)
