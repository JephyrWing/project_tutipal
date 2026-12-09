"""Offline experiment: classify the eval sets with a local Ollama model and compare with the rules.

Not used by the app. Calls Ollama /api/chat directly with a JSON schema (structured output),
think=false, temperature 0. Reports, from one call per row:
  - llm:    the model's route/stuck alone
  - hybrid: rules first; only rows the rules leave as concept take the model's route. stuck comes from
            the rules' stuck words, or the final route being answer_request (no model stuck)
Prompt changes are made by looking at dev only; test and external are run once.

Usage, from tutipal_ai/ (Ollama on localhost):
    python tests/data/agent_classify/eval_llm_router.py dev --model qwen3.5:4b --workers 4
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

from app.services.agent.classify import _STUCK, classify, is_stuck  # noqa: E402

from app.services.agent.router import (  # noqa: E402  (the shipped prompt, so the experiment measures it)
    PROMPT_VERSION,
    ROUTER_OPTIONS,
    ROUTER_SCHEMA as SCHEMA,
    ROUTER_SYSTEM as SYSTEM,
    ROUTES,
)

# History: v1 asked the model for stuck incl. the answer_request rule (dev stuck 56.7%); v2 asks says_stuck only.


def load(split: str) -> list[dict]:
    with (HERE / f"classify_{split}.jsonl").open(encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


async def ask(client: httpx.AsyncClient, args, text: str) -> tuple[dict | None, float]:
    payload = {
        "model": args.model, "stream": False, "think": False, "format": SCHEMA,
        "messages": [{"role": "system", "content": SYSTEM}, {"role": "user", "content": text}],
        "options": {**ROUTER_OPTIONS, "num_ctx": args.num_ctx},
    }
    started = time.perf_counter()
    try:
        response = await client.post(f"{args.base_url}/api/chat", json=payload, timeout=args.timeout)
        response.raise_for_status()
        out = json.loads(response.json()["message"]["content"])
        if out.get("route") not in ROUTES or not isinstance(out.get("says_stuck"), bool):
            out = None
        else:
            # stuck = said stuck, or asking for the answer (same rule as classify.is_stuck), computed in code.
            out = {"route": out["route"], "stuck": out["says_stuck"] or out["route"] == "answer_request"}
    except (httpx.HTTPError, ValueError, KeyError):
        out = None
    return out, time.perf_counter() - started


def score(rows: list[dict], preds: list[tuple[str, bool]]) -> dict:
    confusion = {g: dict.fromkeys(ROUTES, 0) for g in ROUTES}
    stuck_ok = 0
    for row, (route, stuck) in zip(rows, preds):
        confusion[row["route"]][route] += 1
        stuck_ok += stuck == row["stuck"]
    n = len(rows)
    correct = sum(confusion[r][r] for r in ROUTES)
    recall = {r: (confusion[r][r], sum(confusion[r].values())) for r in ROUTES}
    return {"route": (correct, n), "stuck": (stuck_ok, n), "recall": recall, "confusion": confusion,
            "concept_fp": sum(confusion["concept"].values()) - confusion["concept"]["concept"]}


def fmt(name: str, s: dict) -> str:
    c, n = s["route"]
    sc, _ = s["stuck"]
    rec = "  ".join(f"{r}={a}/{b}" for r, (a, b) in s["recall"].items())
    return (f"{name:<7} route {c / n * 100:5.1f}% ({c}/{n})  stuck {sc / n * 100:5.1f}% ({sc}/{n})  "
            f"concept_fp {s['concept_fp']}\n        recall {rec}")


async def main_async(args) -> dict:
    rows = load(args.split)
    sem = asyncio.Semaphore(args.workers)
    async with httpx.AsyncClient() as client:
        async def one(row):
            async with sem:
                return await ask(client, args, row["text"])
        results = await asyncio.gather(*(one(r) for r in rows))
    rule = [(classify(r["text"]), is_stuck(r["text"])) for r in rows]
    invalid = sum(1 for out, _ in results if out is None)
    # An invalid model answer falls back to the rules, as the router would.
    llm = [(out["route"], out["stuck"]) if out else rule[i] for i, (out, _) in enumerate(results)]
    hybrid_routes = [rule[i][0] if rule[i][0] != "concept" else llm[i][0] for i in range(len(rows))]
    hybrid = [(route, bool(_STUCK.search(rows[i]["text"])) or route == "answer_request")
              for i, route in enumerate(hybrid_routes)]
    latencies = sorted(t for _, t in results)
    report = {
        "split": args.split, "model": args.model, "prompt": PROMPT_VERSION, "workers": args.workers,
        "invalid": invalid, "rules": score(rows, rule), "llm": score(rows, llm), "hybrid": score(rows, hybrid),
        "latency_s": {"p50": statistics.median(latencies), "p95": latencies[int(len(latencies) * 0.95) - 1],
                      "max": latencies[-1]},
    }
    if args.misses:
        report["misses"] = [{"id": r["id"], "gold": [r["route"], r["stuck"]], "llm": list(llm[i]), "text": r["text"]}
                            for i, r in enumerate(rows) if llm[i] != (r["route"], r["stuck"])]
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
    for name in ("rules", "llm", "hybrid"):
        print(fmt(name, report[name]))
    lat = report["latency_s"]
    print(f"latency per call (workers={args.workers}): p50 {lat['p50']:.2f}s p95 {lat['p95']:.2f}s max {lat['max']:.2f}s")
    for m in report.get("misses", []):
        print(f"{m['id']:<6} {m['gold']} -> {m['llm']}  {m['text']!r}")
    if args.json_out:
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
