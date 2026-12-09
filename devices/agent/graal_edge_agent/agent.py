# SPDX-License-Identifier: Apache-2.0
"""Boucle principale de l'agent. Aucune exception ne la tue : chaque tâche est isolée, journalisée,
et réessayée au passage suivant."""

from __future__ import annotations

import logging
import os
import signal
import threading
import time
from collections.abc import Callable
from pathlib import Path

from .commands import CommandProcessor
from .config import Config
from .enroll import Identity, PlatformKeyring
from .events import Emitter
from .k8s import Backend
from .mqtt import MqttLink
from .policy import Policy
from .store import Store
from .tracker import Tracker

log = logging.getLogger("graal_edge_agent.agent")

HEARTBEAT = Path(os.environ.get("GRAAL_EDGE_HEARTBEAT", "/tmp/graal-edge-agent.heartbeat"))
STORE_FILE = "agent.db"
PURGE_AFTER_MS = 8 * 24 * 3600 * 1000  # session broker (7 j) + not_after (24 h)
# Relecture des clés de la plateforme (§3.1) : c'est elle qui porte la révocation, même sans kid inconnu.
KEYS_REFRESH_S = 3600


class PolicyHolder:
    """Relit ``policy.yaml`` quand il change ; un fichier invalide = refus de tout (journal ERROR)."""

    def __init__(self, path: str):
        self.path = path
        self._mtime: float | None = -1.0
        self._policy = Policy()

    def __call__(self) -> Policy:
        try:
            mtime = os.stat(self.path).st_mtime
        except OSError:
            mtime = None
        if mtime != self._mtime:
            self._mtime = mtime
            try:
                self._policy = Policy.load(self.path)
                log.info(
                    "politique chargée",
                    extra={
                        "source": self._policy.source,
                        "registries": list(self._policy.allowed_registries),
                    },
                )
            except Exception as e:
                self._policy = Policy(source=f"{self.path} invalide")
                log.error(
                    "politique invalide : tout run est refusé",
                    extra={"path": self.path, "error": str(e)},
                )
        return self._policy


class Periodic:
    def __init__(self, every_s: float, clock: Callable[[], float]):
        self.every, self.clock, self.next = every_s, clock, 0.0

    def due(self) -> bool:
        now = self.clock()
        if now >= self.next:
            self.next = now + self.every
            return True
        return False

    def now(self) -> None:
        self.next = 0.0


class Agent:
    def __init__(
        self,
        config: Config,
        identity: Identity,
        key,
        backend: Backend,
        *,
        store: Store | None = None,
        keyring=None,
        clock: Callable[[], float] = time.time,
        link_factory=MqttLink,
    ):
        self.config, self.identity, self.key, self.backend, self.clock = (
            config,
            identity,
            key,
            backend,
            clock,
        )
        self.store = store or Store(config.state_path / STORE_FILE)
        self.policy = PolicyHolder(config.policy_file)
        self.keyring = keyring or PlatformKeyring(config, identity, clock=clock)
        self.emitter = Emitter(self.store, identity, key, clock)
        self.tracker = Tracker(
            config=config,
            store=self.store,
            backend=backend,
            emitter=self.emitter,
            policy=self.policy,
            clock=clock,
        )
        self.commands = CommandProcessor(
            store=self.store,
            identity=identity,
            keyring=self.keyring,
            emitter=self.emitter,
            policy=self.policy,
            clock=clock,
        )
        self.inflight: dict[int, int] = {}  # mid MQTT → seq de l'outbox
        self.wake = threading.Event()
        self.stop = threading.Event()
        self.timers = {
            "apply": Periodic(config.resync_interval_s, clock),
            "sync": Periodic(config.resync_interval_s, clock),
            "logs": Periodic(config.log_interval_s, clock),
            "presence": Periodic(config.presence_interval_s, clock),
            "gc": Periodic(30, clock),
            "purge": Periodic(3600, clock),
            "version": Periodic(3600, clock),
            "keys": Periodic(KEYS_REFRESH_S, clock),
        }
        self.link = link_factory(
            config,
            identity,
            key,
            on_command=self._on_command,
            on_delivered=self._on_delivered,
            on_connected=self._on_connected,
            will_payload=self.emitter.will,
            clock=clock,
        )

    # ── rappels du lien ───────────────────────────────────────────────────────

    def _on_command(self, topic: str, raw: bytes) -> bool:
        ack = self.commands.handle(topic, raw)
        for name in ("apply", "gc"):
            self.timers[name].now()
        return ack

    def _on_delivered(self, mid: int) -> None:
        seq = self.inflight.pop(mid, None)
        if seq is not None:
            self.store.delivered(seq)

    def _on_connected(self) -> None:
        self.store.put("last_connected_ms", str(self.emitter.now_ms()))
        self.timers["presence"].now()

    # ── tâches ────────────────────────────────────────────────────────────────

    def pump(self) -> None:
        """File locale → broker, dans l'ordre (priorité, puis arrivée), au plus ``max_inflight`` en vol."""
        if not self.link.connected:
            return
        room = self.config.max_inflight - len(self.inflight)
        if room <= 0:
            return
        for row in self.store.next_to_send(room):
            mid = self.link.publish(row.data)
            if mid is None:
                return
            self.store.mark_inflight(row.seq)
            self.inflight[mid] = row.seq

    def presence(self) -> None:
        if self.link.connected:
            self.emitter.presence()
            self.store.put("last_presence_ms", str(self.emitter.now_ms()))

    def _safe(self, name: str, fn: Callable[[], object]) -> None:
        try:
            fn()
        except Exception:
            log.exception("tâche en échec : nouvel essai au prochain passage", extra={"task": name})

    def step(self) -> None:
        t = self.timers
        if t["version"].due():
            self._safe(
                "version", lambda: setattr(self.emitter, "k3s_version", self.backend.version())
            )
        if t["apply"].due():
            self._safe("apply", self.tracker.apply_pending)
        woken = self.wake.is_set()
        self.wake.clear()
        if woken or t["sync"].due():
            self._safe("sync", self.tracker.sync)
        if t["logs"].due():
            self._safe("logs", self.tracker.ship_logs)
        if t["gc"].due():
            self._safe("gc", self.tracker.gc)
        if t["presence"].due():
            self._safe("presence", self.presence)
        if t["keys"].due():
            self._safe("keys", self.keyring.refresh)
        if t["purge"].due():
            self._safe("purge", lambda: self.store.purge(self.emitter.now_ms() - PURGE_AFTER_MS))
        self._safe("pump", self.pump)
        try:
            HEARTBEAT.write_text(str(int(self.clock())))
        except OSError:
            pass

    def run_forever(self) -> None:
        for sig in (signal.SIGTERM, signal.SIGINT):
            try:
                signal.signal(sig, lambda *_: self.stop.set())
            except ValueError:  # pas dans le fil principal (tests)
                pass
        watcher = threading.Thread(target=self._watch, name="k8s-watch", daemon=True)
        watcher.start()
        log.info(
            "agent démarré",
            extra={"device_id": self.identity.device_id, "tenant": self.identity.tenant},
        )
        while not self.stop.is_set():
            self.link.tick(timeout=0.5)
            self.step()
        log.info("arrêt de l'agent")
        self._safe("close", self.link.close)
        self.store.close()

    def _watch(self) -> None:
        try:
            self.backend.watch(self.stop, self.wake.set)
        except Exception:
            log.exception("watch des pods arrêté : la resynchronisation périodique prend le relais")
