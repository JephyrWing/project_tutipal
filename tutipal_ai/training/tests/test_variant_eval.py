"""PT-89 ① 변형 문항 평가 스크립트: 파싱·블라인드 섞기·집계·CI (실모델·Codex 없이)."""

import json
import random
import sys
import types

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
                   ("b", "after"): "pass", ("c", "before"): "unjudged", ("c", "after"): "gen_failed"}
    c_after = next(r for r in rows if r["id"] == "c" and r["arm"] == "after")
    assert c_after["failure_reasons"] == "concept_mismatch,no_material_difference" and c_after["blind_id"] == ""


def test_summarize_rates_reasons_attempts_latency_and_pairs():
    gens, rows = _scenario()
    s = ve.summarize(rows, gens)
    before, after = s["arms"]["before"], s["arms"]["after"]
    assert before["overall"]["pass"] == 1 and before["overall"]["n"] == 2  # 미판정 c 는 분모에서 뺌
    assert after["overall"]["pass"] == 2 and after["overall"]["rate"] == pytest.approx(2 / 3)
    assert after["overall"]["ci"] == pytest.approx(list(ve.wilson_ci(2, 3)))
    assert after["among_generated"] == {"n": 2, "pass": 2, "rate": 1.0, "ci": list(ve.wilson_ci(2, 2))}
    assert after["gen_failed"] == 1 and after["gen_failed_rate"] == pytest.approx(1 / 3)
    assert after["gen_failed_reasons"] == {"concept_mismatch": 1, "no_material_difference": 1}
    assert before["judge_fail_codes"] == {"WRONG_ANSWER": 1} and before["unjudged"] == 1
    assert before["warn_numbers_only"] == 1 and after["warn_numbers_only"] == 1  # 같은 문항이라 판정 공유
    assert after["attempts_mean"] == pytest.approx(2.0)
    assert after["model_calls_mean"] == pytest.approx(4.0)
    assert after["latency_mean_s"] == pytest.approx(40.0) and after["latency_median_s"] == 40
    assert before["by_type"]["CHOICE"]["pass"] == 1 and before["by_type"]["TEXT"]["n"] == 1  # 미판정 c 제외
    p = s["paired"]
    assert (p["both_pass"], p["before_only"], p["after_only"], p["neither"]) == (1, 0, 1, 0)
    assert p["identical_variant"] == 1
    assert p["excluded_unjudged"] == 1  # c 는 전이 미판정이라 짝 비교에서 뺌
    assert before["total"] == 3 and before["gen_failed_rate"] == 0.0  # 생성 실패율 분모는 전체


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
    (out / ve.JUDGE_FORMAT).unlink()  # 11/29 폴더처럼 새 형식 흔적이 없는 옛 폴더로 만든다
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
    # 해시 파일 없이 원문만 있는 폴더 = 옛 형식. report 는 blind_id 로 묶고 그 사실을 남긴다.
    assert summary["judge_binding"] == ve.BINDING_LEGACY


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


# ---------------------------------------------------------------- 판정 재사용·누락 (Codex 1회차 지적)

PASS_TEXT = "RESULT: PASS | WARN: NONE | NOTE: ok"


def _write_originals(tmp_path):
    path = tmp_path / "orig.jsonl"
    path.write_text("".join(json.dumps({"id": k, "subject": "코딩", "source": "작성", "original": v},
                                       ensure_ascii=False) + "\n" for k, v in ORIG.items()), encoding="utf-8")
    return path


@pytest.fixture
def judged_dir(tmp_path, monkeypatch):
    """생성 결과 → prep 까지 한 출력 폴더와, Codex 대신 답을 쓰는 가짜 subprocess.run."""
    originals = _write_originals(tmp_path)
    out = tmp_path / "out"
    out.mkdir()
    gens, _ = _scenario()
    ve.write_jsonl(out / ve.GENERATIONS, gens)
    monkeypatch.setattr(ve, "output_dir_problem", lambda value: None)
    assert ve.main(["prep", "--out-dir", str(out), "--originals", str(originals)]) == 0

    fake = {"calls": [], "answer": lambda prompt: PASS_TEXT, "returncode": 0}

    def fake_run(cmd, input, **kwargs):
        fake["calls"].append(input)
        if fake["returncode"] == 0:
            with open(cmd[cmd.index("-o") + 1], "w", encoding="utf-8") as f:
                f.write(fake["answer"](input))
        return ve.subprocess.CompletedProcess(cmd, fake["returncode"], "", "boom")

    monkeypatch.setattr(ve.subprocess, "run", fake_run)

    def run(*extra):
        command, *rest = extra
        args = [command, "--out-dir", str(out), "--originals", str(originals), *rest]
        if command == "judge":
            args += ["--codex", "codex", "--workers", "1"]
        return ve.main(args)

    return out, fake, run


def test_judge_writes_hash_and_reuses_only_matching_judgments(judged_dir):
    out, fake, run = judged_dir
    items = ve.load_jsonl(out / ve.JUDGE_ITEMS)
    assert run("judge") == 0
    assert len(fake["calls"]) == len(items)
    for item in items:
        assert (out / ve.CODEX_RAW / f"{item['blind_id']}.sha256").read_text(encoding="utf-8").strip() == ve.item_hash(item)
    fake["calls"].clear()
    assert run("judge") == 0
    assert fake["calls"] == []  # 해시가 같으니 재사용


def test_judge_refuses_raw_whose_hash_does_not_match_current_list(judged_dir, capsys):
    out, fake, run = judged_dir
    assert run("judge") == 0
    first = ve.load_jsonl(out / ve.JUDGE_ITEMS)[0]["blind_id"]
    (out / ve.CODEX_RAW / f"{first}.sha256").write_text("0" * 64, encoding="utf-8")
    fake["calls"].clear()
    assert run("judge") == ve.EXIT_INPUT
    assert fake["calls"] == [] and first in capsys.readouterr().err


def test_judge_refuses_legacy_raw_without_hash(judged_dir):
    out, fake, run = judged_dir
    first = ve.load_jsonl(out / ve.JUDGE_ITEMS)[0]["blind_id"]
    (out / ve.CODEX_RAW).mkdir()
    (out / ve.CODEX_RAW / f"{first}.txt").write_text(PASS_TEXT, encoding="utf-8")
    assert run("judge") == ve.EXIT_INPUT
    assert fake["calls"] == []


def test_prep_refuses_changed_list_once_judgments_exist(judged_dir):
    out, _fake, run = judged_dir
    assert run("judge") == 0
    before_items = (out / ve.JUDGE_ITEMS).read_text(encoding="utf-8")
    assert run("prep") == 0  # 같은 생성 결과면 같은 목록이라 다시 써도 됨
    gens = ve.load_jsonl(out / ve.GENERATIONS)
    gens[0]["variant"] = {**gens[0]["variant"], "question": "바뀐 변형"}
    ve.write_jsonl(out / ve.GENERATIONS, gens)
    assert run("prep") == ve.EXIT_INPUT
    assert (out / ve.JUDGE_ITEMS).read_text(encoding="utf-8") == before_items


def test_prep_shuffle_seed_change_is_refused_when_judged(judged_dir):
    _out, _fake, run = judged_dir
    assert run("judge") == 0
    assert run("prep", "--shuffle-seed", "999") == ve.EXIT_INPUT  # blind_id 배정이 바뀜


def test_judge_nonzero_and_lists_unjudged_on_parse_failure(judged_dir, capsys):
    out, fake, run = judged_dir
    items = ve.load_jsonl(out / ve.JUDGE_ITEMS)
    bad = items[0]
    bad_prompt = ve.judge_prompt(bad)
    fake["answer"] = lambda prompt: "형식 없음" if prompt == bad_prompt else PASS_TEXT
    assert run("judge") == ve.EXIT_INCOMPLETE
    assert len(fake["calls"]) == len(items) + 1  # 재시도 1회
    assert bad["blind_id"] in capsys.readouterr().err


def test_judge_nonzero_when_codex_fails_and_leaves_no_raw(judged_dir):
    out, fake, run = judged_dir
    fake["returncode"] = 1
    assert run("judge") == ve.EXIT_INCOMPLETE
    raw = out / ve.CODEX_RAW
    assert not list(raw.glob("J*.txt.part")) and not list(raw.glob("J*.sha256"))
    assert ve._raw_texts(raw) == []  # .err.txt 만 남음


def test_report_refuses_unjudged_unless_allow_missing(judged_dir, capsys):
    out, fake, run = judged_dir
    items = ve.load_jsonl(out / ve.JUDGE_ITEMS)
    key = {k["blind_id"]: k["members"] for k in ve.load_jsonl(out / ve.JUDGE_KEY)}
    # b/before 문항만 판정 실패(형식 없음)로 남긴다
    target = next(i for i in items if {"id": "b", "arm": "before"} in key[i["blind_id"]])
    target_prompt = ve.judge_prompt(target)
    fake["answer"] = lambda prompt: "형식 없음" if prompt == target_prompt else PASS_TEXT
    assert run("judge") == ve.EXIT_INCOMPLETE
    capsys.readouterr()
    assert run("report") == ve.EXIT_INPUT
    assert "b/before" in capsys.readouterr().err
    assert not (out / "summary.json").exists()

    assert run("report", "--allow-missing") == 0
    summary = json.loads((out / "summary.json").read_text(encoding="utf-8"))
    before = summary["arms"]["before"]
    assert before["unjudged"] == 1 and before["total"] == 3
    assert before["overall"] == {"n": 2, "pass": 2, "rate": 1.0, "ci": list(ve.wilson_ci(2, 2))}
    assert summary["allow_missing"] is True and summary["judge_binding"] == ve.BINDING_HASH
    assert summary["paired"]["excluded_unjudged"] == 1
    assert "미판정" in (out / "summary.md").read_text(encoding="utf-8")


def test_report_ignores_raw_with_mismatched_hash(judged_dir):
    out, _fake, run = judged_dir
    assert run("judge") == 0
    first = ve.load_jsonl(out / ve.JUDGE_ITEMS)[0]["blind_id"]
    (out / ve.CODEX_RAW / f"{first}.sha256").write_text("0" * 64, encoding="utf-8")
    assert run("report") == ve.EXIT_INPUT  # 다른 문항 판정일 수 있음
    assert run("report", "--allow-missing") == ve.EXIT_INPUT  # 해시 불일치는 누락이 아니라 상태 오류


def test_report_new_format_without_hash_files_is_hash_loss_not_legacy(judged_dir, capsys):
    """prep 이 표지를 남긴 폴더에서 해시 파일이 모두 사라지면 옛 폴더로 읽지 않는다."""
    out, _fake, run = judged_dir
    assert run("judge") == 0
    for sha in (out / ve.CODEX_RAW).glob("*.sha256"):
        sha.unlink()
    assert ve.binding_mode(out) == ve.BINDING_HASH
    capsys.readouterr()
    assert run("report", "--allow-missing") == ve.EXIT_INPUT
    assert "해시 유실" in capsys.readouterr().err
    assert not (out / "summary.json").exists()


def test_run_json_alone_marks_new_format(tmp_path):
    out = tmp_path / "out"
    (out / ve.CODEX_RAW).mkdir(parents=True)
    (out / ve.CODEX_RAW / "J001.txt").write_text(PASS_TEXT, encoding="utf-8")
    assert ve.binding_mode(out) == ve.BINDING_LEGACY  # 흔적 없음 = 옛 폴더
    (out / ve.RUN_FILE).write_text("{}", encoding="utf-8")
    assert ve.binding_mode(out) == ve.BINDING_HASH  # 생성 지문이 있으면 새 형식


def test_prep_keeps_legacy_folder_legacy(judged_dir):
    """옛 폴더에서 같은 목록으로 prep 을 다시 해도 표지를 남기지 않아 report 가 계속 옛 방식으로 읽는다."""
    out, _fake, run = judged_dir
    (out / ve.JUDGE_FORMAT).unlink()
    (out / ve.CODEX_RAW).mkdir()
    for item in ve.load_jsonl(out / ve.JUDGE_ITEMS):
        (out / ve.CODEX_RAW / f"{item['blind_id']}.txt").write_text(PASS_TEXT, encoding="utf-8")
    assert run("prep") == 0
    assert not (out / ve.JUDGE_FORMAT).exists()
    assert run("report") == 0
    assert json.loads((out / "summary.json").read_text(encoding="utf-8"))["judge_binding"] == ve.BINDING_LEGACY


def test_report_refuses_list_out_of_date_with_generations(judged_dir, capsys):
    out, _fake, run = judged_dir
    assert run("judge") == 0
    gens = ve.load_jsonl(out / ve.GENERATIONS)
    gens[0]["variant"] = {**gens[0]["variant"], "question": "prep 뒤에 바뀐 변형"}
    ve.write_jsonl(out / ve.GENERATIONS, gens)
    assert run("report", "--allow-missing") == ve.EXIT_INPUT  # --allow-missing 으로도 못 넘김
    assert "prep" in capsys.readouterr().err


def test_report_all_judged_matches_hash_binding(judged_dir):
    out, _fake, run = judged_dir
    assert run("judge") == 0
    assert run("report") == 0
    summary = json.loads((out / "summary.json").read_text(encoding="utf-8"))
    assert summary["judge_binding"] == ve.BINDING_HASH and summary["allow_missing"] is False
    assert summary["arms"]["before"]["overall"]["pass"] == 3 and summary["arms"]["after"]["overall"]["pass"] == 2


# ---------------------------------------------------------------- 생성 run 지문 (Codex 1회차 지적)

def _fp(tmp_path, **over):
    originals = over.pop("originals", None) or _write_originals(tmp_path)
    code = tmp_path / "svc.py"
    if not code.exists():
        code.write_text("PROMPT = 1\n", encoding="utf-8")
    args = {"model": "qwen3.5:4b", "base_url": "http://127.0.0.1:11434", "options": {"temperature": 1.0, "seed": 0},
            "think": "false", "think_effective": False, "originals_path": originals, "code_paths": [code],
            "prompts": ["gen", "verify"], **over}
    return ve.run_fingerprint(**args)


def test_run_fingerprint_changes_with_every_component(tmp_path):
    base = _fp(tmp_path)
    assert _fp(tmp_path) == base
    assert _fp(tmp_path, model="gemma3:4b")["model"] != base["model"]
    assert _fp(tmp_path, options={"temperature": 0.0, "seed": 0}) != base
    assert _fp(tmp_path, options={"temperature": 1.0, "seed": 1}) != base
    assert _fp(tmp_path, think="default") != base
    assert _fp(tmp_path, think_effective=True) != base  # default 라도 MODEL_THINK 에 따라 실제 값이 다름
    assert _fp(tmp_path, base_url="http://10.0.0.5:11434")["base_url"] != base["base_url"]
    assert _fp(tmp_path, base_url="http://127.0.0.1:11434/") == base  # 끝 / 만 다르면 같은 서버
    assert _fp(tmp_path, prompts=["gen2", "verify"])["prompt_sha256"] != base["prompt_sha256"]
    other = tmp_path / "other.jsonl"
    other.write_text('{"id": "x"}\n', encoding="utf-8")
    assert _fp(tmp_path, originals=other)["originals_sha256"] != base["originals_sha256"]
    (tmp_path / "svc.py").write_text("PROMPT = 2\n", encoding="utf-8")
    assert _fp(tmp_path)["code_sha256"] != base["code_sha256"]


def test_run_fingerprint_ignores_crlf_checkout(tmp_path):
    lf, crlf = tmp_path / "lf.py", tmp_path / "crlf.py"
    lf.write_bytes(b"a = 1\nb = 2\n")
    crlf.write_bytes(b"a = 1\r\nb = 2\r\n")
    assert ve.sha256_text_file(lf) == ve.sha256_text_file(crlf)


def test_fingerprint_problem_new_same_changed_and_legacy(tmp_path):
    out = tmp_path / "out"
    out.mkdir()
    fp = _fp(tmp_path)
    assert ve.fingerprint_problem(out, fp) is None  # 새 폴더
    ve.write_run_fingerprint(out, fp)
    assert ve.fingerprint_problem(out, fp) is None  # 같은 조건이면 이어 쓰기
    changed = ve.fingerprint_problem(out, {**fp, "model": "gemma3:4b", "think": "true"})
    assert changed and "model" in changed and "think" in changed
    legacy = tmp_path / "legacy"
    legacy.mkdir()
    ve.write_jsonl(legacy / ve.GENERATIONS, [gen("a", "before")])
    assert "옛 폴더" in ve.fingerprint_problem(legacy, fp)


@pytest.fixture
def variant_generate(monkeypatch):
    """추론 서버 의존성(httpx, app.*) 없이 variant_generate.main 의 흐름만 본다."""

    monkeypatch.setattr(sys, "path", list(sys.path))
    monkeypatch.setitem(sys.modules, "httpx", types.ModuleType("httpx"))
    monkeypatch.delitem(sys.modules, "eval.variant_generate", raising=False)
    import eval.variant_generate as vg

    yield vg
    sys.modules.pop("eval.variant_generate", None)


@pytest.fixture
def generate_main(tmp_path, monkeypatch, variant_generate):
    """main 을 모델 없이 돌린다. 지문은 실제 run_fingerprint·effective_think 로 만들고 프롬프트 import 만 뺀다."""
    vg = variant_generate
    originals = _write_originals(tmp_path)
    out = tmp_path / "out"
    calls = []
    for name in ("MODEL_PROVIDER", "MODEL_BASE_URL", "MODEL_NAME", "MODEL_THINK"):
        monkeypatch.setenv(name, "x")  # main 이 바꾸는 환경변수를 테스트 뒤에 되돌리게 등록
    monkeypatch.delenv("MODEL_THINK")
    monkeypatch.delenv("OPENAI_API_KEY", raising=False)
    monkeypatch.setattr(vg, "output_dir_problem", lambda value: None)

    def fingerprint(model, base_url, options, think_label, think, path):
        return ve.run_fingerprint(model=model, base_url=base_url, options=options, think=think_label,
                                  think_effective=vg.effective_think(think), originals_path=path,
                                  code_paths=list(vg.GENERATION_CODE), prompts=["gen", "verify"])

    monkeypatch.setattr(vg, "current_fingerprint", fingerprint)
    monkeypatch.setattr(vg, "install_ollama_options", lambda *a: calls.append("install"))

    def fake_asyncio_run(coro):
        coro.close()
        calls.append("run")

    monkeypatch.setattr(vg, "asyncio", types.SimpleNamespace(run=fake_asyncio_run))

    def main(*extra):
        return vg.main(["--out-dir", str(out), "--originals", str(originals), "--model", "qwen3.5:4b", *extra])

    return vg, out, calls, main


def test_generate_main_refuses_mismatched_fingerprint_before_any_model_call(generate_main):
    _vg, out, calls, main = generate_main
    assert main("--think", "false") == 0
    assert json.loads((out / ve.RUN_FILE).read_text(encoding="utf-8"))["model"] == "qwen3.5:4b"
    assert main("--think", "false") == 0  # 같은 조건 → 이어 쓰기
    calls.clear()
    assert main("--think", "false", "--model", "gemma3:4b") == 2
    assert main("--think", "false", "--seed", "7") == 2
    assert main("--think", "false", "--base-url", "http://10.0.0.5:11434") == 2  # 다른 Ollama 서버
    assert main("--think", "true") == 2
    assert calls == []
    assert json.loads((out / ve.RUN_FILE).read_text(encoding="utf-8"))["model"] == "qwen3.5:4b"
    assert not (out / ve.LOCK_FILE).exists()  # 거부해도 잠금은 풀림


def test_generate_main_think_default_follows_model_think_setting(generate_main, monkeypatch):
    _vg, out, calls, main = generate_main
    assert main() == 0  # --think default, MODEL_THINK 없음 → 실제 false
    recorded = json.loads((out / ve.RUN_FILE).read_text(encoding="utf-8"))
    assert recorded["think"] == "default" and recorded["think_effective"] is False
    monkeypatch.setenv("MODEL_THINK", "true")
    calls.clear()
    assert main() == 2  # 같은 --think default 라도 서비스가 실제로 보내는 think 가 달라짐
    assert calls == []


def test_effective_think_prefers_explicit_value(variant_generate, monkeypatch):
    monkeypatch.setenv("MODEL_THINK", "true")
    assert variant_generate.effective_think(False) is False
    assert variant_generate.effective_think(None) is True
    monkeypatch.delenv("MODEL_THINK")
    assert variant_generate.effective_think(None) is False


def test_generate_main_refuses_second_concurrent_run(generate_main, capsys):
    _vg, out, calls, main = generate_main
    out.mkdir()
    (out / ve.LOCK_FILE).write_text('{"pid": 4242, "started": "2026-11-30T00:00:00+00:00"}', encoding="utf-8")
    assert main("--think", "false") == 2
    err = capsys.readouterr().err
    assert "4242" in err and "지우고" in err
    assert calls == [] and not (out / ve.RUN_FILE).exists()
    assert (out / ve.LOCK_FILE).exists()  # 남의 잠금은 지우지 않는다


def test_run_lock_is_exclusive_records_pid_and_releases_on_error(tmp_path):
    with ve.run_lock(tmp_path, pid=111, now="T0"):
        held = json.loads((tmp_path / ve.LOCK_FILE).read_text(encoding="utf-8"))
        assert held == {"command": "", "pid": 111, "started": "T0"}
        with pytest.raises(ve.EvalStateError, match="111"), ve.run_lock(tmp_path, pid=222):
            pass
        assert (tmp_path / ve.LOCK_FILE).exists()  # 두 번째 시도가 첫 잠금을 지우지 않음
    assert not (tmp_path / ve.LOCK_FILE).exists()
    with pytest.raises(RuntimeError), ve.run_lock(tmp_path):
        raise RuntimeError("생성 중 예외")
    assert not (tmp_path / ve.LOCK_FILE).exists()


def test_append_generation_skips_duplicate_id_arm(tmp_path):
    path = tmp_path / ve.GENERATIONS
    assert ve.append_generation(path, gen("a", "before")) is True
    assert ve.append_generation(path, gen("a", "after")) is True
    assert ve.append_generation(path, {**gen("a", "before"), "status": "failed"}) is False
    rows = ve.load_jsonl(path)
    assert [(r["id"], r["arm"]) for r in rows] == [("a", "before"), ("a", "after")]
    assert rows[0]["status"] == "ok"


def test_generation_code_paths_exist(variant_generate):
    assert all(p.is_file() for p in variant_generate.GENERATION_CODE)


def test_generation_code_includes_request_patch_module(variant_generate):
    names = {p.name for p in variant_generate.GENERATION_CODE}
    assert "variant_request.py" in names  # 요청 본문(options·think)을 바꾸는 코드
    assert "variant_eval.py" not in names  # 집계 코드만 바뀌면 생성 재개를 막지 않는다
    assert variant_generate.patch_chat_body is ve.patch_chat_body


def test_generate_resume_refused_when_request_patch_code_changes(generate_main, monkeypatch, tmp_path):
    vg, _out, calls, main = generate_main
    copy = tmp_path / "variant_request.py"
    real = next(p for p in vg.GENERATION_CODE if p.name == "variant_request.py")
    copy.write_bytes(real.read_bytes())
    monkeypatch.setattr(vg, "GENERATION_CODE", tuple(copy if p == real else p for p in vg.GENERATION_CODE))
    assert main("--think", "false") == 0
    assert main("--think", "false") == 0  # 같은 코드 → 이어 쓰기
    copy.write_text(copy.read_text(encoding="utf-8") + "\n# options 보정 변경\n", encoding="utf-8")
    calls.clear()
    assert main("--think", "false") == 2
    assert calls == []


# ---------------------------------------------------------------- prep·judge·report 잠금 (Codex 3회차 지적)

def test_judge_prep_report_refuse_when_folder_locked(judged_dir, capsys):
    out, fake, run = judged_dir
    lock = out / ve.LOCK_FILE
    lock.write_text('{"command": "judge", "pid": 5151, "started": "T0"}', encoding="utf-8")
    capsys.readouterr()
    assert run("judge") == ve.EXIT_INPUT
    assert "5151" in capsys.readouterr().err
    assert fake["calls"] == [] and not (out / ve.CODEX_RAW).exists()
    assert run("prep") == ve.EXIT_INPUT
    assert run("report", "--allow-missing") == ve.EXIT_INPUT
    assert lock.exists()  # 남의 잠금은 지우지 않는다
    lock.unlink()
    assert run("judge") == 0
    assert not lock.exists()  # 정상 종료하면 해제


def test_judge_releases_lock_on_exception(judged_dir, monkeypatch):
    out, _fake, run = judged_dir

    def explode(*args, **kwargs):
        raise RuntimeError("judge 도중 예외")

    monkeypatch.setattr(ve.subprocess, "run", explode)
    with pytest.raises(RuntimeError):
        run("judge")
    assert not (out / ve.LOCK_FILE).exists()


def test_lock_records_command(tmp_path):
    with ve.run_lock(tmp_path, command="judge", pid=7, now="T1"):
        held = json.loads((tmp_path / ve.LOCK_FILE).read_text(encoding="utf-8"))
    assert held == {"command": "judge", "pid": 7, "started": "T1"}
