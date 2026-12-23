# SPDX-License-Identifier: Apache-2.0
"""Local policy of the site (``/etc/graal/policy.yaml``, protocol §4.1, ADR 0085 §3).

The device decides: a spec that falls outside the policy is refused (``ack`` ``rejected``) with an
explicit reason, without creating anything. **Missing file = no registry allowed**: a box without
a policy runs nothing (reasoned refusal ``POLICY_REGISTRY_DENIED``), it does not trust by
default.

Example ::

    allowed_registries:            # image prefixes: host, or host/path
      - registry.example.com/graal
    allowed_types: [python, docker, bash, notebook]
    require_digest: true           # image@sha256:… mandatory
    max_cpu: "2"                   # per run
    max_memory: 4Gi
    max_timeout_s: 86400
    default_cpu: 500m              # if the spec says nothing
    default_memory: 512Mi
    default_timeout_s: 3600
    run_as_user: 10001             # never 0
    service_ingress_cidrs: []      # empty = the NetworkPolicy refuses all ingress (default)
"""

from __future__ import annotations

import ipaddress
from dataclasses import dataclass, field
from pathlib import Path

import yaml

from .spec import TYPES, EdgeRunSpec, SpecError, parse_cpu, parse_memory


class PolicyError(Exception):
    def __init__(self, reason: str, detail: str):
        super().__init__(f"{reason}: {detail}")
        self.reason = reason
        self.detail = detail


@dataclass(frozen=True)
class Resources:
    cpu: str
    memory: str
    timeout_s: int


@dataclass(frozen=True)
class Policy:
    allowed_registries: tuple[str, ...] = ()
    allowed_types: tuple[str, ...] = TYPES
    require_digest: bool = False
    max_cpu: str = "2"
    max_memory: str = "4Gi"
    max_timeout_s: int = 86400
    default_cpu: str = "500m"
    default_memory: str = "512Mi"
    default_timeout_s: int = 3600
    run_as_user: int = 10001
    service_ingress_cidrs: tuple[str, ...] = ()
    source: str = field(default="default (no registry)", compare=False)

    @classmethod
    def from_dict(cls, data: dict, source: str = "") -> Policy:
        known = set(cls.__dataclass_fields__) - {"source"}
        unknown = set(data) - known
        if unknown:
            raise ValueError(f"policy: unknown keys {sorted(unknown)}")
        values = dict(data)
        for key in ("allowed_registries", "allowed_types", "service_ingress_cidrs"):
            if key in values:
                values[key] = tuple(str(v) for v in (values[key] or ()))
        policy = cls(**values, source=source or "dict")
        policy._check()
        return policy

    @classmethod
    def load(cls, path: str) -> Policy:
        p = Path(path)
        if not p.is_file():
            return cls()
        data = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        if not isinstance(data, dict):
            raise ValueError(f"{path}: a YAML object is expected")
        return cls.from_dict(data, source=str(p))

    def _check(self) -> None:
        bad = set(self.allowed_types) - set(TYPES)
        if bad:
            raise ValueError(f"policy: unknown types {sorted(bad)}")
        if self.run_as_user <= 0:
            raise ValueError("policy: run_as_user must be > 0 (never root)")
        for cidr in self.service_ingress_cidrs:
            ipaddress.ip_network(cidr, strict=False)
        parse_cpu(self.max_cpu), parse_memory(self.max_memory)
        parse_cpu(self.default_cpu), parse_memory(self.default_memory)

    # ── decision ──────────────────────────────────────────────────────────────

    def registry_allowed(self, image: str) -> bool:
        """Prefix on a segment boundary: ``harbor.x/graal`` allows neither ``harbor.x/graalevil``
        nor ``harbor.x.evil.com``."""
        name = image.split("@", 1)[0]
        for prefix in self.allowed_registries:
            prefix = prefix.rstrip("/")
            if name == prefix or name.startswith(prefix + "/"):
                return True
        return False

    def check(self, spec: EdgeRunSpec) -> Resources:
        """The effective resources of the run, or ``PolicyError`` with an explicit reason."""
        if spec.type not in self.allowed_types:
            raise PolicyError(
                "POLICY_TYPE_DENIED",
                f"type {spec.type} not allowed on this site ({', '.join(self.allowed_types)})",
            )
        if not self.allowed_registries:
            raise PolicyError(
                "POLICY_REGISTRY_DENIED", f"no registry allowed (policy: {self.source})"
            )
        if not self.registry_allowed(spec.image):
            raise PolicyError("POLICY_REGISTRY_DENIED", f"registry of {spec.image} not allowed")
        if self.require_digest and "@sha256:" not in spec.image:
            raise PolicyError(
                "POLICY_DIGEST_REQUIRED", "image pinned by digest (@sha256:) required"
            )
        cpu = spec.cpu or self.default_cpu
        memory = spec.memory or self.default_memory
        try:
            if parse_cpu(cpu) > parse_cpu(self.max_cpu):
                raise PolicyError("POLICY_CPU_EXCEEDED", f"cpu {cpu} > limit {self.max_cpu}")
            if parse_memory(memory) > parse_memory(self.max_memory):
                raise PolicyError(
                    "POLICY_MEMORY_EXCEEDED", f"memory {memory} > limit {self.max_memory}"
                )
        except SpecError as e:
            raise PolicyError("SPEC_INVALID", str(e)) from e
        timeout = spec.timeout_s or self.default_timeout_s
        if spec.mode == "batch" and timeout > self.max_timeout_s:
            raise PolicyError(
                "POLICY_TIMEOUT_EXCEEDED", f"timeout_s {timeout} > limit {self.max_timeout_s}"
            )
        return Resources(cpu=cpu, memory=memory, timeout_s=timeout)
