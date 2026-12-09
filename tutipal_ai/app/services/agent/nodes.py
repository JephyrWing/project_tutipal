"""Decision nodes (dict -> dict) for the agent graph. Testable without LangGraph.

The graph only decides what to do; service.run_agent performs the action (variant tool,
need_search line or the single streamed answer). The graph state carries the question and
the protected window only, never memories, summary or material text.

classify_node is rule based. On answer turns router_node then asks the local model for the route of the
current question (contract 7.8), keeping the rule result as the fallback. The other nodes make no model call.
"""
import operator
import time
from typing import Annotated, Literal, TypedDict

from app.services.agent import router
from app.services.agent.classify import hint, route_and_stuck
from app.services.agent.search_gate import build_query, need_search
from app.services.agent.tools import ANSWER_QUESTION, MATERIAL_SEARCH, QUESTION_VARIANT, ToolNotAllowed, require_tool

Action = Literal["answer", "variant", "need_search", "error"]
TOOL_NOT_ALLOWED = "tool_not_allowed"


class AgentState(TypedDict, total=False):
    # inputs
    agent: str
    question: str
    window: list[dict]
    topic: str
    allowed_tools: list[str]
    variant_turn: bool
    search_round: int
    material_count: int
    prefer_materials: bool
    previous_queries: list[str]  # earlier need_search queries from search.state (no material text)
    router_mode: str  # "llm" or "rules" (AGENT_ROUTER)
    deadline_at: float | None  # event-loop time of the first-delta deadline (a number, no text)
    # outputs
    route: str
    hint_level: int | None
    suggest_help: bool
    stuck: bool
    router: str  # "llm" | "rules_fallback" | "rules"
    router_ms: int
    action: Action
    error: str | None
    query: str | None
    nodes: Annotated[list[str], operator.add]


def _guarded(node: str, tool: str, state: AgentState, action: Action) -> dict:
    """Re-check the tool right before the node acts (contract 7.3); a miss ends the run with tool_not_allowed."""
    try:
        require_tool(state["allowed_tools"], tool)
    except ToolNotAllowed:
        return {"nodes": [node], "action": "error", "error": TOOL_NOT_ALLOWED}
    return {"nodes": [node], "action": action}


def classify_node(state: AgentState) -> dict:
    """Route of the current question and whether a student turn is stuck. hint_level and suggest_help
    keep their input defaults (None, False) unless the turn goes through hint_node."""
    route, stuck = route_and_stuck(state["agent"], state["question"])
    return {"route": route, "stuck": stuck, "nodes": ["classify"]}


def _search_query(state: AgentState) -> str | None:
    previous_user = next((m["content"] for m in reversed(state["window"]) if m["role"] == "user"), None)
    return build_query(state["question"], state["topic"], state["search_round"], previous_user=previous_user,
                       previous_queries=state.get("previous_queries", []))


def next_after_classify(state: AgentState) -> str:
    if state["variant_turn"]:
        return "variant"
    # A query that would only repeat an earlier search cannot find anything new: answer instead (Round 1 P3).
    if need_search(allowed_tools=state["allowed_tools"], search_round=state["search_round"],
                   material_count=state["material_count"], prefer_materials=state["prefer_materials"],
                   variant_turn=state["variant_turn"]) and _search_query(state) is not None:
        return "search"
    # Only answer turns are routed by the model; variant and need_search turns never call it.
    if state.get("router_mode", "rules") == "llm":
        return "router"
    return next_after_router(state)


async def router_node(state: AgentState) -> dict:
    """The local model's route for the current question; the classify (rule) result when it cannot answer."""
    started = time.perf_counter()
    route, stuck, source = await router.route_question(
        state["agent"], state["question"], state["route"], state["stuck"], deadline_at=state.get("deadline_at"))
    return {"route": route, "stuck": stuck, "router": source, "router_ms": int((time.perf_counter() - started) * 1000),
            "nodes": ["router"]}


def next_after_router(state: AgentState) -> str:
    return "hint" if state["agent"] == "student" else "compose"


def variant_node(state: AgentState) -> dict:
    return _guarded("variant", QUESTION_VARIANT, state, "variant")


def search_node(state: AgentState) -> dict:
    result = _guarded("search", MATERIAL_SEARCH, state, "need_search")
    if result["action"] == "need_search":
        result["query"] = _search_query(state)
    return result


def hint_values(state: AgentState) -> dict:
    """Student step hint from the classify result and the protected window (AC-2, AC-4, AC-22)."""
    step = hint(state["route"], state["stuck"], state["window"])
    return {"hint_level": step.hint_level, "suggest_help": step.suggest_help}


def hint_node(state: AgentState) -> dict:
    # Only student answer turns come here (next_after_classify); personal keeps hint_level=None, suggest_help=False.
    return {**hint_values(state), "nodes": ["hint"]}


def compose_node(state: AgentState) -> dict:
    return _guarded("compose", ANSWER_QUESTION, state, "answer")
