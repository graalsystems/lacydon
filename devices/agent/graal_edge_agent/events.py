# SPDX-License-Identifier: Apache-2.0
"""Builds signed events (device → platform) and puts them in the local queue."""

from __future__ import annotations

import os
from collections.abc import Callable
from typing import Any

from . import __version__, keys
from .enroll import Identity
from .protocol import EVT_ACK, EVT_PRESENCE, EVT_RUN, new_message
from .store import Store


def capacity() -> dict[str, str]:
    """Machine capacity, in Kubernetes quantities. Read on the host (``/proc``) rather than on the
    Nodes: reading the Nodes would require a cluster-scoped permission that the agent does not have."""
    cpu = str(os.cpu_count() or 1)
    memory = "0"
    try:
        with open("/proc/meminfo", encoding="ascii") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    memory = f"{int(line.split()[1])}Ki"
                    break
    except OSError:
        pass
    return {"cpu": cpu, "memory": memory}


class Emitter:
    def __init__(self, store: Store, identity: Identity, key, clock: Callable[[], float]):
        self.store, self.identity, self.key, self.clock = store, identity, key, clock
        self.k3s_version: str | None = None

    def now_ms(self) -> int:
        return int(self.clock() * 1000)

    def sealed(self, kind: str, body: dict[str, Any], **extra: Any) -> tuple[str, bytes]:
        message_id, payload = new_message(
            kind, self.identity.tenant, self.identity.device_id, body, self.now_ms(), **extra
        )
        return message_id, keys.seal(self.key, payload)

    def emit(self, kind: str, body: dict[str, Any], run_id: str | None = None) -> str:
        message_id, data = self.sealed(kind, body)
        self.store.enqueue(kind, message_id, data, self.now_ms(), run_id=run_id)
        return message_id

    def ack(self, message_id: str, outcome: str, reason: str | None = None) -> str:
        body: dict[str, Any] = {"message_id": message_id, "outcome": outcome}
        if reason:
            body["reason"] = reason[:500]
        return self.emit(EVT_ACK, body)

    def run(
        self,
        run_id: str,
        status: str,
        *,
        reason: str | None = None,
        exit_code: int | None = None,
        results: dict[str, Any] | None = None,
    ) -> str:
        body: dict[str, Any] = {"run_id": run_id, "status": status}
        if reason:
            body["reason"] = reason[:500]
        if exit_code is not None:
            body["exit_code"] = exit_code
        if results is not None:
            body["results"] = results
        return self.emit(EVT_RUN, body, run_id=run_id)

    def presence_body(self, online: bool) -> dict[str, Any]:
        return {
            "online": online,
            "agent_version": __version__,
            "k3s_version": self.k3s_version,
            "capacity": capacity(),
            "generation_applied": self.store.generation_applied,
        }

    def presence(self) -> str:
        return self.emit(EVT_PRESENCE, self.presence_body(True))

    def will(self) -> bytes:
        """The MQTT Will: a signed ``presence`` ``online:false``, remade at every connection (§4.2)."""
        return self.sealed(EVT_PRESENCE, self.presence_body(False))[1]
