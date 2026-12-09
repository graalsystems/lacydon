# SPDX-License-Identifier: Apache-2.0
"""Politique locale du site (``/etc/graal/policy.yaml``, protocole §4.1, ADR 0085 §3).

Le device décide : une spec qui sort de la politique est refusée (``ack`` ``rejected``) avec une
raison nommée, sans rien créer. **Fichier absent = aucun registre autorisé** : un boîtier sans
politique n'exécute rien (refus motivé ``POLICY_REGISTRY_DENIED``), il ne fait pas confiance par
défaut.

Exemple ::

    allowed_registries:            # préfixes d'image : hôte, ou hôte/chemin
      - registry.example.com/graal
    allowed_types: [python, docker, bash, notebook]
    require_digest: true           # image@sha256:… obligatoire
    max_cpu: "2"                   # par run
    max_memory: 4Gi
    max_timeout_s: 86400
    default_cpu: 500m              # si la spec ne dit rien
    default_memory: 512Mi
    default_timeout_s: 3600
    run_as_user: 10001             # jamais 0
    service_ingress_cidrs: []      # vide = la NetworkPolicy refuse toute entrée (défaut)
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
    source: str = field(default="défaut (aucun registre)", compare=False)

    @classmethod
    def from_dict(cls, data: dict, source: str = "") -> Policy:
        known = set(cls.__dataclass_fields__) - {"source"}
        unknown = set(data) - known
        if unknown:
            raise ValueError(f"policy : clés inconnues {sorted(unknown)}")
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
            raise ValueError(f"{path} : un objet YAML est attendu")
        return cls.from_dict(data, source=str(p))

    def _check(self) -> None:
        bad = set(self.allowed_types) - set(TYPES)
        if bad:
            raise ValueError(f"policy : types inconnus {sorted(bad)}")
        if self.run_as_user <= 0:
            raise ValueError("policy : run_as_user doit être > 0 (jamais root)")
        for cidr in self.service_ingress_cidrs:
            ipaddress.ip_network(cidr, strict=False)
        parse_cpu(self.max_cpu), parse_memory(self.max_memory)
        parse_cpu(self.default_cpu), parse_memory(self.default_memory)

    # ── décision ──────────────────────────────────────────────────────────────

    def registry_allowed(self, image: str) -> bool:
        """Préfixe sur une frontière de segment : ``harbor.x/graal`` n'autorise pas ``harbor.x/graalevil``
        ni ``harbor.x.evil.com``."""
        name = image.split("@", 1)[0]
        for prefix in self.allowed_registries:
            prefix = prefix.rstrip("/")
            if name == prefix or name.startswith(prefix + "/"):
                return True
        return False

    def check(self, spec: EdgeRunSpec) -> Resources:
        """Les ressources effectives du run, ou ``PolicyError`` avec une raison nommée."""
        if spec.type not in self.allowed_types:
            raise PolicyError(
                "POLICY_TYPE_DENIED",
                f"type {spec.type} non autorisé sur ce site ({', '.join(self.allowed_types)})",
            )
        if not self.allowed_registries:
            raise PolicyError(
                "POLICY_REGISTRY_DENIED", f"aucun registre autorisé (politique : {self.source})"
            )
        if not self.registry_allowed(spec.image):
            raise PolicyError("POLICY_REGISTRY_DENIED", f"registre de {spec.image} non autorisé")
        if self.require_digest and "@sha256:" not in spec.image:
            raise PolicyError(
                "POLICY_DIGEST_REQUIRED", "image épinglée par digest (@sha256:) exigée"
            )
        cpu = spec.cpu or self.default_cpu
        memory = spec.memory or self.default_memory
        try:
            if parse_cpu(cpu) > parse_cpu(self.max_cpu):
                raise PolicyError("POLICY_CPU_EXCEEDED", f"cpu {cpu} > plafond {self.max_cpu}")
            if parse_memory(memory) > parse_memory(self.max_memory):
                raise PolicyError(
                    "POLICY_MEMORY_EXCEEDED", f"memory {memory} > plafond {self.max_memory}"
                )
        except SpecError as e:
            raise PolicyError("SPEC_INVALID", str(e)) from e
        timeout = spec.timeout_s or self.default_timeout_s
        if spec.mode == "batch" and timeout > self.max_timeout_s:
            raise PolicyError(
                "POLICY_TIMEOUT_EXCEEDED", f"timeout_s {timeout} > plafond {self.max_timeout_s}"
            )
        return Resources(cpu=cpu, memory=memory, timeout_s=timeout)
