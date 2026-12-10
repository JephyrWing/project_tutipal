"""The one shared agent graph (PT-85 D1). The only module that imports the LangGraph graph API.

    START -> classify -> variant -> END
                      -> router -> agent <-> tools      (the tool loop, at most 2 searches)
                                   agent -> hint -> compose -> END   (personal: agent -> compose)

tools pauses the graph with interrupt() while Spring searches (contract 7.8). The paused thread lives in an
in-process checkpointer for at most THREAD_TTL_SECONDS (single uvicorn worker on the AI node); search.state
carries only its random id. A thread that is gone (restart, expiry, other process) is not an error: the
service runs the graph again from START with the round and earlier queries from search.state.
"""
import asyncio
import uuid
from functools import lru_cache

from langgraph.checkpoint.memory import InMemorySaver
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, interrupt

from app.services.agent.nodes import (
    AgentState,
    agent_node,
    classify_node,
    compose_node,
    hint_node,
    next_after_agent,
    next_after_classify,
    next_after_tools,
    router_node,
    tools_denied,
    tools_resumed,
    variant_node,
)

# Longer than Spring's re-search plus a full first-delta deadline; abandoned pauses are dropped after it.
THREAD_TTL_SECONDS = 600.0
MAX_PAUSED_THREADS = 256
# While anything is stored, a sweep runs this often: expired pauses and orphan checkpoints (written late by a
# cancelled run) live at most THREAD_TTL_SECONDS + SWEEP_SECONDS, with or without new requests.
SWEEP_SECONDS = 30.0

SAVER = InMemorySaver()
_paused: dict[str, float] = {}  # thread id -> event-loop time it paused, oldest first
_running: set[str] = set()  # threads of runs in progress
_sweeper: tuple[asyncio.AbstractEventLoop, asyncio.TimerHandle] | None = None


def tools_node(state: AgentState) -> dict:
    """material_search runs in Spring: pause here, hand Spring the query (need_search), resume with its results.

    Nothing before interrupt() has side effects, because a resumed node runs again from the top.
    """
    denied = tools_denied(state)
    if denied is not None:
        return denied
    return tools_resumed(state, interrupt({"query": state["query"]}))


def build_graph(checkpointer=None):
    graph = StateGraph(AgentState)
    graph.add_node("classify", classify_node)
    graph.add_node("variant", variant_node)
    graph.add_node("router", router_node)
    graph.add_node("agent", agent_node)
    graph.add_node("tools", tools_node)
    graph.add_node("hint", hint_node)
    graph.add_node("compose", compose_node)
    graph.add_edge(START, "classify")
    graph.add_conditional_edges("classify", next_after_classify, ["variant", "router", "agent"])
    graph.add_edge("router", "agent")
    graph.add_conditional_edges("agent", next_after_agent, ["tools", "hint", "compose"])
    graph.add_conditional_edges("tools", next_after_tools, {"agent": "agent", "end": END})
    graph.add_edge("hint", "compose")
    graph.add_edge("variant", END)
    graph.add_edge("compose", END)
    return graph.compile(checkpointer=checkpointer)


@lru_cache(maxsize=1)
def shared_graph():
    """Compiled once per process with the shared checkpointer; per-turn state lives in its threads."""
    return build_graph(SAVER)


def new_thread() -> str:
    return uuid.uuid4().hex


def forget(thread: str) -> None:
    """Drop a thread's checkpoints (sync, so it also runs while the caller is being cancelled)."""
    _paused.pop(thread, None)
    _running.discard(thread)
    SAVER.delete_thread(thread)


def _schedule_sweep() -> None:
    """One pending sweep per event loop, only while something is stored."""
    global _sweeper
    loop = asyncio.get_running_loop()
    if _sweeper is not None and _sweeper[0] is loop and not _sweeper[1].cancelled():
        return
    _sweeper = (loop, loop.call_later(SWEEP_SECONDS, _sweep))


def _sweep() -> None:
    global _sweeper
    _sweeper = None
    _prune(asyncio.get_running_loop().time())
    if _paused or SAVER.storage:
        _schedule_sweep()


def _prune(now: float) -> None:
    for thread, at in list(_paused.items()):
        if now - at > THREAD_TTL_SECONDS or len(_paused) > MAX_PAUSED_THREADS:
            forget(thread)
    # A cancelled run can still write a checkpoint after its thread was deleted: sweep orphans.
    for thread in list(SAVER.storage):
        if thread not in _paused and thread not in _running:
            SAVER.delete_thread(thread)


def paused_count() -> int:
    return len(_paused)


async def claim_paused(thread: str) -> dict | None:
    """Take a thread paused in tools for this request and return its state, or None (unknown, expired, taken).

    The claim is atomic (no await before it): of two requests with the same search.state only the first gets
    the thread; the other runs from START. A claimed thread must be resumed with run_turn or forgotten.
    """
    paused_at = _paused.get(thread)
    if paused_at is None:
        return None
    if asyncio.get_running_loop().time() - paused_at > THREAD_TTL_SECONDS:
        forget(thread)
        return None
    del _paused[thread]
    _running.add(thread)
    try:
        snapshot = await shared_graph().aget_state({"configurable": {"thread_id": thread}})
    except BaseException:
        forget(thread)
        _schedule_sweep()
        raise
    if snapshot.next != ("tools",):
        forget(thread)
        return None
    return dict(snapshot.values)


async def run_turn(thread: str, *, state: dict | None, materials: list[dict], deadline_at: float | None,
                   resume: dict | None = None) -> tuple[dict, str | None]:
    """Run (state) or resume (resume) the graph on `thread`. Returns (values, query); query when paused in tools.

    A finished or failed run deletes the thread; a paused one is kept for the next call.
    """
    _paused.pop(thread, None)
    _running.add(thread)  # in flight: never pruned meanwhile
    _prune(asyncio.get_running_loop().time())
    config = {"configurable": {"thread_id": thread, "materials": materials, "deadline_at": deadline_at}}
    try:
        out = await shared_graph().ainvoke(Command(resume=resume) if resume is not None else state, config)
    except BaseException:
        forget(thread)
        _schedule_sweep()  # a cancelled run may still write a checkpoint after this
        raise
    finally:
        _running.discard(thread)
    interrupts = out.get("__interrupt__")
    if not interrupts:
        forget(thread)
        return out, None
    now = asyncio.get_running_loop().time()
    _paused[thread] = now
    _prune(now)
    _schedule_sweep()
    return out, interrupts[0].value["query"]
