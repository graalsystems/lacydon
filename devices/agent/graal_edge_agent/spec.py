# SPDX-License-Identifier: Apache-2.0
"""``EdgeRunSpec`` v1 (protocol §4.1): strict reading, unknown fields ignored (additive evolution)."""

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

# A ConfigMap is bounded to 1 MiB by the apiserver (etcd): we keep some margin for the metadata.
MAX_FILES_BYTES = 900 * 1024
MAX_FILES = 64
MAX_ENV = 256
_ENV_NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_FILE_PATH = re.compile(r"^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$")
_PORT_NAME = re.compile(r"^[a-z0-9]([a-z0-9-]{0,13}[a-z0-9])?$")
_MODE = re.compile(r"^0?[0-7]{3}$")
# The variables the agent sets itself cannot be overridden by the spec.
RESERVED_ENV_PREFIX = "GRAAL_EDGE_"


class SpecError(Exception):
    """Unreadable spec: ``ack`` ``rejected`` with the reason ``SPEC_INVALID``."""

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
        """Stable fingerprint of the spec: used to know whether a service has changed (``desired``)."""
        canonical = json.dumps(self.raw, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(canonical.encode("utf-8")).hexdigest()

    @classmethod
    def from_dict(cls, data: Any) -> EdgeRunSpec:
        if not isinstance(data, dict):
            raise SpecError("spec: an object is expected")
        kind = data.get("type")
        if kind not in TYPES:
            raise SpecError(f"type {kind!r} unknown (expected: {', '.join(TYPES)})")
        mode = data.get("mode", "batch")
        if mode not in MODES:
            raise SpecError(f"mode {mode!r} unknown (expected: batch, service)")
        image = data.get("image")
        if (
            not isinstance(image, str)
            or not image
            or len(image) > 512
            or any(c.isspace() for c in image)
        ):
            raise SpecError("image missing or invalid")
        command = data.get("command") or []
        if not isinstance(command, list) or not all(isinstance(c, str) for c in command):
            raise SpecError("command must be a list of strings")
        env_in = data.get("env") or {}
        if not isinstance(env_in, dict) or len(env_in) > MAX_ENV:
            raise SpecError("env must be an object of strings (256 at most)")
        env: list[tuple[str, str]] = []
        for name, value in sorted(env_in.items()):
            if not isinstance(name, str) or not _ENV_NAME.match(name):
                raise SpecError(f"invalid variable name: {name!r}")
            if name.startswith(RESERVED_ENV_PREFIX):
                raise SpecError(f"variable reserved for the agent: {name}")
            if not isinstance(value, str):
                raise SpecError(f"variable {name} must be a string")
            env.append((name, value))
        files = tuple(_read_files(data.get("files") or []))
        resources = data.get("resources") or {}
        if not isinstance(resources, dict):
            raise SpecError("resources must be an object")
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
            raise SpecError("timeout_s must be an integer > 0")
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
        raise SpecError(f"files must be a list ({MAX_FILES} files at most)")
    out: list[RunFile] = []
    total = 0
    seen: set[str] = set()
    for item in items:
        if not isinstance(item, dict):
            raise SpecError("files: each file is an object")
        path, mode, content = (
            item.get("path"),
            item.get("mode", "0644"),
            item.get("content_b64", ""),
        )
        if not isinstance(path, str) or not _FILE_PATH.match(path) or ".." in path.split("/"):
            raise SpecError(f"invalid file path: {path!r} (relative, without '..')")
        if path in seen:
            raise SpecError(f"duplicate file: {path}")
        seen.add(path)
        if not isinstance(mode, str) or not _MODE.match(mode):
            raise SpecError(f"invalid file mode: {mode!r}")
        if not isinstance(content, str):
            raise SpecError(f"content_b64 of {path} must be a string")
        try:
            total += len(base64.b64decode(content, validate=True))
        except (binascii.Error, ValueError) as e:
            raise SpecError(f"content_b64 of {path} is not base64") from e
        out.append(RunFile(path=path, mode=int(mode, 8) & 0o555, content_b64=content))
    if total > MAX_FILES_BYTES:
        raise SpecError(f"files: {total} bytes, {MAX_FILES_BYTES} at most (ConfigMap)")
    return out


def _read_ports(items: Any) -> list[Port]:
    if not isinstance(items, list) or len(items) > 16:
        raise SpecError("ports must be a list (16 at most)")
    out: list[Port] = []
    for item in items:
        if not isinstance(item, dict):
            raise SpecError("ports: each port is an object")
        name, port = item.get("name"), item.get("port")
        if not isinstance(name, str) or not _PORT_NAME.match(name):
            raise SpecError(f"invalid port name: {name!r}")
        if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
            raise SpecError(f"invalid port: {port!r}")
        out.append(Port(name=name, port=port))
    return out


# ── Kubernetes quantities ─────────────────────────────────────────────────────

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
    """In cores: ``500m`` → 0.5, ``2`` → 2."""
    text = str(value).strip()
    m = _QTY.match(text)
    if not m or m.group(2) not in ("", "m"):
        raise SpecError(f"invalid cpu: {value!r}")
    try:
        number = Decimal(m.group(1))
    except InvalidOperation as e:
        raise SpecError(f"invalid cpu: {value!r}") from e
    cores = number / 1000 if m.group(2) == "m" else number
    if cores <= 0:
        raise SpecError(f"cpu must be > 0: {value!r}")
    return cores


def parse_memory(value: Any) -> int:
    """En octets : ``512Mi`` → 536870912."""
    text = str(value).strip()
    m = _QTY.match(text)
    if not m or m.group(2) not in _MEM_SUFFIX:
        raise SpecError(f"invalid memory: {value!r}")
    number = int(Decimal(m.group(1)) * _MEM_SUFFIX[m.group(2)])
    if number <= 0:
        raise SpecError(f"memory must be > 0: {value!r}")
    return number
