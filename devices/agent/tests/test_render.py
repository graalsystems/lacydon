# SPDX-License-Identifier: Apache-2.0
"""Rendu EdgeRunSpec → objets Kubernetes : chaque champ PSA restricted exigé, sur chaque gabarit."""

from __future__ import annotations

import base64
import uuid

import pytest
from conftest import spec

from graal_edge_agent.k8s import LABEL_RUN, TTL_AFTER_FINISHED_S, render, runner_service_account
from graal_edge_agent.policy import Policy
from graal_edge_agent.spec import EdgeRunSpec

RUN_ID = str(uuid.uuid4())


def objects(policy, **over):
    s = EdgeRunSpec.from_dict(spec(**over))
    return {
        o["kind"]: o
        for o in render(
            RUN_ID,
            s,
            policy.check(s),
            policy,
            namespace="graal-run",
            service_account="graal-edge-runner",
        )
    }


def pod_spec(obj):
    return obj["spec"]["template"]["spec"]


@pytest.fixture(params=["batch", "service"])
def workload(request, policy):
    over = {"mode": request.param}
    if request.param == "service":
        over["ports"] = [{"name": "http", "port": 8080}]
    objs = objects(policy, **over)
    return objs["Job" if request.param == "batch" else "Deployment"]


def test_pod_psa_restricted_complet(workload):
    ps = pod_spec(workload)
    sc = ps["securityContext"]
    assert sc["runAsNonRoot"] is True
    assert isinstance(sc["runAsUser"], int) and sc["runAsUser"] > 0
    assert sc["seccompProfile"] == {"type": "RuntimeDefault"}
    assert ps["automountServiceAccountToken"] is False
    assert ps["serviceAccountName"] == "graal-edge-runner"
    assert ps["enableServiceLinks"] is False
    assert "hostNetwork" not in ps and "hostPID" not in ps and "hostIPC" not in ps
    for c in ps["containers"] + ps.get("initContainers", []):
        csc = c["securityContext"]
        assert csc["allowPrivilegeEscalation"] is False
        assert csc["privileged"] is False
        assert csc["capabilities"] == {"drop": ["ALL"]}
        assert csc["seccompProfile"] == {"type": "RuntimeDefault"}
        assert csc["readOnlyRootFilesystem"] is True
        assert csc["runAsNonRoot"] is True and csc["runAsUser"] > 0
        assert "add" not in csc["capabilities"]


def test_volumes_graal_ro_et_tmp_emptydir(workload):
    ps = pod_spec(workload)
    mounts = {m["mountPath"]: m for m in ps["containers"][0]["volumeMounts"]}
    assert mounts["/graal"]["readOnly"] is True
    assert "readOnly" not in mounts["/tmp"]
    volumes = {v["name"]: v for v in ps["volumes"]}
    assert "emptyDir" in volumes[mounts["/tmp"]["name"]]
    cm = volumes[mounts["/graal"]["name"]]["configMap"]
    assert cm["name"] == f"graal-run-{RUN_ID}-files"
    assert cm["items"] == [{"key": "f0", "path": "run.sh", "mode": 0o555}]
    assert not any("hostPath" in v or "secret" in v for v in ps["volumes"])


def test_labels_run_id_partout(policy):
    for obj in objects(policy).values():
        assert obj["metadata"]["labels"][LABEL_RUN] == RUN_ID
        assert obj["metadata"]["namespace"] == "graal-run"
    job = objects(policy)["Job"]
    assert job["spec"]["template"]["metadata"]["labels"][LABEL_RUN] == RUN_ID


def test_job_echeance_ttl_et_aucune_relance(policy):
    job = objects(policy, timeout_s=1234)["Job"]
    assert job["spec"]["activeDeadlineSeconds"] == 1234
    assert job["spec"]["ttlSecondsAfterFinished"] == TTL_AFTER_FINISHED_S == 7 * 24 * 3600
    assert job["spec"]["backoffLimit"] == 0
    assert pod_spec(job)["restartPolicy"] == "Never"


def test_conteneur_image_commande_env_ressources(policy):
    c = pod_spec(objects(policy)["Job"])["containers"][0]
    assert c["image"] == spec()["image"] and c["command"] == ["/bin/sh", "/graal/run.sh"]
    env = {e["name"]: e["value"] for e in c["env"]}
    assert env["CLE"] == "valeur" and env["HOME"] == "/tmp" and env["GRAAL_EDGE_RUN_ID"] == RUN_ID
    assert not any("valueFrom" in e for e in c["env"])  # aucun Secret en v1
    assert c["resources"] == {
        "requests": {"cpu": "500m", "memory": "512Mi"},
        "limits": {"cpu": "500m", "memory": "512Mi"},
    }


def test_configmap_des_fichiers(policy):
    cm = objects(policy)["ConfigMap"]
    assert base64.b64decode(cm["binaryData"]["f0"]) == b"echo ok"
    assert cm["metadata"]["name"] == f"graal-run-{RUN_ID}-files"


def test_networkpolicy_refuse_toute_entree(policy):
    np = objects(policy)["NetworkPolicy"]
    assert np["spec"]["policyTypes"] == ["Ingress"]
    assert np["spec"]["ingress"] == []
    assert np["spec"]["podSelector"] == {"matchLabels": {LABEL_RUN: RUN_ID}}


def test_service_deployment_et_service(policy):
    objs = objects(policy, mode="service", ports=[{"name": "http", "port": 8080}])
    assert "Job" not in objs
    dep, svc = objs["Deployment"], objs["Service"]
    assert pod_spec(dep)["restartPolicy"] == "Always"
    assert dep["spec"]["replicas"] == 1
    assert "activeDeadlineSeconds" not in dep["spec"]
    assert svc["spec"]["selector"] == {LABEL_RUN: RUN_ID} and svc["spec"]["type"] == "ClusterIP"
    assert svc["spec"]["ports"][0]["port"] == 8080
    assert objs["NetworkPolicy"]["spec"]["ingress"] == []


def test_entree_de_service_ouverte_seulement_par_la_politique():
    p = Policy.from_dict(
        {"allowed_registries": ["harbor.example"], "service_ingress_cidrs": ["10.0.0.0/8"]}
    )
    np = objects(p, mode="service", ports=[{"name": "http", "port": 8080}])["NetworkPolicy"]
    assert np["spec"]["ingress"] == [
        {
            "from": [{"ipBlock": {"cidr": "10.0.0.0/8"}}],
            "ports": [{"protocol": "TCP", "port": 8080}],
        }
    ]


def test_uid_de_la_politique():
    p = Policy.from_dict({"allowed_registries": ["harbor.example"], "run_as_user": 2000})
    ps = pod_spec(objects(p)["Job"])
    assert ps["securityContext"]["runAsUser"] == 2000
    assert ps["containers"][0]["securityContext"]["runAsUser"] == 2000


def test_serviceaccount_sans_jeton():
    sa = runner_service_account("graal-run", "graal-edge-runner")
    assert sa["automountServiceAccountToken"] is False
