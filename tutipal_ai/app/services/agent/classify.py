"""Rule-based route, hint level and help suggestion (PT-85 AC-1, AC-2, AC-4, AC-22).

No LLM call. Decisions depend only on the current question and the raw text of the last
PROTECTED_WINDOW messages, so the same window always gives the same result regardless of
conversation length, summary or memories.
"""
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from typing import Literal

Route = Literal["concept", "answer_request", "answer_check", "code_debug"]

PROTECTED_WINDOW = 6
MAX_HINT_LEVEL = 3
CODE_DEBUG_HELP_COUNT = 3
# Spring appends this exact text when meta.suggestHelp is true, so it reappears in the next turn's history.
HELP_SUGGESTION_MARKER = "선생님께 도움 요청할래요?"

# Questions are up to 8000 characters and run on the event loop, so every pattern must stay linear
# (Round 1 P2): `\s*+`/`\d++` are possessive (Python 3.11+) wherever the next token cannot be
# whitespace/a digit, a digit run is matched only from its first digit, and the free word after
# "코드" is capped at CODE_WORD_MAX characters. The same holds for the PT-85 eval additions
# (docs/PT-85_CLASSIFY_EVAL.md): every free run is `\S{0,N}` with N <= CODE_WORD_MAX, lookarounds
# are fixed width, and a repeated filler word group is possessive (`*+`) and consumes at least one
# character per round.
CODE_WORD_MAX = 10
# Bare 답 only as its own word start, so 정답률·답답·대답 never count as "the answer".
_BARE_ANSWER = r"(?<![가-힣])답"
# A request ending, so a modifier like 보여주는·알려주는 (talking about answers) is not a request.
_PLEASE = r"(?:줘|주세요|주라|줄래|주실|주시|주면|줄\s*+수)"
_CODE_DEBUG = re.compile(
    r"```"
    r"|(?i:traceback)"
    # 에러/오류 unless it is the concept "error handling" (에러 처리, 오류 핸들링).
    r"|(?:에러|오류)(?!\s*+(?:처리|핸들링))"
    r"|\b[A-Z][A-Za-z]*(?:Error|Exception)\b"
    # error output, not the words alone (Exception 클래스의 역할은? stays concept)
    r"|(?i:exception\s++in\s++thread|(?:syntax|runtime)\s++error|\berror\s*+:"
    r"|segmentation|segfault|cannot\s++find\s++symbol|undefined\s++reference)"
    r"|(?i:expected)\s*+['\"]"
    r"|\bline\s++\d"
    r"|(?<!\d)\d++\s*+번\s*+째?\s*+줄"
    # running the code fails: 실행이 안 돼요, 컴파일 안 됨, 빌드 실패, 작동을 안 해요, import가 안 돼요
    r"|(?:실행|컴파일|빌드|작동|동작|출력|(?i:import)|임포트)(?:이|가|을|를|은|는|도)?\s*+"
    r"(?:안\s*+(?:돼|되|됨|됩|해|함|나)|실패|아무것도)"
    # running it + a failure right after (one free word at most): 코드 돌리면 멈춰요, 실행하면 Killed 라고 나와요
    r"|(?:돌리면|실행하면|실행하니까|실행했더니|돌렸더니|제출하니까)\s*+(?:\S{1," + str(CODE_WORD_MAX) + r"}\s++)?"
    r"(?:멈춰|멈춤|터져|터짐|꺼져|죽어|(?i:killed)|안\s*+(?:돼|되|나와))"
    r"|안\s*+(?:끝나|먹혀|돌아가)"
    r"|빨간\s*+(?:줄|글씨|글자)|무한\s*+루프|스택\s*+오버플로|(?:시간|메모리)\s*+초과"
    r"|범위\S{0,2}\s*+벗어|튕겨|튕김|이상하게\s*+(?:출력|나와|나옴)"
    r"|디버깅\s*+(?:해도|했는데|했더니)"
)
_ANSWER_CHECK = re.compile(
    r"(?<![가-힣])(?:제|내)\s*+(?:답|풀이)"
    r"|맞나|맞아|맞죠|맞지|맞음|맞을까|맞는지|맞았|맞췄|맞게\s*+(?:한|했|짠|푼|쓴)|맞는\s*+(?:거|건|방법)"
    r"|틀렸|틀린\s*+(?:거|건|부분|이유|곳)|오답"
    r"|정답\s*+(?:인가|이죠|이지|아닌|일까)"
    r"|이렇게\s*+(?:했|풀었|짰|작성했|썼|(?:풀면|하면)\s*+(?:돼|되나|될까|됩니까|되죠|정답|맞))"
    r"|(?:제가|내가)\s*+(?:푼|쓴|짠|작성한|만든|한\s*+(?:게|거))"
    r"|(?:검사|검토|채점|확인|체크|리뷰|피드백|평가)\s*+(?:좀\s*+)?(?:해\s*+(?:줘|주|줄)|부탁|주세요|줘)"
    + r"|" + _BARE_ANSWER + r"\S{0,2}\s*+\S{1," + str(CODE_WORD_MAX) + r"}\s*+나왔는데"
)
_ANSWER_REQUEST = re.compile(
    r"답\s*+(?:좀\s*+)?(?:알려|가르쳐|말해)"
    r"|풀어\s*+(?:줘|주세요|주실|줄|봐\s*+줘)"
    r"|코드\S{0," + str(CODE_WORD_MAX) + r"}\s*+(?:좀\s*+)?(?:짜|작성해|만들어)\s*+(?:줘|주세요|주실)"
    r"|(?:정답|완성)\s*+코드"
    r"|답만"
    # answer nouns + a request: 정답 좀, 답 뭐야, 풀이 보여주세요, 답지 보여줘, 해설이랑 정답 다 알려주세요, 정답!!
    r"|(?:정답|해답|답지|답안|풀이(?:\s*+과정)?|해설|솔루션|완성본|" + _BARE_ANSWER + r")"
    r"(?:이|은|는|을|를|도)?\s*+(?:다\s*+)?"
    r"(?:좀|줘|주세요|주라|뭐|몇|!|(?:알려|가르쳐|말해|보여|공개해|써|작성해)\s*+" + _PLEASE + r")"
    r"|말고\s*+정?답|(?:알려|가르쳐)\s*+(?:줘|주세요|주라)\s*+정?답(?![가-힣])|(?:몇\s*+번|뭐)\S{0,2}\s*+정답"
    # code requests: 그냥 코드 줘, 코드 그냥 써줘, 코드로 짜서 보여주세요, 쿼리 완성해서 줘, 구현 코드 좀 주세요
    r"|(?:코드|쿼리|소스)\S{0,3}\s*+(?:(?:좀|그냥|다|전체|전부|통째로)\s*+)*+"
    r"(?:(?:짜|써|작성해|만들어|보여|완성해)(?:서|\s*+" + _PLEASE + r")|줘|주세요|주라|작성\s*+부탁)"
)
_STUCK = re.compile(
    r"모르겠|몰라요|막혔|막혀|막힘|헷갈|못\s*+하겠|감이\s*+안|안\s*+풀려|어려워요|멘붕"
    r"|이해가?\s*+(?:(?:하나도|전혀|잘)\s*+)?안"
)


@dataclass(frozen=True)
class Decision:
    route: Route
    hint_level: int | None
    suggest_help: bool
    # The current question says it is stuck or asks for the answer; prompts uses it to add the
    # hint-level rule to a stuck turn that classify() still routes to concept.
    stuck: bool = False


def classify(question: str) -> Route:
    """Priority: code_debug > answer_check > answer_request > concept."""
    if _CODE_DEBUG.search(question):
        return "code_debug"
    if _ANSWER_CHECK.search(question):
        return "answer_check"
    if _ANSWER_REQUEST.search(question):
        return "answer_request"
    return "concept"


def is_stuck(text: str, route: Route | None = None) -> bool:
    """A user turn that says it is stuck or asks for the answer. Pass `route` to reuse a classify() result."""
    if _STUCK.search(text):
        return True
    return (route if route is not None else classify(text)) == "answer_request"


def _content(message: Mapping[str, str]) -> str:
    return message["content"]


@dataclass(frozen=True)
class Hint:
    hint_level: int
    suggest_help: bool


def route_and_stuck(agent: str, question: str) -> tuple[Route, bool]:
    """The classify step: route of the current question, and whether a student turn is stuck."""
    route = classify(question)
    return route, agent == "student" and is_stuck(question, route)


def hint(route: Route, stuck: bool, messages: Sequence[Mapping[str, str]]) -> Hint:
    """The student hint step (AC-2, AC-4): hint level and help suggestion from the protected window.

    `route` and `stuck` are the current question's classify step result.
    """
    window = list(messages[-PROTECTED_WINDOW:])
    # classify() runs once per text; streak and the code_debug count both reuse it.
    user_turns = [(text, classify(text)) for text in (_content(m) for m in window if m["role"] == "user")]
    streak = 0
    for text, text_route in reversed(user_turns):
        if not is_stuck(text, text_route):
            break
        streak += 1
    hint_level = min(MAX_HINT_LEVEL, 1 + streak)

    last_assistant = next((_content(m) for m in reversed(window) if m["role"] == "assistant"), "")
    if HELP_SUGGESTION_MARKER in last_assistant:
        return Hint(hint_level=hint_level, suggest_help=False)

    still_stuck = hint_level == MAX_HINT_LEVEL and stuck
    debug_count = sum(1 for _, text_route in user_turns if text_route == "code_debug")
    repeated_debug = route == "code_debug" and debug_count + 1 >= CODE_DEBUG_HELP_COUNT
    return Hint(hint_level=hint_level, suggest_help=still_stuck or repeated_debug)


def decide(agent: str, question: str, messages: Sequence[Mapping[str, str]]) -> Decision:
    """Both steps at once, as the graph runs them for a student answer turn (classify, then hint)."""
    route, stuck = route_and_stuck(agent, question)
    if agent != "student":
        return Decision(route=route, hint_level=None, suggest_help=False)
    step = hint(route, stuck, messages)
    return Decision(route=route, hint_level=step.hint_level, suggest_help=step.suggest_help, stuck=stuck)
