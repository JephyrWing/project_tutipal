"""복습 연결 추천 하네스: 임베딩(로컬 Ollama bge-m3, 캐시) -> 신호별 후보 -> RRF -> 리랭커 -> 상위 3 -> 지표.

  python -m eval.review_rec.run embed --data D [--ollama URL]
  python -m eval.review_rec.run rec   --data D --split dev    [--rerank-url URL]
  python -m eval.review_rec.run rec   --data D --split sealed --rerank-url URL --confirm-sealed
  python -m eval.review_rec.run pt53  --data D --split dev|sealed [--confirm-sealed]

- 임베딩은 embed 단계에서만 Ollama 를 부른다. rec/pt53 은 캐시만 읽는다(없으면 종료 코드 2).
- 리랭커는 기존 FastAPI /v1/rerank (AI_INTERNAL_KEY 환경 변수). 2초 안에 못 받으면 RRF 순서를 그대로 쓴다.
- 봉인(sealed)은 sealed.sha256 이 맞을 때만, 결과 파일이 없을 때만(1회) 돈다.
- 결과는 D/results/<task>_<split>.json (저장소 밖).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import subprocess
import time
import urllib.error
import urllib.request
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from pathlib import Path

from data_tools.common import (
    exit_error,
    load_jsonl,
    output_dir_problem,
    utf8_stdout,
    write_files_atomic,
)

from . import core
from .dataset import World, load_world

EMBED_MODEL = "bge-m3"
EMBED_KIND = "ollama:bge-m3:1024"

# ---- 사전 등록 파라미터 (docs/REVIEW_REC_EVAL.md 와 같아야 한다. 봉인 측정 전에 커밋)
DEPTH = 20                 # 신호마다 RRF 에 넣는 상위 개수 (RagEvalBm25 와 같은 값)
E_MIN_SIM: float | None = None   # 임베딩 후보 최소 유사도 (None = 제한 없음)
GRAPH_MODE = "mention"     # 그래프 출발 개념: mention(요약에 나온 개념 이름, 없으면 all) | all(설계 문자 그대로)
GRAPH_CHUNK_FACTOR = 0.5   # 2홉(조각) 점수 = 1홉의 절반 (설계 초안)
RERANK_TOP = 10
RERANK_TIMEOUT_S = 2.0
REF_RERANK_TIMEOUT_S = 30.0   # 참고 행 R(풀 전체 재순위) 전용. 운영 예산이 아니다
FINAL_K = 3
PT53_COS = 0.7             # 운영 ReviewService.SIMILAR
PT53_W_GRID = (0.5, 0.6, 0.7, 0.8, 0.9)
PT53_T_GRID = tuple(round(0.40 + 0.01 * i, 2) for i in range(51))   # 0.40 .. 0.90
PT53_ADOPT_GAIN = 0.10

# 채택 규칙 (사전 등록): 요소를 하나 더했을 때 아래를 모두 만족해야 채택.
ADOPT_HIT_GAIN = 0.10
ADOPT_PREC_GAIN = 0.10
MIN_RERANK_OK_RATE = 0.9   # R 판정이 유효하려면 리랭커 호출 성공률이 이 이상


def sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------- 임베딩 캐시


def cache_path(data: Path) -> Path:
    return data / "embeddings_bge-m3.jsonl"


def load_cache(data: Path) -> dict[str, list[float]]:
    p = cache_path(data)
    if not p.exists():
        return {}
    return {r["sha"]: r["vector"] for r in load_jsonl(p, ("sha", "kind", "vector")) if r["kind"] == EMBED_KIND}


def all_texts(world: World, data: Path) -> list[str]:
    texts = [r["summary"] for r in world.records.values()]
    texts += [q["question"] for q in world.quizzes.values()]
    texts += [c["content"] for c in world.chunks.values()]
    for p in load_jsonl(data / "authored" / "pairs.jsonl", ("a", "b")):
        texts += [p["a"], p["b"]]
    return list(dict.fromkeys(texts))


def ollama_embed(base_url: str, texts: list[str], timeout: float = 300) -> list[list[float]]:
    req = urllib.request.Request(base_url.rstrip("/") + "/api/embed",
                                 data=json.dumps({"model": EMBED_MODEL, "input": texts}).encode("utf-8"),
                                 headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    vectors = payload.get("embeddings")
    if not isinstance(vectors, list) or len(vectors) != len(texts) or any(len(v) != 1024 for v in vectors):
        raise ValueError("invalid embedding response")
    return vectors


def cmd_embed(args: argparse.Namespace, data: Path) -> None:
    world = load_world(data)
    cache = load_cache(data)
    missing = [t for t in all_texts(world, data) if sha(t) not in cache]
    rows = []
    start = time.perf_counter()
    for i in range(0, len(missing), 16):
        batch = missing[i:i + 16]
        for t, v in zip(batch, ollama_embed(args.ollama, batch), strict=True):
            rows.append({"sha": sha(t), "kind": EMBED_KIND, "vector": v})
    if rows:
        p = cache_path(data)
        old = p.read_text(encoding="utf-8") if p.exists() else ""
        new = old + "".join(json.dumps(r) + "\n" for r in rows)
        write_files_atomic({p: (new, "utf-8")})
    print(f"embed: {len(rows)} new, {len(cache)} cached, {time.perf_counter() - start:.1f}s")


def vec(cache: dict[str, list[float]], text: str) -> list[float]:
    v = cache.get(sha(text))
    if v is None:
        exit_error("임베딩 캐시에 없는 글이 있다. 먼저 embed 를 실행한다")
    return v


# ---------------------------------------------------------------- 리랭커


@dataclass
class RerankStats:
    calls: int = 0
    failures: int = 0
    latencies_ms: list[float] | None = None

    def add(self, ms: float, ok: bool) -> None:
        self.calls += 1
        self.failures += 0 if ok else 1
        if self.latencies_ms is None:
            self.latencies_ms = []
        self.latencies_ms.append(ms)


def make_reranker(url: str, key: str, timeout: float, stats: RerankStats) -> Callable[[str, list[str]],
                                                                                       list[float] | None]:
    def rerank(query: str, documents: list[str]) -> list[float] | None:
        body = json.dumps({"query": query, "documents": documents}).encode("utf-8")
        req = urllib.request.Request(url.rstrip("/") + "/v1/rerank", data=body, method="POST",
                                     headers={"Content-Type": "application/json", "X-Internal-Key": key})
        start = time.perf_counter()
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                scores = valid_scores(json.loads(resp.read().decode("utf-8")).get("scores"), len(documents))
        except (urllib.error.URLError, TimeoutError, OSError, ValueError, AttributeError):
            scores = None
        ms = (time.perf_counter() - start) * 1000
        if scores is not None and ms > timeout * 1000:   # 응답은 왔지만 예산 초과 = 실패로 본다
            scores = None
        stats.add(ms, scores is not None)
        return scores
    return rerank


def valid_scores(scores: object, n: int) -> list[float] | None:
    """길이 n 의 유한한 숫자 목록만 받는다(bool·문자열·NaN·inf 는 실패 = RRF 순서로 복귀)."""
    if not isinstance(scores, list) or len(scores) != n:
        return None
    out = []
    for s in scores:
        if isinstance(s, bool) or not isinstance(s, (int, float)) or not math.isfinite(s):
            return None
        out.append(float(s))
    return out


# ---------------------------------------------------------------- 파이프라인


@dataclass(frozen=True)
class Signals:
    e: list[str]
    b: list[str]
    g: list[str]


def signals(world: World, cache: dict[str, list[float]], record_id: str, pool: list[str],
            graph_mode: str = GRAPH_MODE, e_min_sim: float | None = E_MIN_SIM) -> Signals:
    summary = world.records[record_id]["summary"]
    texts = {c: world.text(c) for c in pool}
    e = core.ranking(core.cosine_scores(vec(cache, summary), {c: vec(cache, t) for c, t in texts.items()},
                                        e_min_sim))
    b = core.ranking(core.bm25_scores(summary, texts))
    g = core.ranking(core.graph_scores(summary, world.graph_input(record_id, pool), graph_mode, GRAPH_CHUNK_FACTOR))
    return Signals(e, b, g)


def fuse(sig: Signals, parts: Sequence[str]) -> list[str]:
    """신호 하나면 그 신호의 전체 순위(자르지 않음), 둘 이상이면 각 상위 DEPTH 개의 RRF."""
    lists = {"E": sig.e, "B": sig.b, "G": sig.g}
    chosen = [lists[p] for p in parts if p in lists]
    if len(chosen) == 1:
        return list(chosen[0])
    return core.ranking(core.rrf(c[:DEPTH] for c in chosen))


def rerank_order(query: str, ordered: list[str], texts: dict[str, str],
                 reranker: Callable[[str, list[str]], list[float] | None] | None) -> tuple[list[str], bool]:
    """상위 RERANK_TOP 개를 리랭커 점수로 다시 줄 세운다. 실패하면 원래 순서(False)."""
    head = ordered[:RERANK_TOP]
    if reranker is None or not head:
        return list(ordered), False
    scores = reranker(query, [texts[c] for c in head])
    if scores is None:
        return list(ordered), False
    by = dict(zip(head, scores, strict=True))
    return sorted(head, key=lambda c: (-by[c], head.index(c))) + list(ordered[RERANK_TOP:]), True


def rerank_all(query: str, pool: list[str], texts: dict[str, str],
               reranker: Callable[[str, list[str]], list[float] | None]) -> tuple[list[str], bool]:
    """참고 행 R: 풀 전체를 32개씩 나눠 리랭커만으로 줄 세운다."""
    scores: dict[str, float] = {}
    for i in range(0, len(pool), 32):
        part = pool[i:i + 32]
        s = reranker(query, [texts[c] for c in part])
        if s is None:
            return list(pool), False
        scores.update(zip(part, s, strict=True))
    return core.ranking(scores), True


MAIN_ROWS = ("E", "E+B", "E+B+G", "E+B+G+R")
EXTRA_ROWS = ("E+G", "E+R", "E+B+R", "E+G+R", "B", "G", "R")


def evaluate_rows(world: World, cache: dict[str, list[float]], anchors: list[dict], reranker,
                  rows: Sequence[str], graph_mode: str = GRAPH_MODE,
                  e_min_sim: float | None = E_MIN_SIM) -> dict:
    qc = world.quiz_concepts()
    per_row: dict[str, dict] = {r: {"hit": 0.0, "prec": 0.0, "off": 0, "rec_n": 0, "leaks": [],
                                    "rerank_ok": 0, "rerank_try": 0, "items": {}} for r in rows}
    counted = 0
    for a in anchors:
        rid = a["record_id"]
        pool = world.pool(rid)
        allowed = world.expected_allowed(rid)
        texts = {c: world.text(c) for c in pool}
        session = world.records[rid]["session"]
        names = world.concept_names(session)
        chunk_texts = {c: t for c, t in texts.items() if core.kind_of(c) == "chunk"}

        def concepts_of(c: str, _n=names, _t=chunk_texts) -> set[str]:
            return core.item_concepts(c, qc, _n, _t)

        gold = set(a["gold"])
        target: set[str] = set().union(*(concepts_of(g) for g in gold)) if gold else set()
        sig = signals(world, cache, rid, pool, graph_mode, e_min_sim)
        summary = a["summary"]
        if gold:
            counted += 1
        for row in rows:
            parts = row.split("+")
            stats = per_row[row]
            if row == "R":
                if reranker is None:
                    continue
                ordered, ok = rerank_all(summary, pool, texts, reranker)
                stats["rerank_try"] += 1
                stats["rerank_ok"] += int(ok)
                lists = {"R_input": pool, "R": ordered}
            else:
                fused = fuse(sig, [p for p in parts if p != "R"])
                lists = {"E": sig.e, "B": sig.b, "G": sig.g, "fused": fused}
                ordered = fused
                if "R" in parts:
                    if reranker is None:
                        continue
                    ordered, ok = rerank_order(summary, fused, texts, reranker)
                    stats["rerank_try"] += 1
                    stats["rerank_ok"] += int(ok)
                    lists["reranked"] = ordered[:RERANK_TOP]
            final = core.diversify(ordered, FINAL_K)
            lists["final"] = final
            stats["leaks"] += [(rid, n, c) for n, c in core.leaks(lists, allowed)]
            stats["items"][rid] = final
            if gold:
                stats["hit"] += core.hit_at(final, gold, FINAL_K)
                stats["prec"] += core.precision_at(final, gold, FINAL_K)
                if target:
                    stats["off"] += core.off_concept_count(final, target, concepts_of)
                    stats["rec_n"] += len(final)
    out = {}
    for row, s in per_row.items():
        if row not in per_row or (("R" in row.split("+")) and reranker is None):
            continue
        out[row] = {
            "n": counted,
            "hit@3": round(s["hit"] / counted, 4) if counted else None,
            "precision@3": round(s["prec"] / counted, 4) if counted else None,
            "off_concept_rate": round(s["off"] / s["rec_n"], 4) if s["rec_n"] else None,
            # 누출 = 허용 밖 후보가 하나라도 나온 출발점 수. leak_items 는 (출발점, 목록, 후보) 건수
            "leaks": len({rid for rid, _, _ in s["leaks"]}), "leak_items": len(s["leaks"]),
            "leak_examples": s["leaks"][:5],
            "rerank_ok": s["rerank_ok"], "rerank_try": s["rerank_try"],
            "items": s["items"],
        }
    return out


def adoption(table: dict) -> list[dict]:
    """사전 등록 규칙을 순서대로(B -> G -> R) 적용한다."""
    base = "E"
    steps = []
    for add in ("B", "G", "R"):
        parts = base.split("+") + [add]
        cand = "+".join(p for p in ("E", "B", "G", "R") if p in parts)
        if cand not in table or base not in table:
            steps.append({"add": add, "base": base, "candidate": cand, "adopted": False, "why": "row missing"})
            continue
        b, c = table[base], table[cand]
        d_hit = c["hit@3"] - b["hit@3"]
        d_prec = c["precision@3"] - b["precision@3"]
        off_ok = (c["off_concept_rate"] or 0) <= (b["off_concept_rate"] or 0) + 1e-9
        # R 이 붙은 행은 리랭커 호출이 MIN_RERANK_OK_RATE 이상 성공해야 판정한다(대부분 RRF 대체면 R 을 잰 것이 아니다)
        rr_valid = add != "R" or (c.get("rerank_try", 0) > 0
                                  and c.get("rerank_ok", 0) / c["rerank_try"] >= MIN_RERANK_OK_RATE)
        ok = ((d_hit >= ADOPT_HIT_GAIN - 1e-9 or d_prec >= ADOPT_PREC_GAIN - 1e-9) and c["leaks"] == 0 and off_ok
              and rr_valid)
        steps.append({"add": add, "base": base, "candidate": cand, "d_hit@3": round(d_hit, 4),
                      "d_precision@3": round(d_prec, 4), "off_concept_ok": off_ok, "leaks": c["leaks"],
                      "rerank_valid": rr_valid, "adopted": ok})
        if ok:
            base = cand
    return steps


# ---------------------------------------------------------------- PT-53


def bm25_pair(a: str, b: str, corpus: dict[str, str]) -> float:
    """대칭 정규화 BM25: (s(a->b)/s(a->a) + s(b->a)/s(b->b)) / 2. 통계는 corpus(같은 분할의 요약들)에서."""
    def norm(q: str, d: str) -> float:
        docs = dict(corpus)
        docs["__q__"], docs["__d__"] = q, d
        s = core.bm25_scores(q, docs)
        self_s = s.get("__q__", 0.0)
        return s.get("__d__", 0.0) / self_s if self_s else 0.0
    return (norm(a, b) + norm(b, a)) / 2


def pair_features(pairs: list[dict], cache: dict[str, list[float]]) -> list[dict]:
    corpus = {}
    for p in pairs:
        corpus[sha(p["a"])] = p["a"]
        corpus[sha(p["b"])] = p["b"]
    out = []
    for p in pairs:
        cos = core.cosine(vec(cache, p["a"]), vec(cache, p["b"]))
        rest = {k: v for k, v in corpus.items() if k not in (sha(p["a"]), sha(p["b"]))}
        out.append({"pair_id": p["pair_id"], "label": p["label"], "cos": cos, "bm25n": bm25_pair(p["a"], p["b"], rest)})
    return out


def accuracy(feats: list[dict], predict: Callable[[dict], bool]) -> dict:
    tp = sum(1 for f in feats if predict(f) and f["label"] == "same")
    tn = sum(1 for f in feats if not predict(f) and f["label"] == "different")
    fp = sum(1 for f in feats if predict(f) and f["label"] == "different")
    fn = sum(1 for f in feats if not predict(f) and f["label"] == "same")
    n = len(feats)
    return {"n": n, "accuracy": round((tp + tn) / n, 4) if n else None, "tp": tp, "tn": tn, "fp": fp, "fn": fn,
            "false_merge_rate": round(fp / (fp + tn), 4) if fp + tn else None,
            "missed_merge_rate": round(fn / (fn + tp), 4) if fn + tp else None}


def fit_pt53(feats: list[dict]) -> dict:
    """dev 에서 결합 규칙(w*cos + (1-w)*bm25n >= t)과 코사인 단독 임계값을 고른다. 동점: 정확도, w 큰 것, t 작은 것."""
    best = None
    for w in PT53_W_GRID:
        for t in PT53_T_GRID:
            acc = accuracy(feats, lambda f, w=w, t=t: w * f["cos"] + (1 - w) * f["bm25n"] >= t)["accuracy"]
            key = (-acc, -w, t)
            if best is None or key < best[0]:
                best = (key, w, t)
    best_cos = None
    for t in PT53_T_GRID:
        acc = accuracy(feats, lambda f, t=t: f["cos"] >= t)["accuracy"]
        key = (-acc, t)
        if best_cos is None or key < best_cos[0]:
            best_cos = (key, t)
    return {"combo_w": best[1], "combo_t": best[2], "cos_t": best_cos[1]}


def pt53_decision(table: dict) -> dict:
    """사전 등록 규칙 7: 결합이 코사인 0.7보다 정확도 +10%p 이상이고 false merge(잘못 묶음) 수가 늘지 않으면 결합 제안."""
    base = table["cos>=0.7"]
    combo = next(v for k, v in table.items() if "bm25n" in k)
    gain = combo["accuracy"] - base["accuracy"]
    adopt = gain >= PT53_ADOPT_GAIN - 1e-9 and combo["fp"] <= base["fp"]
    return {"accuracy_gain": round(gain, 4), "fp_base": base["fp"], "fp_combo": combo["fp"], "adopt_combo": adopt}


def pt53_table(feats: list[dict], params: dict) -> dict:
    w, t = params["combo_w"], params["combo_t"]
    return {
        "cos>=0.7": accuracy(feats, lambda f: f["cos"] >= PT53_COS),
        f"cos>={params['cos_t']} (dev 맞춤)": accuracy(feats, lambda f: f["cos"] >= params["cos_t"]),
        f"{w}*cos+{round(1 - w, 2)}*bm25n>={t} (dev 맞춤)":
            accuracy(feats, lambda f: w * f["cos"] + (1 - w) * f["bm25n"] >= t),
    }


# ---------------------------------------------------------------- 봉인 · 실행


# 봉인 측정이 읽는 입력 전부(봉인 질의 + 후보·라벨·PT-53 맞춤에 쓰는 dev 쌍 + 임베딩 캐시).
SEALED_INPUTS = (
    "authored/concepts.jsonl", "authored/quizzes.jsonl", "authored/students.jsonl", "authored/answers.jsonl",
    "authored/records.jsonl", "authored/pairs.jsonl", "chunks.jsonl", "anchors_sealed.jsonl",
    "pairs_dev.jsonl", "pairs_sealed.jsonl", "embeddings_bge-m3.jsonl",
)


def file_sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _read_sha_file(path: Path) -> dict[str, str]:
    """'<sha256>  <이름>' 줄 -> {이름: sha256}."""
    out = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            digest, name = line.split(maxsplit=1)
            out[name.strip()] = digest
    return out


def check_sealed(data: Path) -> None:
    """sealed.sha256(분리 때 동결) + sealed_inputs.sha256(봉인 측정 입력 전부, 사전 등록 때 동결) 이 모두 맞아야 한다."""
    inputs_file = data / "sealed_inputs.sha256"
    if not inputs_file.exists():
        exit_error("sealed_inputs.sha256 이 없다. 사전 등록 전에 freeze-inputs 를 실행한다")
    split_frozen, inputs_frozen = _read_sha_file(data / "sealed.sha256"), _read_sha_file(inputs_file)
    missing = [n for n in SEALED_INPUTS if n not in inputs_frozen]
    if missing:
        exit_error(f"봉인 입력 해시 목록에 빠진 파일: {missing}")
    # 두 파일을 합치지 않고 각각 모두 검사한다(같은 파일이 두 곳에 있으면 둘 다 맞아야 한다).
    for frozen in (split_frozen, inputs_frozen):
        for name, digest in frozen.items():
            if file_sha(data / name) != digest:
                exit_error(f"봉인 파일 해시 불일치: {name}")


def cmd_freeze_inputs(args: argparse.Namespace, data: Path) -> None:
    out = data / "sealed_inputs.sha256"
    text = "".join(f"{file_sha(data / n)}  {n}\n" for n in SEALED_INPUTS)
    try:
        with out.open("x", encoding="utf-8", newline="\n") as f:   # 이미 있으면 덮지 않는다(동결)
            f.write(text)
    except FileExistsError:
        exit_error(f"{out.name} 이 이미 있다(동결)")
    print(text, end="")
    print(f"sealed_inputs.sha256 = {file_sha(out)}")


def git_head() -> str:
    try:
        return subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True, text=True, check=True,
                              cwd=Path(__file__).parent).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        return "unknown"


def params_snapshot() -> dict:
    return {"DEPTH": DEPTH, "E_MIN_SIM": E_MIN_SIM, "GRAPH_MODE": GRAPH_MODE,
            "GRAPH_CHUNK_FACTOR": GRAPH_CHUNK_FACTOR, "RRF_K": core.RRF_K, "BM25": [core.BM25_K1, core.BM25_B],
            "RERANK_TOP": RERANK_TOP, "RERANK_TIMEOUT_S": RERANK_TIMEOUT_S,
            "REF_RERANK_TIMEOUT_S": REF_RERANK_TIMEOUT_S, "FINAL_K": FINAL_K,
            "ADOPT": {"hit@3": ADOPT_HIT_GAIN, "precision@3": ADOPT_PREC_GAIN}}


def _result_path(data: Path, task: str, split: str, suffix: str = "") -> Path:
    return data / "results" / f"{task}_{split}{suffix}.json"


def _prepare(args: argparse.Namespace, data: Path, task: str) -> Path:
    out = _result_path(data, task, args.split, args.suffix or "")
    if args.split != "sealed":
        out.parent.mkdir(exist_ok=True)
        return out
    if not args.confirm_sealed:
        exit_error("봉인 측정은 --confirm-sealed 가 있어야 한다(1회)")
    if task == "rec" and not getattr(args, "rerank_url", None):
        exit_error("봉인 추천 측정은 사전 등록된 R 행 때문에 --rerank-url 이 있어야 한다")
    check_sealed(data)
    if out.exists():
        exit_error(f"봉인 결과가 이미 있다(1회만): {out}")
    out.parent.mkdir(exist_ok=True)
    if _marker(out, task).exists():
        exit_error(f"봉인 측정을 이미 시작한 적이 있다(1회만): {_marker(out, task)}")
    return out


def _marker(out: Path, task: str) -> Path:
    return out.parent / f".{task}_sealed.started"


def _start_sealed(args: argparse.Namespace, out: Path, task: str) -> None:
    """봉인 시작 표식: 사전 점검(리랭커 예열 등)이 끝난 뒤, 계산 전에 배타 생성한다.

    측정이 중간에 실패해도 다시 돌리지 않는다(지우면 우회되므로 문서에 시작 시각·결과 해시를 남긴다).
    """
    if args.split != "sealed":
        return
    try:
        with _marker(out, task).open("x", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%dT%H:%M:%S%z") + f" git={git_head()}\n")
    except FileExistsError:
        exit_error(f"봉인 측정을 이미 시작한 적이 있다(1회만): {_marker(out, task)}")


def cmd_rec(args: argparse.Namespace, data: Path) -> None:
    out = _prepare(args, data, "rec")
    world = load_world(data)
    cache = load_cache(data)
    anchors = load_jsonl(data / f"anchors_{args.split}.jsonl", ("record_id", "gold", "summary"))
    stats, ref_stats = RerankStats(), RerankStats()
    reranker = ref_reranker = None
    if args.rerank_url:
        key = os.environ.get("AI_INTERNAL_KEY", "")
        # 예열: 실제와 같은 크기(조각 RERANK_TOP 개)로 1회, 30초 예산, 측정에 넣지 않음. 실패하면 봉인 표식을 만들기 전에 멈춘다.
        sample = [c["content"] for c in list(world.chunks.values())[:RERANK_TOP]]
        if make_reranker(args.rerank_url, key, 30.0, RerankStats())("preflight", sample) is None:
            exit_error("리랭커에 연결하지 못했다")
        reranker = make_reranker(args.rerank_url, key, RERANK_TIMEOUT_S, stats)
        # 참고 행 R(풀 전체 32개씩)은 2초 안에 안 끝나 서버에 일이 밀리고 다음 호출까지 늦춘다.
        # 그래서 다른 행을 모두 잰 뒤 따로, 넉넉한 예산(REF_RERANK_TIMEOUT_S)으로 돌린다. 지연은 따로 기록한다.
        ref_reranker = make_reranker(args.rerank_url, key, REF_RERANK_TIMEOUT_S, ref_stats)
    _start_sealed(args, out, "rec")
    started = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    graph_mode = args.graph_mode or GRAPH_MODE
    e_min_sim = E_MIN_SIM if args.e_min_sim is None else (None if args.e_min_sim < 0 else args.e_min_sim)
    table = evaluate_rows(world, cache, anchors, reranker, [r for r in MAIN_ROWS + EXTRA_ROWS if r != "R"],
                          graph_mode, e_min_sim)
    if ref_reranker is not None:
        table |= evaluate_rows(world, cache, anchors, ref_reranker, ("R",), graph_mode, e_min_sim)

    def lat(s: RerankStats) -> dict:
        v = sorted(s.latencies_ms or [])
        return {"calls": s.calls, "failures": s.failures,
                "p50_ms": round(v[len(v) // 2], 1) if v else None,
                "p95_ms": round(v[max(0, int(len(v) * 0.95) - 1)], 1) if v else None}

    result = {
        "task": "review_rec", "split": args.split, "started": started, "git_head": git_head(),
        "params": {**params_snapshot(), "GRAPH_MODE": graph_mode, "E_MIN_SIM": e_min_sim},
        "anchors": len(anchors), "anchors_with_gold": sum(1 for a in anchors if a["gold"]),
        "rerank": lat(stats), "rerank_ref_R": lat(ref_stats),
        "table": table, "adoption": adoption(table),
        "label_note": "정답은 Codex 초안 라벨(사람 확인 전), 데이터는 AI 작성",
    }
    write_files_atomic({out: (json.dumps(result, ensure_ascii=False, indent=1) + "\n", "utf-8")})
    print_table(result)


def print_table(result: dict) -> None:
    print(f"split={result['split']} anchors={result['anchors']} (gold {result['anchors_with_gold']}) "
          f"rerank={result['rerank']}")
    print(f"{'row':10} {'Hit@3':>7} {'P@3':>7} {'off':>7} {'leaks':>6} {'rr ok':>8}")
    for row, r in result["table"].items():
        print(f"{row:10} {r['hit@3']:>7} {r['precision@3']:>7} {r['off_concept_rate']!s:>7} {r['leaks']:>6} "
              f"{r['rerank_ok']}/{r['rerank_try']:<4}")
    for s in result["adoption"]:
        print("adopt", json.dumps(s, ensure_ascii=False))


def cmd_pt53(args: argparse.Namespace, data: Path) -> None:
    out = _prepare(args, data, "pt53")
    _start_sealed(args, out, "pt53")
    cache = load_cache(data)
    dev = pair_features(load_jsonl(data / "pairs_dev.jsonl", ("pair_id", "a", "b", "label")), cache)
    params = fit_pt53(dev)
    feats = dev if args.split == "dev" else pair_features(
        load_jsonl(data / "pairs_sealed.jsonl", ("pair_id", "a", "b", "label")), cache)
    table = pt53_table(feats, params)
    result = {"task": "pt53", "split": args.split, "git_head": git_head(), "params_from_dev": params,
              "table": table, "decision": pt53_decision(table),
              "features": [{k: (round(v, 4) if isinstance(v, float) else v) for k, v in f.items()} for f in feats]}
    write_files_atomic({out: (json.dumps(result, ensure_ascii=False, indent=1) + "\n", "utf-8")})
    print(json.dumps({k: result[k] for k in ("split", "params_from_dev", "table", "decision")}, ensure_ascii=False,
                     indent=1))


def main(argv: list[str] | None = None) -> None:
    utf8_stdout()
    parser = argparse.ArgumentParser(prog="eval.review_rec.run")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("embed")
    p.add_argument("--data", required=True)
    p.add_argument("--ollama", default="http://127.0.0.1:11434")
    sub.add_parser("freeze-inputs").add_argument("--data", required=True)
    for name in ("rec", "pt53"):
        p = sub.add_parser(name)
        p.add_argument("--data", required=True)
        p.add_argument("--split", choices=("dev", "sealed"), required=True)
        p.add_argument("--confirm-sealed", action="store_true")
        p.add_argument("--suffix", help="dev 탐색 결과 파일 이름 꼬리(봉인에는 쓰지 않음)")
        if name == "rec":
            p.add_argument("--rerank-url")
            p.add_argument("--graph-mode", choices=("mention", "all"), help="dev 탐색용. 봉인은 사전 등록값")
            p.add_argument("--e-min-sim", type=float, help="dev 탐색용(음수 = 제한 없음). 봉인은 사전 등록값")
    args = parser.parse_args(argv)
    why = output_dir_problem(args.data)
    if why:
        parser.error(f"--data 는 git 저장소 밖이어야 한다: {why}")
    if getattr(args, "split", None) == "sealed" and (getattr(args, "graph_mode", None) or
                                                      getattr(args, "e_min_sim", None) is not None or args.suffix):
        parser.error("봉인 측정에서는 사전 등록 파라미터만 쓴다(--graph-mode/--e-min-sim/--suffix 금지)")
    try:
        {"embed": cmd_embed, "freeze-inputs": cmd_freeze_inputs, "rec": cmd_rec,
         "pt53": cmd_pt53}[args.cmd](args, Path(args.data))
    except (OSError, ValueError, KeyError) as e:
        exit_error(str(e))


if __name__ == "__main__":
    main()
