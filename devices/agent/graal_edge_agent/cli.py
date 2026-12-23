# SPDX-License-Identifier: Apache-2.0
"""``graal-edge-agent enroll | run | status | health``."""

from __future__ import annotations

import argparse
import json
import logging
import os
import sys
import time

from . import __version__
from . import config as config_mod
from . import enroll as enroll_mod
from . import log as log_mod

log = logging.getLogger("graal_edge_agent")


def _config(args: argparse.Namespace) -> config_mod.Config:
    return config_mod.load(args.config)


def cmd_enroll(args: argparse.Namespace) -> int:
    cfg = _config(args)
    api = args.api or cfg.api_url
    if not api:
        print("--api (or api_url in the configuration) is required", file=sys.stderr)
        return 2
    try:
        identity, created = enroll_mod.enroll(cfg, api, args.code, args.name)
    except enroll_mod.EnrollError as e:
        log.error(str(e))
        return 1
    print(
        json.dumps(
            {
                "enrolled": True,
                "created": created,
                "device_id": identity.device_id,
                "tenant": identity.tenant,
                "kid": identity.kid,
            }
        )
    )
    return 0


def _enroll_reason(e: Exception) -> str:
    """Stable cause, read by install.sh (instead of guessing from the exception text)."""
    if isinstance(e, enroll_mod.EnrollRefused):
        return "REFUSED"
    text = f"{type(e).__name__} {e}".lower()
    if "proxy" in text or "407" in text:
        return "PROXY"
    if "certificate" in text or "ssl" in text or "tls" in text:
        return "TLS"
    if "name or service" in text or "nodename" in text or "getaddrinfo" in text or "dns" in text:
        return "DNS"
    return "NETWORK"


def _wait_for_identity(cfg: config_mod.Config, sleep=time.sleep) -> enroll_mod.Identity:
    """Not enrolled yet: enrolls with ``GRAAL_EDGE_ENROLL_CODE`` if provided, otherwise waits
    for a ``graal-edge-agent enroll`` (through ``kubectl exec``) to write the identity on the PVC.

    The code is only given up on a definitive refusal (400 ``ENROLLMENT_REFUSED``): a
    transient failure (DNS, proxy, TLS, 5xx) is retried every 10 to 60 s, with the same code."""
    announced = False
    code: str | None = os.environ.pop("GRAAL_EDGE_ENROLL_CODE", None)
    delay = 10
    while True:
        identity = enroll_mod.Identity.load(cfg.state_path)
        if identity is not None:
            return identity
        if code and cfg.api_url:
            try:
                return enroll_mod.enroll(cfg, cfg.api_url, code)[0]
            except Exception as e:
                reason = _enroll_reason(e)
                log.error("enrollment failed", extra={"reason": reason, "error": str(e)})
                if reason == "REFUSED":
                    code = None
                else:
                    _heartbeat()
                    sleep(delay)
                    delay = min(delay * 2, 60)
                    continue
        if not announced:
            log.info("waiting for enrollment: graal-edge-agent enroll --api URL --code XXXX-XXXX")
            announced = True
        _heartbeat()  # waiting is not failing: the liveness probe stays green
        sleep(10)


def _heartbeat() -> None:
    from .agent import HEARTBEAT

    try:
        HEARTBEAT.write_text(str(int(time.time())))
    except OSError:
        pass


def cmd_run(args: argparse.Namespace) -> int:
    from .agent import Agent
    from .k8s import KubeBackend

    cfg = _config(args)
    identity = _wait_for_identity(cfg)
    key = enroll_mod.device_key(cfg)
    while True:
        try:
            backend = KubeBackend(cfg.run_namespace, cfg.kubeconfig)
            break
        except Exception as e:
            log.error("k3s unreachable: new attempt in 30 s", extra={"error": str(e)})
            _heartbeat()
            time.sleep(30)
    Agent(cfg, identity, key, backend).run_forever()
    return 0


def cmd_status(args: argparse.Namespace) -> int:
    from .agent import STORE_FILE
    from .store import Store

    cfg = _config(args)
    identity = enroll_mod.Identity.load(cfg.state_path)
    out: dict[str, object] = {"agent_version": __version__, "enrolled": identity is not None}
    if identity is not None:
        out.update(
            device_id=identity.device_id,
            tenant=identity.tenant,
            kid=identity.kid,
            platform_kid=identity.platform_kid,
            mqtt_url=identity.mqtt_url,
            proxy=bool(cfg.proxy),
        )
        db = cfg.state_path / STORE_FILE
        if db.exists():
            store = Store(db, readonly=True)
            try:
                out.update(
                    generation_applied=store.generation_applied,
                    outbox=store.outbox_counts(),
                    runs=store.run_counts(),
                    last_connected_ms=store.get("last_connected_ms"),
                    last_presence_ms=store.get("last_presence_ms"),
                )
            finally:
                store.close()
    print(json.dumps(out, indent=2, ensure_ascii=False))
    return 0 if identity is not None else 3


def cmd_health(args: argparse.Namespace) -> int:
    """Liveness probe: the main loop ran less than 120 s ago."""
    from .agent import HEARTBEAT

    try:
        age = time.time() - HEARTBEAT.stat().st_mtime
    except OSError:
        return 1
    return 0 if age < 120 else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="graal-edge-agent", description="graal edge agent (protocol v1)."
    )
    parser.add_argument(
        "--config", help=f"configuration file (default {config_mod.DEFAULT_CONFIG_PATH})"
    )
    parser.add_argument("--version", action="version", version=__version__)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("enroll", help="enrolls the device with a single-use code")
    p.add_argument("--api", help="graal API URL (https://…)")
    p.add_argument(
        "--code", required=True, help="enrollment code XXXX-XXXX (console › Devices)"
    )
    p.add_argument("--name", help="device name (default: host name)")
    p.set_defaults(fn=cmd_enroll)
    sub.add_parser("run", help="main loop").set_defaults(fn=cmd_run)
    sub.add_parser("status", help="local state, without network (no secret printed)").set_defaults(
        fn=cmd_status
    )
    sub.add_parser("health", help="liveness probe (exit code)").set_defaults(fn=cmd_health)
    args = parser.parse_args(argv)
    try:
        cfg_level = config_mod.load(args.config).log_level
    except config_mod.ConfigError as e:
        print(f"invalid configuration: {e}", file=sys.stderr)
        return 2
    if args.command != "health":
        log_mod.setup(cfg_level)
    return int(args.fn(args) or 0)


if __name__ == "__main__":
    sys.exit(main())
