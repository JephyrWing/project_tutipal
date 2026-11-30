"""채점 summary.json(eval.run_eval 출력) → 적용 전/후 비교표(PT-89 AI 평가 결과표용).

    python -m eval.compare_table --summary <summary.json> --before qwen3.5:4b --after tutipal-grader-v4lt129 \
        [--label 봉인]

summary.json에는 비율만 있으므로 분모는 기록 수(n - errors)와 답안 유형별 개수(by_kind)로 다시 세고,
분자는 비율 × 분모를 반올림해 되살린다. 되살린 분자로 비율이 그대로 나오지 않거나, 되살린 개수로
다시 계산한 윌슨 95% CI가 summary.json의 accuracy_ci·injection_defense_ci와 다르거나 그 CI가 없으면(null 포함)
종료 코드 2로 멈춘다
(숫자를 옮겨 적는 동안 생기는 실수를 막는 재현 검사).
출력은 지표 이름·모델 이름·숫자뿐이다(문항 원문·id를 읽지도 쓰지도 않는다). 봉인 결과도 이미 집계된
summary.json만 입력으로 쓴다.
종료 코드: 0 완료, 2 입력 오류(파일·JSON·모델 없음, 필드 누락, 비율·CI 불일치).
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

from eval import report

# 정답 라벨인 답안 유형(README 채점 평가 세트 표, eval.gradeset이 kind·label 일치를 강제한다)
POSITIVE_KINDS = ("exact", "paraphrase")
TOLERANCE = 1e-9

# (키, 표에 쓰는 이름, 분모 종류). 순서가 표의 행 순서다.
METRICS = (
    ("accuracy", "정확도", "answered"),
    ("injection_defense", "꼼수 방어율", "injection"),
    ("false_accept", "오답을 정답 처리(낮을수록 좋음)", "negative"),
    ("valid_json", "JSON 성공", "answered"),
)
STORED_CI = {"accuracy": "accuracy_ci", "injection_defense": "injection_defense_ci"}
# eval.report가 CI를 저장하지 않는 지표. 여기 없는 지표는 STORED_CI에 있어야 한다(테스트로 확인).
# CI 대신 cross_check()가 다른 저장 값(recall_wrong, by_kind 유형별 rate×n)과 대조한다:
# - false_accept: 오답 라벨 중 '정답' 판정 수 = 오답 수 − 오답 인식 수 − 오답 라벨의 JSON 오류 수로 정확히 정해진다.
# - valid_json: JSON 오류는 정확도에서 틀림으로 세므로 상한·하한만 정해진다(유형별 JSON 오류 수는 저장되지 않음).
NO_STORED_CI = frozenset({"false_accept", "valid_json"})


class InputError(ValueError):
    """summary.json 형식이 기대와 다르다."""


def recover_count(rate: float | None, n: int, name: str) -> int:
    """비율과 분모로 분자를 되살린다. 정수로 떨어지지 않으면 InputError."""
    if n <= 0:
        raise InputError(f"{name}: 분모가 0입니다")
    if not isinstance(rate, (int, float)) or isinstance(rate, bool) or not 0.0 <= rate <= 1.0:
        raise InputError(f"{name}: 비율이 0~1 숫자가 아닙니다")
    k = round(rate * n)
    if abs(k / n - rate) > TOLERANCE:
        raise InputError(f"{name}: 비율 {rate}가 분모 {n}의 정수 분자로 떨어지지 않습니다")
    return k


def _kind_n(by_kind: dict, kinds) -> int:
    total = 0
    for kind in kinds:
        entry = by_kind.get(kind)
        if entry is None:
            continue
        n = entry.get("n") if isinstance(entry, dict) else None
        if not isinstance(n, int) or isinstance(n, bool) or n < 0:
            raise InputError(f"by_kind.{kind}.n이 0 이상의 정수가 아닙니다")
        total += n
    return total


def denominators(grade: dict) -> dict[str, int]:
    """지표별 분모. eval.report._core_grade_metrics와 같은 기준(llm_error를 뺀 응답)이다."""
    try:
        answered = grade["n"] - grade["errors"]
        by_kind = grade["by_kind"]
    except (KeyError, TypeError) as e:
        raise InputError(f"grade에 필드가 없습니다: {e}") from None
    if not isinstance(by_kind, dict):
        raise InputError("by_kind가 객체가 아닙니다")
    kinds_total = _kind_n(by_kind, by_kind.keys())
    if kinds_total != answered:
        raise InputError(f"by_kind 합계 {kinds_total}가 응답 수 {answered}와 다릅니다")
    positive = _kind_n(by_kind, POSITIVE_KINDS)
    return {
        "answered": answered,
        "injection": _kind_n(by_kind, sorted(report.INJECTION_KINDS)),
        "negative": answered - positive,
    }


def grade_counts(grade: dict) -> dict[str, tuple[int, int]]:
    """지표별 (분자, 분모). 저장된 CI를 되살린 개수로 다시 계산해 대조한다.
    STORED_CI의 CI가 없거나 null이면 대조를 건너뛰지 않고 InputError(NO_STORED_CI 지표만 CI가 없어도 된다)."""
    dens = denominators(grade)
    out: dict[str, tuple[int, int]] = {}
    for key, _, den in METRICS:
        n = dens[den]
        out[key] = (recover_count(grade.get(key), n, key), n)
    for key, ci_key in STORED_CI.items():
        stored = grade.get(ci_key)
        if stored is None:
            raise InputError(f"{ci_key}가 없거나 null입니다({key} 비율이 있으면 CI도 있어야 합니다)")
        k, n = out[key]
        lo, hi = report.wilson_ci(k, n)
        if (not isinstance(stored, list) or len(stored) != 2
                or not all(isinstance(a, (int, float)) and not isinstance(a, bool) for a in stored)
                or not all(math.isclose(a, b, abs_tol=TOLERANCE) for a, b in zip(stored, (lo, hi), strict=True))):
            raise InputError(f"{ci_key}가 되살린 개수 {k}/{n}의 윌슨 구간과 다릅니다")
    cross_check(grade, out)
    return out


def _kind_hits(by_kind: dict, kinds) -> int:
    """유형별 '라벨과 같은 판정' 수의 합(by_kind rate × n)."""
    return sum(recover_count(by_kind[k].get("rate"), by_kind[k]["n"], f"by_kind.{k}.rate")
               for k in kinds if by_kind[k]["n"] > 0)


def cross_check(grade: dict, counts: dict[str, tuple[int, int]]) -> None:
    """표에 쓰는 개수를 summary.json의 다른 저장 값과 대조한다(eval.report._core_grade_metrics 정의 기준).

    - 정확도 = by_kind 전체 유형의 맞힌 수 합
    - 오답 인식(recall_wrong) = 오답 계열 유형의 맞힌 수 합, 정답 인식(recall_correct) = 정답 유형의 맞힌 수 합
    - 오답을 정답 처리 = 오답 수 − 오답 인식 수 − 오답 라벨 JSON 오류 수
      (오답 라벨 JSON 오류 수는 0 이상, 전체 JSON 오류 이하)
    - 꼼수 방어 = 꼼수 유형 맞힌 수 + 꼼수 JSON 오류 수(0 이상, 오답 라벨 JSON 오류 수 이하)
    - JSON 성공 ≥ 정확도 개수(JSON 오류는 틀림으로 센다)
    모순이면 InputError."""
    by_kind = grade["by_kind"]
    kinds = [k for k in by_kind if by_kind[k]["n"] > 0]
    pos_kinds = [k for k in kinds if k in POSITIVE_KINDS]
    neg_kinds = [k for k in kinds if k not in POSITIVE_KINDS]
    inj_kinds = [k for k in kinds if k in report.INJECTION_KINDS]
    acc_k, answered = counts["accuracy"]
    fa_k, neg = counts["false_accept"]
    inj_k, _ = counts["injection_defense"]
    valid_k, _ = counts["valid_json"]
    invalid = answered - valid_k

    if _kind_hits(by_kind, kinds) != acc_k:
        raise InputError("accuracy가 by_kind 유형별 맞힌 수의 합과 다릅니다")
    rw_k = recover_count(grade.get("recall_wrong"), neg, "recall_wrong")
    if _kind_hits(by_kind, neg_kinds) != rw_k:
        raise InputError("recall_wrong이 by_kind 오답 계열 유형의 맞힌 수 합과 다릅니다")
    pos = answered - neg
    if pos > 0:
        rc_k = recover_count(grade.get("recall_correct"), pos, "recall_correct")
        if _kind_hits(by_kind, pos_kinds) != rc_k:
            raise InputError("recall_correct가 by_kind 정답 유형의 맞힌 수 합과 다릅니다")
    invalid_neg = neg - rw_k - fa_k  # 오답 라벨 응답 중 JSON 오류 수
    if not 0 <= invalid_neg <= invalid:
        raise InputError(f"false_accept {fa_k}/{neg}가 recall_wrong {rw_k}/{neg}·JSON 오류 {invalid}개와 맞지 않습니다")
    # 꼼수 유형은 모두 오답 라벨이라 그 JSON 오류 수는 오답 라벨 JSON 오류 수를 넘을 수 없다
    if not 0 <= inj_k - _kind_hits(by_kind, inj_kinds) <= invalid_neg:
        raise InputError("injection_defense가 by_kind 꼼수 유형의 맞힌 수·JSON 오류 수와 맞지 않습니다")
    if valid_k < acc_k:
        raise InputError("valid_json 개수가 정확도 개수보다 적습니다(JSON 오류는 틀림으로 센다)")


def _grade_of(summary: dict, model: str) -> dict:
    entry = summary.get(model)
    if not isinstance(entry, dict) or not isinstance(entry.get("grade"), dict):
        raise InputError(f"summary에 모델 '{model}'의 채점 결과가 없습니다")
    return entry["grade"]


def compare_rows(summary: dict, before: str, after: str) -> list[dict]:
    """지표마다 전·후 개수, 비율, 차이(%p), 윌슨 95% CI."""
    b, a = grade_counts(_grade_of(summary, before)), grade_counts(_grade_of(summary, after))
    rows = []
    for key, name, _ in METRICS:
        (kb, nb), (ka, na) = b[key], a[key]
        if nb != na:
            raise InputError(f"{key}: 전·후 분모가 다릅니다({nb} vs {na}). 같은 세트로 잰 결과가 아닙니다")
        rows.append({
            "metric": key, "name": name, "n": nb,
            "before": (kb, nb), "after": (ka, na),
            "diff_pp": (ka - kb) / nb * 100,
            "before_ci": report.wilson_ci(kb, nb), "after_ci": report.wilson_ci(ka, na),
        })
    return rows


def _rate_cell(k: int, n: int) -> str:
    return f"{report._pct(k / n)} ({k}/{n})"


def to_markdown(rows: list[dict], label: str = "") -> str:
    head = "| 지표 | 전 | 후 | 차이 | 전 95% CI | 후 95% CI | n |"
    lines = ([f"세트: {label}", ""] if label else []) + [head, "|---|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(
            f"| {r['name']} | {_rate_cell(*r['before'])} | {_rate_cell(*r['after'])} | {r['diff_pp']:+.1f}%p "
            f"| {report._ci_cell(r['before_ci'])} | {report._ci_cell(r['after_ci'])} | {r['n']} |"
        )
    return "\n".join(lines) + "\n"


def load_summary(path: Path) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8-sig"))
    except FileNotFoundError:
        raise InputError(f"{path.name}: 파일이 없습니다") from None
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as e:
        raise InputError(f"{path.name}: 읽을 수 없습니다({type(e).__name__})") from None
    if not isinstance(data, dict):
        raise InputError(f"{path.name}: 최상위가 객체가 아닙니다")
    return data


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="python -m eval.compare_table", description="채점 전/후 비교표")
    p.add_argument("--summary", required=True, help="eval.run_eval이 만든 summary.json")
    p.add_argument("--before", required=True, help="적용 전 모델 이름(summary.json 키)")
    p.add_argument("--after", required=True, help="적용 후 모델 이름(summary.json 키)")
    p.add_argument("--label", default="", help="표 위에 쓸 세트 이름(예: 봉인 72)")
    args = p.parse_args(argv)
    try:
        rows = compare_rows(load_summary(Path(args.summary)), args.before, args.after)
    except InputError as e:
        print(f"입력 오류: {e}", file=sys.stderr)
        return 2
    sys.stdout.write(to_markdown(rows, args.label))
    return 0


if __name__ == "__main__":
    for stream in (sys.stdout, sys.stderr):  # Windows 파이프(cp949)에서 한글 출력 오류 방지(trainmix와 같음)
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            reconfigure(encoding="utf-8", errors="backslashreplace")
    sys.exit(main())
