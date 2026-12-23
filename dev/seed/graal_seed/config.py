# SPDX-License-Identifier: Apache-2.0
"""Seed configuration, with the same contract as `dev/lib/common.sh`:

- `dev/.env` is read **key by key**, never sourced (it contains secrets);
- an explicit environment variable always wins over `dev/.env`;
- non-secret values (Keycloak URL, S3 port and identity) come from `docker compose config`,
  the source of truth of the local loop — not from a hard-coded copy here.

Nothing in this file writes a secret anywhere other than `dev/.env` (gitignored, chmod 600), and the
only secret it writes there is that of the `agent-mcp` application (see `steps.py`).
"""

from __future__ import annotations

import functools
import json
import os
import re
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path

SEED_DIR = Path(__file__).resolve().parent.parent  # dev/seed
DEV_DIR = SEED_DIR.parent  # dev
REPO_ROOT = DEV_DIR.parent


def _env_file() -> Path:
    """`dev/.env` lives in the MAIN CLONE: a worktree has no copy of it (gitignored).

    Same fallback as `dev/lib/common.sh` (2026-09-26): `GRAAL_DEV_ENV` wins; otherwise that of the
    worktree if it exists; otherwise that of the main clone. Without a fallback, the seed run from a
    worktree declared "GRAAL_SEED_CLIENT_SECRET missing from dev/.env" although it is there, next door
    (measured on 2026-10-03, dev/k3d/platform/checks/two-replicas.sh).
    """
    force = os.environ.get("GRAAL_DEV_ENV")
    if force:
        return Path(force)
    local = DEV_DIR / ".env"
    if local.is_file():
        return local
    try:
        common = subprocess.run(
            ["git", "-C", str(DEV_DIR), "rev-parse", "--path-format=absolute", "--git-common-dir"],
            check=True, capture_output=True, text=True).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        return local
    principal = Path(common).parent / "dev" / ".env"
    return principal if principal.is_file() else local


ENV_FILE = _env_file()
COMPOSE_FILE = DEV_DIR / "compose.yaml"
DATA_DIR = DEV_DIR / "data"

# Same alphabet as `env_set` of common.sh: a value with a space or a quote is not read back
# correctly by `sed -n "s/^KEY=//p"`, so we refuse it rather than breaking the file.
_VALUE_OK = re.compile(r"^[A-Za-z0-9._:/@+=,-]*$")


class ConfigError(RuntimeError):
    """An indispensable value is missing: the message says which one and where to set it."""


def env_get(key_name: str, env_file: Path = ENV_FILE) -> str:
    """Explicit environment variable, otherwise last occurrence in dev/.env, otherwise ''."""
    value = os.environ.get(key_name, "")
    if value:
        return value
    if not env_file.is_file():
        return ""
    found = ""
    for line in env_file.read_text(encoding="utf-8").splitlines():
        if line.startswith(f"{key_name}="):
            found = line[len(key_name) + 1 :]
    return found


def env_set(key_name: str, value: str, env_file: Path = ENV_FILE) -> None:
    """Sets `key=value` in dev/.env (replaces or adds), temporary file + mv, chmod 600."""
    if not _VALUE_OK.match(value):
        raise ConfigError(f"unsupported value for {key_name} (allowed characters: A-Z a-z 0-9 . _ : / @ + = , -)")
    lines: list[str] = []
    if env_file.is_file():
        lines = env_file.read_text(encoding="utf-8").splitlines()
    else:
        lines = ["# dev/.env: LOCAL values (gitignored). Template: dev/.env.example."]
    replaced = False
    for i, line in enumerate(lines):
        if line.startswith(f"{key_name}="):
            lines[i] = f"{key_name}={value}"
            replaced = True
    if not replaced:
        lines.append(f"{key_name}={value}")
    _write_env(env_file, lines)


def env_unset(key_name: str, env_file: Path = ENV_FILE) -> bool:
    """Removes `key` from dev/.env. Returns True if a line was removed."""
    if not env_file.is_file():
        return False
    lines = env_file.read_text(encoding="utf-8").splitlines()
    remaining_ones = [line for line in lines if not line.startswith(f"{key_name}=")]
    if len(remaining_ones) == len(lines):
        return False
    _write_env(env_file, remaining_ones)
    return True


def _write_env(env_file: Path, lines: list[str]) -> None:
    # The symbolic link is followed: we write into the target file, not in place of the link.
    target = env_file.resolve()
    fd, tmp = tempfile.mkstemp(prefix=".env.", dir=str(target.parent))
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, target)


@functools.cache
def compose_config() -> dict | None:
    """`docker compose config --format json` (compose defaults + dev/.env). None if unavailable."""
    try:
        output = subprocess.run(
            ["docker", "compose", "-f", str(COMPOSE_FILE), "config", "--format", "json"],
            capture_output=True,
            text=True,
            timeout=30,
            check=True,
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return None
    try:
        return json.loads(output)
    except json.JSONDecodeError:
        return None


def _compose_env(service: str, key_name: str) -> str:
    cfg = compose_config()
    if not cfg:
        return ""
    return str(cfg.get("services", {}).get(service, {}).get("environment", {}).get(key_name, "") or "")


def _compose_port(service: str, target: int) -> str:
    cfg = compose_config()
    if not cfg:
        return ""
    for port in cfg.get("services", {}).get(service, {}).get("ports", []):
        if int(port.get("target", 0)) == target:
            return str(port.get("published", ""))
    return ""


@dataclass(frozen=True)
class Config:
    api_url: str
    kc_url: str
    admin_realm: str
    admin_tenant: str
    tenant: str
    s3_endpoint: str
    s3_internal_endpoint: str
    s3_access_key: str
    s3_secret_key: str
    bucket: str
    seed_client_id: str
    seed_client_secret: str
    data_dir: Path
    env_file: Path

    # Secrets read on demand (never in a repr, never logged).
    @property
    def demo_password(self) -> str:
        return env_get("GRAAL_DEMO_PASSWORD", self.env_file)

    @property
    def platform_admin_password(self) -> str:
        return env_get("PLATFORM_ADMIN_PASSWORD", self.env_file)

    @property
    def kc_admin_username(self) -> str:
        return env_get("KEYCLOAK_ADMIN_USERNAME", self.env_file) or "admin"

    @property
    def kc_admin_password(self) -> str:
        return env_get("KEYCLOAK_ADMIN_PASSWORD", self.env_file)

    @property
    def trial_mode(self) -> bool:
        """Platform tenant: no creation of tenant or user, platform-admin plays claire."""
        return self.tenant == self.admin_tenant


def load(api_url: str, tenant: str, data_dir: Path | None = None, env_file: Path = ENV_FILE) -> Config:
    kc_url = env_get("KEYCLOAK_URL", env_file) or _compose_env("keycloak", "KC_HOSTNAME") or "http://localhost:8089"
    s3_port = env_get("GRAAL_S3_PORT", env_file) or _compose_port("seaweedfs", 8333) or "8333"
    s3_access_key = env_get("S3_ACCESS_KEY", env_file) or _compose_env("seaweedfs", "S3_ACCESS_KEY")
    s3_secret_key = env_get("S3_SECRET_KEY", env_file) or _compose_env("seaweedfs", "S3_SECRET_KEY")
    if not s3_access_key or not s3_secret_key:
        raise ConfigError(
            "S3 identity not found: neither S3_ACCESS_KEY/S3_SECRET_KEY in the environment or dev/.env, "
            "nor `docker compose -f dev/compose.yaml config` reachable"
        )
    seed_secret = env_get("GRAAL_SEED_CLIENT_SECRET", env_file)
    if not seed_secret:
        raise ConfigError("GRAAL_SEED_CLIENT_SECRET missing from dev/.env → dev/keycloak/bootstrap.sh")
    return Config(
        api_url=api_url.rstrip("/"),
        kc_url=kc_url.rstrip("/"),
        admin_realm=env_get("GRAAL_ADMIN_REALM", env_file) or "admin",
        admin_tenant="graal-admin",
        tenant=tenant,
        # Where the SEED writes the data (boto3, from the workstation). Default: the SeaweedFS of the local
        # stack. `GRAAL_SEED_S3_ENDPOINT` targets another storage — the Ceph RGW of the `dev` cluster
        # (`http://10.0.40.1`), which a hard-coded `localhost` made unreachable.
        s3_endpoint=env_get("GRAAL_SEED_S3_ENDPOINT", env_file) or f"http://localhost:{s3_port}",
        # `host.k3d.internal`, NOT `seaweedfs`. This URL is passed to the JOB, which runs in a
        # POD of the k3d cluster — not on the compose network. Measured on 2026-09-26 with `seaweedfs`:
        # the `driver` container of the demo job ended with
        #   OSError: When getting information for key 'raw/eco2mix' in bucket 'energie-demo':
        #   AWS Error NETWORK_CONNECTION during HeadObject: curlCode: 28, Resolving timed out
        # after the init container had, for its part, downloaded the code correctly. The same name is resolved on
        # both sides: k3d injects it into its nodes, and `dev/api-image.sh` gives it to the graal-api
        # container with `--add-host host.k3d.internal:host-gateway`.
        s3_internal_endpoint=env_get("GRAAL_SEED_S3_ENDPOINT_INTERNAL", env_file)
        or f"http://host.k3d.internal:{s3_port}",
        s3_access_key=s3_access_key,
        s3_secret_key=s3_secret_key,
        bucket=env_get("GRAAL_SEED_BUCKET", env_file) or tenant,
        seed_client_id=env_get("GRAAL_SEED_CLIENT_ID", env_file) or "graal-seed",
        seed_client_secret=seed_secret,
        data_dir=data_dir or DATA_DIR,
        env_file=env_file,
    )
