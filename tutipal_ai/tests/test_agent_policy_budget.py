"""Contract 6.3: the policy part of the system prompt stays within its share of the budget.

fit_context never shortens the policy, so a longer persona or rule silently pushes conversation
and materials out. This test fails first instead, for every combination build_instructions can make.
"""
import itertools

import pytest

from app.services.agent.context import BUDGET, estimate_tokens
from app.services.agent.prompts import HINT_RULES, POLICY_BUDGET, build_instructions

# Longest topic the request model accepts (AgentChatRequest.topic max_length=30), all Hangul.
LONGEST_TOPIC = "가" * 30

COMBINATIONS = list(itertools.product(
    ("student", "personal"),
    (False, True),                                      # hide_answers
    ("concept", "answer_request", "answer_check", "code_debug"),
    (None, *HINT_RULES),                                # hint_level
    (False, True),                                      # stuck
    (False, True),                                      # variant_fallback
))
CASES = [
    (agent, topic, hide_answers, route, hint_level, stuck, variant_fallback)
    for agent, hide_answers, route, hint_level, stuck, variant_fallback in COMBINATIONS
    for topic in ((LONGEST_TOPIC, "자유 주제") if agent == "personal" else (LONGEST_TOPIC,))
]


def test_policy_budget_is_a_share_of_the_total_budget():
    assert 0 < POLICY_BUDGET < BUDGET


@pytest.mark.parametrize("agent,topic,hide_answers,route,hint_level,stuck,variant_fallback", CASES)
def test_policy_rules_fit_policy_budget(agent, topic, hide_answers, route, hint_level, stuck, variant_fallback):
    instructions = build_instructions(agent=agent, topic=topic, difficulty=5, hide_answers=hide_answers,
                                      route=route, hint_level=hint_level, stuck=stuck,
                                      variant_fallback=variant_fallback)

    assert estimate_tokens(instructions) <= POLICY_BUDGET


@pytest.mark.parametrize(("agent", "topic", "allows_free_topic"), [
    ("personal", "general", True),
    ("personal", "자유 주제", True),
    ("personal", "코딩", False),
    ("student", "자유 주제", False),
])
def test_free_topic_rule_applies_to_personal_general_chat(agent, topic, allows_free_topic):
    instructions = build_instructions(agent=agent, topic=topic, difficulty=3, hide_answers=False,
                                      route="concept", hint_level=None)
    assert ("개인 자유 주제에서는" in instructions) is allows_free_topic
