"""PT-85 classify eval set: canonical JSONL shape and the fixed dev/test split.

Only dev is scored here. test is measured by hand, once before and once after a rule change
(tests/data/agent_classify/eval_classify.py, docs/PT-85_CLASSIFY_EVAL.md).
"""
import importlib.util
import json
from pathlib import Path

import pytest

DATA = Path(__file__).resolve().parent / "data" / "agent_classify"
ROUTES = {"concept", "answer_request", "answer_check", "code_debug"}


def _rows(split):
    with (DATA / f"classify_{split}.jsonl").open(encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def _eval_module():
    spec = importlib.util.spec_from_file_location("eval_classify", DATA / "eval_classify.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.mark.parametrize("split,per_route", [("dev", 30), ("test", 20)])
def test_split_is_balanced_and_well_formed(split, per_route):
    rows = _rows(split)
    for row in rows:
        assert set(row) == {"id", "text", "route", "stuck", "note"}, row
        assert row["route"] in ROUTES
        assert isinstance(row["stuck"], bool) and isinstance(row["text"], str) and row["text"].strip()
        # Asking for the answer counts as stuck (classify.is_stuck), so every answer_request row is stuck.
        if row["route"] == "answer_request":
            assert row["stuck"], row["id"]
    assert {r: sum(1 for x in rows if x["route"] == r) for r in ROUTES} == dict.fromkeys(ROUTES, per_route)


def test_splits_do_not_overlap():
    dev, test, external = _rows("dev"), _rows("test"), _rows("external")
    ids = [r["id"] for r in dev + test + external]
    assert len(ids) == len(set(ids))
    texts = [r["text"] for r in dev + test + external]
    assert len(texts) == len(set(texts))


def test_external_set_is_well_formed_and_sourced():
    rows = _rows("external")
    assert len(rows) == 79
    for row in rows:
        assert set(row) == {"id", "text", "route", "stuck", "note"}, row
        assert row["route"] in ROUTES and isinstance(row["stuck"], bool)
        assert row["note"].startswith(("[codex]", "[claude]")), row["id"]
    assert {r: sum(1 for x in rows if x["route"] == r) for r in ROUTES} == \
        {"concept": 20, "answer_request": 20, "answer_check": 19, "code_debug": 20}


def test_review_examples_stay_in_dev():
    assert all(not r["note"].startswith("외부 리뷰 예문") for r in _rows("test"))


def test_eval_script_reports_every_metric():
    module = _eval_module()
    result = module.evaluate(_rows("dev"))
    assert result["total"] == 120
    assert set(result["per_route"]) == ROUTES
    assert sum(sum(row.values()) for row in result["confusion"].values()) == 120
    text = module.report("dev", result)
    for label in ("route accuracy", "stuck accuracy", "precision", "recall", "confusion"):
        assert label in text


@pytest.mark.parametrize("split", ["test", "external"])
def test_eval_script_refuses_misses_outside_dev(split):
    with pytest.raises(SystemExit):
        _eval_module().main([split, "--misses"])
