# SPDX-License-Identifier: Apache-2.0
"""Trousseau de la plateforme (§3.1) : ancre d'enrôlement, endossement, révocation, anti-rejeu, état
0600. Le cas d'attaque : un proxy qui déchiffre le TLS sert sa propre liste de clés."""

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
    """Ce que doit rendre ``GET /api/v1/edge/keys`` : une enveloppe §3 de ``kind: keys``."""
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
    """``GET /edge/keys`` : rend ``served`` (modifiable entre deux appels)."""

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


# ── l'attaque : une liste servie par un intermédiaire ─────────────────────────


def test_liste_non_signee_ignoree(ring, api, platform, clock, caplog):
    """Compatibilité : l'ancien format ``{keys: [...]}`` n'ajoute plus rien."""
    intruder = keys.generate_key()
    api.served = {"keys": [entry(intruder)]}
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert ring.refresh() is False
    assert set(ring.keys) == {platform.kid}
    assert [r.reason for r in caplog.records] == ["UNSIGNED"]


def test_champ_keys_en_clair_a_cote_de_l_enveloppe_ignore(ring, api, platform, clock):
    """Contrat additif : un ``keys`` nu laissé au premier niveau ne compte pas, seule l'enveloppe."""
    intruder = keys.generate_key()
    api.served = {**key_list(platform.key, [platform.key], at=ms(clock)), "keys": [entry(intruder)]}
    ring.refresh()
    assert set(ring.keys) == {platform.kid}


def test_liste_falsifiee_refusee(ring, api, platform, clock, caplog):
    """Une liste légitime (signée par l'ancre) dont un intermédiaire réécrit le contenu."""
    intruder = keys.generate_key()
    good = key_list(platform.key, [platform.key], at=ms(clock))
    forged = json.loads(base64.b64decode(good["payload"]))
    forged["body"]["keys"].append(entry(intruder))
    api.served = {**good, "payload": base64.b64encode(json.dumps(forged).encode()).decode()}
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert ring.refresh() is False
    assert set(ring.keys) == {platform.kid}
    assert caplog.records[-1].reason == "BAD_SIGNATURE"


def test_liste_signee_par_une_cle_inconnue_refusee(ring, api, platform, clock, caplog):
    intruder = keys.generate_key()
    api.served = key_list(intruder, [platform.key, intruder], at=ms(clock))
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert ring.refresh() is False
    assert set(ring.keys) == {platform.kid}
    assert caplog.records[-1].reason == "UNKNOWN_SIGNER"


def test_commande_de_l_intrus_rejetee_unknown_kid(
    ring, api, platform, clock, store, identity, emitter, policy, device_key
):
    """De bout en bout : l'intrus sert sa liste PUIS signe un ``run`` ; rien ne s'exécute."""
    intruder = keys.generate_key()
    api.served = key_list(intruder, [intruder], at=ms(clock))
    proc = proc_for(ring, store, identity, emitter, policy, clock)
    msg = run_cmd(platform, clock)
    proc.handle(TOPIC, platform.seal(msg, key=intruder))
    assert len(api.calls) == 1  # la liste a bien été relue sur le kid inconnu
    (ack,) = acks(store, device_key)
    assert ack["outcome"] == "rejected" and ack["reason"].startswith("UNKNOWN_KID")
    assert store.get_run(msg["body"]["run_id"]) is None


def test_enveloppe_d_un_autre_kind_refusee(ring, api, platform, clock):
    """Une commande signée par la plateforme n'est pas une liste de clés."""
    other = keys.generate_key()
    api.served = key_list(platform.key, [platform.key, other], at=ms(clock), kind="run")
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


@pytest.mark.parametrize(
    "mutate",
    [
        lambda e: e.update(kid="ffffffffffffffff"),  # kid mensonger
        lambda e: e.update(public_key_pem="pas une clé"),
        lambda e: e.update(not_after="demain"),
    ],
)
def test_une_entree_fausse_refuse_toute_la_liste(ring, api, platform, clock, mutate):
    new = keys.generate_key()
    bad = entry(new)
    mutate(bad)
    api.served = key_list(platform.key, [platform.key, bad], at=ms(clock))
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


def test_liste_vide_refusee(ring, api, platform, clock):
    api.served = key_list(platform.key, [], at=ms(clock))
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


# ── rotation et révocation légitimes ──────────────────────────────────────────


def test_rotation_a_endosse_b(
    ring, api, platform, clock, store, identity, emitter, policy, device_key
):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    proc = proc_for(ring, store, identity, emitter, policy, clock)
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock), key=b))
    assert set(ring.keys) == {platform.kid, keys.kid(b.public_key())}
    assert acks(store, device_key)[-1]["outcome"] == "accepted"
    # l'ancienne clé signe encore tant qu'elle est listée
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock)))
    assert acks(store, device_key)[-1]["outcome"] == "accepted"


def test_revocation_a_retiree_apres_rotation(
    ring, api, platform, clock, store, identity, emitter, policy, device_key
):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    assert ring.refresh() is True
    clock.advance(3600)
    api.served = key_list(b, [b], at=ms(clock))  # B, désormais approuvée, retire A
    assert refresh_now(ring, clock) is True
    assert set(ring.keys) == {keys.kid(b.public_key())}
    proc = proc_for(ring, store, identity, emitter, policy, clock)
    clock.advance(PlatformKeyring.REFRESH_MIN_S)
    msg = run_cmd(platform, clock)
    proc.handle(TOPIC, platform.seal(msg))  # signée par A, l'ancre d'enrôlement
    (ack,) = acks(store, device_key)
    assert ack["outcome"] == "rejected" and ack["reason"].startswith("UNKNOWN_KID")
    assert store.get_run(msg["body"]["run_id"]) is None


def test_revocation_d_un_coup_a_signe_la_liste_sans_a(ring, api, platform, clock):
    """Fuite de A : la plateforme publie ``{B}`` signée par A ; le device bascule en une relecture."""
    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    assert ring.refresh() is True and set(ring.keys) == {keys.kid(b.public_key())}


def test_rejeu_d_une_liste_plus_ancienne_refuse(ring, api, platform, clock, caplog):
    b = keys.generate_key()
    old = key_list(b, [b, platform.key], at=ms(clock))  # signée par B, encore listant A
    api.served = key_list(platform.key, [b, platform.key], at=ms(clock))
    assert ring.refresh() is True
    clock.advance(10)
    api.served = key_list(b, [b], at=ms(clock))
    assert refresh_now(ring, clock) is True
    api.served = old  # l'intermédiaire rejoue une liste authentique mais périmée
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert refresh_now(ring, clock) is False
    assert set(ring.keys) == {keys.kid(b.public_key())}
    assert caplog.records[-1].reason == "ROLLBACK"


def test_repliques_decalees_meme_contenu_sans_bruit(ring, api, platform, clock, caplog):
    api.served = key_list(platform.key, [platform.key], at=ms(clock))
    assert ring.refresh() is False  # même ensemble : rien ne change
    api.served = key_list(platform.key, [platform.key], at=ms(clock) - 2000)
    with caplog.at_level(logging.WARNING, "graal_edge_agent.enroll"):
        assert refresh_now(ring, clock) is False
    assert caplog.records == []


def test_not_after_borne_la_cle(ring, api, platform, clock):
    b = keys.generate_key()
    deadline = int(clock()) + 3600
    api.served = key_list(platform.key, [b, entry(platform.key, not_after=deadline)], at=ms(clock))
    assert ring.refresh() is True
    assert set(ring.keys) == {platform.kid, keys.kid(b.public_key())}
    clock.advance(3601)
    assert set(ring.keys) == {keys.kid(b.public_key())}


def test_debit_et_url(ring, api, platform, clock):
    api.served = key_list(platform.key, [platform.key], at=ms(clock))
    ring.refresh()
    assert ring.refresh() is False and len(api.calls) == 1  # au plus une relecture par 5 min
    assert api.calls[0] == ("GET", "https://api.example/api/v1/edge/keys")
    clock.advance(PlatformKeyring.REFRESH_MIN_S)
    ring.refresh()
    assert len(api.calls) == 2


def test_reseau_absent_garde_le_trousseau(ring, platform):
    def down(*a, **k):
        raise OSError("réseau absent")

    ring.http = down
    assert ring.refresh() is False and set(ring.keys) == {platform.kid}


# ── état sur disque ──────────────────────────────────────────────────────────


def test_redemarrage_etat_persiste_en_0600(ring, api, platform, clock, config, identity):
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
    # A (l'ancre de identity.json) ne ressuscite pas au redémarrage
    assert set(again.keys) == {keys.kid(b.public_key())} and again.at == ring.at


def test_ancien_trousseau_non_endosse_ignore(config, identity, platform, clock):
    """Une clé injectée par l'ancien agent (format liste) n'est jamais reprise."""
    intruder = keys.generate_key()
    config.state_path.mkdir(parents=True)
    path = config.state_path / PLATFORM_KEYS_FILE
    path.write_text(json.dumps([entry(intruder)]))
    path.chmod(0o600)
    assert set(PlatformKeyring(config, identity, http=Api(), clock=clock).keys) == {platform.kid}


def test_trousseau_aux_droits_larges_ignore(ring, api, platform, clock, config, identity):
    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    ring.refresh()
    path = config.state_path / PLATFORM_KEYS_FILE
    path.chmod(0o644)
    assert set(PlatformKeyring(config, identity, http=Api(), clock=clock).keys) == {platform.kid}


def test_trousseau_d_un_autre_enrolement_ignore(ring, api, platform, clock, config, identity):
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


def test_ecriture_atomique_ne_garde_pas_les_droits_d_un_tmp(ring, api, platform, clock, config):
    tmp = config.state_path / (PLATFORM_KEYS_FILE + ".tmp")
    tmp.write_text("{}")
    tmp.chmod(0o644)
    b = keys.generate_key()
    api.served = key_list(platform.key, [b], at=ms(clock))
    ring.refresh()
    path = config.state_path / PLATFORM_KEYS_FILE
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
