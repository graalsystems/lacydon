# SPDX-License-Identifier: Apache-2.0
"""Traitement des commandes reçues (protocole §3, §4.1).

Ordre des contrôles, pour chaque message de ``…/cmd`` :

1. enveloppe : JSON, base64, ``kid`` connu (sinon relecture de ``GET /api/v1/edge/keys``),
   signature de la plateforme sur les octets du payload ;
2. message : ``v == 1``, ``id`` UUID, sujet == ``graal/v1/<t>/<d>/cmd``, ``tenant`` et ``device`` ==
   ceux de l'identité du device ;
3. idempotence par ``id`` : un ``id`` déjà vu est ignoré (son ``ack`` est déjà dans la file) ;
4. selon ``kind`` : ``run`` (``run_id`` connu → ``duplicate`` ; ``not_after`` passé → ``expired`` ;
   politique), ``cancel``, ``desired`` (``generation`` ≤ appliquée → ignorée).

Tout passe dans UNE transaction SQLite (``seen`` + run + ``ack``) : le PUBACK au broker n'est envoyé
qu'après. Aucun objet Kubernetes n'est créé ici : un run accepté est ``pending`` et la boucle de
l'agent l'applique (et le réessaie si le k3s ne répond pas).
"""

from __future__ import annotations

import logging
import time
from collections.abc import Callable
from typing import Any

from .enroll import Identity
from .events import Emitter
from .keys import EnvelopeError, open_envelope
from .policy import Policy, PolicyError
from .protocol import (
    ACCEPTED,
    CMD_CANCEL,
    CMD_DESIRED,
    CMD_RUN,
    DUPLICATE,
    EXPIRED,
    FAILED,
    KILLED,
    REJECTED,
    VERSION,
    is_uuid,
)
from .spec import EdgeRunSpec, SpecError
from .store import Store

log = logging.getLogger("graal_edge_agent.commands")

# Un message non authentifié reçoit un `ack rejected` (§3), mais pas au-delà de ce débit : un broker
# compromis ne transforme pas le device en amplificateur.
REJECT_BURST, REJECT_WINDOW_S = 30, 60


class Rejected(Exception):
    def __init__(self, outcome: str, reason: str):
        super().__init__(reason)
        self.outcome, self.reason = outcome, reason


class CommandProcessor:
    def __init__(
        self,
        *,
        store: Store,
        identity: Identity,
        keyring,
        emitter: Emitter,
        policy: Callable[[], Policy],
        clock: Callable[[], float] = time.time,
        on_desired_applied: Callable[[], None] = lambda: None,
    ):
        self.store, self.identity, self.keyring = store, identity, keyring
        self.emitter, self.policy, self.clock = emitter, policy, clock
        self.on_desired_applied = on_desired_applied
        self._rejects: list[float] = []

    # ── entrée ────────────────────────────────────────────────────────────────

    def handle(self, topic: str, raw: bytes) -> bool:
        """Traite une commande ; ``True`` = PUBACK au broker. Lève seulement si la base est en panne
        (pas de PUBACK : le broker la redonnera)."""
        try:
            opened = self._open(raw)
        except EnvelopeError as e:
            log.warning(
                "commande ignorée : enveloppe non authentique",
                extra={"reason": e.reason, "detail": e.detail, "message_id": e.message_id},
            )
            if e.message_id and is_uuid(e.message_id) and self._may_reject():
                with self.store.tx():
                    self.emitter.ack(e.message_id, REJECTED, f"{e.reason}: {e.detail}")
            return True
        message = opened.message
        message_id = message.get("id")
        if not is_uuid(message_id):
            log.warning("commande ignorée : id absent ou pas un UUID")
            return True
        with self.store.tx():
            if self.store.seen(message_id):
                log.info("commande déjà traitée : ignorée", extra={"message_id": message_id})
                return True
            self.store.mark_seen(message_id, str(message.get("kind")), self.emitter.now_ms())
            try:
                self._check_addressing(topic, message)
                self._dispatch(message)
            except Rejected as r:
                log.warning(
                    "commande refusée",
                    extra={
                        "message_id": message_id,
                        "kind": message.get("kind"),
                        "outcome": r.outcome,
                        "reason": r.reason,
                    },
                )
                self.emitter.ack(message_id, r.outcome, r.reason)
        return True

    def _open(self, raw: bytes):
        try:
            return open_envelope(raw, self.keyring.keys)
        except EnvelopeError as e:
            # Rotation de la clé de la plateforme : relire les clés publiées, une fois.
            if e.reason == "UNKNOWN_KID" and self.keyring.refresh():
                return open_envelope(raw, self.keyring.keys)
            raise

    def _may_reject(self) -> bool:
        now = self.clock()
        self._rejects = [t for t in self._rejects if now - t < REJECT_WINDOW_S]
        if len(self._rejects) >= REJECT_BURST:
            return False
        self._rejects.append(now)
        return True

    def _check_addressing(self, topic: str, message: dict[str, Any]) -> None:
        if message.get("v") != VERSION:
            raise Rejected(REJECTED, f"BAD_VERSION: v={message.get('v')!r}, 1 attendu")
        if message.get("tenant") != self.identity.tenant:
            raise Rejected(REJECTED, "WRONG_TENANT: le message vise un autre locataire")
        if message.get("device") != self.identity.device_id:
            raise Rejected(REJECTED, "WRONG_DEVICE: le message vise un autre device")
        if topic != self.identity.topic_cmd:
            raise Rejected(REJECTED, f"TOPIC_MISMATCH: reçu sur {topic}")

    def _dispatch(self, message: dict[str, Any]) -> None:
        kind = message.get("kind")
        body = message.get("body")
        if not isinstance(body, dict):
            raise Rejected(REJECTED, "MALFORMED: body doit être un objet")
        if kind == CMD_RUN:
            self._run(message, body)
        elif kind == CMD_CANCEL:
            self._cancel(message, body)
        elif kind == CMD_DESIRED:
            self._desired(message, body)
        else:
            raise Rejected(REJECTED, f"UNKNOWN_KIND: {kind!r}")

    # ── run ───────────────────────────────────────────────────────────────────

    def _run(self, message: dict[str, Any], body: dict[str, Any]) -> None:
        message_id = message["id"]
        run_id = body.get("run_id")
        if not is_uuid(run_id):
            raise Rejected(REJECTED, "MALFORMED: run_id absent ou pas un UUID")
        run_id = run_id.lower()
        not_after = message.get("not_after")
        if not isinstance(not_after, int) or isinstance(not_after, bool):
            raise Rejected(REJECTED, "MALFORMED: not_after (s Unix) est requis sur un run")
        if self.store.get_run(run_id) is not None:
            raise Rejected(DUPLICATE, "RUN_ALREADY_KNOWN: run_id déjà reçu, pas de relance")
        if self.clock() > not_after:
            raise Rejected(EXPIRED, f"RUN_EXPIRED: not_after {not_after} dépassé")
        spec = self._spec(body.get("spec"))
        if spec.mode != "batch":
            raise Rejected(
                REJECTED, "SPEC_INVALID: un service continu passe par desired, pas par run"
            )
        self._check_policy(spec)
        self.store.insert_run(
            run_id,
            source="run",
            mode="batch",
            spec=spec.raw,
            digest=spec.digest,
            now_ms=self.emitter.now_ms(),
            job_id=_opt_str(body.get("job_id")),
            project_id=_opt_str(body.get("project_id")),
            not_after=not_after,
        )
        self.emitter.ack(message_id, ACCEPTED)
        log.info(
            "run accepté", extra={"message_id": message_id, "run_id": run_id, "type": spec.type}
        )

    def _spec(self, data: Any) -> EdgeRunSpec:
        try:
            return EdgeRunSpec.from_dict(data)
        except SpecError as e:
            raise Rejected(REJECTED, f"SPEC_INVALID: {e}") from e

    def _check_policy(self, spec: EdgeRunSpec) -> None:
        try:
            self.policy().check(spec)
        except PolicyError as e:
            raise Rejected(REJECTED, f"{e.reason}: {e.detail}") from e

    # ── cancel ────────────────────────────────────────────────────────────────

    def _cancel(self, message: dict[str, Any], body: dict[str, Any]) -> None:
        message_id = message["id"]
        run_id = body.get("run_id")
        if not is_uuid(run_id):
            raise Rejected(REJECTED, "MALFORMED: run_id absent ou pas un UUID")
        run_id = run_id.lower()
        run = self.store.get_run(run_id)
        if run is None:
            raise Rejected(REJECTED, "UNKNOWN_RUN: run_id inconnu de ce device")
        if run.terminal:
            # Un statut terminal ne se réécrit pas (§4.2) : rien à arrêter.
            self.emitter.ack(message_id, ACCEPTED, f"ALREADY_TERMINAL: {run.status}")
            return
        now = self.emitter.now_ms()
        self.store.set_status(run_id, KILLED, now)
        self.emitter.ack(message_id, ACCEPTED)
        self.emitter.run(run_id, KILLED, reason="CANCELLED")
        log.info("run annulé", extra={"message_id": message_id, "run_id": run_id})

    # ── desired ───────────────────────────────────────────────────────────────

    def _desired(self, message: dict[str, Any], body: dict[str, Any]) -> None:
        message_id = message["id"]
        generation = message.get("generation")
        if not isinstance(generation, int) or isinstance(generation, bool) or generation < 0:
            raise Rejected(REJECTED, "MALFORMED: generation (entier) est requis sur desired")
        applied = self.store.generation_applied
        if generation <= applied:
            raise Rejected(DUPLICATE, f"STALE_GENERATION: {generation} ≤ {applied} déjà appliquée")
        services = body.get("services")
        if not isinstance(services, list):
            raise Rejected(REJECTED, "MALFORMED: services doit être une liste")

        policy = self.policy()
        wanted: dict[str, EdgeRunSpec] = {}
        refused: dict[str, str] = {}
        for item in services:
            run_id = item.get("run_id") if isinstance(item, dict) else None
            if not is_uuid(run_id):
                raise Rejected(REJECTED, "MALFORMED: chaque service porte un run_id UUID")
            run_id = run_id.lower()
            if run_id in wanted or run_id in refused:
                raise Rejected(REJECTED, f"MALFORMED: run_id {run_id} en double")
            try:
                spec = EdgeRunSpec.from_dict(item)
                if spec.mode != "service":
                    raise SpecError("un élément de desired est un service (mode service)")
                policy.check(spec)
                wanted[run_id] = spec
            except SpecError as e:
                refused[run_id] = f"SPEC_INVALID: {e}"
            except PolicyError as e:
                refused[run_id] = f"{e.reason}: {e.detail}"

        now = self.emitter.now_ms()
        current = {r.run_id: r for r in self.store.runs(active=True, source="desired")}
        for run_id, spec in wanted.items():
            known = current.get(run_id) or self.store.get_run(run_id)
            if known is not None and known.source != "desired":
                refused[run_id] = "RUN_ID_CONFLICT: run_id déjà utilisé par un run ponctuel"
                continue
            if known is None:
                self.store.insert_run(
                    run_id,
                    source="desired",
                    mode="service",
                    spec=spec.raw,
                    digest=spec.digest,
                    now_ms=now,
                )
            elif known.terminal:
                # Un statut terminal ne se réécrit pas (§4.2) : un service relancé prend un run_id neuf.
                refused[run_id] = f"RUN_TERMINAL: run_id déjà {known.status}"
            elif known.digest != spec.digest:
                self.store.update_spec(run_id, spec.raw, spec.digest, now)
        for run_id in current:
            if run_id in wanted and run_id not in refused:
                continue
            reason = refused.get(run_id)
            if reason:
                self.store.set_status(run_id, FAILED, now, error=reason)
                self.emitter.run(run_id, FAILED, reason=f"RUN_REJECTED: {reason}")
            else:
                self.store.set_status(run_id, KILLED, now)
                self.emitter.run(run_id, KILLED, reason="REMOVED_FROM_DESIRED")
        for run_id, reason in refused.items():
            if run_id in current:
                continue  # déjà signalé ci-dessus
            known = self.store.get_run(run_id)
            if known is None:  # un run_id inconnu refusé : la plateforme apprend pourquoi
                self.emitter.run(run_id, FAILED, reason=f"RUN_REJECTED: {reason}")

        self.store.generation_applied = generation
        if refused:
            detail = "; ".join(f"{k} ({v})" for k, v in sorted(refused.items()))
            self.emitter.ack(message_id, REJECTED, f"SERVICES_REJECTED: {detail}")
        else:
            self.emitter.ack(message_id, ACCEPTED)
        log.info(
            "état désiré appliqué",
            extra={"generation": generation, "services": len(wanted), "refused": len(refused)},
        )
        self.emitter.presence()
        self.on_desired_applied()


def _opt_str(value: Any) -> str | None:
    return str(value) if value is not None else None
