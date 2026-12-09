# SPDX-License-Identifier: Apache-2.0
"""Outillage des tests : une « plateforme » (sa clé de signature), un device enrôlé, un faux k3s et un
faux lien MQTT. Aucun cluster, aucun broker."""

from __future__ import annotations

import base64
import json
import threading
import uuid
from typing import Any

import pytest

from graal_edge_agent import keys
from graal_edge_agent.config import Config
from graal_edge_agent.enroll import Identity
from graal_edge_agent.events import Emitter
from graal_edge_agent.k8s import LABEL_RUN
from graal_edge_agent.policy import Policy
from graal_edge_agent.protocol import topic_cmd, topic_evt
from graal_edge_agent.store import Store

TENANT = "energie-demo-8d432892"
DEVICE = "6f1c2b9e-3d4a-4f5b-9c8d-7e6f5a4b3c2d"
IMAGE = "harbor.example/graal/runtime-python@sha256:" + "a" * 64


class Clock:
    def __init__(self, t: float = 1_800_000_000.0):
        self.t = t

    def __call__(self) -> float:
        return self.t

    def advance(self, s: float) -> None:
        self.t += s


class Platform:
    """Ce que fait graal-api : signer des commandes, vérifier des événements."""

    def __init__(self):
        self.key = keys.generate_key()
        self.kid = keys.kid(self.key.public_key())

    def message(
        self,
        kind: str,
        body: dict[str, Any],
        *,
        tenant=TENANT,
        device=DEVICE,
        at: int = 1_800_000_000_000,
        **extra: Any,
    ) -> dict[str, Any]:
        return {
            "v": 1,
            "id": str(uuid.uuid4()),
            "kind": kind,
            "tenant": tenant,
            "device": device,
            "at": at,
            **extra,
            "body": body,
        }

    def seal(self, message: dict[str, Any], key=None, kid: str | None = None) -> bytes:
        payload = json.dumps(message).encode()
        key = key or self.key
        env = {
            "payload": base64.b64encode(payload).decode(),
            "sig": base64.b64encode(keys.sign(key, payload)).decode(),
            "kid": kid or keys.kid(key.public_key()),
        }
        return json.dumps(env).encode()


def open_event(data: bytes, device_key) -> dict[str, Any]:
    """La vérification d'un événement par la plateforme (clé publique du device)."""
    public = device_key.public_key()
    opened = keys.open_envelope(data, {keys.kid(public): public})
    return opened.message


class Keyring:
    def __init__(self, platform: Platform):
        self.keys = {platform.kid: platform.key.public_key()}
        self.extra: dict[str, Any] = {}
        self.refreshes = 0

    def refresh(self) -> bool:
        self.refreshes += 1
        if self.extra:
            self.keys.update(self.extra)
            self.extra = {}
            return True
        return False


class FakeBackend:
    """Un faux k3s : objets en mémoire, sélecteurs ``k=v`` (conjonction par virgule)."""

    def __init__(self):
        self.objects: dict[tuple[str, str], dict[str, Any]] = {}
        self.logs: dict[str, str] = {}
        self.fail_apply: Exception | None = None
        self.applied: list[list[dict[str, Any]]] = []
        self.deleted: list[str] = []
        self.ensured: list[dict[str, Any]] = []

    def ensure(self, obj):
        self.ensured.append(obj)
        self.objects.setdefault((obj["kind"], obj["metadata"]["name"]), obj)

    def apply(self, objects):
        if self.fail_apply:
            raise self.fail_apply
        self.applied.append(objects)
        for obj in objects:
            key = (obj["kind"], obj["metadata"]["name"])
            if obj["kind"] == "Job" and key in self.objects:
                continue
            self.objects[key] = json.loads(json.dumps(obj))

    def delete_run(self, run_id):
        self.deleted.append(run_id)
        for key in [k for k, v in self.objects.items() if _labels(v).get(LABEL_RUN) == run_id]:
            del self.objects[key]

    def list(self, kind, selector):
        wanted = dict(part.split("=", 1) for part in selector.split(","))
        return [
            v
            for (k, _), v in self.objects.items()
            if k == kind and all(_labels(v).get(a) == b for a, b in wanted.items())
        ]

    def read_log(self, pod, *, since_seconds=None, tail_lines=None):
        text = self.logs.get(pod, "")
        if tail_lines:
            text = "\n".join(text.splitlines()[-tail_lines:])
        return text

    def version(self):
        return "v1.31.4+k3s1"

    def watch(self, stop: threading.Event, wake):
        stop.wait()

    # aides de test
    def add_pod(
        self,
        run_id: str,
        name: str,
        phase: str = "Running",
        *,
        exit_code: int | None = None,
        waiting: str | None = None,
        created: str = "2026-10-19T10:00:00Z",
    ):
        state: dict[str, Any] = {}
        if exit_code is not None:
            state = {"terminated": {"exitCode": exit_code}}
        elif waiting:
            state = {"waiting": {"reason": waiting, "message": "x"}}
        elif phase == "Running":
            state = {"running": {}}
        self.objects[("Pod", name)] = {
            "kind": "Pod",
            "metadata": {
                "name": name,
                "creationTimestamp": created,
                "labels": {LABEL_RUN: run_id, "graal.systems/managed-by": "graal-edge-agent"},
            },
            "status": {"phase": phase, "containerStatuses": [{"name": "run", "state": state}]},
        }

    def set_job_condition(self, run_id: str, type_: str, reason: str | None = None):
        job = self.objects[("Job", f"graal-run-{run_id}")]
        job["status"] = {"conditions": [{"type": type_, "status": "True", "reason": reason}]}


def _labels(obj):
    return (obj.get("metadata") or {}).get("labels") or {}


@pytest.fixture
def clock():
    return Clock()


@pytest.fixture
def platform():
    return Platform()


@pytest.fixture
def device_key():
    return keys.generate_key()


@pytest.fixture
def identity(platform, device_key):
    return Identity(
        device_id=DEVICE,
        tenant=TENANT,
        api_url="https://api.example",
        platform_kid=platform.kid,
        platform_public_key=keys.public_key_pem(platform.key.public_key()),
        mqtt_url="wss://api.example/mqtt",
        topic_cmd=topic_cmd(TENANT, DEVICE),
        topic_evt=topic_evt(TENANT, DEVICE),
        username=DEVICE,
        kid=keys.kid(device_key.public_key()),
    )


@pytest.fixture
def config(tmp_path):
    return Config(state_dir=str(tmp_path / "state"), policy_file=str(tmp_path / "policy.yaml"))


@pytest.fixture
def store():
    s = Store(":memory:")
    yield s
    s.close()


@pytest.fixture
def emitter(store, identity, device_key, clock):
    return Emitter(store, identity, device_key, clock)


@pytest.fixture
def policy():
    return Policy.from_dict(
        {"allowed_registries": ["harbor.example/graal"], "max_cpu": "2", "max_memory": "4Gi"}
    )


@pytest.fixture
def backend():
    return FakeBackend()


def spec(**over: Any) -> dict[str, Any]:
    base = {
        "type": "python",
        "mode": "batch",
        "image": IMAGE,
        "command": ["/bin/sh", "/graal/run.sh"],
        "env": {"CLE": "valeur"},
        "files": [
            {"path": "run.sh", "mode": "0755", "content_b64": base64.b64encode(b"echo ok").decode()}
        ],
        "resources": {"cpu": "500m", "memory": "512Mi"},
        "timeout_s": 600,
    }
    base.update(over)
    return base


def events(store: Store, device_key, kind: str | None = None) -> list[dict[str, Any]]:
    out = [open_event(row.data, device_key) for row in store.outbox_all()]
    return [m for m in out if kind is None or m["kind"] == kind]
