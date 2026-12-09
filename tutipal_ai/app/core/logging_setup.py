"""Send the app's own log lines (loggers under `app`) to stderr next to uvicorn's.

`uvicorn app.main:app` configures only uvicorn's loggers, so without this every `app.*` INFO line
(agent route/outcome/round, rerank/tokenize counts) was dropped and production turns could not be
traced (docs/PT-85_CLASSIFY_EVAL.md 6). These lines carry names, counts and outcomes only, never
request text (contract 7.8).

APP_LOG_LEVEL: DEBUG / INFO / WARNING / ERROR / CRITICAL (case-insensitive), default INFO.
"""
import logging
import sys

APP_LOGGER = "app"
LEVEL_ENV = "APP_LOG_LEVEL"
DEFAULT_LEVEL = logging.INFO
LEVELS = {"DEBUG": logging.DEBUG, "INFO": logging.INFO, "WARNING": logging.WARNING,
          "ERROR": logging.ERROR, "CRITICAL": logging.CRITICAL}
FORMAT = "%(levelname)s:     %(name)s %(message)s"
_HANDLER_NAME = "tutipal-app-stderr"


def _level(raw: str | None) -> tuple[int, bool]:
    value = (raw or "").strip().upper()
    if not value:
        return DEFAULT_LEVEL, True
    if value in LEVELS:
        return LEVELS[value], True
    return DEFAULT_LEVEL, False


def configure_app_logging(raw_level: str | None) -> logging.Logger:
    """Idempotent: one stderr handler on the `app` logger. Propagation stays on (pytest caplog keeps working).

    `uvicorn app.main:app` leaves the root logger without handlers, so each line is written once. A log
    config that also gives the root logger a handler would print app lines twice; count with one source.
    """
    logger = logging.getLogger(APP_LOGGER)
    level, valid = _level(raw_level)
    logger.setLevel(level)
    if not any(handler.get_name() == _HANDLER_NAME for handler in logger.handlers):
        handler = logging.StreamHandler(sys.stderr)
        handler.set_name(_HANDLER_NAME)
        handler.setFormatter(logging.Formatter(FORMAT))
        logger.addHandler(handler)
    if not valid:
        logger.warning("invalid %s, using INFO", LEVEL_ENV)
    return logger
