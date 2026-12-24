# SPDX-License-Identifier: Apache-2.0
"""Platform keyring (§3.1): enrollment anchor, endorsement, revocation, anti-replay, state
0600. The attack case: a proxy that decrypts TLS serves its own list of keys."""

from __future__ import annotations

import base64
import json
import logging
import stat
import uuid

import pytest
from conftest import DEVICE, TENANT, spec

from graal_edge_agent import keys
from graal_edge_agent.commands import CommandProcessor
from graal_edge_agent.enroll import PLATFORM_KEYS_FILE, PlatformKeyring
from graal_edge_agent.protocol import topic_cmd

TOPIC = topic_cmd(TENANT, DEVICE)


def entry(key, not_after: int | None = None) -> dict:
    item = {
        "kid": keys.kid(key.public_key()),
        "public_key_pem": keys.public_key_pem(key.public_key()),
    }
    if not_after is not None:
        item["not_after"] = not_after
    return item


def key_list(signer, listed, *, at: int, kind: str = "keys", **over) -> dict:
    """What ``GET /api/v1/edge/keys`` must return: a §3 envelope of ``kind: keys``."""
    message = {
        "v": 1,
        "id": str(uuid.uuid4()),
        "kind": kind,
        "at": at,
        "body": {"keys": [entry(k) if not isinstance(k, dict) else k for k in listed]},
        **over,
    }
    payload = json.dumps(message).encode()
    return {
        "payload": base64.b64encode(payload).decode(),
        "sig": base64.b64encode(keys.sign(signer, payload)).decode(),
        "kid": keys.kid(signer.public_key()),
    }


class Api:
    """``GET /edge/keys``: returns ``served`` (modifiable between two calls)."""

    def __init__(self, served=None, status=200):
        self.served, self.status, self.calls = served, status, []

    def __call__(self, config, method, url, body=None, timeout=30):
        self.calls.append((method, url))
        return self.status, self.served


@pytest.fixture
def api():
    return Api()


@pytest.fixture
def ring(config, identity, api, clock):
    config.state_path.mkdir(parents=True, exist_ok=True)
    return PlatformKeyring(config, identity, http=api, clock=clock)


def ms(clock) -> int:
    return int(clock() * 1000)


def refresh_now(ring, clock) -> bool:
    clock.advance(PlatformKeyring.REFRESH_MIN_S)
    return ring.refresh()


def proc_for(ring, store, identity, emitter, policy, clock):
    return CommandProcessor(
        store=store,
        identity=identity,
        keyring=ring,
        emitter=emitter,
        policy=lambda: policy,
        clock=clock,
    )


def run_cmd(platform, clock):
    return platform.message(
        "run",
        {"run_id": str(uuid.uuid4()), "job_id": "j1", "project_id": "p1", "spec": spec()},
        not_after=int(clock()) + 3600,
    )


def acks(store, device_key):
    from conftest import events

    return [e["body"] for e in events(store, device_key, "ack")]


# ── the attack: a list served by an intermediary ──────────────────────────────


def test_unsigned_list_ignored(ring, api, platform, clock, caplog):
    """Compatibility: the old ``{keys: [...]}`` format no longer adds anything."""
    intruder = keys.generate_key()
    api.served = {"keys": [entry(intruder)]}
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert ring.refresh() is False
    assert set(ring.keys) == {platform.kid}
    assert [r.reason for r in caplog.records] == ["UNSIGNED"]


def test_plaintext_keys_field_beside_envelope_ignored(ring, api, platform, clock):
    """Additive contract: a bare ``keys`` left at the first level does not count, only the envelope."""
    intruder = keys.generate_key()
    api.served = {**key_list(platform.key, [platform.key], at=ms(clock)), "keys": [entry(intruder)]}
    ring.refresh()
    assert set(ring.keys) == {platform.kid}


def test_forged_list_refused(ring, api, platform, clock, caplog):
    """A legitimate list (signed by the anchor) whose content an intermediary rewrites."""
    intruder = keys.generate_key()
    good = key_list(platform.key, [platform.key], at=ms(clock))
    forged = json.loads(base64.b64decode(good["payload"]))
    forged["body"]["keys"].append(entry(intruder))
    api.served = {**good, "payload": base64.b64encode(json.dumps(forged).encode()).decode()}
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert ring.refresh() is False
    assert set(ring.keys) == {platform.kid}
    assert caplog.records[-1].reason == "BAD_SIGNATURE"


def test_list_signed_by_unknown_key_refused(ring, api, platform, clock, caplog):
    intruder = keys.generate_key()
    api.served = key_list(intruder, [platform.key, intruder], at=ms(clock))
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert ring.refresh() is False
    assert set(ring.keys) == {platform.kid}
    assert caplog.records[-1].reason == "UNKNOWN_SIGNER"


def test_intruder_command_rejected_unknown_kid(
    ring, api, platform, clock, store, identity, emitter, policy, device_key
):
    """End to end: the intruder serves its list THEN signs a ``run``; nothing runs."""
    intruder = keys.generate_key()
    api.served = key_list(intruder, [intruder], at=ms(clock))
    proc = proc_for(ring, store, identity, emitter, policy, clock)
    msg = run_cmd(platform, clock)
    proc.handle(TOPIC, platform.seal(msg, key=intruder))
    assert len(api.calls) == 1  # the list was indeed reread on the unknown kid
    (ack,) = acks(store, device_key)
    assert ack["outcome"] == "rejected" and ack["reason"].startswith("UNKNOWN_KID")
    assert store.get_run(msg["body"]["run_id"]) is None


def test_envelope_of_another_kind_refused(ring, api, platform, clock):
    """A command signed by the platform is not a list of keys."""
    other = keys.generate_key()
    api.served = key_list(platform.key, [platform.key, other], at=ms(clock), kind="run")
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


@pytest.mark.parametrize(
    "mutate",
    [
        lambda e: e.update(kid="ffffffffffffffff"),  # kid mensonger
        lambda e: e.update(public_key_pem="not a key"),
        lambda e: e.update(not_after="tomorrow"),
    ],
)
def test_one_bad_entry_refuses_the_whole_list(ring, api, platform, clock, mutate):
    new = keys.generate_key()
    bad = entry(new)
    mutate(bad)
    api.served = key_list(platform.key, [platform.key, bad], at=ms(clock))
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


def test_empty_list_refused(ring, api, platform, clock):
    api.served = key_list(platform.key, [], at=ms(clock))
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


# ── legitimate rotation and revocation ────────────────────────────────────────


def test_rotation_a_endorses_b(
    ring, api, platform, clock, store, identity, emitter, policy, device_key
):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    proc = proc_for(ring, store, identity, emitter, policy, clock)
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock), key=b))
    assert set(ring.keys) == {platform.kid, keys.kid(b.public_key())}
    assert acks(store, device_key)[-1]["outcome"] == "accepted"
    # the old key still signs as long as it is listed
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock)))
    assert acks(store, device_key)[-1]["outcome"] == "accepted"


def test_revocation_a_removed_after_rotation(
    ring, api, platform, clock, store, identity, emitter, policy, device_key
):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    assert ring.refresh() is True
    clock.advance(3600)
    api.served = key_list(b, [b], at=ms(clock))  # B, now approved, removes A
    assert refresh_now(ring, clock) is True
    assert set(ring.keys) == {keys.kid(b.public_key())}
    proc = proc_for(ring, store, identity, emitter, policy, clock)
    clock.advance(PlatformKeyring.REFRESH_MIN_S)
    msg = run_cmd(platform, clock)
    proc.handle(TOPIC, platform.seal(msg))  # signed by A, the enrollment anchor
    (ack,) = acks(store, device_key)
    assert ack["outcome"] == "rejected" and ack["reason"].startswith("UNKNOWN_KID")
    assert store.get_run(msg["body"]["run_id"]) is None


def test_one_shot_revocation_a_signs_the_list_without_a(ring, api, platform, clock):
    """Leak of A: the platform publishes ``{B}`` signed by A; the device switches over in one reread."""
    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    assert ring.refresh() is True and set(ring.keys) == {keys.kid(b.public_key())}


def test_replay_of_an_older_list_refused(ring, api, platform, clock, caplog):
    b = keys.generate_key()
    old = key_list(b, [b, platform.key], at=ms(clock))  # signed by B, still listing A
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    assert ring.refresh() is True
    clock.advance(10)
    api.served = key_list(b, [b], at=ms(clock))
    assert refresh_now(ring, clock) is True
    api.served = old  # the intermediary replays an authentic but outdated list
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert refresh_now(ring, clock) is False
    assert set(ring.keys) == {keys.kid(b.public_key())}
    assert caplog.records[-1].reason == "ROLLBACK"


def test_lagging_replicas_same_content_without_noise(ring, api, platform, clock, caplog):
    api.served = key_list(platform.key, [platform.key], at=ms(clock))
    assert ring.refresh() is False  # same set: nothing changes
    api.served = key_list(platform.key, [platform.key], at=ms(clock) - 2000)
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert refresh_now(ring, clock) is False
    assert caplog.records == []


def test_not_after_bounds_the_key(ring, api, platform, clock):
    b = keys.generate_key()
    deadline = int(clock()) + 3600
    api.served = key_list(platform.key, [b, entry(platform.key, not_after=deadline)], at=ms(clock))
    assert ring.refresh() is True
    assert set(ring.keys) == {platform.kid, keys.kid(b.public_key())}
    clock.advance(3601)
    assert set(ring.keys) == {keys.kid(b.public_key())}


def test_debit_and_url(ring, api, platform, clock):
    api.served = key_list(platform.key, [platform.key], at=ms(clock))
    ring.refresh()
    assert ring.refresh() is False and len(api.calls) == 1  # at most one reread per 5 min
    assert api.calls[0] == ("GET", "https://api.example/api/v1/edge/keys")
    clock.advance(PlatformKeyring.REFRESH_MIN_S)
    ring.refresh()
    assert len(api.calls) == 2


def test_missing_network_keeps_the_keyring(ring, platform):
    def down(*a, **k):
        raise OSError("network absent")

    ring.http = down
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


# ── state on disk ────────────────────────────────────────────────────────────


def test_restart_state_persisted_as_0600(ring, api, platform, clock, config, identity):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    ring.refresh()
    clock.advance(60)
    api.served = key_list(b, [b], at=ms(clock))
    refresh_now(ring, clock)
    path = config.state_path / PLATFORM_KEYS_FILE
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    state = json.loads(path.read_text())
    assert state["format"] == 2 and state["device_id"] == DEVICE and state["at"] == ring.at
    assert "PRIVATE" not in path.read_text()
    again = PlatformKeyring(config, identity, http=Api(), clock=clock)
    # A (the anchor of identity.json) does not come back to life at restart
    assert set(again.keys) == {keys.kid(b.public_key())} and again.at == ring.at


def test_old_unendorsed_keyring_ignored(config, identity, platform, clock):
    """A key injected by the old agent (list format) is never taken over."""
    intruder = keys.generate_key()
    config.state_path.mkdir(parents=True)
    path = config.state_path / PLATFORM_KEYS_FILE
    path.write_text(json.dumps([entry(intruder)]))
    path.chmod(0o600)
    assert set(PlatformKeyring(config, identity, http=Api(), clock=clock).keys) == {platform.kid}


def test_keyring_with_broad_permissions_ignored(ring, api, platform, clock, config, identity):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    ring.refresh()
    path = config.state_path / PLATFORM_KEYS_FILE
    path.chmod(0o644)
    assert set(PlatformKeyring(config, identity, http=Api(), clock=clock).keys) == {platform.kid}


def test_keyring_of_another_enrollment_ignored(ring, api, platform, clock, config, identity):
    from dataclasses import replace

    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    ring.refresh()
    other = keys.generate_key()
    reenrolled = replace(
        identity,
        platform_kid=keys.kid(other.public_key()),
        platform_public_key=keys.public_key_pem(other.public_key()),
    )
    ring2 = PlatformKeyring(config, reenrolled, http=Api(), clock=clock)
    assert set(ring2.keys) == {keys.kid(other.public_key())}


def test_atomic_write_does_not_keep_tmp_permissions(ring, api, platform, clock, config):
    tmp = config.state_path / (PLATFORM_KEYS_FILE + ".tmp")
    tmp.write_text("{}")
    tmp.chmod(0o644)
    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    ring.refresh()
    path = config.state_path / PLATFORM_KEYS_FILE
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
