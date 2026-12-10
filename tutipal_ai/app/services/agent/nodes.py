"""Decision nodes for the agent graph. Testable without LangGraph (graph.py adds the tools interrupt).

The graph decides what to do; service.run_agent performs the action (variant tool, need_search line or the
single streamed answer). The graph state carries the question and the protected window only, never
memories, summary or material text: materials and the deadline come per run in config["configurable"].

Tool loop (contract 7.8): classify (rules) -> router (model route) -> agent (model: search or answer).
`search` goes to tools_node, which pauses the graph with interrupt() and hands the query to Spring through
need_search; Spring's next call resumes it with the new materials and the graph returns to agent.
Rules are the fallback of both model calls.
"""
import operator
import time
from typing import Annotated, Literal, TypedDict

from langchain_core.runnables import RunnableConfig

from app.models.agent import MAX_SEARCH_ROUND
from app.services.agent import action, router
from app.services.agent.classify import hint, route_and_stuck
from app.services.agent.search_gate import _same, build_query
from app.services.agent.tools import ANSWER_QUESTION, MATERIAL_SEARCH, QUESTION_VARIANT, ToolNotAllowed, require_tool

Action = Literal["answer", "variant", "error"]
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
    binding: str  # hash of the request fields a resumed thread must match (no text)
    # outputs
    route: str
    hint_level: int | None
    suggest_help: bool
    stuck: bool
    router: str  # "llm" | "rules_fallback" | "rules"
    router_ms: int
    search_by: str  # who made the last agent decision: "llm" | "rules_fallback" | "rules"
    action_ms: int
    next_step: str  # agent decision: "search" | "answer"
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


def _run(config: RunnableConfig | None) -> dict:
    return (config or {}).get("configurable", {})


def next_after_classify(state: AgentState) -> str:
    if state["variant_turn"]:
        return "variant"
    # Variant turns never call the model; answer turns are routed by it once, before the loop.
    if state.get("router_mode", "rules") == "llm":
        return "router"
    return "agent"


async def router_node(state: AgentState, config: RunnableConfig | None = None) -> dict:
    """The local model's route for the current question; the classify (rule) result when it cannot answer."""
    started = time.perf_counter()
    route, stuck, source = await router.route_question(
        state["agent"], state["question"], state["route"], state["stuck"], deadline_at=_run(config).get("deadline_at"))
    return {"route": route, "stuck": stuck, "router": source, "router_ms": int((time.perf_counter() - started) * 1000),
            "nodes": ["router"]}


def search_allowed(state: AgentState) -> bool:
    """Contract 3: material_search allowed, preferMaterials on, rounds left. Personal turns never qualify."""
    return (MATERIAL_SEARCH in state["allowed_tools"] and state["prefer_materials"]
            and state["search_round"] < MAX_SEARCH_ROUND and not state["variant_turn"])


def _fresh(query: str, state: AgentState) -> bool:
    """Spring already searched with the question, and an earlier query found nothing better (Round 1 P3)."""
    return not _same(query, state["question"]) and not any(_same(query, old) for old in state.get("previous_queries", []))


async def agent_node(state: AgentState, config: RunnableConfig | None = None) -> dict:
    """Search again or answer. The model decides when allowed; the rule (no materials -> search) is the fallback.

    A model query that repeats the question or an earlier query is replaced by the rule query; when no fresh
    query exists the agent answers with what it has.
    """
    run = _run(config)
    materials = run.get("materials", [])
    started = time.perf_counter()

    def step(next_step: str, query: str | None, source: str) -> dict:
        if next_step == "search" and query is None:
            next_step = "answer"
        return {"next_step": next_step, "query": query if next_step == "search" else None, "search_by": source,
                "action_ms": state.get("action_ms", 0) + int((time.perf_counter() - started) * 1000),
                "material_count": len(materials), "nodes": ["agent"]}

    if not search_allowed(state):
        # No model call; after the last allowed search the earlier decision-maker stays in meta.searchBy.
        return step("answer", None, state.get("search_by", "rules"))
    if state.get("router_mode", "rules") == "llm" and not router._cloud():
        content = action.action_input(topic=state["topic"], question=state["question"], materials=materials,
                                      previous_queries=state.get("previous_queries", []))
        decided = await action.model_action(content, deadline_at=run.get("deadline_at"))
        if decided is not None:
            next_step, query = decided
            if next_step == "search" and not _fresh(query, state):
                query = _search_query(state)
            return step(next_step, query, "llm")
        source = "rules_fallback"
    else:
        source = "rules"
    return step("search" if not materials else "answer", _search_query(state) if not materials else None, source)


def next_after_agent(state: AgentState) -> str:
    return "tools" if state["next_step"] == "search" else next_after_router(state)


def tools_denied(state: AgentState) -> dict | None:
    """Re-check material_search before pausing (contract 7.3); a miss ends the run with tool_not_allowed."""
    try:
        require_tool(state["allowed_tools"], MATERIAL_SEARCH)
    except ToolNotAllowed:
        return {"nodes": ["tools"], "action": "error", "error": TOOL_NOT_ALLOWED}
    return None


def tools_resumed(state: AgentState, resumed: object) -> dict:
    """State after Spring's search: one more round, the query remembered, the new material count."""
    count = resumed.get("material_count", 0) if isinstance(resumed, dict) else 0
    return {"nodes": ["tools"], "search_round": state["search_round"] + 1,
            "previous_queries": [*state.get("previous_queries", []), state["query"]],
            "material_count": count, "query": None}


def next_after_tools(state: AgentState) -> str:
    return "end" if state.get("action") == "error" else "agent"


def next_after_router(state: AgentState) -> str:
    return "hint" if state["agent"] == "student" else "compose"


def variant_node(state: AgentState) -> dict:
    return _guarded("variant", QUESTION_VARIANT, state, "variant")


def hint_values(state: AgentState) -> dict:
    """Student step hint from the classify result and the protected window (AC-2, AC-4, AC-22)."""
    step = hint(state["route"], state["stuck"], state["window"])
    return {"hint_level": step.hint_level, "suggest_help": step.suggest_help}


def hint_node(state: AgentState) -> dict:
    # Only student answer turns come here (next_after_classify); personal keeps hint_level=None, suggest_help=False.
    return {**hint_values(state), "nodes": ["hint"]}


def compose_node(state: AgentState) -> dict:
    return _guarded("compose", ANSWER_QUESTION, state, "answer")
