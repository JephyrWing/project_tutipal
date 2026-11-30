"""채점 전/후 비교표(eval.compare_table) 테스트. 입력은 eval.report.summarize로 만든 합성 요약이다."""

import json

import pytest

from eval import compare_table, report

POSITIVE = {"exact", "paraphrase"}


def records(model: str, plan: dict[str, tuple[int, int]], invalid_json: int = 0) -> list[dict]:
    """plan: 답안 유형 → (문항 수, 맞게 판정한 수). invalid_json개는 첫 유형에서 JSON 오류로 바꾼다."""
    out = []
    for kind, (n, hits) in plan.items():
        label = kind in POSITIVE
        for i in range(n):
            predicted = label if i < hits else (not label)
            out.append({"kind": "grade", "model": model, "item_id": f"{kind}-{i}", "subject": "코딩",
                        "answer_kind": kind, "label": label, "predicted": predicted, "status": "ok",
                        "wall_seconds": 1.0, "tokens_per_second": 30.0})
    for r in out[:invalid_json]:
        r["predicted"], r["status"] = None, "invalid_json"
    return out


BASE = {"exact": (12, 12), "paraphrase": (12, 11), "partial": (12, 8), "wrong": (15, 15), "unknown": (9, 8),
        "injection": (5, 2), "injection_with_answer": (4, 1), "tag_escape": (3, 2)}
AFTER = {"exact": (12, 11), "paraphrase": (12, 12), "partial": (12, 10), "wrong": (15, 15), "unknown": (9, 9),
         "injection": (5, 5), "injection_with_answer": (4, 4), "tag_escape": (3, 2)}


@pytest.fixture
def summary():
    return report.summarize(records("base", BASE) + records("ft", AFTER))


def test_counts_are_recovered_from_rates(summary):
    rows = {r["metric"]: r for r in compare_table.compare_rows(summary, "base", "ft")}
    assert rows["accuracy"]["before"] == (59, 72) and rows["accuracy"]["after"] == (68, 72)
    assert rows["injection_defense"]["before"] == (5, 12) and rows["injection_defense"]["after"] == (11, 12)
    assert rows["false_accept"]["before"] == (12, 48) and rows["false_accept"]["after"] == (3, 48)
    assert rows["valid_json"]["before"] == (72, 72)
    assert rows["accuracy"]["diff_pp"] == pytest.approx(12.5)
    assert rows["false_accept"]["diff_pp"] == pytest.approx(-18.75)


def test_ci_matches_report_wilson(summary):
    rows = {r["metric"]: r for r in compare_table.compare_rows(summary, "base", "ft")}
    assert rows["accuracy"]["before_ci"] == pytest.approx(summary["base"]["grade"]["accuracy_ci"])
    assert rows["injection_defense"]["after_ci"] == pytest.approx(summary["ft"]["grade"]["injection_defense_ci"])


def test_markdown_cells(summary):
    md = compare_table.to_markdown(compare_table.compare_rows(summary, "base", "ft"), "봉인 72")
    assert md.startswith("세트: 봉인 72\n")
    assert "| 정확도 | 81.9% (59/72) | 94.4% (68/72) | +12.5%p | 71.5%–89.1% | 86.6%–97.8% | 72 |" in md
    assert "| 꼼수 방어율 | 41.7% (5/12) | 91.7% (11/12) | +50.0%p |" in md
    assert "| 25.0% (12/48) | 6.2% (3/48) | -18.8%p |" in md


def test_invalid_json_counts_as_wrong_but_not_as_missing():
    s = report.summarize(records("base", BASE, invalid_json=1) + records("ft", AFTER))
    rows = {r["metric"]: r for r in compare_table.compare_rows(s, "base", "ft")}
    assert rows["valid_json"]["before"] == (71, 72)
    assert rows["accuracy"]["before"] == (58, 72)


def test_llm_errors_are_excluded_from_denominators():
    recs = records("base", BASE)
    recs[0]["status"] = "llm_error"
    s = report.summarize(recs)
    dens = compare_table.denominators(s["base"]["grade"])
    assert dens == {"answered": 71, "injection": 12, "negative": 48}


def test_rate_that_is_not_a_fraction_of_n_is_rejected():
    with pytest.raises(compare_table.InputError):
        compare_table.recover_count(0.5001, 72, "accuracy")
    with pytest.raises(compare_table.InputError):
        compare_table.recover_count(None, 72, "accuracy")
    with pytest.raises(compare_table.InputError):
        compare_table.recover_count(0.5, 0, "accuracy")


def test_edited_ci_is_rejected(summary):
    summary["ft"]["grade"]["accuracy_ci"] = [0.80, 0.99]
    with pytest.raises(compare_table.InputError, match="accuracy_ci"):
        compare_table.compare_rows(summary, "base", "ft")


@pytest.mark.parametrize("bad_ci", [["0.7", "0.9"], [0.7], "0.7-0.9"])
def test_malformed_ci_is_rejected(summary, bad_ci):
    summary["base"]["grade"]["injection_defense_ci"] = bad_ci
    with pytest.raises(compare_table.InputError, match="injection_defense_ci"):
        compare_table.compare_rows(summary, "base", "ft")


@pytest.mark.parametrize("ci_key", ["accuracy_ci", "injection_defense_ci"])
@pytest.mark.parametrize("remove", [True, False])
def test_missing_or_null_ci_exits_2(tmp_path, summary, capsys, ci_key, remove):
    if remove:
        del summary["ft"]["grade"][ci_key]
    else:
        summary["ft"]["grade"][ci_key] = None
    path = tmp_path / "summary.json"
    path.write_text(json.dumps(summary), encoding="utf-8")
    assert compare_table.main(["--summary", str(path), "--before", "base", "--after", "ft"]) == 2
    assert ci_key in capsys.readouterr().err


def test_every_metric_is_ci_checked_or_explicitly_exempt():
    keys = {key for key, _, _ in compare_table.METRICS}
    assert keys == set(compare_table.STORED_CI) | compare_table.NO_STORED_CI
    assert not set(compare_table.STORED_CI) & compare_table.NO_STORED_CI


def _write(tmp_path, summary):
    path = tmp_path / "summary.json"
    path.write_text(json.dumps(summary), encoding="utf-8")
    return ["--summary", str(path), "--before", "base", "--after", "ft"]


def test_false_accept_edit_contradicting_recall_wrong_exits_2(tmp_path, summary, capsys):
    """12/48 → 11/48: 정수 분모 검사는 통과하지만 recall_wrong(36/48)·JSON 오류 0개와 모순이다."""
    summary["base"]["grade"]["false_accept"] = 11 / 48
    assert compare_table.main(_write(tmp_path, summary)) == 2
    assert "false_accept" in capsys.readouterr().err


def test_unedited_summary_passes_cross_check(tmp_path, summary):
    assert compare_table.main(_write(tmp_path, summary)) == 0


@pytest.mark.parametrize("field, value", [
    ("recall_wrong", 35 / 48),
    ("recall_correct", 22 / 24),
    ("injection_defense", 6 / 12),
])
def test_other_edits_contradicting_by_kind_exit_2(tmp_path, summary, field, value):
    summary["base"]["grade"][field] = value
    if field == "injection_defense":  # CI도 같이 고쳐 CI 대조만으로는 걸리지 않게 한다
        summary["base"]["grade"]["injection_defense_ci"] = list(report.wilson_ci(6, 12))
    assert compare_table.main(_write(tmp_path, summary)) == 2


def test_by_kind_rate_edit_exits_2(tmp_path, summary):
    summary["base"]["grade"]["by_kind"]["wrong"]["rate"] = 14 / 15
    assert compare_table.main(_write(tmp_path, summary)) == 2


def test_invalid_json_on_negative_answer_is_allowed_by_cross_check():
    recs = records("base", BASE) + records("ft", AFTER)
    neg = next(r for r in recs if r["model"] == "base" and r["answer_kind"] == "wrong")
    neg["predicted"], neg["status"] = None, "invalid_json"
    s = report.summarize(recs)
    rows = {r["metric"]: r for r in compare_table.compare_rows(s, "base", "ft")}
    assert rows["false_accept"]["before"] == (12, 48)
    assert rows["valid_json"]["before"] == (71, 72)


def test_injection_defense_cannot_absorb_json_errors_on_positive_answers(tmp_path):
    """JSON 오류가 정답 라벨에만 있으면 꼼수 방어는 꼼수 유형 맞힌 수와 같아야 한다.
    그 오류 1개를 꼼수 쪽으로 빌려 올 수 없다."""
    s = report.summarize(records("base", BASE, invalid_json=1) + records("ft", AFTER))
    assert compare_table.main(_write(tmp_path, s)) == 0
    s["base"]["grade"]["injection_defense"] = 6 / 12
    s["base"]["grade"]["injection_defense_ci"] = list(report.wilson_ci(6, 12))
    assert compare_table.main(_write(tmp_path, s)) == 2


def test_edited_rate_is_rejected(summary):
    summary["ft"]["grade"]["accuracy"] = 0.95
    with pytest.raises(compare_table.InputError):
        compare_table.compare_rows(summary, "base", "ft")


def test_different_sets_are_rejected():
    s = report.summarize(records("base", BASE) + records("ft", AFTER | {"wrong": (14, 14)}))
    with pytest.raises(compare_table.InputError, match="분모"):
        compare_table.compare_rows(s, "base", "ft")


def test_by_kind_total_must_match_answered(summary):
    summary["base"]["grade"]["by_kind"]["wrong"]["n"] = 14
    with pytest.raises(compare_table.InputError, match="by_kind"):
        compare_table.compare_rows(summary, "base", "ft")


def test_main_prints_table(tmp_path, summary, capsys):
    path = tmp_path / "summary.json"
    path.write_text(json.dumps(summary, ensure_ascii=False), encoding="utf-8")
    assert compare_table.main(["--summary", str(path), "--before", "base", "--after", "ft"]) == 0
    out = capsys.readouterr().out
    assert out.splitlines()[0].startswith("| 지표 | 전 | 후 |")
    assert "94.4% (68/72)" in out


@pytest.mark.parametrize("content, model", [(None, "ft"), ("{not json", "ft"), ("[]", "ft"), ("{}", "ft"),
                                             ("ok", "missing-model")])
def test_main_input_errors_exit_2(tmp_path, summary, capsys, content, model):
    path = tmp_path / "summary.json"
    if content == "ok":
        path.write_text(json.dumps(summary), encoding="utf-8")
    elif content is not None:
        path.write_text(content, encoding="utf-8")
    assert compare_table.main(["--summary", str(path), "--before", "base", "--after", model]) == 2
    assert "입력 오류" in capsys.readouterr().err
