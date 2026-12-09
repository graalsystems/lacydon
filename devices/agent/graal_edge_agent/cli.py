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
        print("--api (ou api_url dans la configuration) est requis", file=sys.stderr)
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
    """Cause stable, lue par install.sh (au lieu de deviner dans le texte de l'exception)."""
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
    """Pas encore enrôlé : enrôle avec ``GRAAL_EDGE_ENROLL_CODE`` s'il est fourni, sinon attend
    qu'un ``graal-edge-agent enroll`` (par ``kubectl exec``) écrive l'identité sur le PVC.

    Le code n'est abandonné que sur un refus définitif (400 ``ENROLLMENT_REFUSED``) : une panne
    passagère (DNS, proxy, TLS, 5xx) est réessayée de 10 à 60 s, avec le même code."""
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
                log.error("enrôlement en échec", extra={"reason": reason, "error": str(e)})
                if reason == "REFUSED":
                    code = None
                else:
                    _heartbeat()
                    sleep(delay)
                    delay = min(delay * 2, 60)
                    continue
        if not announced:
            log.info("en attente d'enrôlement : graal-edge-agent enroll --api URL --code XXXX-XXXX")
            announced = True
        _heartbeat()  # en attente n'est pas en panne : la sonde de vivacité reste verte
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
            log.error("k3s injoignable : nouvel essai dans 30 s", extra={"error": str(e)})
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
    """Sonde de vivacité : la boucle principale a tourné il y a moins de 120 s."""
    from .agent import HEARTBEAT

    try:
        age = time.time() - HEARTBEAT.stat().st_mtime
    except OSError:
        return 1
    return 0 if age < 120 else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="graal-edge-agent", description="Agent edge de graal (protocole v1)."
    )
    parser.add_argument(
        "--config", help=f"fichier de configuration (défaut {config_mod.DEFAULT_CONFIG_PATH})"
    )
    parser.add_argument("--version", action="version", version=__version__)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("enroll", help="enrôle le device avec un code à usage unique")
    p.add_argument("--api", help="URL de l'API graal (https://…)")
    p.add_argument(
        "--code", required=True, help="code d'enrôlement XXXX-XXXX (console › Appareils)"
    )
    p.add_argument("--name", help="nom du device (défaut : nom d'hôte)")
    p.set_defaults(fn=cmd_enroll)
    sub.add_parser("run", help="boucle principale").set_defaults(fn=cmd_run)
    sub.add_parser("status", help="état local, sans réseau (aucun secret affiché)").set_defaults(
        fn=cmd_status
    )
    sub.add_parser("health", help="sonde de vivacité (code de sortie)").set_defaults(fn=cmd_health)
    args = parser.parse_args(argv)
    try:
        cfg_level = config_mod.load(args.config).log_level
    except config_mod.ConfigError as e:
        print(f"configuration invalide : {e}", file=sys.stderr)
        return 2
    if args.command != "health":
        log_mod.setup(cfg_level)
    return int(args.fn(args) or 0)


if __name__ == "__main__":
    sys.exit(main())
