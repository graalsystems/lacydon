# SPDX-License-Identifier: Apache-2.0
"""Politique locale : registres, types, plafonds, défauts, fichier absent ou invalide."""

from __future__ import annotations

import pytest
from conftest import IMAGE, spec

from graal_edge_agent.agent import PolicyHolder
from graal_edge_agent.policy import Policy, PolicyError
from graal_edge_agent.spec import EdgeRunSpec, SpecError, parse_cpu, parse_memory


def s(**over):
    return EdgeRunSpec.from_dict(spec(**over))


def reason(policy, **over):
    with pytest.raises(PolicyError) as e:
        policy.check(s(**over))
    return e.value.reason


def test_fichier_absent_refuse_tout(tmp_path):
    policy = Policy.load(str(tmp_path / "absent.yaml"))
    assert reason(policy) == "POLICY_REGISTRY_DENIED"


@pytest.mark.parametrize(
    "image,ok",
    [
        (IMAGE, True),
        ("harbor.example/graal", True),
        ("harbor.example/graal/sous/chemin:1", True),
        ("harbor.example/graalevil/x:1", False),
        ("harbor.example.evil.com/graal/x:1", False),
        ("evil.io/harbor.example/graal/x:1", False),
    ],
)
def test_registre_par_frontiere_de_segment(policy, image, ok):
    assert policy.registry_allowed(image) is ok


def test_types_autorises(policy):
    restricted = Policy.from_dict(
        {"allowed_registries": ["harbor.example"], "allowed_types": ["python"]}
    )
    assert reason(restricted, type="bash") == "POLICY_TYPE_DENIED"
    restricted.check(s(type="python"))


def test_plafonds_et_defauts(policy):
    assert reason(policy, resources={"cpu": "2500m"}) == "POLICY_CPU_EXCEEDED"
    assert reason(policy, resources={"memory": "5Gi"}) == "POLICY_MEMORY_EXCEEDED"
    r = policy.check(s(resources={}, timeout_s=None))
    assert (r.cpu, r.memory, r.timeout_s) == ("500m", "512Mi", 3600)
    r = policy.check(s(resources={"cpu": "2", "memory": "4Gi"}))
    assert (r.cpu, r.memory) == ("2", "4Gi")


def test_digest_exige():
    strict = Policy.from_dict({"allowed_registries": ["harbor.example"], "require_digest": True})
    assert reason(strict, image="harbor.example/graal/x:latest") == "POLICY_DIGEST_REQUIRED"
    strict.check(s())


def test_timeout_plafonne():
    p = Policy.from_dict({"allowed_registries": ["harbor.example"], "max_timeout_s": 100})
    assert reason(p, timeout_s=101) == "POLICY_TIMEOUT_EXCEEDED"


@pytest.mark.parametrize(
    "data",
    [
        {"run_as_user": 0},
        {"allowed_types": ["spark"]},
        {"inconnue": 1},
        {"max_cpu": "beaucoup"},
        {"service_ingress_cidrs": ["pas-un-cidr"]},
    ],
)
def test_politique_invalide(data):
    with pytest.raises((ValueError, SpecError)):
        Policy.from_dict(data)


def test_politique_invalide_sur_disque_refuse_tout(tmp_path):
    path = tmp_path / "policy.yaml"
    path.write_text("run_as_user: 0\nallowed_registries: [harbor.example]\n")
    holder = PolicyHolder(str(path))
    assert reason(holder()) == "POLICY_REGISTRY_DENIED"
    path.write_text("allowed_registries: [harbor.example]\n")
    import os

    os.utime(path, (1, 1))
    holder()._check()
    holder().check(s())  # relue sans redémarrage


def test_quantites():
    assert parse_cpu("500m") == parse_cpu("0.5")
    assert parse_memory("1Gi") == 2**30 and parse_memory("1G") == 10**9
    assert parse_memory("1024") == 1024
