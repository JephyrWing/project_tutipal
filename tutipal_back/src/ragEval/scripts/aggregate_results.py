"""PT-86: builds docs/eval/PT-86_rag_eval_results.json from tutipal_back/build/rag-eval (summary rows + extras).

Usage: python aggregate_results.py <repo root> <extras.json>   (extras = cost, decisions, adoption; see the report)
"""
import json
import sys
from pathlib import Path

repo = Path(sys.argv[1])
extras = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
out_dir = repo / "tutipal_back/build/rag-eval"
rows = {}
for line in (out_dir / "results/summary.jsonl").read_text(encoding="utf-8").splitlines():
    if line.strip():
        row = json.loads(line)
        rows[row["row"]] = row  # last run of a row wins (dev rows may be re-run; sealed rows are guarded)
probes = {}
for p in sorted((out_dir / "results").glob("bm25probe_*.json")):
    probes[p.stem] = json.loads(p.read_text(encoding="utf-8"))
index_meta = json.loads((out_dir / "cache/index-meta.json").read_text(encoding="utf-8"))
# sealed-v2 (2026-11-29 re-freeze) and sealed-v3 (90 queries) rows go to their own blocks so the v1 rows/extras
# stay as recorded
v2_keys = sorted(k for k in rows if rows[k]["split"] == "sealed-v2")
v3_all = sorted(k for k in rows if rows[k]["split"] == "sealed-v3")
# sealed-v3 hybrid-rrf rows (pre-registered in 14절, measured after the v3 block was recorded) get their own block
v3h_keys = [k for k in v3_all if rows[k].get("mode") == "hybrid-rrf"]
# graph / three-way hybrid rows (pre-registered in 18절) likewise
v3g_keys = [k for k in v3_all if str(rows[k].get("mode", "")).startswith("hybrid3-rrf")]
v3_keys = [k for k in v3_all if k not in v3h_keys and k not in v3g_keys]
# dev sanity rows of the three-way hybrid (18절) go with that block, not with the v1 rows
dev3_keys = sorted(k for k in rows if rows[k]["split"] == "dev" and str(rows[k].get("mode", "")).startswith("hybrid3-rrf"))
v1_keys = sorted((k for k in rows if k not in v2_keys and k not in v3_all and k not in dev3_keys),
                 key=lambda k: (rows[k]["split"] != "dev", k))
v2_extras = extras.pop("sealed_v2", None)
v3_extras = extras.pop("sealed_v3", None)
v3h_extras = extras.pop("sealed_v3_hybrid", None)
v3g_extras = extras.pop("sealed_v3_hybrid3", None)
result = {
    "card": "PT-86",
    "report": "docs/PT-86_RAG_EVAL.md",
    "raw_results": "tutipal_back/build/rag-eval/results/*.jsonl (not committed; reproduce with the report commands)",
    "index": index_meta,
    "rows": [rows[k] for k in v1_keys],
    "bm25_probe_dev": probes,
    **extras,
}
if v2_keys or v2_extras:
    result["sealed_v2"] = {**(v2_extras or {}), "rows": [rows[k] for k in v2_keys]}
if v3_keys or v3_extras:   # each v3 row carries its own "subset_new60" block (secondary report, frozen in 11절)
    result["sealed_v3"] = {**(v3_extras or {}), "rows": [rows[k] for k in v3_keys]}
if v3h_keys or v3h_extras:
    result["sealed_v3_hybrid"] = {**(v3h_extras or {}), "rows": [rows[k] for k in v3h_keys]}
if v3g_keys or v3g_extras:
    result["sealed_v3_hybrid3"] = {**(v3g_extras or {}), "dev_rows": [rows[k] for k in dev3_keys],
                                   "rows": [rows[k] for k in v3g_keys]}
target = repo / "docs/eval/PT-86_rag_eval_results.json"
target.parent.mkdir(parents=True, exist_ok=True)
target.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print("wrote", target, len(result["rows"]), "rows")
