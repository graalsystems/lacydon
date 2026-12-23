# SPDX-License-Identifier: Apache-2.0
"""Logs of the low-code engine: text (default) or JSON, with the trace_id of the request.

``LOG_FORMAT`` chooses the format:

- ``plain`` (default, local loop): ``logging.conf`` (or ``LOG_CONFIG``), unchanged;
- ``json``: one JSON line per event on standard output (Loki), with the
  ``trace_id`` of the current request. Standard library only.

The ``trace_id`` comes from the W3C ``traceparent`` header that graal-api sets on its
calls (``TraceparentPropagation``), otherwise from ``X-Request-Id``: the engine's line
links to the trace and the logs of the graal-api request that called it.
:class:`TraceContextMiddleware` puts it in a ``contextvar`` for the duration of the
request; :class:`TraceIdFilter` copies it onto each record.
"""

from __future__ import annotations

import contextvars
import json
import logging
import logging.config
import os
import re
from datetime import UTC, datetime
from typing import Any

from etl.config import LOG_CONFIG

#: Formats accepted by ``LOG_FORMAT``.
PLAIN = "plain"
JSON = "json"
FORMATS = (PLAIN, JSON)

_TRACE_ID: contextvars.ContextVar[str | None] = contextvars.ContextVar(
    "graal_trace_id", default=None
)

# version-traceid-parentid-flags (W3C Trace Context); an all-zero traceId is invalid.
_TRACEPARENT = re.compile(r"^[0-9a-f]{2}-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}$")
# Same form as what graal-api accepts for a request identifier.
_REQUEST_ID = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")


def log_format() -> str:
    """The format requested by ``LOG_FORMAT`` (empty = ``plain``); an unknown value is refused."""
    value = os.getenv("LOG_FORMAT", "").strip().lower() or PLAIN
    if value not in FORMATS:
        raise ValueError(
            f"LOG_FORMAT={value}: unknown log format (expected: {', '.join(FORMATS)})"
        )
    return value


def trace_id_from_headers(
    traceparent: str | None, request_id: str | None
) -> str | None:
    """The trace_id of a request: that of ``traceparent``, otherwise ``X-Request-Id`` if well formed."""
    if traceparent:
        match = _TRACEPARENT.match(traceparent.strip().lower())
        if match and set(match.group(1)) != {"0"}:
            return match.group(1)
    if request_id and _REQUEST_ID.match(request_id.strip()):
        return request_id.strip()
    return None


def current_trace_id() -> str | None:
    """The trace_id of the current request, or ``None`` outside a request."""
    return _TRACE_ID.get()


class TraceIdFilter(logging.Filter):
    """Copies the trace_id of the current request onto each record (``record.trace_id``)."""

    def filter(self, record: logging.LogRecord) -> bool:
        if getattr(record, "trace_id", None) is None:
            record.trace_id = current_trace_id()
        return True


class JsonFormatter(logging.Formatter):
    """One JSON line per record, with field names close to ECS (those of graal-api)."""

    def format(self, record: logging.LogRecord) -> str:
        document: dict[str, Any] = {
            "@timestamp": datetime.fromtimestamp(record.created, tz=UTC).isoformat(
                timespec="milliseconds"
            ),
            "log.level": record.levelname,
            "log.logger": record.name,
            "message": record.getMessage(),
            "service.name": "graal-lowcode",
            "process.thread.name": record.threadName,
        }
        trace_id = getattr(record, "trace_id", None) or current_trace_id()
        if trace_id:
            document["trace_id"] = trace_id
        if record.exc_info:
            document["error.type"] = (
                record.exc_info[0].__name__ if record.exc_info[0] else None
            )
            document["error.message"] = (
                str(record.exc_info[1]) if record.exc_info[1] else None
            )
            document["error.stack_trace"] = self.formatException(record.exc_info)
        return json.dumps(document, ensure_ascii=False, default=str)


def json_logging_config() -> dict[str, Any]:
    """The ``dictConfig`` configuration of the JSON format: same levels as ``logging.conf``."""
    return {
        "version": 1,
        "disable_existing_loggers": False,
        "filters": {"trace": {"()": "etl.log.TraceIdFilter"}},
        "formatters": {"json": {"()": "etl.log.JsonFormatter"}},
        "handlers": {
            "console": {
                "class": "logging.StreamHandler",
                "stream": "ext://sys.stdout",
                "formatter": "json",
                "filters": ["trace"],
            }
        },
        "root": {"level": "INFO", "handlers": ["console"]},
        "loggers": {"urllib3.connectionpool": {"level": "WARNING"}},
    }


def logging_config() -> dict[str, Any] | str:
    """What ``uvicorn.run(log_config=…)`` receives: the JSON dictionary, or the text format file."""
    return json_logging_config() if log_format() == JSON else LOG_CONFIG


def configure_logging() -> None:
    """Applies the format chosen by ``LOG_FORMAT`` to the current process."""
    config = logging_config()
    if isinstance(config, dict):
        logging.config.dictConfig(config)
    else:
        logging.config.fileConfig(fname=config, disable_existing_loggers=False)


class TraceContextMiddleware:
    """ASGI middleware: sets the request's trace_id (``traceparent`` / ``X-Request-Id``) while it is processed."""

    def __init__(self, app: Any) -> None:
        self.app = app

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        headers = {name.lower(): value for name, value in scope.get("headers", [])}
        traceparent = headers.get(b"traceparent")
        request_id = headers.get(b"x-request-id")
        token = _TRACE_ID.set(
            trace_id_from_headers(
                traceparent.decode("latin-1") if traceparent else None,
                request_id.decode("latin-1") if request_id else None,
            )
        )
        try:
            await self.app(scope, receive, send)
        finally:
            _TRACE_ID.reset(token)
