"""Measure the rule-based classifier (app/services/agent/classify.py) on the PT-85 eval set.

Usage, from tutipal_ai/:
    python tests/data/agent_classify/eval_classify.py dev
    python tests/data/agent_classify/eval_classify.py test
    python tests/data/agent_classify/eval_classify.py external   # written by Codex and a separate Claude agent
    python tests/data/agent_classify/eval_classify.py dev --misses   # list wrong rows (dev only)

The set is hand-written student phrasing, not real conversations. Fix rules by looking at dev only;
test is never used to pick rules: it was measured before, after the dev changes, and once more after
the review narrowing, with no rule change since (docs/PT-85_CLASSIFY_EVAL.md 2). The external
set was written from EXTERNAL_GUIDE.md by writers that never saw the rules; it is measured, never tuned on.
"""
import argparse
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]  # tutipal_ai/
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.services.agent.classify import classify, is_stuck  # noqa: E402

ROUTES = ("concept", "answer_request", "answer_check", "code_debug")
SPLITS = ("dev", "test", "external")
FIELDS = ("id", "text", "route", "stuck", "note")


def load(split: str) -> list[dict]:
    path = HERE / f"classify_{split}.jsonl"
    with path.open(encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def evaluate(rows: list[dict]) -> dict:
    confusion = {gold: {pred: 0 for pred in ROUTES} for gold in ROUTES}
    misses = []
    stuck_ok = 0
    for row in rows:
        route = classify(row["text"])
        stuck = is_stuck(row["text"], route)
        confusion[row["route"]][route] += 1
        stuck_ok += stuck == row["stuck"]
        if route != row["route"] or stuck != row["stuck"]:
            misses.append({"id": row["id"], "gold": (row["route"], row["stuck"]), "pred": (route, stuck),
                           "text": row["text"]})
    total = len(rows)
    correct = sum(confusion[r][r] for r in ROUTES)
    per_route = {}
    for r in ROUTES:
        predicted = sum(confusion[g][r] for g in ROUTES)
        actual = sum(confusion[r].values())
        per_route[r] = {
            "precision": confusion[r][r] / predicted if predicted else None,
            "recall": confusion[r][r] / actual if actual else None,
            "support": actual,
        }
    concept_total = sum(confusion["concept"].values())
    return {
        "total": total,
        "route_accuracy": correct / total if total else None,
        "stuck_accuracy": stuck_ok / total if total else None,
        "per_route": per_route,
        "confusion": confusion,
        # concept rows sent to another route (over-classification), and non-concept rows left as concept (misses).
        "concept_false_positive": concept_total - confusion["concept"]["concept"],
        "fell_to_concept": sum(confusion[g]["concept"] for g in ROUTES if g != "concept"),
        "misses": misses,
    }


def _pct(value: float | None) -> str:
    return "-" if value is None else f"{value * 100:5.1f}%"


def report(split: str, result: dict) -> str:
    lines = [f"split={split} n={result['total']}",
             f"route accuracy  {_pct(result['route_accuracy'])}",
             f"stuck accuracy  {_pct(result['stuck_accuracy'])}",
             f"concept rows sent elsewhere (false positive) {result['concept_false_positive']}",
             f"other rows left as concept {result['fell_to_concept']}",
             "", f"{'route':<15} {'precision':>9} {'recall':>8} {'n':>4}"]
    for r in ROUTES:
        m = result["per_route"][r]
        lines.append(f"{r:<15} {_pct(m['precision']):>9} {_pct(m['recall']):>8} {m['support']:>4}")
    short = {"concept": "concept", "answer_request": "ans_req", "answer_check": "ans_chk", "code_debug": "code_dbg"}
    lines += ["", "confusion (rows = gold, cols = predicted)",
              f"{'':<15}" + "".join(f"{short[p]:>9}" for p in ROUTES)]
    for g in ROUTES:
        lines.append(f"{g:<15}" + "".join(f"{result['confusion'][g][p]:>9}" for p in ROUTES))
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("split", choices=SPLITS)
    parser.add_argument("--misses", action="store_true", help="list wrong rows (use on dev only)")
    parser.add_argument("--json", action="store_true", help="print the result as JSON")
    args = parser.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")  # Korean rows on a cp949 Windows console
    if args.misses and args.split != "dev":
        parser.error("--misses is for dev only: rules are fixed by looking at dev")
    result = evaluate(load(args.split))
    if args.json:
        print(json.dumps({k: v for k, v in result.items() if k != "misses"}, ensure_ascii=False, indent=2))
    else:
        print(report(args.split, result))
    if args.misses:
        print("\nmisses (gold -> predicted)")
        for m in result["misses"]:
            print(f"{m['id']:<6} {m['gold']} -> {m['pred']}  {m['text']!r}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
