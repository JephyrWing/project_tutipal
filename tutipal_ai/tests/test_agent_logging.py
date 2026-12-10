"""App log lines reach stderr, and need_search turns can be counted per round without request text."""
import logging

import pytest

from agent_support import run, student_body
from app.core import logging_setup
from app.services.agent.search_gate import next_state

pytestmark = pytest.mark.anyio

SECRET_QUESTION = "PRIVATE-QUESTION-TEXT 반복문 뭐예요"


@pytest.fixture
def app_logger():
    logger = logging.getLogger(logging_setup.APP_LOGGER)
    saved_level, saved_handlers = logger.level, list(logger.handlers)
    yield logger
    logger.setLevel(saved_level)
    logger.handlers[:] = saved_handlers


def _search(search_round):
    # Rounds after 0 must carry the state Spring got from the previous need_search line (contract 7.3).
    state = None
    for index in range(search_round):
        state = next_state(state, f"이전 검색어 {index}")
    return {"round": search_round, "state": state}


def _ours(logger):
    return [h for h in logger.handlers if h.get_name() == logging_setup._HANDLER_NAME]


def test_main_turns_app_info_logging_on():
    import app.main  # noqa: F401  (configures at import)

    logger = logging.getLogger(logging_setup.APP_LOGGER)
    assert len(_ours(logger)) == 1
    assert logging.getLogger("app.services.agent.service").isEnabledFor(logging.INFO)


@pytest.mark.parametrize("raw,level", [(None, logging.INFO), ("", logging.INFO), (" warning ", logging.WARNING),
                                       ("debug", logging.DEBUG)])
def test_level_from_env_value(app_logger, raw, level):
    logging_setup.configure_app_logging(raw)
    assert app_logger.level == level


def test_invalid_level_falls_back_to_info(app_logger, caplog):
    with caplog.at_level(logging.WARNING, logger=logging_setup.APP_LOGGER):
        logging_setup.configure_app_logging("verbose")
    assert app_logger.level == logging.INFO
    assert "invalid APP_LOG_LEVEL" in caplog.text


def test_configure_is_idempotent_and_keeps_propagation(app_logger):
    logging_setup.configure_app_logging("INFO")
    logging_setup.configure_app_logging("INFO")
    assert len(_ours(app_logger)) == 1
    assert app_logger.propagate is True


@pytest.mark.parametrize("search_round", [0, 1])
async def test_need_search_turn_logs_round_without_text(monkeypatch, caplog, search_round):
    body = student_body(question=SECRET_QUESTION, materials=[], search=_search(search_round))
    with caplog.at_level(logging.INFO, logger="app.services.agent.service"):
        events, llm, _ = await run(body, monkeypatch)
    assert events[-1]["status"] == "need_search"
    assert not llm.calls
    decided = [r.getMessage() for r in caplog.records if r.getMessage().startswith("agent decided")]
    assert len(decided) == 1
    assert f"action=need_search round={search_round}" in decided[0]
    assert "PRIVATE-QUESTION-TEXT" not in caplog.text


async def test_answer_turn_logs_round_too(monkeypatch, caplog):
    with caplog.at_level(logging.INFO, logger="app.services.agent.service"):
        await run(student_body(search=_search(2)), monkeypatch)
    assert any("action=answer round=2" in r.getMessage() for r in caplog.records)
