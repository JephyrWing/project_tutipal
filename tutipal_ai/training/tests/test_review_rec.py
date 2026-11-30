"""복습 연결 추천 평가(eval.review_rec): BM25 · RRF · 그래프 점수 · 상위 3 · 누출 검사 · 분리 고정 · 청커 이식.

무거운 의존성(Ollama, 리랭커, numpy) 없이 돈다. 임베딩·리랭커는 가짜 값으로 대신한다.
"""

import json
import math

import pytest

from eval.review_rec import build, chunker, core, run
from eval.review_rec.dataset import load_world

# ---------------------------------------------------------------- BM25 · 코사인 · RRF


def test_bigrams_match_java_rules():
    # 소문자, ASCII 공백 제거, 문자 2-gram (RagEvalBm25.bigrams)
    assert core.bigrams("Ab c\n") == ["ab", "bc"]
    assert core.bigrams("a") == []


def test_bm25_scores_only_matching_docs_and_formula():
    docs = {"d1": "해시 테이블", "d2": "교착 상태"}
    s = core.bm25_scores("해시", docs)
    assert set(s) == {"d1"}
    # 손 계산: N=2, df(해시)=1 -> idf = ln(1 + (2-1+0.5)/(1+0.5)) = ln 2
    t1, t2 = core.bigrams("해시 테이블"), core.bigrams("교착 상태")
    avg = (len(t1) + len(t2)) / 2
    expected = math.log(2) * 1 * 2.2 / (1 + 1.2 * (1 - 0.75 + 0.75 * len(t1) / avg))
    assert s["d1"] == pytest.approx(expected)


def test_bm25_empty_pool():
    assert core.bm25_scores("x", {}) == {}


def test_cosine_basic_and_zero():
    assert core.cosine([1, 0], [1, 0]) == pytest.approx(1.0)
    assert core.cosine([1, 0], [0, 1]) == pytest.approx(0.0)
    assert core.cosine([0, 0], [1, 1]) == 0.0
    with pytest.raises(ValueError):
        core.cosine([1], [1, 2])


def test_ranking_ties_break_by_id():
    assert core.ranking({"b": 1.0, "a": 1.0, "c": 2.0}) == ["c", "a", "b"]
    assert core.ranking({"b": 1.0, "a": 1.0, "c": 2.0}, top=2) == ["c", "a"]


def test_rrf_k60():
    s = core.rrf([["x", "y"], ["y"]], k=60)
    assert s["x"] == pytest.approx(1 / 61)
    assert s["y"] == pytest.approx(1 / 62 + 1 / 61)
    assert core.ranking(s) == ["y", "x"]


# ---------------------------------------------------------------- 그래프


def _graph():
    return core.GraphInput(
        wrong_quiz_concepts={"quiz:Q1": ["C1"], "quiz:Q2": ["C1", "C2"], "quiz:Q3": ["C3"]},
        concept_names={"C1": "로드 팩터", "C2": "분리 체이닝", "C3": "퀵 정렬", "C4": "세마포어"},
        chunk_texts={"chunk:a": "로드  팩터는 원소 수 / 버킷 수", "chunk:b": "세마포어 설명", "chunk:c": "무관"},
    )


def test_graph_mention_mode_uses_concepts_named_in_summary():
    s = core.graph_scores("오늘은 로드 팩터 공부", _graph(), "mention", 0.5)
    # 1홉: C1 이 달린 오답 Q1, Q2 (각 1점). 2홉: 본문에 '로드 팩터'(공백 정규화)가 나오는 조각 a = 0.5
    assert s == {"quiz:Q1": 1.0, "quiz:Q2": 1.0, "chunk:a": 0.5}


def test_graph_mention_falls_back_to_all_when_no_concept_named():
    s = core.graph_scores("아무 개념도 없는 글", _graph(), "mention", 0.5)
    assert s == core.graph_scores("다른 글", _graph(), "all", 0.5)


def test_graph_all_mode_weights_by_wrong_answer_count():
    s = core.graph_scores("x", _graph(), "all", 0.5)
    # 가중치: C1=2(Q1,Q2), C2=1, C3=1. Q2 = C1+C2 = 3. 조각 a = C1 2 x 0.5 = 1. C4(세마포어)는 내 오답 개념이 아님
    assert s == {"quiz:Q1": 2.0, "quiz:Q2": 3.0, "quiz:Q3": 1.0, "chunk:a": 1.0}
    assert "chunk:b" not in s


def test_graph_unknown_mode():
    with pytest.raises(ValueError):
        core.graph_scores("x", _graph(), "llm")


# ---------------------------------------------------------------- 상위 3


def test_diversify_swaps_in_missing_kind():
    ordered = ["quiz:1", "quiz:2", "quiz:3", "chunk:a", "chunk:b"]
    assert core.diversify(ordered, 3) == ["quiz:1", "quiz:2", "chunk:a"]
    ordered = ["chunk:a", "chunk:b", "chunk:c", "quiz:1"]
    assert core.diversify(ordered, 3) == ["chunk:a", "chunk:b", "quiz:1"]


def test_diversify_keeps_order_when_mixed_or_impossible():
    assert core.diversify(["quiz:1", "chunk:a", "quiz:2", "chunk:b"], 3) == ["quiz:1", "chunk:a", "quiz:2"]
    assert core.diversify(["chunk:a", "chunk:b", "chunk:c", "chunk:d"], 3) == ["chunk:a", "chunk:b", "chunk:c"]
    assert core.diversify(["chunk:a"], 3) == ["chunk:a"]


def test_metrics():
    rec = ["a", "b", "c"]
    assert core.hit_at(rec, {"c"}) == 1.0
    assert core.hit_at(rec, {"z"}) == 0.0
    assert core.precision_at(rec, {"a", "c", "z"}) == pytest.approx(2 / 3)
    assert core.precision_at(["a"], {"a"}) == pytest.approx(1 / 3)   # 분모는 항상 3


def test_off_concept_count():
    concepts = {"x": {"C1"}, "y": {"C2"}, "z": set()}
    assert core.off_concept_count(["x", "y", "z"], {"C1"}, lambda c: concepts[c]) == 2


# ---------------------------------------------------------------- 권한 · 누출


ANSWERS = [
    core.Answer("S1", "Q1", False),   # 내 오답 -> 허용
    core.Answer("S1", "Q2", True),    # 맞힘 -> 제외
    core.Answer("S1", "Q3", None),    # 채점 전 -> 제외
    core.Answer("S2", "Q4", False),   # 남의 오답 -> 제외
    core.Answer("S1", "Q9", False),   # 다른 수업 오답 -> 제외
]
QUIZ_SESSION = {"Q1": "A", "Q2": "A", "Q3": "A", "Q4": "A", "Q9": "B"}
CHUNK_SESSION = {"a1": "A", "b1": "B"}


def test_expected_allowed_only_my_wrong_answers_and_my_session():
    allowed = core.expected_allowed("S1", "A", {"S1": ["A"]}, ANSWERS, QUIZ_SESSION, CHUNK_SESSION)
    assert allowed == {"quiz:Q1", "chunk:a1"}


def test_expected_allowed_empty_when_not_enrolled():
    assert core.expected_allowed("S1", "B", {"S1": ["A"]}, ANSWERS, QUIZ_SESSION, CHUNK_SESSION) == set()


def test_leaks_reports_every_list_and_item():
    allowed = {"quiz:Q1", "chunk:a1"}
    assert core.leaks({"final": ["quiz:Q1", "chunk:a1"]}, allowed) == []
    assert core.leaks({"E": ["chunk:b1"], "final": ["quiz:Q4"]}, allowed) == [("E", "chunk:b1"), ("final", "quiz:Q4")]


# ---------------------------------------------------------------- 분리 고정


def test_split_groups_deterministic_balanced_and_order_free():
    groups = {f"SA{i}": "a" for i in range(1, 6)} | {f"SB{i}": "b" for i in range(1, 6)}
    dev1, sealed1 = core.split_groups(groups, 3, "seed")
    dev2, sealed2 = core.split_groups(dict(reversed(list(groups.items()))), 3, "seed")
    assert (dev1, sealed1) == (dev2, sealed2)
    assert len(dev1) == 3 and len(sealed1) == 7
    assert not set(dev1) & set(sealed1)
    assert {groups[g] for g in dev1} == {"a", "b"}
    # 실제 데이터의 고정 결과(build.SPLIT_SEED). 바뀌면 봉인 세트가 바뀐 것이다.
    real = {f"SA{i}": "session-a" for i in range(1, 6)} | {f"SB{i}": "session-b" for i in range(1, 6)}
    assert core.split_groups(real, build.N_DEV_STUDENTS, build.SPLIT_SEED)[0] == ["SA1", "SA4", "SB4"]


def test_split_pairs_keeps_same_a_text_together():
    pairs = [{"pair_id": f"P{i}", "a": f"A{i // 2}", "b": f"B{i}"} for i in range(10)]
    dev, sealed = build.split_pairs(pairs, 4, "seed")
    assert len(dev) == 4 and len(sealed) == 6
    assert not {p["a"] for p in dev} & {p["a"] for p in sealed}
    again = build.split_pairs(list(reversed(pairs)), 4, "seed")[0]
    assert {p["pair_id"] for p in again} == {p["pair_id"] for p in dev}   # 입력 순서와 무관


# ---------------------------------------------------------------- 청커 이식 (Chunker.split(text, 800, 100))


def test_chunker_merges_paragraphs_and_overlaps():
    p1, p2 = "가" * 500, "나" * 400
    out = chunker.split(f"{p1}\n\n{p2}")
    assert len(out) == 2
    assert out[0] == p1
    # 두 번째 조각은 앞 조각 끝 100자( "가"*98 + "\n\n" 에서 strip) 를 겹쳐 시작한다
    assert out[1].startswith("가" * 98) and out[1].endswith(p2)


def test_chunker_long_paragraph_and_short_filter():
    out = chunker.split("x" * 1700)
    assert [len(c) for c in out] == [800, 900, 200]  # 800 / (겹침 100 + 800) / (겹침 100 + 100)
    assert chunker.split("짧음\n\n\n\n") == []        # 20자 미만은 버림
    assert chunker.split("a \t b\r\nc" + "d" * 20) == ["a b\nc" + "d" * 20]


# ---------------------------------------------------------------- 작은 세계로 하네스 끝까지 (가짜 임베딩 · 리랭커)


def _write(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows), encoding="utf-8")


@pytest.fixture()
def tiny(tmp_path):
    a = tmp_path / "authored"
    _write(a / "concepts.jsonl", [{"concept_id": "C1", "session": "A", "name": "로드 팩터"},
                                  {"concept_id": "C2", "session": "A", "name": "퀵 정렬"},
                                  {"concept_id": "C9", "session": "B", "name": "로드 팩터"}])
    _write(a / "quizzes.jsonl", [
        {"quiz_id": "Q1", "session": "A", "question": "로드 팩터 기준은?", "concept_ids": ["C1"]},
        {"quiz_id": "Q2", "session": "A", "question": "퀵 정렬 최악은?", "concept_ids": ["C2"]},
        {"quiz_id": "Q3", "session": "A", "question": "로드 팩터 계산", "concept_ids": ["C1"]},
        {"quiz_id": "Q9", "session": "B", "question": "로드 팩터 다른 수업", "concept_ids": ["C9"]}])
    _write(a / "students.jsonl", [{"student_id": "S1", "sessions": ["A"]}, {"student_id": "S2", "sessions": ["A"]},
                                  {"student_id": "S3", "sessions": ["B"]}])
    _write(a / "answers.jsonl", [{"student_id": "S1", "quiz_id": "Q1", "correct": False},
                                 {"student_id": "S1", "quiz_id": "Q2", "correct": False},
                                 {"student_id": "S1", "quiz_id": "Q3", "correct": None},
                                 {"student_id": "S2", "quiz_id": "Q3", "correct": False},
                                 {"student_id": "S3", "quiz_id": "Q9", "correct": False}])
    _write(a / "records.jsonl", [{"record_id": "R1", "student_id": "S1", "session": "A",
                                  "summary": "HashMap 로드 팩터 0.75 화면"}])
    _write(tmp_path / "chunks.jsonl", [
        {"chunk_id": "a#01", "session": "A", "content": "로드 팩터는 원소 수를 버킷 수로 나눈 값"},
        {"chunk_id": "a#02", "session": "A", "content": "퀵 정렬은 피벗으로 나눈다"},
        {"chunk_id": "b#01", "session": "B", "content": "로드 팩터 다른 수업 자료"}])
    world = load_world(tmp_path)
    texts = [world.records["R1"]["summary"]] + [q["question"] for q in world.quizzes.values()] + \
        [c["content"] for c in world.chunks.values()]
    cache = {run.sha(t): [1.0, float(i)] for i, t in enumerate(texts)}
    cache[run.sha(world.records["R1"]["summary"])] = [1.0, 0.0]
    return world, cache


def test_pool_matches_independent_permission_check(tiny):
    world, _ = tiny
    assert set(world.pool("R1")) == world.expected_allowed("R1") == {"quiz:Q1", "quiz:Q2", "chunk:a#01",
                                                                       "chunk:a#02"}


def test_evaluate_rows_no_leak_and_metrics(tiny):
    world, cache = tiny
    anchors = [{"record_id": "R1", "summary": world.records["R1"]["summary"], "gold": ["quiz:Q1", "chunk:a#01"]}]

    def fake_rerank(query, docs):
        return [1.0 if "로드" in d else 0.0 for d in docs]

    table = run.evaluate_rows(world, cache, anchors, fake_rerank, run.MAIN_ROWS + run.EXTRA_ROWS)
    for row, r in table.items():
        assert r["leaks"] == 0, row
        assert len(r["items"]["R1"]) <= 3
    assert table["E+B+G+R"]["hit@3"] == 1.0
    assert table["E+B+G+R"]["rerank_ok"] == 1


def test_evaluate_rows_detects_injected_leak(tiny, monkeypatch):
    world, cache = tiny
    anchors = [{"record_id": "R1", "summary": world.records["R1"]["summary"], "gold": ["quiz:Q1"]}]
    real_pool = world.pool
    # 권한 필터가 망가져 남의 오답(Q3: S2 의 오답, S1 은 채점 전)과 다른 수업 조각이 섞인 경우
    monkeypatch.setattr(world, "pool", lambda rid: real_pool(rid) + ["quiz:Q3", "chunk:b#01"])
    table = run.evaluate_rows(world, cache, anchors, None, ("E", "B"))
    assert table["E"]["leaks"] > 0
    assert {c for _, _, c in table["E"]["leak_examples"]} & {"quiz:Q3", "chunk:b#01"}


def test_rerank_failure_falls_back_to_fused_order(tiny):
    world, cache = tiny
    anchors = [{"record_id": "R1", "summary": world.records["R1"]["summary"], "gold": ["quiz:Q1"]}]
    with_fail = run.evaluate_rows(world, cache, anchors, lambda q, d: None, ("E+B+G", "E+B+G+R"))
    assert with_fail["E+B+G+R"]["items"] == with_fail["E+B+G"]["items"]
    assert with_fail["E+B+G+R"]["rerank_ok"] == 0


# ---------------------------------------------------------------- 채택 규칙 · PT-53


def _row(hit, prec, off, leaks=0):
    return {"hit@3": hit, "precision@3": prec, "off_concept_rate": off, "leaks": leaks}


def test_adoption_rule_sequential():
    table = {"E": _row(0.5, 0.3, 0.2), "E+B": _row(0.6, 0.3, 0.2),          # +10%p -> 채택
             "E+B+G": _row(0.65, 0.35, 0.2),                                # +5%p, +0.05 -> 미채택
             "E+B+R": _row(0.6, 0.45, 0.3)}                                 # P 개선이지만 다른 개념 악화 -> 미채택
    steps = run.adoption(table)
    assert [s["adopted"] for s in steps] == [True, False, False]
    assert steps[2]["candidate"] == "E+B+R"


def test_adoption_rejects_leak():
    steps = run.adoption({"E": _row(0.1, 0.1, 0.5), "E+B": _row(0.9, 0.9, 0.1, leaks=1)})
    assert steps[0]["adopted"] is False


def test_adoption_r_needs_enough_successful_rerank_calls():
    good = _row(0.9, 0.9, 0.1) | {"rerank_ok": 9, "rerank_try": 10}
    bad = _row(0.9, 0.9, 0.1) | {"rerank_ok": 8, "rerank_try": 10}
    assert run.adoption({"E": _row(0.1, 0.1, 0.5), "E+R": good})[2]["adopted"] is True
    step = run.adoption({"E": _row(0.1, 0.1, 0.5), "E+R": bad})[2]
    assert step["adopted"] is False and step["rerank_valid"] is False


def test_leaks_counted_per_anchor(tiny, monkeypatch):
    world, cache = tiny
    anchors = [{"record_id": "R1", "summary": world.records["R1"]["summary"], "gold": ["quiz:Q1"]}]
    real_pool = world.pool
    monkeypatch.setattr(world, "pool", lambda rid: real_pool(rid) + ["chunk:b#01"])
    table = run.evaluate_rows(world, cache, anchors, None, ("E",))
    assert table["E"]["leaks"] == 1                 # 출발점 하나
    assert table["E"]["leak_items"] >= 2            # E 목록 + fused (+ final) 에서 같은 후보


def test_pt53_accuracy_and_fit():
    feats = [{"label": "same", "cos": 0.8, "bm25n": 0.5}, {"label": "same", "cos": 0.66, "bm25n": 0.9},
             {"label": "different", "cos": 0.68, "bm25n": 0.1}, {"label": "different", "cos": 0.5, "bm25n": 0.2}]
    base = run.accuracy(feats, lambda f: f["cos"] >= 0.7)
    assert base["accuracy"] == 0.75 and base["fn"] == 1 and base["false_merge_rate"] == 0.0
    params = run.fit_pt53(feats)
    w, t = params["combo_w"], params["combo_t"]
    assert run.accuracy(feats, lambda f: w * f["cos"] + (1 - w) * f["bm25n"] >= t)["accuracy"] == 1.0


def test_pt53_decision_rule():
    base = {"accuracy": 0.6, "fp": 5}
    assert run.pt53_decision({"cos>=0.7": base, "x*bm25n": {"accuracy": 0.7, "fp": 5}})["adopt_combo"] is True
    assert run.pt53_decision({"cos>=0.7": base, "x*bm25n": {"accuracy": 0.69, "fp": 0}})["adopt_combo"] is False
    assert run.pt53_decision({"cos>=0.7": base, "x*bm25n": {"accuracy": 0.9, "fp": 6}})["adopt_combo"] is False


def test_bm25_pair_symmetric_and_bounded():
    corpus = {"x": "전혀 다른 글", "y": "또 다른 문장"}
    same = run.bm25_pair("스택 push pop", "스택 push pop", corpus)
    diff = run.bm25_pair("스택 push pop", "큐 enqueue", corpus)
    assert same == pytest.approx(1.0)
    assert 0 <= diff < same
    assert run.bm25_pair("a b c 스택", "스택 d", corpus) == pytest.approx(run.bm25_pair("스택 d", "a b c 스택", corpus))


# ---------------------------------------------------------------- 봉인 가드


def test_sealed_run_requires_confirm_and_hash(tmp_path, capsys):
    (tmp_path / "pairs_sealed.jsonl").write_text("{}\n", encoding="utf-8")
    (tmp_path / "sealed.sha256").write_text("0" * 64 + "  pairs_sealed.jsonl\n", encoding="utf-8")
    with pytest.raises(SystemExit) as e:
        run.main(["pt53", "--data", str(tmp_path), "--split", "sealed"])
    assert e.value.code == 2
    with pytest.raises(SystemExit) as e:
        run.main(["pt53", "--data", str(tmp_path), "--split", "sealed", "--confirm-sealed"])
    assert e.value.code == 2
    assert "sealed_inputs.sha256" in capsys.readouterr().err   # 입력 동결 없이는 봉인 측정 불가


def _sealed_dir(tmp_path):
    for name in run.SEALED_INPUTS:
        (tmp_path / name).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / name).write_text(f"{name}\n", encoding="utf-8")
    (tmp_path / "sealed.sha256").write_text(
        "".join(f"{run.file_sha(tmp_path / n)}  {n}\n" for n in ("anchors_sealed.jsonl", "pairs_sealed.jsonl")),
        encoding="utf-8")
    return tmp_path


def test_sealed_inputs_must_be_frozen_and_unchanged(tmp_path, capsys):
    d = _sealed_dir(tmp_path)
    with pytest.raises(SystemExit):
        run.check_sealed(d)                                   # sealed_inputs.sha256 없음
    run.main(["freeze-inputs", "--data", str(d)])
    run.check_sealed(d)                                       # 통과
    with pytest.raises(SystemExit):
        run.main(["freeze-inputs", "--data", str(d)])         # 동결: 다시 쓰지 않음
    (d / "authored" / "records.jsonl").write_text("changed\n", encoding="utf-8")   # 봉인 외 입력 변경도 잡는다
    with pytest.raises(SystemExit):
        run.check_sealed(d)
    assert "records.jsonl" in capsys.readouterr().err


def test_sealed_check_does_not_let_inputs_file_override_split_hash(tmp_path):
    d = _sealed_dir(tmp_path)
    (d / "anchors_sealed.jsonl").write_text("changed after split\n", encoding="utf-8")   # 분리 뒤 바뀜
    run.main(["freeze-inputs", "--data", str(d)])          # 바뀐 내용으로 입력 해시를 동결해도
    with pytest.raises(SystemExit):
        run.check_sealed(d)                                 # 분리 때 해시(sealed.sha256)가 막는다


def test_sealed_rec_requires_reranker_and_runs_once(tmp_path, monkeypatch):
    d = _sealed_dir(tmp_path)
    run.main(["freeze-inputs", "--data", str(d)])
    ns = run.argparse.Namespace(split="sealed", confirm_sealed=True, suffix=None, rerank_url=None)
    with pytest.raises(SystemExit):
        run._prepare(ns, d, "rec")                            # R 행 없이 봉인 확정 금지
    ns.rerank_url = "http://127.0.0.1:1"
    out = run._prepare(ns, d, "rec")                          # 점검만, 표식은 아직 없음(예열 실패 시 재시도 가능)
    run._prepare(ns, d, "rec")
    run._start_sealed(ns, out, "rec")                         # 예열 뒤 시작 표식 생성
    with pytest.raises(SystemExit):
        run._prepare(ns, d, "rec")                            # 결과가 없어도 두 번째 시작은 거부
    with pytest.raises(SystemExit):
        run._start_sealed(ns, out, "rec")


def test_sealed_rec_preflight_failure_leaves_no_marker(tmp_path, monkeypatch):
    d = _sealed_dir(tmp_path)
    run.main(["freeze-inputs", "--data", str(d)])
    monkeypatch.setattr(run, "load_world", lambda data: run.argparse.Namespace(chunks={"c": {"content": "x"}}))
    monkeypatch.setattr(run, "load_cache", lambda data: {})
    monkeypatch.setattr(run, "load_jsonl", lambda *a, **k: [])
    monkeypatch.setattr(run, "make_reranker", lambda *a, **k: (lambda q, d: None))   # 예열 실패
    with pytest.raises(SystemExit):   # 표식을 만들기 전에 멈춘다
        run.main(["rec", "--data", str(d), "--split", "sealed", "--confirm-sealed", "--rerank-url", "http://127.0.0.1:9"])
    assert not (d / "results" / ".rec_sealed.started").exists()


def test_valid_scores_rejects_bad_reranker_payloads():
    assert run.valid_scores([1, 0.5], 2) == [1.0, 0.5]
    assert run.valid_scores([1], 2) is None
    assert run.valid_scores(["bad", 1], 2) is None
    assert run.valid_scores([float("nan"), 1], 2) is None
    assert run.valid_scores([True, 1], 2) is None
    assert run.valid_scores(None, 0) is None


def test_single_signal_row_uses_full_ranking_not_depth():
    sig = run.Signals(e=[f"chunk:{i:02d}" for i in range(25)] + ["quiz:Q"], b=[], g=[])
    assert len(run.fuse(sig, ["E"])) == 26
    assert core.diversify(run.fuse(sig, ["E"]), 3)[-1] == "quiz:Q"   # 21위 밖 문항도 혼합 규칙에 쓰인다
    assert len(run.fuse(run.Signals(sig.e, sig.e[::-1], []), ["E", "B"])) <= 2 * run.DEPTH


def test_reference_r_row_checks_its_whole_input(tiny, monkeypatch):
    world, cache = tiny
    anchors = [{"record_id": "R1", "summary": world.records["R1"]["summary"], "gold": ["quiz:Q1"]}]
    real_pool = world.pool
    monkeypatch.setattr(world, "pool", lambda rid: real_pool(rid) + ["chunk:b#01"])
    # 리랭커가 다른 수업 조각을 맨 아래로 보내 최종 3개에는 안 나와도 입력 단계에서 누출로 센다
    table = run.evaluate_rows(world, cache, anchors, lambda q, d: [0.0 if "다른" in x else 1.0 for x in d], ("R",))
    assert table["R"]["leaks"] >= 1
    assert "chunk:b#01" not in table["R"]["items"]["R1"]


def test_pair_groups_join_shared_b_text():
    pairs = [{"pair_id": "P1", "a": "A1", "b": "X"}, {"pair_id": "P2", "a": "A2", "b": "X"},
             {"pair_id": "P3", "a": "A3", "b": "Y"}]
    groups = build.pair_groups(pairs)
    assert sorted(len(g) for g in groups.values()) == [1, 2]
    dev, sealed = build.split_pairs(pairs, 2, "seed")
    assert not ({t for p in dev for t in (p["a"], p["b"])} & {t for p in sealed for t in (p["a"], p["b"])})


def test_chunker_rejects_supplementary_plane_text():
    with pytest.raises(ValueError):
        chunker.split("이모지 \U0001F600 " + "가" * 30)


def test_sealed_run_forbids_tuning_flags(tmp_path):
    with pytest.raises(SystemExit) as e:
        run.main(["rec", "--data", str(tmp_path), "--split", "sealed", "--confirm-sealed", "--graph-mode", "all"])
    assert e.value.code == 2
