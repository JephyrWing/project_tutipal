"""학습 직전 데이터 형식 점검: system 프롬프트가 백엔드 QuizAi.GRADE_SYSTEM 과 같은지, user 모양이
QuizAi.grade() 와 같은지, assistant 응답 JSON 이 reason·correct·feedback 이고 correct 가 라벨과 같은지 본다.

사용 (tutipal_ai/training 에서, 표준 라이브러리만):
  python -m qlora.check_data --data <train_aug.jsonl> [--quizai <QuizAi.java>]
--data 를 안 주면 환경 변수 TUTIPAL_GRADING_TRAIN. 종료 코드: 0 통과, 1 불일치(형식이 깨진 messages 포함 :
bad_messages: 목록이 아니거나, 객체가 아닌 항목, role·content 가 문자열이 아닌 항목), 2 입력 오류(파일 없음·JSON 아님).
검수 시트 check·봉인 누수 검사를 대신하지 않는다(README 의 학습 전 확인 참고).
"""

from __future__ import annotations

import argparse
import json
import os
from collections import Counter
from collections.abc import Mapping, Sequence

from data_tools.build_grading_train import QUIZAI_REL, check_prompt
from data_tools.common import exit_error, load_jsonl, repo_root, utf8_stdout
from qlora import core

DATA_ENV = "TUTIPAL_GRADING_TRAIN"


def check_rows(rows: Sequence[Mapping], grade_system: str = core.GRADE_SYSTEM) -> dict:
    """숫자 요약과 불일치 수. 원문은 담지 않는다."""
    bad_messages = bad_system = bad_user = bad_reply = bad_roles = 0
    for r in rows:
        msgs = r.get("messages")
        if not well_formed_messages(msgs):
            bad_messages += 1
            continue
        if tuple(m["role"] for m in msgs) != ("system", "user", "assistant"):
            bad_roles += 1
            continue
        if msgs[0]["content"] != grade_system:
            bad_system += 1
        fields = ("question", "model_answer", "student_answer")
        if not all(isinstance(r.get(f), str) for f in fields) or msgs[1]["content"] != core.grade_user_message(r):
            bad_user += 1
        obj, valid = core.parse_grade_reply(msgs[2]["content"])
        if not valid or list(obj) != list(core.GRADE_REPLY_KEYS) or obj["correct"] != r.get("label"):
            bad_reply += 1
    return {
        "rows": len(rows),
        "kind": dict(Counter(r.get("kind") for r in rows)),
        "label": {str(k): v for k, v in Counter(r.get("label") for r in rows).items()},
        "source": dict(Counter(r.get("source") for r in rows)),
        "bad_messages": bad_messages, "bad_roles": bad_roles, "bad_system": bad_system, "bad_user": bad_user,
        "bad_reply": bad_reply,
    }


def well_formed_messages(msgs: object) -> bool:
    """messages 가 객체 목록이고 항목마다 role·content 가 문자열인지(형식만 본다)."""
    return isinstance(msgs, list) and all(
        isinstance(m, Mapping) and isinstance(m.get("role"), str) and isinstance(m.get("content"), str) for m in msgs)


def problems(summary: Mapping) -> int:
    return sum(summary[k] for k in ("bad_messages", "bad_roles", "bad_system", "bad_user", "bad_reply"))


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", default=os.environ.get(DATA_ENV) or None, help=f"학습 JSONL (기본: {DATA_ENV})")
    ap.add_argument("--quizai", default=str(repo_root() / QUIZAI_REL), help="백엔드 QuizAi.java (GRADE_SYSTEM 대조)")
    args = ap.parse_args(argv)
    if not args.data:
        ap.error(f"--data 또는 환경 변수 {DATA_ENV} 가 필요하다")
    utf8_stdout()
    check_prompt(args.quizai)  # 다르면 종료(스크립트의 GRADE_SYSTEM 을 먼저 맞춘다)
    try:
        rows = load_jsonl(args.data, required=("messages",))
    except (OSError, ValueError) as e:
        exit_error(str(e))
    summary = check_rows(rows)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    raise SystemExit(1 if problems(summary) else 0)


if __name__ == "__main__":
    main()
