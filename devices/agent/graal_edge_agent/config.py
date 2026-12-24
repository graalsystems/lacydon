# SPDX-License-Identifier: Apache-2.0
"""Configuration: ``/etc/graal/edge-agent.yaml``, then the environment variables.

No secret here: the device key is born on the box (``state_dir/device.key``), the enrollment
code is passed as an argument and is never written.

| YAML key | Variable | Default |
|---|---|---|
| ``api_url`` | ``GRAAL_EDGE_API_URL`` | — (required for ``enroll``) |
| ``state_dir`` | ``GRAAL_EDGE_STATE_DIR`` | ``/var/lib/graal-edge`` |
| ``policy_file`` | ``GRAAL_EDGE_POLICY_FILE`` | ``/etc/graal/policy.yaml`` |
| ``run_namespace`` | ``GRAAL_EDGE_RUN_NAMESPACE`` | ``graal-run`` |
| ``runner_service_account`` | ``GRAAL_EDGE_RUNNER_SA`` | ``graal-edge-runner`` |
| ``ca_file`` | ``GRAAL_EDGE_CA_FILE`` | host store |
| ``proxy`` | ``GRAAL_EDGE_PROXY``, otherwise ``HTTPS_PROXY`` | none |
| ``kubeconfig`` | ``GRAAL_EDGE_KUBECONFIG`` | *in-cluster* configuration |
| ``device_name`` | ``GRAAL_EDGE_DEVICE_NAME`` | host name |
| ``log_level`` | ``GRAAL_EDGE_LOG_LEVEL`` | ``INFO`` |
"""

from __future__ import annotations

import os
from dataclasses import dataclass, fields
from pathlib import Path

import yaml

DEFAULT_CONFIG_PATH = "/etc/graal/edge-agent.yaml"

# Bounds of protocol v1: broker token ≤ 300 s (§5, security review), presence 60 s (§4.2), logs 10,000 lines (§6).
MAX_TOKEN_TTL_S = 300


class ConfigError(Exception):
    pass


@dataclass
class Config:
    api_url: str | None = None
    state_dir: str = "/var/lib/graal-edge"
    policy_file: str = "/etc/graal/policy.yaml"
    run_namespace: str = "graal-run"
    runner_service_account: str = "graal-edge-runner"
    ca_file: str | None = None
    proxy: str | None = None
    kubeconfig: str | None = None
    device_name: str | None = None
    log_level: str = "INFO"
    presence_interval_s: int = 60
    log_interval_s: int = 5
    log_max_lines_per_run: int = 10000
    resync_interval_s: int = 10
    token_ttl_s: int = MAX_TOKEN_TTL_S
    # 0 = no reconnection at expiry: the broker only verifies the token at CONNECT (E0 test bench,
    # check 7a) and the agent mints a new one at each connection. > 0: deliberate reconnection.
    token_renew_margin_s: int = 0
    keepalive_s: int = 60
    max_inflight: int = 20

    @property
    def state_path(self) -> Path:
        return Path(self.state_dir)

    def validate(self) -> Config:
        if not 60 <= self.token_ttl_s <= MAX_TOKEN_TTL_S:
            raise ConfigError(
                f"token_ttl_s must be between 60 and {MAX_TOKEN_TTL_S} s (protocol §5)"
            )
        if not 0 <= self.token_renew_margin_s < self.token_ttl_s:
            raise ConfigError("token_renew_margin_s must be between 0 and token_ttl_s")
        if self.log_max_lines_per_run < 1:
            raise ConfigError("log_max_lines_per_run must be ≥ 1")
        if self.presence_interval_s < 5:
            raise ConfigError("presence_interval_s must be ≥ 5")
        if self.api_url is not None and not self.api_url.startswith(("https://", "http://")):
            raise ConfigError("api_url must be an http(s) URL")
        return self


_ENV = {
    "api_url": "GRAAL_EDGE_API_URL",
    "state_dir": "GRAAL_EDGE_STATE_DIR",
    "policy_file": "GRAAL_EDGE_POLICY_FILE",
    "run_namespace": "GRAAL_EDGE_RUN_NAMESPACE",
    "runner_service_account": "GRAAL_EDGE_RUNNER_SA",
    "ca_file": "GRAAL_EDGE_CA_FILE",
    "proxy": "GRAAL_EDGE_PROXY",
    "kubeconfig": "GRAAL_EDGE_KUBECONFIG",
    "device_name": "GRAAL_EDGE_DEVICE_NAME",
    "log_level": "GRAAL_EDGE_LOG_LEVEL",
}


def load(path: str | None = None, env: dict[str, str] | None = None) -> Config:
    """YAML file (absent = defaults), then the environment, which wins."""
    env = dict(os.environ) if env is None else env
    path = path or env.get("GRAAL_EDGE_CONFIG") or DEFAULT_CONFIG_PATH
    values: dict[str, object] = {}
    p = Path(path)
    if p.is_file():
        loaded = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        if not isinstance(loaded, dict):
            raise ConfigError(f"{path}: a YAML object is expected")
        values.update(loaded)
    known = {f.name: f for f in fields(Config)}
    unknown = set(values) - set(known)
    if unknown:
        raise ConfigError(f"{path}: unknown keys {sorted(unknown)}")
    for key, var in _ENV.items():
        if env.get(var):
            values[key] = env[var]
    if not values.get("proxy"):
        values["proxy"] = env.get("HTTPS_PROXY") or env.get("https_proxy") or None
    for key, value in list(values.items()):
        if known[key].type in ("int",) and value is not None:
            values[key] = int(value)  # type: ignore[arg-type]
    return Config(**values).validate()  # type: ignore[arg-type]
