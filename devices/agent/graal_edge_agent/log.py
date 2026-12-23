# SPDX-License-Identifier: Apache-2.0
"""Agent log: one JSON line per event, on stdout, never a secret.

The secrets the agent handles (private key, broker token, enrollment code) are never passed
to the log; the filter below is belt and braces: it masks a PEM key,
a ``GRAAL-EDGE-V1.…`` token and an ``XXXX-XXXX`` code that would slip in through an exception.
"""

from __future__ import annotations

import json
import logging
import re
import sys
import time

_PEM = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", re.S)
_TOKEN = re.compile(r"GRAAL-EDGE-V1\.[A-Za-z0-9_.\-]+")
# Not stuck to another segment: without this, two groups of digits of a UUID were masked
# ("47c9ad43-[code masked]-…") and the identifier became impossible to find in the log.
_CODE = re.compile(r"(?<![\w-])[A-Z2-9]{4}-[A-Z2-9]{4}(?![\w-])")

# Standard attributes of a LogRecord: everything else is an "extra" field to serialize.
_STANDARD = set(vars(logging.LogRecord("", 0, "", 0, "", None, None))) | {"message", "asctime"}


def redact(text: str) -> str:
    text = _PEM.sub("[private key masked]", text)
    text = _TOKEN.sub("GRAAL-EDGE-V1.[token masked]", text)
    return _CODE.sub("[code masked]", text)


class JsonFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        entry: dict[str, object] = {
            "ts": time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(record.created))
            + f".{int(record.msecs):03d}Z",
            "level": record.levelname,
            "logger": record.name,
            "msg": redact(record.getMessage()),
        }
        for key, value in vars(record).items():
            if key not in _STANDARD and not key.startswith("_"):
                entry[key] = redact(value) if isinstance(value, str) else value
        if record.exc_info:
            entry["exc"] = redact(self.formatException(record.exc_info))
        return json.dumps(entry, ensure_ascii=False, default=str)


def setup(level: str = "INFO") -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(JsonFormatter())
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level.upper())
    # Chatty libraries stay at WARNING level (urllib3 logs URLs).
    for noisy in ("urllib3", "kubernetes"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
