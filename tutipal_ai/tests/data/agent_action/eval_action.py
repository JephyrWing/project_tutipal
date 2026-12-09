"""Offline experiment: does the local model decide search vs answer better than the current rule?

Not used by the app. One Ollama /api/chat call per row with the shipped prompt (app/services/agent/action.py):
JSON schema, think=false, temperature 0, seed 0. Compared with the rule in search_gate.need_search
(search only when no materials are attached). Prompt changes look at dev only; test and external run once.

Query checks for model `search` decisions: non-empty, at most QUERY_MAX_CHARS, not a previous query and
not the bare question (Spring already searched with the question).

Usage, from tutipal_ai/ (Ollama on localhost):
    python tests/data/agent_action/eval_action.py dev --workers 4
"""
import argparse
import asyncio
import json
import statistics
import sys
import time
from pathlib import Path

import httpx

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.services.agent.action import (  # noqa: E402  (the shipped prompt, so the experiment measures it)
    ACTION_OPTIONS, ACTION_SCHEMA, ACTION_SYSTEM, PROMPT_VERSION, action_input, parse_action)

CATEGORIES = ("none_needed", "none_chat", "covered", "off_topic", "partial", "covered_chat")


def load(split: str) -> list[dict]:
    with (HERE / f"action_{split}.jsonl").open(encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def rule_action(row: dict) -> str:
    """search_gate.need_search for a student turn with material_search allowed and preferMaterials on."""
    return "search" if not row["materials"] else "answer"


def _norm(text: str) -> str:
    return " ".join(text.split()).casefold()


async def ask(client: httpx.AsyncClient, args, row: dict) -> tuple[tuple[str, str] | None, float]:
    content = action_input(topic=row["topic"], question=row["question"], materials=row["materials"],
                           previous_queries=row["previous_queries"])
    payload = {"model": args.model, "stream": False, "think": False, "format": ACTION_SCHEMA,
               "messages": [{"role": "system", "content": ACTION_SYSTEM}, {"role": "user", "content": content}],
               "options": {**ACTION_OPTIONS, "num_ctx": args.num_ctx}}
    started = time.perf_counter()
    try:
        response = await client.post(f"{args.base_url}/api/chat", json=payload, timeout=args.timeout)
        response.raise_for_status()
        out = parse_action(json.loads(response.json()["message"]["content"]))
    except (httpx.HTTPError, ValueError, KeyError):
        out = None
    return out, time.perf_counter() - started


def score(rows: list[dict], actions: list[str]) -> dict:
    n = len(rows)
    ok = sum(a == r["action"] for r, a in zip(rows, actions))
    cat = {c: [0, 0] for c in CATEGORIES}
    tp = fp = fn = 0
    for r, a in zip(rows, actions):
        cat[r["category"]][1] += 1
        cat[r["category"]][0] += a == r["action"]
        tp += a == "search" and r["action"] == "search"
        fp += a == "search" and r["action"] == "answer"
        fn += a == "answer" and r["action"] == "search"
    return {"accuracy": (ok, n), "category": cat, "search_tp": tp, "search_fp": fp, "search_fn": fn}


def fmt(name: str, s: dict) -> str:
    ok, n = s["accuracy"]
    cats = "  ".join(f"{c}={a}/{b}" for c, (a, b) in s["category"].items())
    return (f"{name:<6} action {ok / n * 100:5.1f}% ({ok}/{n})  search fp {s['search_fp']} fn {s['search_fn']}\n"
            f"       {cats}")


async def main_async(args) -> dict:
    rows = load(args.split)
    sem = asyncio.Semaphore(args.workers)
    async with httpx.AsyncClient() as client:
        async def one(row):
            async with sem:
                return await ask(client, args, row)
        results = await asyncio.gather(*(one(r) for r in rows))
    rule = [rule_action(r) for r in rows]
    invalid = sum(1 for out, _ in results if out is None)
    # An invalid model answer falls back to the rule, as the graph would.
    llm = [out[0] if out else rule[i] for i, (out, _) in enumerate(results)]
    searched = [(rows[i], out[1]) for i, (out, _) in enumerate(results) if out and out[0] == "search"]
    bad_query = sum(1 for r, q in searched
                    if _norm(q) == _norm(r["question"]) or _norm(q) in {_norm(p) for p in r["previous_queries"]})
    latencies = sorted(t for _, t in results)
    report = {"split": args.split, "model": args.model, "prompt": PROMPT_VERSION, "workers": args.workers,
              "invalid": invalid, "rules": score(rows, rule), "llm": score(rows, llm),
              "queries": {"search_calls": len(searched), "repeat_or_bare_question": bad_query},
              "latency_s": {"p50": statistics.median(latencies), "p95": latencies[int(len(latencies) * 0.95) - 1],
                            "max": latencies[-1]}}
    if args.misses:
        report["misses"] = [{"id": r["id"], "category": r["category"], "gold": r["action"], "llm": llm[i],
                             "query": results[i][0][1] if results[i][0] else None, "question": r["question"]}
                            for i, r in enumerate(rows) if llm[i] != r["action"]]
    return report


def main(argv=None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("split", choices=("dev", "test", "external"))
    parser.add_argument("--model", default="qwen3.5:4b")
    parser.add_argument("--base-url", default="http://localhost:11434")
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--num-ctx", type=int, default=8192, help="keep equal to production MODEL_NUM_CTX")
    parser.add_argument("--timeout", type=float, default=60.0)
    parser.add_argument("--misses", action="store_true", help="dev only")
    parser.add_argument("--json-out", type=Path)
    args = parser.parse_args(argv)
    if args.misses and args.split != "dev":
        parser.error("--misses is for dev only")
    sys.stdout.reconfigure(encoding="utf-8")
    report = asyncio.run(main_async(args))
    print(f"split={report['split']} model={report['model']} prompt={report['prompt']} "
          f"workers={report['workers']} invalid={report['invalid']}")
    for name in ("rules", "llm"):
        print(fmt(name, report[name]))
    q = report["queries"]
    print(f"llm search queries: {q['search_calls']}, repeat or bare question {q['repeat_or_bare_question']}")
    lat = report["latency_s"]
    print(f"latency per call (workers={args.workers}): p50 {lat['p50']:.2f}s p95 {lat['p95']:.2f}s max {lat['max']:.2f}s")
    for m in report.get("misses", []):
        print(f"{m['id']:<8} {m['category']:<12} {m['gold']} -> {m['llm']}  q={m['query']!r}  {m['question']!r}")
    if args.json_out:
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
