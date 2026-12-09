# SPDX-License-Identifier: Apache-2.0
"""Constantes et messages du protocole v1 (``devices/protocole-v1.md`` §2 et §4)."""

from __future__ import annotations

import json
import uuid
from typing import Any

VERSION = 1

# Commandes (plateforme → device) et événements (device → plateforme).
CMD_RUN, CMD_CANCEL, CMD_DESIRED = "run", "cancel", "desired"
EVT_PRESENCE, EVT_ACK, EVT_RUN, EVT_LOG = "presence", "ack", "run", "log"
# Liste signée des clés de la plateforme (GET /api/v1/edge/keys, §3.1) : jamais sur MQTT.
KIND_KEYS = "keys"

ACCEPTED, REJECTED, DUPLICATE, EXPIRED = "accepted", "rejected", "duplicate", "expired"
RUNNING, COMPLETE, FAILED, KILLED = "running", "complete", "failed", "killed"
TERMINAL = frozenset({COMPLETE, FAILED, KILLED})

# Priorité d'envoi de la file locale (§6) : ack et run, puis presence, puis log.
PRIORITY = {EVT_ACK: 0, EVT_RUN: 0, EVT_PRESENCE: 1, EVT_LOG: 2}


def topic_cmd(tenant: str, device: str) -> str:
    return f"graal/v1/{tenant}/{device}/cmd"


def topic_evt(tenant: str, device: str) -> str:
    return f"graal/v1/{tenant}/{device}/evt"


def is_uuid(value: object) -> bool:
    if not isinstance(value, str):
        return False
    try:
        uuid.UUID(value)
        return True
    except ValueError:
        return False


def new_message(
    kind: str, tenant: str, device: str, body: dict[str, Any], at_ms: int, **extra: Any
) -> tuple[str, bytes]:
    """Un message v1 sérialisé : ``(id, octets)``. Ce sont CES octets qui sont signés."""
    message_id = str(uuid.uuid4())
    message: dict[str, Any] = {
        "v": VERSION,
        "id": message_id,
        "kind": kind,
        "tenant": tenant,
        "device": device,
        "at": at_ms,
        **extra,
        "body": body,
    }
    return message_id, json.dumps(message, separators=(",", ":"), ensure_ascii=False).encode(
        "utf-8"
    )
