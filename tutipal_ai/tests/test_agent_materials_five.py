"""PT-86 35: Spring sends up to 5 reranked materials (1500 chars each, 5300 in total) to /v1/agent/chat.

The context budget (contract 6.3, BUDGET 3000) is unchanged: five short materials all reach the prompt, five long ones
are dropped lowest rank first until the turn fits, and meta.context reports how many.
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


async def test_spring_maximum_is_accepted_and_fitted_to_the_budget(llm):
    # Spring's packing cap: 5 items, 5300 chars in total (1060 each here)
    response = await post(student_body(materials=materials(5, 1060)))

    assert response.status_code == 200
    context = meta(response)["context"]
    assert context["budget"] == 3000
    assert context["estimatedInputTokens"] <= 3000
    kept = 5 - context["dropped"]["materials"]
    assert 1 <= kept < 5
    system = llm.systems[-1]
    # lowest rank (last) dropped first: the kept ones are the first `kept`
    assert all(f"자료{i}-" in system for i in range(kept))
    assert all(f"자료{i}-" not in system for i in range(kept, 5))
