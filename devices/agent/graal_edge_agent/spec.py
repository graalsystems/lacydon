# SPDX-License-Identifier: Apache-2.0
"""``EdgeRunSpec`` v1 (protocole §4.1) : lecture stricte, champs inconnus ignorés (évolution additive)."""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import re
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from typing import Any

TYPES = ("python", "docker", "bash", "notebook")
MODES = ("batch", "service")

# Une ConfigMap est bornée à 1 MiB par l'apiserver (etcd) : on garde de la marge pour les métadonnées.
MAX_FILES_BYTES = 900 * 1024
MAX_FILES = 64
MAX_ENV = 256
_ENV_NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_FILE_PATH = re.compile(r"^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$")
_PORT_NAME = re.compile(r"^[a-z0-9]([a-z0-9-]{0,13}[a-z0-9])?$")
_MODE = re.compile(r"^0?[0-7]{3}$")
# Les variables que l'agent pose lui-même ne sont pas surchargeables par la spec.
RESERVED_ENV_PREFIX = "GRAAL_EDGE_"


class SpecError(Exception):
    """Spec illisible : ``ack`` ``rejected`` avec la raison ``SPEC_INVALID``."""

    reason = "SPEC_INVALID"


@dataclass(frozen=True)
class RunFile:
    path: str
    mode: int
    content_b64: str


@dataclass(frozen=True)
class Port:
    name: str
    port: int


@dataclass(frozen=True)
class EdgeRunSpec:
    type: str
    mode: str
    image: str
    command: tuple[str, ...] = ()
    env: tuple[tuple[str, str], ...] = ()
    files: tuple[RunFile, ...] = ()
    cpu: str | None = None
    memory: str | None = None
    ports: tuple[Port, ...] = ()
    timeout_s: int | None = None
    raw: dict[str, Any] = field(default_factory=dict, compare=False, hash=False)

    @property
    def digest(self) -> str:
        """Empreinte stable de la spec : sert à savoir si un service a changé (``desired``)."""
        canonical = json.dumps(self.raw, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(canonical.encode("utf-8")).hexdigest()

    @classmethod
    def from_dict(cls, data: Any) -> EdgeRunSpec:
        if not isinstance(data, dict):
            raise SpecError("spec : un objet est attendu")
        kind = data.get("type")
        if kind not in TYPES:
            raise SpecError(f"type {kind!r} inconnu (attendus : {', '.join(TYPES)})")
        mode = data.get("mode", "batch")
        if mode not in MODES:
            raise SpecError(f"mode {mode!r} inconnu (attendus : batch, service)")
        image = data.get("image")
        if (
            not isinstance(image, str)
            or not image
            or len(image) > 512
            or any(c.isspace() for c in image)
        ):
            raise SpecError("image absente ou invalide")
        command = data.get("command") or []
        if not isinstance(command, list) or not all(isinstance(c, str) for c in command):
            raise SpecError("command doit être une liste de chaînes")
        env_in = data.get("env") or {}
        if not isinstance(env_in, dict) or len(env_in) > MAX_ENV:
            raise SpecError("env doit être un objet de chaînes (256 au plus)")
        env: list[tuple[str, str]] = []
        for name, value in sorted(env_in.items()):
            if not isinstance(name, str) or not _ENV_NAME.match(name):
                raise SpecError(f"nom de variable invalide : {name!r}")
            if name.startswith(RESERVED_ENV_PREFIX):
                raise SpecError(f"variable réservée à l'agent : {name}")
            if not isinstance(value, str):
                raise SpecError(f"la variable {name} doit être une chaîne")
            env.append((name, value))
        files = tuple(_read_files(data.get("files") or []))
        resources = data.get("resources") or {}
        if not isinstance(resources, dict):
            raise SpecError("resources doit être un objet")
        cpu, memory = resources.get("cpu"), resources.get("memory")
        if cpu is not None:
            parse_cpu(cpu)
        if memory is not None:
            parse_memory(memory)
        ports = tuple(_read_ports(data.get("ports") or []))
        timeout = data.get("timeout_s")
        if timeout is not None and (
            not isinstance(timeout, int) or isinstance(timeout, bool) or timeout <= 0
        ):
            raise SpecError("timeout_s doit être un entier > 0")
        return cls(
            type=kind,
            mode=mode,
            image=image,
            command=tuple(command),
            env=tuple(env),
            files=files,
            cpu=str(cpu) if cpu is not None else None,
            memory=str(memory) if memory is not None else None,
            ports=ports,
            timeout_s=timeout,
            raw=data,
        )


def _read_files(items: Any) -> list[RunFile]:
    if not isinstance(items, list) or len(items) > MAX_FILES:
        raise SpecError(f"files doit être une liste ({MAX_FILES} fichiers au plus)")
    out: list[RunFile] = []
    total = 0
    seen: set[str] = set()
    for item in items:
        if not isinstance(item, dict):
            raise SpecError("files : chaque fichier est un objet")
        path, mode, content = (
            item.get("path"),
            item.get("mode", "0644"),
            item.get("content_b64", ""),
        )
        if not isinstance(path, str) or not _FILE_PATH.match(path) or ".." in path.split("/"):
            raise SpecError(f"chemin de fichier invalide : {path!r} (relatif, sans « .. »)")
        if path in seen:
            raise SpecError(f"fichier en double : {path}")
        seen.add(path)
        if not isinstance(mode, str) or not _MODE.match(mode):
            raise SpecError(f"mode de fichier invalide : {mode!r}")
        if not isinstance(content, str):
            raise SpecError(f"content_b64 de {path} doit être une chaîne")
        try:
            total += len(base64.b64decode(content, validate=True))
        except (binascii.Error, ValueError) as e:
            raise SpecError(f"content_b64 de {path} n'est pas du base64") from e
        out.append(RunFile(path=path, mode=int(mode, 8) & 0o555, content_b64=content))
    if total > MAX_FILES_BYTES:
        raise SpecError(f"files : {total} octets, {MAX_FILES_BYTES} au plus (ConfigMap)")
    return out


def _read_ports(items: Any) -> list[Port]:
    if not isinstance(items, list) or len(items) > 16:
        raise SpecError("ports doit être une liste (16 au plus)")
    out: list[Port] = []
    for item in items:
        if not isinstance(item, dict):
            raise SpecError("ports : chaque port est un objet")
        name, port = item.get("name"), item.get("port")
        if not isinstance(name, str) or not _PORT_NAME.match(name):
            raise SpecError(f"nom de port invalide : {name!r}")
        if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
            raise SpecError(f"port invalide : {port!r}")
        out.append(Port(name=name, port=port))
    return out


# ── quantités Kubernetes ──────────────────────────────────────────────────────

_MEM_SUFFIX = {
    "": 1,
    "k": 10**3,
    "M": 10**6,
    "G": 10**9,
    "T": 10**12,
    "Ki": 2**10,
    "Mi": 2**20,
    "Gi": 2**30,
    "Ti": 2**40,
}
_QTY = re.compile(r"^([0-9]+(?:\.[0-9]+)?)([A-Za-z]*)$")


def parse_cpu(value: Any) -> Decimal:
    """En cœurs : ``500m`` → 0.5, ``2`` → 2."""
    text = str(value).strip()
    m = _QTY.match(text)
    if not m or m.group(2) not in ("", "m"):
        raise SpecError(f"cpu invalide : {value!r}")
    try:
        number = Decimal(m.group(1))
    except InvalidOperation as e:
        raise SpecError(f"cpu invalide : {value!r}") from e
    cores = number / 1000 if m.group(2) == "m" else number
    if cores <= 0:
        raise SpecError(f"cpu doit être > 0 : {value!r}")
    return cores


def parse_memory(value: Any) -> int:
    """En octets : ``512Mi`` → 536870912."""
    text = str(value).strip()
    m = _QTY.match(text)
    if not m or m.group(2) not in _MEM_SUFFIX:
        raise SpecError(f"memory invalide : {value!r}")
    number = int(Decimal(m.group(1)) * _MEM_SUFFIX[m.group(2)])
    if number <= 0:
        raise SpecError(f"memory doit être > 0 : {value!r}")
    return number
