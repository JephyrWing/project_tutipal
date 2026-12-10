"""Run one agent turn and stream NDJSON lines (contract 7.5-7.8).

The graph decides (contract 7.8): rules, then on answer turns the local router (route) and the agent loop
(search or answer). A search pauses the graph in its tools node; this module sends need_search with the
thread id in search.state, and Spring's next call resumes that thread with the new materials. This module
then performs the decision: the PT-84 variant tool, a need_search line, or the single answer call through
the existing stream_chat, so cancellation and provider fallback stay exactly as in /v1/chat.

`stream_chat` and `generate_question_variant` are module globals looked up at call time so
tests can replace them. Logs carry node names, counts and outcomes only, never request text.
"""
import asyncio
import hashlib
import json
import logging
import math
import os
import time
from collections.abc import AsyncIterator
from contextlib import aclosing
from typing import Any

from app.models.agent import AgentChatRequest
from app.models.inference import ChatRequest, Message
from app.models.question_variant import VariantFailure, VariantResult
from app.services.agent import prompts
from app.services.agent.classify import PROTECTED_WINDOW
from app.services.agent.context import BUDGET, FittedContext, fit_context, shorten
from app.services.agent.graph import claim_paused, forget, new_thread, run_turn
from app.services.agent.nodes import hint_values
from app.services.agent.router import router_mode
from app.services.agent.search_gate import next_state, previous_queries, state_thread
from app.services.agent.tools import ANSWER_QUESTION, ToolNotAllowed, require_tool
from app.services.inference_service import stream_chat
from app.services.question_variant_service import generate_question_variant

log = logging.getLogger(__name__)

PING_INTERVAL_SECONDS = 10
FALLBACK_MIN_REMAINING_SECONDS = 30
DEFAULT_DEADLINE_SECONDS = 120.0
# asyncio runs a timer up to the monotonic clock resolution early (about 15.6 ms on Windows). The router and agent
# decision timeouts are clipped to the same deadline, so they may wake first and fall back to rules a few ms before
# it. Inside this slack the deadline counts as reached, so the answer's first-delta wait ends such a run in
# agent_timeout before the answer call is sent. need_search needs no answer time and is not affected.
DEADLINE_SLACK_SECONDS = time.get_clock_info("monotonic").resolution
# Share of the policy part for the original quiz text in a variant fallback answer (Round 1 P10).
ORIGINAL_QUESTION_LIMIT = 200
# Failure reasons that never get the general-answer fallback (D3).
NO_FALLBACK_REASONS = {"model_unavailable", "invalid_original"}

_PING = json.dumps({"ping": True}) + "\n"
_END = object()
# Strong references so cancelled helper tasks are not garbage collected before they finish cleaning up.
_background: set[asyncio.Task] = set()


class _DeadlineReached(Exception):
    pass


class _ProducerFailed(Exception):
    def __init__(self, error: BaseException) -> None:
        super().__init__(type(error).__name__)
        self.error = error


def deadline_seconds() -> float:
    """AGENT_DEADLINE_SECONDS (decimals allowed) limits everything before the first delta. Default 120."""
    raw = os.getenv("AGENT_DEADLINE_SECONDS", "").strip()
    if not raw:
        return DEFAULT_DEADLINE_SECONDS
    try:
        value = float(raw)
    except ValueError:
        value = math.nan
    if not math.isfinite(value) or value <= 0:
        log.warning("invalid AGENT_DEADLINE_SECONDS, using %s", DEFAULT_DEADLINE_SECONDS)
        return DEFAULT_DEADLINE_SECONDS
    return value


def _line(payload: dict[str, Any]) -> str:
    return json.dumps(payload, ensure_ascii=False) + "\n"


def _now() -> float:
    return asyncio.get_running_loop().time()


def _out_of_time(deadline: float) -> bool:
    return deadline - _now() <= DEADLINE_SLACK_SECONDS


async def _tick(waitable: asyncio.Future, deadline: float) -> bool:
    """Wait until `waitable` is done (True) or a ping is due (False). Raises _DeadlineReached past the deadline."""
    if _out_of_time(deadline):
        raise _DeadlineReached
    done, _ = await asyncio.wait({waitable}, timeout=min(PING_INTERVAL_SECONDS, deadline - _now()))
    if done:
        return True
    if _out_of_time(deadline):
        raise _DeadlineReached
    return False


async def _stop(task: asyncio.Task | None) -> None:
    """Cancel a helper task and wait for its cleanup unless this coroutine is itself being cancelled."""
    if task is None or task.done():
        return
    task.cancel()
    _background.add(task)
    task.add_done_callback(_background.discard)
    await asyncio.gather(task, return_exceptions=True)


def _binding(request: AgentChatRequest) -> str:
    """Fields a resumed thread must share with this request, hashed: everything the graph state was built from
    (the protected window included, since hint_node reads it from the checkpoint)."""
    window = [m.model_dump() for m in request.context.messages[-PROTECTED_WINDOW:]]
    key = json.dumps([request.agent, request.context.scope.model_dump(mode="json"), request.question, window,
                      list(request.allowedTools), request.policy.topic, request.policy.preferMaterials],
                     ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(key.encode("utf-8")).hexdigest()


def _initial_state(request: AgentChatRequest, binding: str = "") -> dict:
    window = [m.model_dump() for m in request.context.messages[-PROTECTED_WINDOW:]]
    return {
        "agent": request.agent,
        "question": request.question,
        "window": window,
        "topic": request.policy.topic,
        "allowed_tools": list(request.allowedTools),
        "variant_turn": request.variantSource is not None,
        "search_round": request.search.round,
        "material_count": len(request.materials),
        "prefer_materials": request.policy.preferMaterials,
        "previous_queries": previous_queries(request.search.state),
        # No step hint unless the turn passes hint_node (student answer turns only): personal stays null/false.
        "hint_level": None,
        "suggest_help": False,
        "router_mode": router_mode(),
        "binding": binding,
        # Not routed by the model unless the turn passes router_node (answer turns only).
        "router": "rules",
        "router_ms": 0,
        # Not decided by the model unless the turn passes agent_node with search allowed.
        "search_by": "rules",
        "action_ms": 0,
        "nodes": [],
    }


def _empty_context() -> dict:
    return {"estimatedInputTokens": 0, "budget": BUDGET,
            "dropped": {"messages": 0, "memories": 0, "materials": 0, "screenSummary": 0}, "truncated": []}


class _Turn:
    """Per-request bookkeeping for the final meta line and the one log line."""

    def __init__(self, request: AgentChatRequest, decided: dict) -> None:
        self.request = request
        self.nodes = list(decided["nodes"])
        self.route = decided["route"]
        self.hint_level = decided["hint_level"]
        self.suggest_help = decided["suggest_help"]
        self.router = decided.get("router", "rules")
        self.search_by = decided.get("search_by", "rules")
        self.resumed = False
        self.llm_calls = 0
        self.variant: str | None = None
        self.retryable = False
        self.context = _empty_context()
        self.used_memory_ids: list[str] = []
        self.used_summary_id: str | None = None
        self.material_ids: list[str] = []
        self.failed = False
        self.answered = False

    def use_context(self, fitted: FittedContext) -> None:
        self.context = {"estimatedInputTokens": fitted.estimated_input_tokens, "budget": BUDGET,
                        "dropped": dict(fitted.dropped), "truncated": list(fitted.truncated)}
        self.used_memory_ids = [str(m["id"]) for m in fitted.memories]
        self.used_summary_id = str(fitted.summary["id"]) if fitted.summary else None

    def meta(self) -> str:
        return _line({"meta": {
            "agent": self.request.agent,
            "route": self.route,
            "nodes": [*self.nodes, "respond"],
            "llmCalls": self.llm_calls,
            "hintLevel": self.hint_level,
            "suggestHelp": self.suggest_help,
            "router": self.router,
            "searchBy": self.search_by,
            "resumed": self.resumed,
            "searchRound": self.request.search.round,
            "variant": self.variant,
            "retryable": self.retryable,
            "context": self.context,
            "usedMemoryIds": self.used_memory_ids,
            "usedSummaryId": self.used_summary_id,
        }})


async def _decide(request: AgentChatRequest, deadline: float) -> tuple[dict, str | None, str, bool]:
    """(graph values, need_search query or None, thread id, resumed). Resumes the paused thread named by
    search.state when it still matches this request; otherwise runs the graph from START."""
    materials = [m.model_dump() for m in request.materials]
    binding = _binding(request)
    thread = state_thread(request.search.state)
    if thread is not None and request.search.round > 0:
        values = await claim_paused(thread)
        if (values is not None and values.get("binding") == binding
                and values.get("search_round") == request.search.round - 1):
            out, query = await run_turn(thread, state=None, materials=materials, deadline_at=deadline,
                                        resume={"material_count": len(materials)})
            return out, query, thread, True
        if values is not None:
            forget(thread)
        log.info("agent thread restart round=%d", request.search.round)
    thread = new_thread()
    out, query = await run_turn(thread, state=_initial_state(request, binding), materials=materials,
                                deadline_at=deadline)
    return out, query, thread, False


async def run_agent(request: AgentChatRequest) -> AsyncIterator[str]:
    started = _now()
    deadline = started + deadline_seconds()
    # The model decisions (router, agent loop) run before any output: ping meanwhile and keep the deadline.
    task = asyncio.create_task(_decide(request, deadline))
    try:
        while not await _tick(task, deadline):
            yield _PING
        decided, query, thread, resumed = task.result()
    except _DeadlineReached:
        await _stop(task)
        log.warning("agent decision deadline reached")
        yield _line({"error": "agent_timeout"})
        return
    finally:
        if not task.done():
            task.cancel()
            _background.add(task)
            task.add_done_callback(_background.discard)
    turn = _Turn(request, decided)
    turn.resumed = resumed
    outcome = "error"
    try:
        # round = request search.round, so need_search turns can be counted per round (no question or query text).
        log.info("agent decided agent=%s nodes=%s route=%s hint=%s help=%s action=%s round=%d router=%s routerMs=%d "
                 "searchBy=%s actionMs=%d resumed=%s",
                 request.agent, ",".join(turn.nodes), turn.route, turn.hint_level, turn.suggest_help,
                 "need_search" if query is not None else decided["action"], request.search.round, turn.router,
                 decided.get("router_ms", 0), turn.search_by, decided.get("action_ms", 0), resumed)
        if query is not None:
            state = next_state(request.search.state, query, thread)
            outcome = "need_search"
            yield _line({"status": "need_search", "query": query, "state": state})
            return
        if decided["action"] == "error":
            yield _line({"error": decided["error"]})
            return

        variant_fallback = False
        if decided["action"] == "variant":
            turn.route, turn.hint_level, turn.suggest_help = "variant", None, False
            result: VariantResult | None = None
            async with aclosing(_run_variant(request, deadline)) as lines:
                async for line in lines:
                    if isinstance(line, str):
                        yield line
                    else:
                        result = line
            if result is None:
                raise RuntimeError("variant tool produced no result")
            yield _line({"variant": result.model_dump(mode="json", exclude_none=True)})
            turn.variant = result.status
            if result.status == "ok":
                outcome = "variant_ok"
                yield turn.meta()
                return
            reasons = set(result.failure_reasons)
            turn.retryable = "invalid_original" not in reasons
            if reasons & NO_FALLBACK_REASONS or deadline - _now() < FALLBACK_MIN_REMAINING_SECONDS:
                # Spring sends the fixed notice; no LLM call (D3).
                outcome = "variant_failed"
                yield turn.meta()
                return
            try:
                require_tool(request.allowedTools, ANSWER_QUESTION)
            except ToolNotAllowed:
                yield _line({"error": "tool_not_allowed"})
                return
            turn.nodes.append("compose")
            # The fallback answer skipped hint_node, but a student answer still carries its step hint (7.5).
            turn.hint_level = hint_values(decided)["hint_level"] if request.agent == "student" else None
            variant_fallback = True

        async with aclosing(_answer(request, turn, decided, deadline, variant_fallback)) as lines:
            async for line in lines:
                yield line
        if turn.failed:
            return
        # An empty fallback answer after a failed variant ends like the fixed-notice path (contract 7.6).
        outcome = "answered" if turn.answered else "variant_failed"
        yield turn.meta()
    finally:
        log.info("agent finished agent=%s nodes=%s outcome=%s llmCalls=%d variant=%s elapsedMs=%d",
                 request.agent, ",".join(turn.nodes), outcome, turn.llm_calls, turn.variant,
                 int((_now() - started) * 1000))


async def _run_variant(request: AgentChatRequest, deadline: float) -> AsyncIterator[str | VariantResult]:
    """Run the PT-84 tool inside the remaining deadline, pinging meanwhile. Out of time -> model_unavailable."""
    source = request.variantSource.model_dump(exclude_none=True)
    task = asyncio.create_task(generate_question_variant(source))
    try:
        try:
            while not await _tick(task, deadline):
                yield _PING
            result = task.result()
        except _DeadlineReached:
            await _stop(task)
            log.warning("agent variant out of time")
            result = VariantFailure(attempts=1, failure_reasons=["model_unavailable"])
        except Exception as error:  # the tool must not break the stream; report it as unavailable
            log.warning("agent variant failed: %s", type(error).__name__)
            result = VariantFailure(attempts=1, failure_reasons=["model_unavailable"])
        log.info("agent variant status=%s attempts=%d", result.status, result.attempts)
        yield result
    finally:
        if not task.done():
            task.cancel()
            _background.add(task)
            task.add_done_callback(_background.discard)


def _chat_request(request: AgentChatRequest, turn: _Turn, decided: dict,
                  variant_fallback: bool) -> ChatRequest:
    policy = request.policy
    original = None
    if variant_fallback and request.variantSource is not None:
        source = request.variantSource.model_dump(exclude_none=True)
        original = shorten(prompts.original_question_text(source), ORIGINAL_QUESTION_LIMIT)[0]
    instructions = prompts.build_instructions(
        agent=request.agent, topic=policy.topic, difficulty=policy.difficulty, hide_answers=policy.hideAnswers,
        route=decided["route"], hint_level=turn.hint_level, stuck=decided["stuck"], variant_fallback=variant_fallback,
        original_question=original,
    )
    context = request.context
    fitted = fit_context(
        system=instructions,
        question=request.question,
        messages=[m.model_dump() for m in context.messages],
        summary=context.summary.model_dump() if context.summary else None,
        memories=[m.model_dump() for m in context.memories],
        materials=[m.model_dump() for m in request.materials],
        screen_summary=context.screenSummary,
    )
    turn.use_context(fitted)
    turn.material_ids = [str(m["id"]) for m in fitted.materials]
    messages = [Message(role=m["role"], content=m["content"]) for m in fitted.messages]
    messages.append(Message(role="user", content=fitted.question))
    return ChatRequest(system=fitted.render_system(instructions), messages=messages)


async def _pump(lines: AsyncIterator[str], queue: asyncio.Queue) -> None:
    """Drain stream_chat in one task so its timeouts and HTTP stream stay bound to a single task."""
    try:
        async for line in lines:
            await queue.put(line)
    except Exception as error:
        await queue.put(_ProducerFailed(error))
        return
    finally:
        await lines.aclose()
    await queue.put(_END)


async def _answer(request: AgentChatRequest, turn: _Turn, decided: dict, deadline: float,
                  variant_fallback: bool) -> AsyncIterator[str]:
    """The one answer LLM call. The deadline applies until the first delta only (contract 7.8)."""
    chat = _chat_request(request, turn, decided, variant_fallback)
    queue: asyncio.Queue = asyncio.Queue(maxsize=16)
    producer = asyncio.create_task(_pump(stream_chat(chat), queue))
    turn.llm_calls = 1
    first = True
    get: asyncio.Future | None = None
    try:
        while True:
            if first:
                get = asyncio.ensure_future(queue.get())
                try:
                    while not await _tick(get, deadline):
                        yield _PING
                except _DeadlineReached:
                    log.warning("agent first delta deadline reached")
                    await _stop(producer)
                    turn.failed = True
                    yield _line({"error": "agent_timeout"})
                    return
                item = await get
                get = None
            else:
                # After the first delta there is no deadline or ping: await the queue directly (Round 1 P13).
                item = await queue.get()
            if item is _END:
                if first and not variant_fallback:
                    # The model ended without any text: report it instead of a successful empty answer (7.5).
                    log.warning("agent answer stream ended without text")
                    turn.failed = True
                    yield _line({"error": "llm_unavailable"})
                elif first:
                    # Variant line already sent: end with meta and no delta so Spring sends the fixed notice (7.6).
                    log.warning("agent fallback answer ended without text")
                return
            if isinstance(item, _ProducerFailed):
                raise item.error
            if first:
                payload = json.loads(item)
                if "delta" in payload and not payload["delta"]:
                    continue  # an empty piece is not output; start waits for real text
                if "delta" in payload:
                    first = False
                    turn.answered = True
                    yield _line({"start": {"materialIds": turn.material_ids}})
                failed = "error" in payload
            else:
                # Inside a JSON string every quote is escaped, so an unescaped "error" token is a key or a value
                # equal to "error"; only such a line is parsed to tell which (no json.loads per delta).
                failed = '"error"' in item and "error" in json.loads(item)
            yield item
            if failed:
                turn.failed = True
                return
    finally:
        if get is not None and not get.done():
            get.cancel()
        if not producer.done():
            producer.cancel()
            _background.add(producer)
            producer.add_done_callback(_background.discard)
