# SPDX-License-Identifier: Apache-2.0
"""Engine logs: LOG_FORMAT, JSON format, trace_id read from traceparent / X-Request-Id."""

import io
import json
import logging

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl import log
from etl.config import LOG_CONFIG

TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
TRACEPARENT = f"00-{TRACE_ID}-00f067aa0ba902b7-01"


@pytest.mark.parametrize(
    ("traceparent", "request_id", "expected"),
    [
        (TRACEPARENT, None, TRACE_ID),
        (TRACEPARENT.upper(), None, TRACE_ID),
        (TRACEPARENT, "other", TRACE_ID),
        (None, "req-42:a.b", "req-42:a.b"),
        ("00-00000000000000000000000000000000-00f067aa0ba902b7-01", "repli", "repli"),
        ("not-a-traceparent", None, None),
        (None, "with space", None),
        (None, "x" * 129, None),
        (None, None, None),
    ],
)
def test_trace_id_from_headers(traceparent, request_id, expected):
    assert log.trace_id_from_headers(traceparent, request_id) == expected


def test_log_format(monkeypatch):
    monkeypatch.delenv("LOG_FORMAT", raising=False)
    assert log.log_format() == "plain"
    monkeypatch.setenv("LOG_FORMAT", "")
    assert log.log_format() == "plain"
    monkeypatch.setenv("LOG_FORMAT", " JSON ")
    assert log.log_format() == "json"
    assert isinstance(log.logging_config(), dict)
    monkeypatch.setenv("LOG_FORMAT", "plain")
    assert log.logging_config() == LOG_CONFIG
    monkeypatch.setenv("LOG_FORMAT", "ecs")
    with pytest.raises(ValueError, match="LOG_FORMAT=ecs"):
        log.log_format()


def _json_handler(stream: io.StringIO) -> logging.Handler:
    handler = logging.StreamHandler(stream)
    handler.setFormatter(log.JsonFormatter())
    handler.addFilter(log.TraceIdFilter())
    return handler


def test_json_formatter_one_valid_line_per_record():
    stream = io.StringIO()
    logger = logging.getLogger("test.lowcode.json")
    logger.propagate = False
    logger.addHandler(_json_handler(stream))
    logger.setLevel(logging.INFO)
    try:
        logger.info("without a request: %s", "ok")
        try:
            raise RuntimeError("“simulated” failure")
        except RuntimeError:
            logger.exception("failure")
    finally:
        logger.handlers.clear()
    lines = stream.getvalue().splitlines()
    assert len(lines) == 2
    first, second = (json.loads(line) for line in lines)
    assert first["message"] == "without a request: ok"
    assert first["log.level"] == "INFO"
    assert first["log.logger"] == "test.lowcode.json"
    assert first["service.name"] == "graal-lowcode"
    assert "trace_id" not in first
    assert second["log.level"] == "ERROR"
    assert second["error.type"] == "RuntimeError"
    assert "“simulated” failure" in second["error.stack_trace"]


def _traced_app(stream: io.StringIO) -> TestClient:
    app = FastAPI()
    logger = logging.getLogger("test.lowcode.request")
    logger.propagate = False
    logger.handlers.clear()
    logger.addHandler(_json_handler(stream))
    logger.setLevel(logging.INFO)

    @app.get("/trace")
    async def trace():
        logger.info("in the request")
        return {"trace_id": log.current_trace_id()}

    app.add_middleware(log.TraceContextMiddleware)
    return TestClient(app)


def test_middleware_sets_the_trace_id_of_the_request():
    stream = io.StringIO()
    client = _traced_app(stream)

    assert client.get("/trace", headers={"traceparent": TRACEPARENT}).json() == {
        "trace_id": TRACE_ID
    }
    assert client.get("/trace", headers={"X-Request-Id": "req-7"}).json() == {
        "trace_id": "req-7"
    }
    assert client.get("/trace").json() == {"trace_id": None}
    # Outside a request: nothing leaks from one request to another.
    assert log.current_trace_id() is None

    lines = [json.loads(line) for line in stream.getvalue().splitlines()]
    assert [line.get("trace_id") for line in lines] == [TRACE_ID, "req-7", None]


def test_json_configuration_applies_to_the_process(monkeypatch, capsys):
    monkeypatch.setenv("LOG_FORMAT", "json")
    try:
        log.configure_logging()
        logging.getLogger("etl.trial").info("en JSON")
        out = capsys.readouterr().out.strip().splitlines()
        assert json.loads(out[-1])["message"] == "en JSON"
    finally:
        monkeypatch.setenv("LOG_FORMAT", "plain")
        log.configure_logging()
