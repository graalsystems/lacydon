# SPDX-License-Identifier: Apache-2.0
"""Journal de l'agent : une ligne JSON par événement, sur stdout, jamais de secret.

Les secrets que l'agent manipule (clé privée, jeton broker, code d'enrôlement) ne sont jamais passés
au journal ; le filtre ci-dessous est une ceinture en plus des bretelles : il masque une clé PEM,
un jeton ``GRAAL-EDGE-V1.…`` et un code ``XXXX-XXXX`` qui s'y glisseraient par une exception.
"""

from __future__ import annotations

import json
import logging
import re
import sys
import time

_PEM = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", re.S)
_TOKEN = re.compile(r"GRAAL-EDGE-V1\.[A-Za-z0-9_.\-]+")
# Pas collé à un autre segment : sans cela, deux groupes de chiffres d'un UUID étaient masqués
# (« 47c9ad43-[code masqué]-… ») et l'identifiant devenait introuvable dans le journal.
_CODE = re.compile(r"(?<![\w-])[A-Z2-9]{4}-[A-Z2-9]{4}(?![\w-])")

# Attributs standard d'un LogRecord : tout le reste est un champ « extra » à sérialiser.
_STANDARD = set(vars(logging.LogRecord("", 0, "", 0, "", None, None))) | {"message", "asctime"}


def redact(text: str) -> str:
    text = _PEM.sub("[clé privée masquée]", text)
    text = _TOKEN.sub("GRAAL-EDGE-V1.[jeton masqué]", text)
    return _CODE.sub("[code masqué]", text)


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
    # Les bibliothèques bavardes restent au niveau WARNING (urllib3 journalise les URL).
    for noisy in ("urllib3", "kubernetes"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
