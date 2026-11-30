"""평가 데이터 만들기: 조각 -> Codex 라벨 프롬프트 -> 라벨 모으기 -> dev/봉인 분리·동결.

  python -m eval.review_rec.build chunks  --data D --corpus C [--verify-cache EMB]
  python -m eval.review_rec.build prompts --data D
  (Codex CLI 로 D/labels/prompt_*.md 를 읽어 D/labels/codex_*.json 을 쓴다. 저장소 밖에서 사람이 실행)
  python -m eval.review_rec.build collect --data D
  python -m eval.review_rec.build split   --data D [--seed S]

D 는 git 저장소 밖이어야 한다. 봉인 파일이 이미 있으면 split 은 덮지 않는다(동결).
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

from data_tools.common import (
    exit_error,
    jsonl_text,
    load_jsonl,
    output_dir_problem,
    utf8_stdout,
    write_files_atomic,
    write_jsonl,
)

from . import chunker, core
from .dataset import load_world

SPLIT_SEED = "review-rec-20261129"
N_DEV_STUDENTS = 3          # 학생 6기록 단위라 dev 18 / 봉인 42 (20/40 에 가장 가까운 학생 단위 분리)
N_DEV_PAIRS = 40
LABEL_NOTE = "Codex 초안, 사람 확인 전"
AUTHOR_NOTE = "데이터(문항·개념·학생·화면 요약·요약 쌍) 작성자 = AI(Claude). 실제 학생 데이터 아님"

CRITERIA = """판정 기준(반드시 지킬 것):
- 정답 = 이 학생이 방금 본 화면(출발점 요약) 다음에 '이어서 복습하면 좋은 것'. 같은 개념이거나 같은 학습 맥락(같은 절·같은
  예제·같은 문제를 푸는 데 직접 필요한 내용)이어야 한다.
- 단어가 겹친다는 이유만으로는 정답이 아니다. '반복문', '스택', '큐', '트리', '해시'처럼 같은 단어라도 다른 뜻이나 다른
  주제로 쓰였으면 정답이 아니다. 화면이 실제로 무엇을 배우는 중인지를 기준으로 판단할 것.
- 후보는 아래 목록 안에서만 고른다(목록 밖 id 금지). 출발점마다 1~4개. 정말 이어서 볼 만한 것이 하나도 없으면 빈 목록과 이유.
- 문항(quiz:)은 이 학생이 틀린 문항이다. 조각(chunk:)은 이 수업 자료의 일부다. 종류 비율은 신경 쓰지 말고 관련성만 본다.
- 확신이 낮은 것은 넣지 않는다(정밀도 우선)."""


def _require_data(parser: argparse.ArgumentParser, data: str) -> Path:
    why = output_dir_problem(data)
    if why:
        parser.error(f"--data 는 git 저장소 밖 로컬 데이터 폴더여야 한다: {data!r} — {why}")
    return Path(data)


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


# ---------------------------------------------------------------- chunks


def cmd_chunks(args: argparse.Namespace, data: Path) -> None:
    chunks = chunker.corpus_chunks(Path(args.corpus))
    if args.verify_cache:
        bad = chunker.verify_against_cache(chunks, chunker.cached_shas(Path(args.verify_cache)))
        if bad:
            exit_error(f"Java char800-v1 결과와 다른 조각 {len(bad)}개: {[c.chunk_id for c in bad[:5]]}")
    rows = [{"chunk_id": c.chunk_id, "session": c.session, "filename": c.filename, "page": c.page,
             "chunker": chunker.CHUNKER_ID, "sha256": c.sha256, "content": c.content} for c in chunks]
    write_jsonl(data / "chunks.jsonl", rows)
    per = {s: sum(1 for c in chunks if c.session == s) for s in sorted({c.session for c in chunks})}
    print(f"chunks: {len(rows)} {per} verified={bool(args.verify_cache)}")


# ---------------------------------------------------------------- prompts


def _candidate_block(world, cid: str) -> str:
    if core.kind_of(cid) == "quiz":
        q = world.quizzes[cid[len(core.QUIZ):]]
        extra = f" 보기: {' / '.join(q['choices'])}" if q.get("choices") else ""
        return f"[{cid}] (문항, {q['type']}) {q['question']}{extra}"
    c = world.chunks[cid[len(core.CHUNK):]]
    body = c["content"].replace("\n", " ")
    return f"[{cid}] (자료 조각, {c['filename']} p={c['page']}) {body}"


def cmd_prompts(args: argparse.Namespace, data: Path) -> None:
    world = load_world(data)
    out: dict[Path, tuple[str, str]] = {}
    students = sorted({r["student_id"] for r in world.records.values()})
    for sid in students:
        recs = sorted((r for r in world.records.values() if r["student_id"] == sid), key=lambda r: r["record_id"])
        pool = world.pool(recs[0]["record_id"])
        if any(world.pool(r["record_id"]) != pool for r in recs):
            exit_error(f"{sid}: 기록마다 후보 풀이 다르다(수업이 여러 개?)")
        lines = [
            "너는 복습 추천 평가 데이터의 라벨러다. 파일을 고치지 말고 판정만 JSON 으로 답하라.",
            "", CRITERIA, "",
            "출력 형식(JSON 하나만, 설명 문장 없이):",
            '{"labels": [{"record_id": "...", "gold": ["quiz:..", "chunk:.."], "reason": "한 문장"}]}',
            "", f"## 학생 {sid}의 출발점(화면 요약) {len(recs)}개",
        ]
        lines += [f"- {r['record_id']}: {r['summary']}" for r in recs]
        lines += ["", f"## 후보 {len(pool)}개"]
        lines += [_candidate_block(world, c) for c in pool]
        out[data / "labels" / f"prompt_{sid}.md"] = ("\n".join(lines) + "\n", "utf-8")
    pairs = load_jsonl(data / "authored" / "pairs.jsonl", ("pair_id", "a", "b"))
    lines = [
        "너는 학습 화면 요약 묶음 판정의 라벨러다. 파일을 고치지 말고 판정만 JSON 으로 답하라.",
        "",
        "두 요약이 '같은 학습'(같은 화면·같은 내용을 다르게 요약한 것, 하나의 복습 묶음으로 세야 함)이면 same,",
        "'비슷하지만 다른 학습'(for 문과 while 문, 스택과 큐처럼 주제가 이웃하지만 따로 복습해야 하는 내용)이면 different.",
        "단어가 많이 겹쳐도 배우는 내용이 다르면 different, 표현이 달라도 같은 내용이면 same.",
        "",
        "출력 형식(JSON 하나만): {\"labels\": [{\"pair_id\": \"P001\", \"label\": \"same\"|\"different\"}]}",
        "", f"## 쌍 {len(pairs)}개",
    ]
    lines += [f"- {p['pair_id']}\n  A: {p['a']}\n  B: {p['b']}" for p in pairs]
    out[data / "labels" / "prompt_pairs.md"] = ("\n".join(lines) + "\n", "utf-8")
    (data / "labels").mkdir(exist_ok=True)
    write_files_atomic(out)
    print(f"prompts: {len(out)} files in {data / 'labels'}")


# ---------------------------------------------------------------- collect


def _parse_codex(path: Path) -> dict:
    text = path.read_text(encoding="utf-8-sig").strip()
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end < start:
        raise ValueError(f"{path.name}: JSON 이 없다")
    return json.loads(text[start:end + 1])


def cmd_collect(args: argparse.Namespace, data: Path) -> None:
    world = load_world(data)
    anchors = []
    for rid in sorted(world.records):
        rec = world.records[rid]
        path = data / "labels" / f"codex_{rec['student_id']}.json"
        labels = {x["record_id"]: x for x in _parse_codex(path)["labels"]}
        if rid not in labels:
            exit_error(f"{path.name}: {rid} 라벨 없음")
        pool = set(world.pool(rid))
        gold = list(dict.fromkeys(labels[rid]["gold"]))
        outside = [g for g in gold if g not in pool]
        if outside:
            exit_error(f"{rid}: 후보 풀 밖 정답 {outside}")
        if len(gold) > 4:
            exit_error(f"{rid}: 정답 {len(gold)}개(최대 4)")
        anchors.append({"record_id": rid, "student_id": rec["student_id"], "session": rec["session"],
                        "kind": rec.get("kind", "normal"), "summary": rec["summary"], "gold": gold,
                        "label_reason": labels[rid].get("reason", ""), "label_source": "codex",
                        "label_status": LABEL_NOTE})
    pairs = load_jsonl(data / "authored" / "pairs.jsonl", ("pair_id", "a", "b", "intent"))
    plabels = {x["pair_id"]: x["label"] for x in _parse_codex(data / "labels" / "codex_pairs.json")["labels"]}
    prow = []
    for p in pairs:
        lab = plabels.get(p["pair_id"])
        if lab not in ("same", "different"):
            exit_error(f"{p['pair_id']}: 라벨 없음/형식 오류 {lab!r}")
        prow.append({**p, "label": lab, "label_source": "codex", "label_status": LABEL_NOTE})
    write_files_atomic({data / "anchors_all.jsonl": (jsonl_text(anchors), "utf-8"),
                        data / "pairs_all.jsonl": (jsonl_text(prow), "utf-8")})
    empty = sum(1 for a in anchors if not a["gold"])
    agree = sum(1 for p in prow if p["label"] == p["intent"])
    print(f"anchors: {len(anchors)} (empty gold {empty}), pairs: {len(prow)} (codex == author intent {agree})")


# ---------------------------------------------------------------- split


def pair_groups(pairs: list[dict]) -> dict[str, list[dict]]:
    """요약 문장(A든 B든)을 하나라도 같이 쓰는 쌍은 같은 그룹(dev/봉인에 나뉘어 들어가지 않게).

    그룹 키 = 그룹 안 A 문장 중 사전순 첫 번째(그룹마다 A 가 하나면 그 A 문장).
    """
    parent: dict[str, str] = {}

    def find(x: str) -> str:
        parent.setdefault(x, x)
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    for p in pairs:
        ra, rb = find(p["a"]), find(p["b"])
        if ra != rb:
            parent[rb] = ra
    members: dict[str, list[dict]] = {}
    for p in pairs:
        members.setdefault(find(p["a"]), []).append(p)
    return {min(q["a"] for q in group): group for group in members.values()}


def split_pairs(pairs: list[dict], n_dev: int, seed: str) -> tuple[list[dict], list[dict]]:
    groups = pair_groups(pairs)
    order = sorted(groups, key=lambda g: core.stable_hash(seed, g))
    dev: list[dict] = []
    for g in order:
        if len(dev) + len(groups[g]) <= n_dev:
            dev.extend(groups[g])
    dev_ids = {p["pair_id"] for p in dev}
    return ([p for p in pairs if p["pair_id"] in dev_ids], [p for p in pairs if p["pair_id"] not in dev_ids])


def cmd_split(args: argparse.Namespace, data: Path) -> None:
    sealed_files = [data / "anchors_sealed.jsonl", data / "pairs_sealed.jsonl"]
    if any(f.exists() for f in sealed_files) and not args.check_only:
        exit_error("봉인 파일이 이미 있다(동결). 다시 만들지 않는다")
    anchors = load_jsonl(data / "anchors_all.jsonl", ("record_id", "student_id", "session", "gold"))
    students = {a["student_id"]: a["session"] for a in anchors}
    dev_students, _ = core.split_groups(students, N_DEV_STUDENTS, args.seed)
    a_dev = [a for a in anchors if a["student_id"] in dev_students]
    a_sealed = [a for a in anchors if a["student_id"] not in dev_students]
    pairs = load_jsonl(data / "pairs_all.jsonl", ("pair_id", "a", "b", "label"))
    p_dev, p_sealed = split_pairs(pairs, N_DEV_PAIRS, args.seed)
    if args.check_only:
        print(json.dumps({"dev_students": dev_students, "anchors": [len(a_dev), len(a_sealed)],
                          "pairs": [len(p_dev), len(p_sealed)]}, ensure_ascii=False))
        return
    files = {
        data / "anchors_dev.jsonl": a_dev, data / "anchors_sealed.jsonl": a_sealed,
        data / "pairs_dev.jsonl": p_dev, data / "pairs_sealed.jsonl": p_sealed,
    }
    write_files_atomic({p: (jsonl_text(rows), "utf-8") for p, rows in files.items()})
    manifest_inputs = ["chunks.jsonl", "anchors_all.jsonl", "pairs_all.jsonl"] + \
        [f"authored/{n}" for n in ("concepts.jsonl", "quizzes.jsonl", "students.jsonl", "answers.jsonl",
                                   "records.jsonl", "pairs.jsonl")] + [p.name for p in files]
    manifest = {
        "dataset": "review_rec_20261129", "split_seed": args.seed, "dev_students": dev_students,
        "counts": {"anchors_dev": len(a_dev), "anchors_sealed": len(a_sealed),
                   "pairs_dev": len(p_dev), "pairs_sealed": len(p_sealed)},
        "author_note": AUTHOR_NOTE, "label_note": LABEL_NOTE,
        "sha256": {n: sha256_file(data / n) for n in manifest_inputs},
    }
    write_files_atomic({data / "MANIFEST.json": (json.dumps(manifest, ensure_ascii=False, indent=1) + "\n", "utf-8"),
                        data / "sealed.sha256": (
                            "".join(f"{sha256_file(f)}  {f.name}\n" for f in sealed_files), "utf-8")})
    print(json.dumps(manifest["counts"], ensure_ascii=False), "dev_students", dev_students)


def main(argv: list[str] | None = None) -> None:
    utf8_stdout()
    parser = argparse.ArgumentParser(prog="eval.review_rec.build")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("chunks")
    p.add_argument("--data", required=True)
    p.add_argument("--corpus", required=True)
    p.add_argument("--verify-cache")
    for name in ("prompts", "collect"):
        sub.add_parser(name).add_argument("--data", required=True)
    p = sub.add_parser("split")
    p.add_argument("--data", required=True)
    p.add_argument("--seed", default=SPLIT_SEED)
    p.add_argument("--check-only", action="store_true")
    args = parser.parse_args(argv)
    data = _require_data(parser, args.data)
    try:
        {"chunks": cmd_chunks, "prompts": cmd_prompts, "collect": cmd_collect, "split": cmd_split}[args.cmd](args, data)
    except (OSError, ValueError, KeyError) as e:
        exit_error(str(e))


if __name__ == "__main__":
    main()
