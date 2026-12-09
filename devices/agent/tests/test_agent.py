# SPDX-License-Identifier: Apache-2.0
"""La boucle de l'agent avec un faux lien MQTT : file → broker, PUBACK, présence, Will, robustesse."""

from __future__ import annotations

import uuid

import pytest
from conftest import DEVICE, TENANT, Keyring, open_event, spec

from graal_edge_agent.agent import Agent
from graal_edge_agent.protocol import topic_cmd


class FakeLink:
    def __init__(
        self, config, identity, key, *, on_command, on_delivered, on_connected, will_payload, clock
    ):
        self.on_command, self.on_delivered, self.on_connected = (
            on_command,
            on_delivered,
            on_connected,
        )
        self.will_payload = will_payload
        self.connected = False
        self.sent: list[tuple[int, bytes]] = []
        self.acked: list[int] = []
        self._mid = 0

    def connect(self):
        self.connected = True
        self.on_connected()

    def publish(self, data):
        if not self.connected:
            return None
        self._mid += 1
        self.sent.append((self._mid, data))
        return self._mid

    def deliver(self, raw, topic=None):
        topic = topic or topic_cmd(TENANT, DEVICE)
        if self.on_command(topic, raw):
            self.acked.append(1)

    def puback_all(self):
        for mid, _ in list(self.sent):
            self.on_delivered(mid)
        self.sent.clear()

    def tick(self, timeout=0.0):
        pass

    def close(self):
        self.connected = False


@pytest.fixture
def agent(
    config, identity, device_key, backend, store, platform, clock, tmp_path, monkeypatch, policy
):
    monkeypatch.setattr("graal_edge_agent.agent.HEARTBEAT", tmp_path / "hb")
    (tmp_path / "policy.yaml").write_text("allowed_registries: [harbor.example/graal]\n")
    return Agent(
        config,
        identity,
        device_key,
        backend,
        store=store,
        keyring=Keyring(platform),
        clock=clock,
        link_factory=FakeLink,
    )


def sent_kinds(agent, device_key):
    return [open_event(d, device_key)["kind"] for _, d in agent.link.sent]


def test_rien_ne_part_hors_ligne_puis_tout_dans_l_ordre(agent, device_key, store):
    agent.emitter.emit("log", {"run_id": "r", "seq": 1, "lines": []})
    agent.emitter.run("r", "running")
    agent.step()
    assert agent.link.sent == []
    agent.link.connect()
    agent.step()
    assert sent_kinds(agent, device_key) == ["run", "presence", "log"]
    agent.link.puback_all()
    assert store.outbox_all() == []


def test_puback_purge_seulement_ce_qui_est_acquitte(agent, store):
    agent.link.connect()
    for _ in range(3):
        agent.emitter.ack(str(uuid.uuid4()), "accepted")
    agent.step()
    mid, _ = agent.link.sent[0]
    agent.link.on_delivered(mid)
    assert len(store.outbox_all()) == 3  # 2 ack + 1 présence restent
    assert len(agent.inflight) == 3


def test_plafond_en_vol(agent, config):
    config.max_inflight = 2
    agent.link.connect()
    for _ in range(5):
        agent.emitter.ack(str(uuid.uuid4()), "accepted")
    agent.step()
    assert len(agent.link.sent) == 2
    agent.link.puback_all()
    agent.step()
    assert len(agent.link.sent) == 2


def test_will_est_une_presence_hors_ligne_signee(agent, device_key):
    will = open_event(agent.emitter.will(), device_key)
    assert will["kind"] == "presence" and will["body"]["online"] is False
    assert will["tenant"] == TENANT and will["device"] == DEVICE


def test_presence_periodique_avec_generation(agent, device_key, clock, store):
    agent.link.connect()
    store.generation_applied = 4
    agent.step()
    clock.advance(30)
    agent.step()
    clock.advance(31)
    agent.step()
    presences = [open_event(d, device_key) for _, d in agent.link.sent]
    assert [p["kind"] for p in presences] == ["presence", "presence"]
    body = presences[0]["body"]
    assert body["online"] is True and body["generation_applied"] == 4
    assert body["k3s_version"] == "v1.31.4+k3s1" and set(body["capacity"]) == {"cpu", "memory"}


def test_commande_de_bout_en_bout(agent, platform, clock, backend, device_key):
    agent.link.connect()
    run_id = str(uuid.uuid4())
    msg = platform.message("run", {"run_id": run_id, "spec": spec()}, not_after=int(clock()) + 60)
    agent.link.deliver(platform.seal(msg))
    assert agent.link.acked == [1]
    agent.step()
    assert ("Job", f"graal-run-{run_id}") in backend.objects
    acks = [open_event(d, device_key) for _, d in agent.link.sent]
    assert {"message_id": msg["id"], "outcome": "accepted"} in [
        a["body"] for a in acks if a["kind"] == "ack"
    ]


def test_aucune_exception_ne_tue_la_boucle(agent, backend, monkeypatch):
    def boom(*a, **k):
        raise RuntimeError("k3s en panne")

    monkeypatch.setattr(backend, "list", boom)
    monkeypatch.setattr(backend, "version", boom)
    agent.store.insert_run("r", source="run", mode="batch", spec=spec(), digest="d", now_ms=0)
    agent.store.set_status("r", "applied", 0)
    agent.step()  # ne lève pas
    agent.step()


def test_heartbeat(agent, tmp_path):
    agent.step()
    assert (tmp_path / "hb").exists()
