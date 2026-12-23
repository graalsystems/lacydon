# SPDX-License-Identifier: Apache-2.0
"""Local policy: registries, types, caps, defaults, missing or invalid file."""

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


def test_missing_file_refuses_everything(tmp_path):
    policy = Policy.load(str(tmp_path / "absent.yaml"))
    assert reason(policy) == "POLICY_REGISTRY_DENIED"


@pytest.mark.parametrize(
    "image,ok",
    [
        (IMAGE, True),
        ("harbor.example/graal", True),
        ("harbor.example/graal/sub/path:1", True),
        ("harbor.example/graalevil/x:1", False),
        ("harbor.example.evil.com/graal/x:1", False),
        ("evil.io/harbor.example/graal/x:1", False),
    ],
)
def test_registry_by_segment_boundary(policy, image, ok):
    assert policy.registry_allowed(image) is ok


def test_allowed_types(policy):
    restricted = Policy.from_dict(
        {"allowed_registries": ["harbor.example"], "allowed_types": ["python"]}
    )
    assert reason(restricted, type="bash") == "POLICY_TYPE_DENIED"
    restricted.check(s(type="python"))


def test_caps_and_defaults(policy):
    assert reason(policy, resources={"cpu": "2500m"}) == "POLICY_CPU_EXCEEDED"
    assert reason(policy, resources={"memory": "5Gi"}) == "POLICY_MEMORY_EXCEEDED"
    r = policy.check(s(resources={}, timeout_s=None))
    assert (r.cpu, r.memory, r.timeout_s) == ("500m", "512Mi", 3600)
    r = policy.check(s(resources={"cpu": "2", "memory": "4Gi"}))
    assert (r.cpu, r.memory) == ("2", "4Gi")


def test_digest_required():
    strict = Policy.from_dict({"allowed_registries": ["harbor.example"], "require_digest": True})
    assert reason(strict, image="harbor.example/graal/x:latest") == "POLICY_DIGEST_REQUIRED"
    strict.check(s())


def test_timeout_capped():
    p = Policy.from_dict({"allowed_registries": ["harbor.example"], "max_timeout_s": 100})
    assert reason(p, timeout_s=101) == "POLICY_TIMEOUT_EXCEEDED"


@pytest.mark.parametrize(
    "data",
    [
        {"run_as_user": 0},
        {"allowed_types": ["spark"]},
        {"unknown": 1},
        {"max_cpu": "a-lot"},
        {"service_ingress_cidrs": ["not-a-cidr"]},
    ],
)
def test_invalid_policy(data):
    with pytest.raises((ValueError, SpecError)):
        Policy.from_dict(data)


def test_invalid_policy_on_disk_refuses_everything(tmp_path):
    path = tmp_path / "policy.yaml"
    path.write_text("run_as_user: 0\nallowed_registries: [harbor.example]\n")
    holder = PolicyHolder(str(path))
    assert reason(holder()) == "POLICY_REGISTRY_DENIED"
    path.write_text("allowed_registries: [harbor.example]\n")
    import os

    os.utime(path, (1, 1))
    holder()._check()
    holder().check(s())  # reread without restart


def test_quantities():
    assert parse_cpu("500m") == parse_cpu("0.5")
    assert parse_memory("1Gi") == 2**30 and parse_memory("1G") == 10**9
    assert parse_memory("1024") == 1024
