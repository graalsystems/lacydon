# SPDX-License-Identifier: Apache-2.0
"""Journaux du moteur low-code : texte (défaut) ou JSON, avec le trace_id de la requête.

``LOG_FORMAT`` choisit le format :

- ``plain`` (défaut, boucle locale) : ``logging.conf`` (ou ``LOG_CONFIG``), inchangé ;
- ``json`` : une ligne JSON par événement sur la sortie standard (Loki), avec le
  ``trace_id`` de la requête en cours. Bibliothèque standard seule.

Le ``trace_id`` vient de l'en-tête W3C ``traceparent`` que graal-api pose sur ses
appels (``TraceparentPropagation``), sinon de ``X-Request-Id`` : la ligne du moteur
se relie à la trace et aux journaux de la requête de graal-api qui l'a appelé.
:class:`TraceContextMiddleware` le pose dans une ``contextvar`` le temps de la
requête ; :class:`TraceIdFilter` le recopie sur chaque enregistrement.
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

#: Formats acceptés par ``LOG_FORMAT``.
PLAIN = "plain"
JSON = "json"
FORMATS = (PLAIN, JSON)

_TRACE_ID: contextvars.ContextVar[str | None] = contextvars.ContextVar(
    "graal_trace_id", default=None
)

# version-traceid-parentid-flags (W3C Trace Context) ; un traceId de zéros est invalide.
_TRACEPARENT = re.compile(r"^[0-9a-f]{2}-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}$")
# Même forme que ce qu'accepte graal-api pour un identifiant de requête.
_REQUEST_ID = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")


def log_format() -> str:
    """Le format demandé par ``LOG_FORMAT`` (vide = ``plain``) ; une valeur inconnue est refusée."""
    value = os.getenv("LOG_FORMAT", "").strip().lower() or PLAIN
    if value not in FORMATS:
        raise ValueError(
            f"LOG_FORMAT={value} : format de journal inconnu (attendu : {', '.join(FORMATS)})"
        )
    return value


def trace_id_from_headers(
    traceparent: str | None, request_id: str | None
) -> str | None:
    """Le trace_id d'une requête : celui de ``traceparent``, sinon ``X-Request-Id`` s'il est bien formé."""
    if traceparent:
        match = _TRACEPARENT.match(traceparent.strip().lower())
        if match and set(match.group(1)) != {"0"}:
            return match.group(1)
    if request_id and _REQUEST_ID.match(request_id.strip()):
        return request_id.strip()
    return None


def current_trace_id() -> str | None:
    """Le trace_id de la requête en cours, ou ``None`` hors requête."""
    return _TRACE_ID.get()


class TraceIdFilter(logging.Filter):
    """Recopie le trace_id de la requête en cours sur chaque enregistrement (``record.trace_id``)."""

    def filter(self, record: logging.LogRecord) -> bool:
        if getattr(record, "trace_id", None) is None:
            record.trace_id = current_trace_id()
        return True


class JsonFormatter(logging.Formatter):
    """Une ligne JSON par enregistrement, aux noms de champs proches d'ECS (ceux de graal-api)."""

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
    """La configuration ``dictConfig`` du format JSON : mêmes niveaux que ``logging.conf``."""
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
    """Ce que reçoit ``uvicorn.run(log_config=…)`` : le dictionnaire JSON, ou le fichier du format texte."""
    return json_logging_config() if log_format() == JSON else LOG_CONFIG


def configure_logging() -> None:
    """Applique le format choisi par ``LOG_FORMAT`` au processus courant."""
    config = logging_config()
    if isinstance(config, dict):
        logging.config.dictConfig(config)
    else:
        logging.config.fileConfig(fname=config, disable_existing_loggers=False)


class TraceContextMiddleware:
    """Middleware ASGI : pose le trace_id de la requête (``traceparent`` / ``X-Request-Id``) le temps de son traitement."""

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
