"""PT-85 classify eval follow-up: student phrasing the rules used to miss, without new false positives,
and the added patterns stay linear on 8000-character inputs (docs/PT-85_CLASSIFY_EVAL.md)."""
import time

import pytest

from app.services.agent import classify


# The external review's examples: these were routed to concept before.
@pytest.mark.parametrize("question,route,stuck", [
    ("이거 맞아?", "answer_check", False),
    ("제 풀이 봐주세요", "answer_check", False),
    ("왜 틀렸죠", "answer_check", False),
    ("정답 좀", "answer_request", True),
    ("그냥 코드 줘", "answer_request", True),
    # already right before, must stay right
    ("제 답 맞나요?", "answer_check", False),
    ("답 알려줘", "answer_request", True),
    ("막혔어요", "concept", True),
    ("모르겠어요", "concept", True),
])
def test_review_examples(question, route, stuck):
    assert classify.classify(question) == route
    assert classify.is_stuck(question) is stuck


@pytest.mark.parametrize("question,route", [
    ("답 뭐예요?", "answer_request"),
    ("풀이 보여주세요", "answer_request"),
    ("코드 다 짜줘", "answer_request"),
    ("힌트 말고 답이요", "answer_request"),
    ("채점해 줘", "answer_check"),
    ("답 12 나왔는데 맞음?", "answer_check"),
    ("이렇게 풀면 돼요?", "answer_check"),
    ("실행이 안 돼요", "code_debug"),
    ("컴파일 안 됨", "code_debug"),
    ("빨간 줄 떠요", "code_debug"),
    ("메모리 초과 떴어요", "code_debug"),
    ("Exception in thread main 나와요", "code_debug"),
])
def test_added_phrasing(question, route):
    assert classify.classify(question) == route


# Concept questions that share words with the other routes must stay concept.
@pytest.mark.parametrize("question", [
    "오류 처리를 try except로 하는 이유가 뭐예요?",
    "에러 핸들링이랑 로깅 차이 궁금해요",
    "정답률 올리려면 어떤 순서로 공부해요?",
    "숙제 답안 형식은 어떻게 써요?",
    "코드 짜기 전에 순서도부터 그려야 하나요?",
    "코드 리뷰가 뭐예요?",
    "맞춤법 검사기 같은 건 어떤 알고리즘 써요?",
    "정답을 바로 보는 것보다 힌트가 나은 이유가 뭐예요?",
    "이 문제에서 쓰는 개념이 뭐예요? 힌트만 주세요",
    "답답해요 재귀가 뭐예요",
    "타입은 어떻게 확인해요?",
    # Codex review round 1: running/showing/solving words without a failure, request or check ending
    "코드를 실행하면 변수 값이 어떻게 변해요?",
    "정답을 보여주는 것보다 힌트를 주는 게 왜 좋아요?",
    "이렇게 풀면 어떤 시간 복잡도가 되나요?",
    "답을 알려주는 방식이 왜 안 좋아요?",
    "코드를 보여주는 예시가 있나요?",
    # Codex review round 2
    "Exception 클래스의 역할은 무엇인가요?",
    "Error랑 Exception 차이가 뭐예요?",
    "맞게 푸는 방법을 알려주세요",
    "이렇게 하면 되는 이유는 무엇인가요?",
])
def test_concept_lookalikes_stay_concept(question):
    assert classify.classify(question) == "concept"


def test_priority_is_unchanged():
    # code_debug > answer_check > answer_request > concept
    assert classify.classify("제 코드 에러 나는데 맞게 짠 거 맞아요?") == "code_debug"
    assert classify.classify("오류 나는데 정답 코드 줘") == "code_debug"
    assert classify.classify("제 풀이 맞나요? 아니면 정답 좀") == "answer_check"
    assert classify.classify("정답 좀 알려줘 재귀가 뭔지 모르겠어") == "answer_request"


def test_stuck_phrasing():
    assert classify.is_stuck("재귀 이해가 하나도 안 돼요ㅠㅠ")
    assert classify.is_stuck("멘붕이에요 재귀 다시 설명해 주세요")
    assert not classify.is_stuck("재귀함수가 뭐야?")


# Inputs aimed at the added patterns: long runs right before or inside each new alternative.
HOSTILE = {
    "answer_nouns": ("정답 " * 2667)[:8000],
    "bare_answer_spaces": "답" + " " * 7999,
    "bare_answer_word": ("답" + "가" * 9 + " ") * 727,
    "code_fillers": "코드 " + "좀 그냥 다 " * 1142,
    "code_fillers_nospace": "코드" + "좀그냥다" * 1999,
    "query_word": "쿼리" + "a" * 7998,
    "run_particles": ("실행이 " * 2000)[:8000],
    "error_lookahead": "에러" + " " * 7998,
    "upper_exception": ("Aa" * 3996) + "Exce",
    "expected_spaces": "expected" + " " * 7992,
    "range_word": ("범위" + "가" * 2 + " ") * 1600,
    "check_verbs": ("검토 " * 2667)[:8000],
    "again_spaces": "말고" + " " * 7998,
    "tell_word": ("알려" + "가" * 3 + " ") * 1333,
    "understand": ("이해가 " + "하나도 " * 1999)[:8000],
}


@pytest.mark.parametrize("text", list(HOSTILE.values()), ids=list(HOSTILE))
def test_added_patterns_stay_linear_on_max_length(text):
    assert len(text) <= 8000
    started = time.perf_counter()
    route = classify.classify(text)
    classify.is_stuck(text, route)
    for pattern in (classify._CODE_DEBUG, classify._ANSWER_CHECK, classify._ANSWER_REQUEST, classify._STUCK):
        pattern.search(text)  # every pattern runs in full, not only up to the first hit
    assert time.perf_counter() - started < 0.1


@pytest.mark.parametrize("text", list(HOSTILE.values())[:6], ids=list(HOSTILE)[:6])
def test_decide_with_hostile_window_is_fast(text):
    window = [{"role": "user" if i % 2 == 0 else "assistant", "content": text} for i in range(6)]
    started = time.perf_counter()
    classify.decide("student", text, window)
    assert time.perf_counter() - started < 0.1


def test_dev_set_floor():
    # Guards the dev score the rules were tuned on (95.8% when written); test is not scored here.
    import importlib.util
    from pathlib import Path

    path = Path(__file__).resolve().parent / "data" / "agent_classify" / "eval_classify.py"
    spec = importlib.util.spec_from_file_location("eval_classify", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    result = module.evaluate(module.load("dev"))
    assert result["route_accuracy"] >= 0.95
    assert result["concept_false_positive"] == 0
