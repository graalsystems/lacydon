# SPDX-License-Identifier: Apache-2.0
"""Suivi local sur un faux k3s : application, statuts, résultats, logs, réconciliation, ménage."""

from __future__ import annotations

import uuid

import pytest
from conftest import DEVICE, TENANT, Keyring, events, spec

from graal_edge_agent.commands import CommandProcessor
from graal_edge_agent.k8s import object_name
from graal_edge_agent.logship import decode_log_body
from graal_edge_agent.protocol import topic_cmd
from graal_edge_agent.tracker import Tracker

TOPIC = topic_cmd(TENANT, DEVICE)


@pytest.fixture
def tracker(config, store, backend, emitter, policy, clock):
    return Tracker(
        config=config,
        store=store,
        backend=backend,
        emitter=emitter,
        policy=lambda: policy,
        clock=clock,
    )


@pytest.fixture
def proc(store, identity, platform, emitter, policy, clock):
    return CommandProcessor(
        store=store,
        identity=identity,
        keyring=Keyring(platform),
        emitter=emitter,
        policy=lambda: policy,
        clock=clock,
    )


def accept(proc, platform, clock, **over):
    run_id = str(uuid.uuid4())
    msg = platform.message(
        "run", {"run_id": run_id, "spec": spec(**over)}, not_after=int(clock()) + 60
    )
    proc.handle(TOPIC, platform.seal(msg))
    return run_id


def run_events(store, device_key):
    return [e["body"] for e in sorted(events(store, device_key, "run"), key=lambda e: e["at"])]


def test_run_accepte_puis_applique(proc, tracker, platform, clock, backend, store):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    assert ("Job", object_name(run_id)) in backend.objects
    assert ("ConfigMap", object_name(run_id) + "-files") in backend.objects
    assert ("NetworkPolicy", object_name(run_id) + "-deny-ingress") in backend.objects
    assert backend.ensured[0]["metadata"]["name"] == "graal-edge-runner"
    assert store.get_run(run_id).status == "applied"


def test_k3s_indisponible_reessaye(proc, tracker, platform, clock, backend, store):
    run_id = accept(proc, platform, clock)
    backend.fail_apply = RuntimeError("connexion refusée")
    tracker.apply_pending()
    assert store.get_run(run_id).status == "pending"
    backend.fail_apply = None
    tracker.apply_pending()
    assert store.get_run(run_id).status == "applied"


def test_echeance_depassee_avant_lancement(
    proc, tracker, platform, clock, backend, store, device_key
):
    accept(proc, platform, clock)
    clock.advance(120)
    tracker.apply_pending()
    assert backend.applied == []
    assert run_events(store, device_key)[0]["status"] == "failed"
    assert run_events(store, device_key)[0]["reason"].startswith("RUN_EXPIRED")


def test_cycle_complet_running_complete_resultats_logs(
    proc, tracker, platform, clock, backend, store, device_key
):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    pod = f"{object_name(run_id)}-abcde"
    backend.add_pod(run_id, pod, "Running")
    backend.logs[pod] = "2026-10-19T10:00:00Z début"
    tracker.sync()
    tracker.ship_logs()
    backend.add_pod(run_id, pod, "Succeeded", exit_code=0)
    backend.logs[pod] += (
        '\n2026-10-19T10:00:01Z fin\n2026-10-19T10:00:02Z GRAAL_RUN_RESULTS {"rows":3}'
    )
    backend.set_job_condition(run_id, "Complete")
    tracker.sync()
    assert run_events(store, device_key) == [
        {"run_id": run_id, "status": "running"},
        {"run_id": run_id, "status": "complete", "exit_code": 0, "results": {"rows": 3}},
    ]
    logs = sorted((e["body"] for e in events(store, device_key, "log")), key=lambda b: b["seq"])
    assert [b["seq"] for b in logs] == [1, 2]
    assert [x["l"] for b in logs for x in decode_log_body(b)] == [
        "début",
        "fin",
        'GRAAL_RUN_RESULTS {"rows":3}',
    ]
    assert store.get_run(run_id).status == "complete"
    tracker.sync()  # un statut terminal ne se réémet pas
    assert len(run_events(store, device_key)) == 2


def test_echec_avec_code_de_sortie(proc, tracker, platform, clock, backend, store, device_key):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    backend.add_pod(run_id, "p", "Failed", exit_code=3)
    backend.set_job_condition(run_id, "Failed", "BackoffLimitExceeded")
    tracker.sync()
    final = run_events(store, device_key)[-1]
    assert final["status"] == "failed" and final["exit_code"] == 3
    assert final["reason"].startswith("EXIT_CODE")


def test_echeance_du_job(proc, tracker, platform, clock, backend, store, device_key):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    backend.set_job_condition(run_id, "Failed", "DeadlineExceeded")
    tracker.sync()
    final = run_events(store, device_key)[-1]
    assert final["status"] == "failed" and final["reason"].startswith("TIMEOUT")


def test_image_invalide_echoue_tout_de_suite(
    proc, tracker, platform, clock, backend, store, device_key
):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    backend.add_pod(run_id, "p", "Pending", waiting="InvalidImageName")
    tracker.sync()
    assert run_events(store, device_key)[-1]["reason"].startswith("POD_INVALIDIMAGENAME")
    assert run_id in backend.deleted


def test_job_disparu(proc, tracker, platform, clock, backend, store, device_key):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    del backend.objects[("Job", object_name(run_id))]
    tracker.sync()
    assert store.get_run(run_id).status == "applied"  # pas tout de suite
    clock.advance(121)
    tracker.sync()
    assert run_events(store, device_key)[-1]["reason"].startswith("JOB_LOST")


def test_plafond_de_logs_par_run(
    proc, tracker, platform, clock, backend, store, device_key, config
):
    config.log_max_lines_per_run = 10
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    backend.add_pod(run_id, "p", "Running")
    backend.logs["p"] = "\n".join(f"2026-10-19T10:00:{i:02d}Z l{i}" for i in range(30))
    tracker.ship_logs()
    tracker.ship_logs()
    lines = [x for e in events(store, device_key, "log") for x in decode_log_body(e["body"])]
    assert len(lines) == 10 and lines[-1]["s"] == "agent"
    assert store.get_run(run_id).log_lines == 10


def test_annulation_supprime_les_objets(proc, tracker, platform, clock, backend, store):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    proc.handle(TOPIC, platform.seal(platform.message("cancel", {"run_id": run_id})))
    tracker.sync()
    tracker.gc()
    assert not [k for k in backend.objects if run_id in k[1]]


def test_menage_garde_un_job_termine_mais_supprime_les_orphelins(
    proc, tracker, platform, clock, backend, store
):
    run_id = accept(proc, platform, clock)
    tracker.apply_pending()
    backend.set_job_condition(run_id, "Complete")
    tracker.sync()
    tracker.gc()
    assert ("Job", object_name(run_id)) in backend.objects  # le TTL (7 j) s'en charge
    del backend.objects[("Job", object_name(run_id))]  # TTL passé
    tracker.gc()
    assert not [k for k in backend.objects if run_id in k[1]]


# ── réconciliation de l'état désiré ──────────────────────────────────────────


def svc(run_id, **over):
    return {
        **spec(mode="service", ports=[{"name": "http", "port": 8080}], **over),
        "run_id": run_id,
    }


def push_desired(proc, platform, generation, services):
    proc.handle(
        TOPIC,
        platform.seal(platform.message("desired", {"services": services}, generation=generation)),
    )


def test_reconciliation_desired(proc, tracker, platform, backend, store, device_key):
    a, b = str(uuid.uuid4()), str(uuid.uuid4())
    push_desired(proc, platform, 1, [svc(a), svc(b)])
    tracker.apply_pending()
    for rid in (a, b):
        assert ("Deployment", object_name(rid)) in backend.objects
        assert ("Service", object_name(rid)) in backend.objects
        backend.objects[("Deployment", object_name(rid))]["status"] = {"availableReplicas": 1}
    tracker.sync()
    assert {e["run_id"] for e in run_events(store, device_key) if e["status"] == "running"} == {
        a,
        b,
    }

    # gen 2 : a modifié, b retiré
    push_desired(proc, platform, 2, [svc(a, env={"CLE": "v2"})])
    tracker.apply_pending()
    tracker.gc()
    dep = backend.objects[("Deployment", object_name(a))]
    env = {e["name"]: e["value"] for e in dep["spec"]["template"]["spec"]["containers"][0]["env"]}
    assert env["CLE"] == "v2"
    assert not [k for k in backend.objects if b in k[1]]
    assert {"run_id": b, "status": "killed", "reason": "REMOVED_FROM_DESIRED"} in run_events(
        store, device_key
    )


def test_service_supprime_a_la_main_est_recree(proc, tracker, platform, backend, store):
    a = str(uuid.uuid4())
    push_desired(proc, platform, 1, [svc(a)])
    tracker.apply_pending()
    del backend.objects[("Deployment", object_name(a))]
    tracker.sync()
    assert store.get_run(a).status == "pending"
    tracker.apply_pending()
    assert ("Deployment", object_name(a)) in backend.objects


def test_politique_resserree_apres_l_ack(
    proc, tracker, platform, clock, backend, store, device_key, policy
):
    from graal_edge_agent.policy import Policy

    accept(proc, platform, clock)
    tracker.policy = lambda: Policy()  # policy.yaml vidé entre l'ack et l'application
    tracker.apply_pending()
    assert backend.applied == []
    assert run_events(store, device_key)[-1]["reason"].startswith("RUN_REJECTED")
