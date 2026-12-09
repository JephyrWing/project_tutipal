"""PT-86 35: Spring sends up to 5 reranked materials (1500 chars each, 5300 in total) to /v1/agent/chat.

PM 12/9: the context budget (contract 6.3) is 6000 with MODEL_NUM_CTX=8192, so Spring's maximum (5 materials, 5300 chars)
reaches the prompt whole at a typical history. Past the budget, materials are still dropped lowest rank first.
"""
import json

import httpx
import pytest
from agent_support import AUTH, FakeLLM, FakeVariant, student_body

from app.main import app
from app.models.agent import MAX_MATERIALS, AgentChatRequest
from app.services.agent import service

pytestmark = pytest.mark.anyio


@pytest.fixture
def llm(monkeypatch):
    fake = FakeLLM()
    monkeypatch.setattr(service, "stream_chat", fake)
    monkeypatch.setattr(service, "generate_question_variant", FakeVariant())
    return fake


def materials(count: int, chars: int) -> list[dict]:
    return [{"id": f"c_{i}", "source": f"자료{i}.pdf", "page": i + 1, "content": f"자료{i}-" + "가" * (chars - 4)}
            for i in range(count)]


LECTURE = ("해시 테이블은 키를 해시 함수로 바꿔 배열의 칸을 고르고, 충돌이 나면 체이닝이나 개방 주소법으로 처리한다. "
           "TCP는 3-way handshake로 연결을 맺고 슬라이딩 윈도우로 흐름을 제어한다. "
           "for i in range(n): 구문은 0부터 n-1까지 반복한다. ")


def lecture_materials(count: int, chars: int) -> list[dict]:
    """Lecture-like text (Korean sentences with spaces, punctuation, some code), like the chunks Spring sends."""
    return [{"id": f"c_{i}", "source": f"자료{i}.pdf", "page": i + 1,
             "content": (f"자료{i}-" + LECTURE * (chars // len(LECTURE) + 1))[:chars]} for i in range(count)]


async def post(body):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        return await client.post("/v1/agent/chat", json=body, headers=AUTH)


def meta(response) -> dict:
    return [json.loads(line) for line in response.text.splitlines() if line.strip()][-1]["meta"]


def test_limit_is_five():
    assert MAX_MATERIALS == 5
    AgentChatRequest(**student_body(materials=materials(5, 1500)))


async def test_five_short_materials_all_reach_the_prompt(llm):
    response = await post(student_body(materials=materials(5, 100)))

    assert response.status_code == 200
    assert meta(response)["context"]["dropped"]["materials"] == 0
    system = llm.systems[-1]
    assert all(f"자료{i}-" in system for i in range(5))


def typical_history() -> list[dict]:
    """Six turns of a normal tutoring chat (Korean question, short code, Korean explanation)."""
    user = "이 코드에서 i가 왜 4까지만 나와요?\nfor i in range(5):\n    print(i)"
    assistant = "range(5)는 0부터 시작해서 5개의 수를 만들어요. 그래서 마지막 값은 4가 돼요. 시작 값을 바꿔 보면 차이를 볼 수 있어요."
    return [{"role": "user" if i % 2 == 0 else "assistant", "content": user if i % 2 == 0 else assistant}
            for i in range(6)]


async def test_spring_maximum_keeps_all_five_materials_at_typical_history(llm):
    # Spring's packing cap: 5 items, 5300 chars in total (1060 each here)
    body = student_body(materials=lecture_materials(5, 1060))
    body["context"]["messages"] = typical_history()
    response = await post(body)

    assert response.status_code == 200
    context = meta(response)["context"]
    assert context["budget"] == 6000
    assert context["dropped"] == {"messages": 0, "memories": 0, "materials": 0, "screenSummary": 0}
    assert context["truncated"] == []
    assert context["estimatedInputTokens"] <= 6000
    system = llm.systems[-1]
    assert all(f"자료{i}-" in system for i in range(5))


async def test_over_the_budget_materials_still_drop_lowest_rank_first(llm):
    body = student_body(materials=materials(5, 1500))
    body["context"]["messages"] = [{"role": "user" if i % 2 == 0 else "assistant", "content": "가" * 600}
                                   for i in range(6)]
    response = await post(body)

    assert response.status_code == 200
    context = meta(response)["context"]
    assert context["estimatedInputTokens"] <= 6000
    kept = 5 - context["dropped"]["materials"]
    assert 1 <= kept < 5
    system = llm.systems[-1]
    assert all(f"자료{i}-" in system for i in range(kept))
    assert all(f"자료{i}-" not in system for i in range(kept, 5))
