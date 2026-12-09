# SPDX-License-Identifier: Apache-2.0
"""Commandes : signature, adressage, échéance, idempotence (id et run_id), generation, politique."""

from __future__ import annotations

import uuid

import pytest
from conftest import DEVICE, TENANT, Keyring, events, spec

from graal_edge_agent import keys
from graal_edge_agent.commands import REJECT_BURST, CommandProcessor
from graal_edge_agent.protocol import topic_cmd

TOPIC = topic_cmd(TENANT, DEVICE)


@pytest.fixture
def keyring(platform):
    return Keyring(platform)


@pytest.fixture
def proc(store, identity, keyring, emitter, policy, clock):
    return CommandProcessor(
        store=store,
        identity=identity,
        keyring=keyring,
        emitter=emitter,
        policy=lambda: policy,
        clock=clock,
    )


def run_cmd(platform, clock, run_id=None, **spec_over):
    return platform.message(
        "run",
        {
            "run_id": run_id or str(uuid.uuid4()),
            "job_id": "j1",
            "project_id": "p1",
            "spec": spec(**spec_over),
        },
        not_after=int(clock()) + 3600,
    )


def acks(store, device_key):
    return [e["body"] for e in events(store, device_key, "ack")]


def test_run_valide_accepte(proc, platform, clock, store, device_key):
    msg = run_cmd(platform, clock)
    assert proc.handle(TOPIC, platform.seal(msg)) is True
    assert acks(store, device_key) == [{"message_id": msg["id"], "outcome": "accepted"}]
    run = store.get_run(msg["body"]["run_id"])
    assert run.status == "pending" and run.job_id == "j1" and run.not_after == msg["not_after"]


def test_evenement_ack_signe_par_le_device_et_adresse(proc, platform, clock, store, device_key):
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock)))
    (ack,) = events(store, device_key, "ack")
    assert ack["v"] == 1 and ack["tenant"] == TENANT and ack["device"] == DEVICE
    uuid.UUID(ack["id"])
    assert ack["at"] == int(clock() * 1000)


def test_signature_falsifiee_rejected(proc, platform, clock, store, device_key):
    msg = run_cmd(platform, clock)
    forged = platform.seal(msg, key=keys.generate_key(), kid=platform.kid)
    assert proc.handle(TOPIC, forged) is True
    (ack,) = acks(store, device_key)
    assert ack["message_id"] == msg["id"] and ack["outcome"] == "rejected"
    assert ack["reason"].startswith("BAD_SIGNATURE")
    assert store.get_run(msg["body"]["run_id"]) is None
    # un message non authentifié n'empoisonne pas l'idempotence : le vrai passe ensuite
    proc.handle(TOPIC, platform.seal(msg))
    assert acks(store, device_key)[-1]["outcome"] == "accepted"


def test_kid_inconnu_rejected_apres_relecture_des_cles(
    proc, platform, clock, store, device_key, keyring
):
    msg = run_cmd(platform, clock)
    other = keys.generate_key()
    proc.handle(TOPIC, platform.seal(msg, key=other))
    assert keyring.refreshes == 1
    assert acks(store, device_key)[0]["reason"].startswith("UNKNOWN_KID")


def test_rotation_de_cle_acceptee_apres_relecture(
    proc, platform, clock, store, device_key, keyring
):
    new = keys.generate_key()
    keyring.extra = {keys.kid(new.public_key()): new.public_key()}
    msg = run_cmd(platform, clock)
    proc.handle(TOPIC, platform.seal(msg, key=new))
    assert acks(store, device_key)[0]["outcome"] == "accepted"


@pytest.mark.parametrize(
    "over,reason",
    [
        ({"device": "autre-device"}, "WRONG_DEVICE"),
        ({"tenant": "autre-locataire"}, "WRONG_TENANT"),
    ],
)
def test_mauvais_destinataire_rejected(proc, platform, clock, store, device_key, over, reason):
    msg = run_cmd(platform, clock)
    msg.update(over)
    proc.handle(TOPIC, platform.seal(msg))
    assert acks(store, device_key)[0]["reason"].startswith(reason)
    assert store.runs() == []


def test_mauvais_sujet_rejected(proc, platform, clock, store, device_key):
    proc.handle(f"graal/v1/{TENANT}/autre/cmd", platform.seal(run_cmd(platform, clock)))
    assert acks(store, device_key)[0]["reason"].startswith("TOPIC_MISMATCH")


def test_version_et_kind_inconnus(proc, platform, clock, store, device_key):
    msg = run_cmd(platform, clock)
    msg["v"] = 2
    proc.handle(TOPIC, platform.seal(msg))
    proc.handle(TOPIC, platform.seal(platform.message("reboot", {})))
    reasons = [a["reason"].split(":")[0] for a in acks(store, device_key)]
    assert reasons == ["BAD_VERSION", "UNKNOWN_KIND"]


def test_not_after_depasse_expired(proc, platform, clock, store, device_key):
    msg = run_cmd(platform, clock)
    msg["not_after"] = int(clock()) - 1
    proc.handle(TOPIC, platform.seal(msg))
    ack = acks(store, device_key)[0]
    assert ack["outcome"] == "expired" and ack["reason"].startswith("RUN_EXPIRED")
    assert store.get_run(msg["body"]["run_id"]) is None


def test_meme_id_ignore(proc, platform, clock, store, device_key):
    raw = platform.seal(run_cmd(platform, clock))
    proc.handle(TOPIC, raw)
    assert proc.handle(TOPIC, raw) is True  # PUBACK quand même : le broker cesse de la redonner
    assert len(acks(store, device_key)) == 1


def test_meme_run_id_nouvel_id_duplicate(proc, platform, clock, store, device_key):
    run_id = str(uuid.uuid4())
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock, run_id)))
    again = run_cmd(platform, clock, run_id)
    proc.handle(TOPIC, platform.seal(again))
    ack = acks(store, device_key)[-1]
    assert ack == {
        "message_id": again["id"],
        "outcome": "duplicate",
        "reason": ack["reason"],
    } and ack["reason"].startswith("RUN_ALREADY_KNOWN")
    assert len(store.runs()) == 1


def test_idempotence_survit_au_redemarrage(
    tmp_path, identity, keyring, device_key, policy, clock, platform
):
    from graal_edge_agent.events import Emitter
    from graal_edge_agent.store import Store

    raw = platform.seal(run_cmd(platform, clock))
    for _ in range(2):
        s = Store(tmp_path / "agent.db")
        p = CommandProcessor(
            store=s,
            identity=identity,
            keyring=keyring,
            emitter=Emitter(s, identity, device_key, clock),
            policy=lambda: policy,
            clock=clock,
        )
        p.handle(TOPIC, raw)
        n = len(events(s, device_key, "ack"))
        s.close()
    assert n == 1


@pytest.mark.parametrize(
    "over,reason",
    [
        ({"image": "docker.io/library/python:3.12"}, "POLICY_REGISTRY_DENIED"),
        ({"image": "harbor.example/graalevil/x@sha256:" + "b" * 64}, "POLICY_REGISTRY_DENIED"),
        ({"resources": {"cpu": "4", "memory": "1Gi"}}, "POLICY_CPU_EXCEEDED"),
        ({"resources": {"cpu": "1", "memory": "8Gi"}}, "POLICY_MEMORY_EXCEEDED"),
        ({"type": "spark"}, "SPEC_INVALID"),
        ({"mode": "service"}, "SPEC_INVALID"),
        ({"files": [{"path": "../etc/passwd", "content_b64": ""}]}, "SPEC_INVALID"),
        ({"env": {"GRAAL_EDGE_RUN_ID": "x"}}, "SPEC_INVALID"),
    ],
)
def test_politique_et_spec_refus_motives(proc, platform, clock, store, device_key, over, reason):
    msg = run_cmd(platform, clock, **over)
    proc.handle(TOPIC, platform.seal(msg))
    ack = acks(store, device_key)[0]
    assert ack["outcome"] == "rejected" and ack["reason"].startswith(reason), ack
    assert store.runs() == []


def test_cancel_d_un_run_actif(proc, platform, clock, store, device_key):
    msg = run_cmd(platform, clock)
    run_id = msg["body"]["run_id"]
    proc.handle(TOPIC, platform.seal(msg))
    cancel = platform.message("cancel", {"run_id": run_id})
    proc.handle(TOPIC, platform.seal(cancel))
    assert store.get_run(run_id).status == "killed"
    runs = [e["body"] for e in events(store, device_key, "run")]
    assert runs == [{"run_id": run_id, "status": "killed", "reason": "CANCELLED"}]
    assert acks(store, device_key)[-1] == {"message_id": cancel["id"], "outcome": "accepted"}


def test_cancel_run_inconnu(proc, platform, store, device_key):
    proc.handle(TOPIC, platform.seal(platform.message("cancel", {"run_id": str(uuid.uuid4())})))
    assert acks(store, device_key)[0]["reason"].startswith("UNKNOWN_RUN")


def test_rejets_non_authentifies_bornes_en_debit(proc, platform, clock, store, device_key):
    evil = keys.generate_key()
    for _ in range(REJECT_BURST + 10):
        proc.handle(TOPIC, platform.seal(run_cmd(platform, clock), key=evil, kid=platform.kid))
    assert len(acks(store, device_key)) == REJECT_BURST
    clock.advance(61)
    proc.handle(TOPIC, platform.seal(run_cmd(platform, clock), key=evil, kid=platform.kid))
    assert len(acks(store, device_key)) == REJECT_BURST + 1


# ── desired ──────────────────────────────────────────────────────────────────


def service(run_id, **over):
    return {
        **spec(mode="service", ports=[{"name": "http", "port": 8080}], **over),
        "run_id": run_id,
    }


def desired(platform, generation, services):
    return platform.message("desired", {"services": services}, generation=generation)


def test_desired_cree_met_a_jour_et_supprime(proc, platform, store, device_key):
    a, b = str(uuid.uuid4()), str(uuid.uuid4())
    proc.handle(TOPIC, platform.seal(desired(platform, 1, [service(a), service(b)])))
    assert {r.run_id for r in store.runs(active=True)} == {a, b}
    assert store.generation_applied == 1
    digest_a = store.get_run(a).digest
    store.set_status(a, "running", 0)
    store.set_status(b, "running", 0)

    proc.handle(TOPIC, platform.seal(desired(platform, 2, [service(a, env={"CLE": "nouvelle"})])))
    assert store.get_run(a).digest != digest_a and store.get_run(a).status == "pending"
    assert store.get_run(b).status == "killed"
    runs = [e["body"] for e in events(store, device_key, "run")]
    assert runs == [{"run_id": b, "status": "killed", "reason": "REMOVED_FROM_DESIRED"}]
    assert store.generation_applied == 2
    # une présence part tout de suite avec generation_applied à jour
    assert events(store, device_key, "presence")[-1]["body"]["generation_applied"] == 2


def test_desired_spec_identique_ne_relance_pas(proc, platform, store):
    a = str(uuid.uuid4())
    proc.handle(TOPIC, platform.seal(desired(platform, 1, [service(a)])))
    store.set_status(a, "running", 0)
    proc.handle(TOPIC, platform.seal(desired(platform, 2, [service(a)])))
    assert store.get_run(a).status == "running"


@pytest.mark.parametrize("generation", [3, 2])
def test_generation_inferieure_ou_egale_ignoree(proc, platform, store, device_key, generation):
    a = str(uuid.uuid4())
    proc.handle(TOPIC, platform.seal(desired(platform, 3, [service(a)])))
    old = desired(platform, generation, [])
    proc.handle(TOPIC, platform.seal(old))
    assert store.generation_applied == 3
    assert store.get_run(a).status == "pending"  # rien supprimé
    ack = acks(store, device_key)[-1]
    assert ack["message_id"] == old["id"] and ack["outcome"] == "duplicate"
    assert ack["reason"].startswith("STALE_GENERATION")


def test_desired_service_hors_politique(proc, platform, store, device_key):
    ok, bad = str(uuid.uuid4()), str(uuid.uuid4())
    proc.handle(
        TOPIC, platform.seal(desired(platform, 1, [service(ok), service(bad, image="evil.io/x:1")]))
    )
    assert {r.run_id for r in store.runs(active=True)} == {ok}
    assert store.generation_applied == 1  # pas de boucle presence → desired
    ack = acks(store, device_key)[-1]
    assert (
        ack["outcome"] == "rejected"
        and bad in ack["reason"]
        and "POLICY_REGISTRY_DENIED" in ack["reason"]
    )
    failed = [e["body"] for e in events(store, device_key, "run")]
    assert failed[0]["run_id"] == bad and failed[0]["status"] == "failed"


def test_desired_sans_generation_rejected(proc, platform, store, device_key):
    proc.handle(TOPIC, platform.seal(platform.message("desired", {"services": []})))
    assert acks(store, device_key)[0]["reason"].startswith("MALFORMED")
    assert store.generation_applied == 0
