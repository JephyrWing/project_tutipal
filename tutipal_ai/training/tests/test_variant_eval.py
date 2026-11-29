"""PT-89 ① 변형 문항 평가 스크립트: 파싱·블라인드 섞기·집계·CI (실모델·Codex 없이)."""

import json
import random

import pytest

from eval import variant_eval as ve

ORIG = {
    "a": {"type": "CHOICE", "question": "Q-a", "choices": ["1", "2"], "answerIndex": 0},
    "b": {"type": "TEXT", "question": "Q-b", "modelAnswer": "M-b"},
    "c": {"type": "TEXT", "question": "Q-c", "modelAnswer": "M-c"},
}
META = {k: {"type": v["type"], "subject": "코딩", "source": "작성"} for k, v in ORIG.items()}


def gen(id_, arm, status="ok", variant=None, attempts=1, reasons=(), latency=1.0, calls=1):
    if status == "ok" and variant is None:
        variant = {**ORIG[id_], "question": f"V-{id_}-{ve.ARMS.index(arm)}", "explanation": "e"}
    return {"id": id_, "arm": arm, "status": status, "variant": variant if status == "ok" else None,
            "attempts": attempts, "failure_reasons": list(reasons), "latency_s": latency, "model_calls": calls}


# ---------------------------------------------------------------- 원본 세트

def test_originals_file_is_fixed_30_with_mix():
    rows = ve.load_originals()
    assert len(rows) == 30
    types = [r["original"]["type"] for r in rows]
    assert types.count("CHOICE") == 10 and types.count("TEXT") == 20
    subjects = [r["subject"] for r in rows]
    assert subjects.count("코딩") == max(subjects.count(s) for s in set(subjects))
    assert all(r["source"] == "작성" or r["source"].startswith("repo:") for r in rows)
    assert not any("sealed" in r["source"].lower() for r in rows)


def test_originals_validate_against_service_schema_shape():
    for r in ve.load_originals():
        o = r["original"]
        if o["type"] == "CHOICE":
            assert 2 <= len(o["choices"]) <= 5 and 0 <= o["answerIndex"] < len(o["choices"])
            assert set(o) == {"type", "question", "choices", "answerIndex"}
        else:
            assert set(o) == {"type", "question", "modelAnswer"} and o["modelAnswer"]


# ---------------------------------------------------------------- 판정 파싱

def test_parse_pass_with_warning():
    v = ve.parse_verdict("풀이...\nRESULT: PASS | WARN: NUMBERS_ONLY | NOTE: 숫자만 바뀜")
    assert v == {"verdict": "pass", "codes": [], "warn": ["NUMBERS_ONLY"], "note": "숫자만 바뀜"}


def test_parse_pass_without_warning():
    v = ve.parse_verdict("RESULT: PASS | WARN: NONE | NOTE: 좋음")
    assert v["verdict"] == "pass" and v["warn"] == []


def test_parse_fail_codes_and_last_line_wins():
    text = "RESULT: PASS | WARN: NONE | NOTE: 초안\n**RESULT: FAIL | CODES: WRONG_ANSWER, bad_explanation | NOTE: 정답 2번**"
    v = ve.parse_verdict(text)
    assert v["verdict"] == "fail"
    assert v["codes"] == ["WRONG_ANSWER", "BAD_EXPLANATION"]
    assert v["note"] == "정답 2번"


def test_parse_unknown_or_missing_codes_become_other():
    assert ve.parse_verdict("RESULT: FAIL | CODES: TOO_EASY | NOTE: x")["codes"] == ["OTHER"]
    assert ve.parse_verdict("RESULT: FAIL | NOTE: x")["codes"] == ["OTHER"]


@pytest.mark.parametrize("text", ["", "통과입니다", "RESULT: MAYBE | NOTE: x", None])
def test_parse_without_result_line_is_judge_error(text):
    assert ve.parse_verdict(text)["verdict"] == ve.JUDGE_ERROR


# ---------------------------------------------------------------- 블라인드

def test_blind_items_hide_arm_and_source_and_merge_identical():
    same = {**ORIG["a"], "question": "same", "explanation": "e"}
    gens = [gen("a", "before", variant=same), gen("a", "after", variant=same, attempts=2),
            gen("b", "before"), gen("b", "after"), gen("c", "before", status="failed", reasons=["invalid_format"]),
            gen("c", "after")]
    items, key = ve.build_blind_items(gens, ORIG, random.Random(1))
    assert len(items) == 4  # a 두 개 합침, c 전 생성 실패는 제외
    for item in items:
        assert set(item) == {"blind_id", "original", "candidate"}
        assert set(item["candidate"]) <= {"type", "question", "choices", "answerIndex", "modelAnswer", "explanation"}
        prompt = ve.judge_prompt(item)
        for leak in ("before", "after", "전(", "후(", "attempts", '"id"'):
            assert leak not in prompt
    merged = [k for k in key if len(k["members"]) == 2]
    assert merged and merged[0]["members"] == [{"id": "a", "arm": "after"}, {"id": "a", "arm": "before"}]


def test_blind_order_is_seeded_and_not_input_order():
    gens = [gen(i, arm, variant={**ORIG[i], "question": f"{i}{arm}{n}", "explanation": "e"})
            for n in range(5) for i in ("a", "b") for arm in ve.ARMS]
    gens = [{**g, "id": g["id"]} for g in gens]
    # 같은 (id, arm) 이 여러 번 있어도 내용 단위로 묶이므로 20개 서로 다른 후보
    _, key1 = ve.build_blind_items(gens, ORIG, random.Random(7))
    _, key2 = ve.build_blind_items(gens, ORIG, random.Random(7))
    _, key3 = ve.build_blind_items(gens, ORIG, random.Random(8))
    assert key1 == key2
    assert key1 != key3
    arms_in_order = [k["members"][0]["arm"] for k in key1]
    assert arms_in_order != sorted(arms_in_order)


# ---------------------------------------------------------------- 집계

def test_wilson_ci_known_values():
    lo, hi = ve.wilson_ci(15, 30)
    assert lo == pytest.approx(0.3315, abs=1e-3) and hi == pytest.approx(0.6685, abs=1e-3)
    assert ve.wilson_ci(0, 30)[0] == 0.0
    assert ve.wilson_ci(30, 30)[1] == 1.0
    assert ve.wilson_ci(0, 0) is None


def test_exact_mcnemar():
    assert ve.exact_mcnemar_p(0, 0) is None
    assert ve.exact_mcnemar_p(0, 6) == pytest.approx(2 / 64)
    assert ve.exact_mcnemar_p(3, 3) == 1.0


def _scenario():
    same = {**ORIG["a"], "question": "same", "explanation": "e"}
    gens = [gen("a", "before", variant=same, latency=10), gen("a", "after", variant=same, latency=20, calls=2),
            gen("b", "before", latency=10), gen("b", "after", attempts=2, latency=40, calls=4),
            gen("c", "before", latency=10),
            gen("c", "after", status="failed", attempts=3, reasons=["concept_mismatch", "no_material_difference"],
                latency=60, calls=6)]
    _items, key = ve.build_blind_items(gens, ORIG, random.Random(3))
    by_member = {(m["id"], m["arm"]): k["blind_id"] for k in key for m in k["members"]}
    verdicts = {
        by_member[("a", "before")]: ve.parse_verdict("RESULT: PASS | WARN: NUMBERS_ONLY | NOTE: ok"),
        by_member[("b", "before")]: ve.parse_verdict("RESULT: FAIL | CODES: WRONG_ANSWER | NOTE: x"),
        by_member[("b", "after")]: ve.parse_verdict("RESULT: PASS | WARN: NONE | NOTE: ok"),
        by_member[("c", "before")]: ve.parse_verdict("garbage"),
    }
    rows = ve.outcomes(gens, key, verdicts, META)
    return gens, rows


def test_outcomes_join_blind_verdicts_back_to_arms():
    _, rows = _scenario()
    got = {(r["id"], r["arm"]): r["verdict"] for r in rows}
    assert got == {("a", "before"): "pass", ("a", "after"): "pass", ("b", "before"): "fail",
                   ("b", "after"): "pass", ("c", "before"): "judge_error", ("c", "after"): "gen_failed"}
    c_after = next(r for r in rows if r["id"] == "c" and r["arm"] == "after")
    assert c_after["failure_reasons"] == "concept_mismatch,no_material_difference" and c_after["blind_id"] == ""


def test_summarize_rates_reasons_attempts_latency_and_pairs():
    gens, rows = _scenario()
    s = ve.summarize(rows, gens)
    before, after = s["arms"]["before"], s["arms"]["after"]
    assert before["overall"]["pass"] == 1 and before["overall"]["n"] == 3
    assert after["overall"]["pass"] == 2 and after["overall"]["rate"] == pytest.approx(2 / 3)
    assert after["overall"]["ci"] == pytest.approx(list(ve.wilson_ci(2, 3)))
    assert after["among_generated"] == {"n": 2, "pass": 2, "rate": 1.0, "ci": list(ve.wilson_ci(2, 2))}
    assert after["gen_failed"] == 1 and after["gen_failed_rate"] == pytest.approx(1 / 3)
    assert after["gen_failed_reasons"] == {"concept_mismatch": 1, "no_material_difference": 1}
    assert before["judge_fail_codes"] == {"WRONG_ANSWER": 1} and before["judge_errors"] == 1
    assert before["warn_numbers_only"] == 1 and after["warn_numbers_only"] == 1  # 같은 문항이라 판정 공유
    assert after["attempts_mean"] == pytest.approx(2.0)
    assert after["model_calls_mean"] == pytest.approx(4.0)
    assert after["latency_mean_s"] == pytest.approx(40.0) and after["latency_median_s"] == 40
    assert before["by_type"]["CHOICE"]["pass"] == 1 and before["by_type"]["TEXT"]["n"] == 2
    p = s["paired"]
    assert (p["both_pass"], p["before_only"], p["after_only"], p["neither"]) == (1, 0, 1, 1)
    assert p["identical_variant"] == 1


def test_markdown_states_codex_not_human_and_csv_roundtrip(tmp_path):
    gens, rows = _scenario()
    md = ve.to_markdown(ve.summarize(rows, gens))
    assert "Codex" in md and "사람 판정 아님" in md
    path = tmp_path / "r.csv"
    ve.write_csv(path, rows)
    text = path.read_text(encoding="utf-8-sig")
    assert text.splitlines()[0] == ",".join(ve.CSV_FIELDS)
    assert len(text.splitlines()) == 7


def test_report_command_end_to_end(tmp_path, monkeypatch):
    originals = tmp_path / "orig.jsonl"
    originals.write_text("".join(json.dumps({"id": k, "subject": "코딩", "source": "작성", "original": v},
                                            ensure_ascii=False) + "\n" for k, v in ORIG.items()), encoding="utf-8")
    out = tmp_path / "out"
    out.mkdir()
    gens, _ = _scenario()
    ve.write_jsonl(out / ve.GENERATIONS, gens)
    monkeypatch.setattr(ve, "output_dir_problem", lambda value: None)
    assert ve.main(["prep", "--out-dir", str(out), "--originals", str(originals)]) == 0
    items = ve.load_jsonl(out / ve.JUDGE_ITEMS)
    (out / ve.CODEX_RAW).mkdir()
    for item in items:
        (out / ve.CODEX_RAW / f"{item['blind_id']}.txt").write_text("RESULT: PASS | WARN: NONE | NOTE: ok",
                                                                    encoding="utf-8")
    assert ve.main(["report", "--out-dir", str(out), "--originals", str(originals)]) == 0
    summary = json.loads((out / "summary.json").read_text(encoding="utf-8"))
    assert summary["arms"]["before"]["overall"]["pass"] == 3
    assert summary["arms"]["after"]["overall"]["pass"] == 2
    assert summary["originals_sha256"] == ve.sha256_file(originals)
    assert "Not a human" in summary["judge"]


def test_out_dir_inside_repo_is_refused(capsys):
    with pytest.raises(SystemExit) as exc:
        ve.main(["report", "--out-dir", str(ve.EVAL_DIR)])
    assert exc.value.code == 2


# ---------------------------------------------------------------- 생성 요청 보정

def test_patch_chat_body_adds_options_and_optional_think_without_mutating():
    body = {"model": "m", "messages": [], "format": "json", "options": {"num_predict": 9}}
    same_as_prod = ve.patch_chat_body(body, {"temperature": 1.0, "seed": 0}, None)
    assert same_as_prod == {**body, "options": {"num_predict": 9, "temperature": 1.0, "seed": 0}}
    assert "think" not in same_as_prod
    assert ve.patch_chat_body(body, {"seed": 0}, False)["think"] is False
    assert body == {"model": "m", "messages": [], "format": "json", "options": {"num_predict": 9}}
