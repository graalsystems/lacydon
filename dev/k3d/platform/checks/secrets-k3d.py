#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Do the Secrets cited by the charts RENDERED FOR k3d exist on k3d — names AND keys?

    python3 dev/k3d/platform/checks/secrets-k3d.py            # renders the three charts itself
    python3 dev/k3d/platform/checks/secrets-k3d.py --autotest # negative control of the checker

Why. `dev/k3d/platform/up.sh` stacks `<operator>/deploy/<chart>/values-dev.yaml` then
`values/<chart>-local.yaml`. A key added to values-dev that names a platform Secret
(Infisical, Ansible) passes every chart check, then leaves the k3d pod in
`CreateContainerConfigError` — and graal-api, Keycloak with it. Measured on 2026-10-03:
`graal-postgres-cluster-walg-dev` (37c9f60e), seen only at the next `up.sh`.

What k3d provides, and nothing else:
  - `graal-app-secrets`, created by `up.sh`: its keys are the script's `--from-literal=KEY=`;
  - the Secrets of the Zalando operator, `<user>.<cluster>.credentials.postgresql.acid.zalan.do`
    (keys `username`, `password`) for each user of the rendered `postgresql` resource;
  - the cert-manager TLS Secrets: `Certificate.spec.secretName`, and `VirtualServer.spec.tls.secret`
    when the VirtualServer carries `tls.cert-manager` (keys `tls.crt`, `tls.key`, `ca.crt`);
  - every `kind: Secret` of a rendering or of the k3d manifests (`dev/k3d/**/manifests/*.yaml`).

A missing `optional: true` reference is reported without failing.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
from pathlib import Path

import yaml

ROOT_DIR = Path(__file__).resolve().parents[4]
# The operator's profile (values-dev.yaml) lives in their deployment repository (2026-12-06):
# GRAAL_OPERATOR_DIR, by default ../lacydon-deploy next to the clone (same rule as dev/lib/common.sh).
OPERATOR = (ROOT_DIR / os.environ.get("GRAAL_OPERATOR_DIR", "../lacydon-deploy")).resolve()
CHARTS = ("postgres", "keycloak", "graal")  # postgres first: it declares the users
NS = "graal"
UP_SH = ROOT_DIR / "dev/k3d/platform/up.sh"
MANIFESTS = sorted(ROOT_DIR.glob("dev/k3d/**/manifests/*.yaml"))
ZALANDO_KEYS = {"username", "password"}
TLS_KEYS = {"tls.crt", "tls.key", "ca.crt"}


def render(chart: str) -> list[dict]:
    output = subprocess.run(
        ["helm", "template", chart, str(ROOT_DIR / "deploy" / chart), "-n", NS,
         "-f", str(OPERATOR / "deploy" / chart / "values-dev.yaml"),
         "-f", str(ROOT_DIR / "dev/k3d/platform/values" / f"{chart}-local.yaml")],
        check=True, capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(output) if d]


def up_sh_keys(text_value: str) -> set[str]:
    block = text_value.split("create secret generic graal-app-secrets", 1)
    if len(block) < 2:
        return set()
    body = block[1].split("| k ", 1)[0].split("| kubectl", 1)[0]
    return set(re.findall(r"--from-literal=([A-Za-z0-9_.-]+)=", body))


def supplied(docs: list[dict], up_sh: str) -> dict[str, set[str] | None]:
    """Name → known keys (None = unknown keys, only the name is checked)."""
    available: dict[str, set[str] | None] = {"graal-app-secrets": up_sh_keys(up_sh)}
    for d in docs:
        kind, spec = d.get("kind"), d.get("spec") or {}
        if kind == "postgresql":
            cluster = d["metadata"]["name"]
            for user in (spec.get("users") or {}):
                available[f"{user}.{cluster}.credentials.postgresql.acid.zalan.do"] = set(ZALANDO_KEYS)
        elif kind == "Certificate" and spec.get("secretName"):
            available[spec["secretName"]] = set(TLS_KEYS)
        elif kind == "VirtualServer" and (spec.get("tls") or {}).get("cert-manager") and spec["tls"].get("secret"):
            available[spec["tls"]["secret"]] = set(TLS_KEYS)
        elif kind == "Secret":
            available[d["metadata"]["name"]] = set((d.get("data") or {}) | (d.get("stringData") or {}))
    return available


def references(o, file_or_url_path: str, acc: list[tuple[str, str | None, bool, str]]) -> None:
    """(name, key or None, optional, where)."""
    if isinstance(o, dict):
        for k, v in o.items():
            here = f"{file_or_url_path}.{k}"
            if k == "secretKeyRef" and isinstance(v, dict):
                acc.append((v.get("name"), v.get("key"), bool(v.get("optional")), here))
            elif k == "secretRef" and isinstance(v, dict):
                acc.append((v.get("name"), None, bool(v.get("optional")), here))
            elif k == "secret" and isinstance(v, dict) and "secretName" in v:
                acc.append((v["secretName"], None, bool(v.get("optional")), here))
            elif k == "imagePullSecrets" and isinstance(v, list):
                acc.extend((x.get("name"), None, False, here) for x in v)
            else:
                references(v, here, acc)
    elif isinstance(o, list):
        for i, x in enumerate(o):
            references(x, f"{file_or_url_path}[{i}]", acc)


def verify(docs: list[dict], up_sh: str) -> tuple[list[str], list[str]]:
    available = supplied(docs, up_sh)
    errors, notes = [], []
    for d in docs:
        if d.get("kind") == "VirtualServer":
            continue  # its tls.secret is a PRODUCT (cert-manager), not a dependency
        acc: list = []
        references(d.get("spec") or {}, "spec", acc)
        for item_name, key_name, optional, ou in acc:
            obj = f"{d['kind']}/{d['metadata']['name']} {ou}"
            keys = available.get(item_name, "absent")
            if keys == "absent":
                target = notes if optional else errors
                target.append(f"Secret '{item_name}' missing from k3d — {obj}")
            elif key_name and keys is not None and key_name not in keys:
                target = notes if optional else errors
                target.append(f"key '{key_name}' missing from Secret '{item_name}' on k3d — {obj}")
    return errors, notes


def autotest() -> int:
    up = (
        "k create secret generic graal-app-secrets --dry-run=client -o yaml \\\n"
        "  --from-literal=A=1 \\\n  | k apply -f -"
    )
    base = [{"kind": "postgresql", "metadata": {"name": "pg"}, "spec": {"users": {"graal": []}}}]
    pod = lambda refs: {"kind": "Deployment", "metadata": {"name": "x"},  # noqa: E731
                        "spec": {"template": {"spec": {"containers": [{"env": refs}]}}}}
    ref = lambda n, k, opt=False: {"valueFrom": {"secretKeyRef": {"name": n, "key": k, "optional": opt}}}  # noqa: E731
    case_name = [
        ("Secret missing", [pod([ref("walg-dev", "AWS_ACCESS_KEY_ID")])], 1),
        ("key missing from graal-app-secrets", [pod([ref("graal-app-secrets", "B")])], 1),
        ("key present", [pod([ref("graal-app-secrets", "A")])], 0),
        ("derived Zalando Secret", [pod([ref("graal.pg.credentials.postgresql.acid.zalan.do", "password")])], 0),
        ("missing but optional", [pod([ref("walg-dev", "X", True)])], 0),
    ]
    rc = 0
    for item_name, docs, expected_value in case_name:
        errors, _ = verify(base + docs, up)
        ok = (len(errors) > 0) == bool(expected_value)
        rc |= not ok
        print(f"  {'✓' if ok else '✗'} self-test: {item_name} ({len(errors)} error(s))")
    return rc


def main() -> int:
    if "--autotest" in sys.argv:
        return autotest()
    docs = [d for c in CHARTS for d in render(c)]
    for f in MANIFESTS:
        docs += [d for d in yaml.safe_load_all(f.read_text()) if d]
    errors, notes = verify(docs, UP_SH.read_text())
    for n in notes:
        print(f"  · {n} (optional)")
    for e in errors:
        print(f"  ✗ {e}", file=sys.stderr)
    if errors:
        print(f"  {len(errors)} reference(s) that k3d does not provide: override in "
              "dev/k3d/platform/values/<chart>-local.yaml, or provide the Secret in up.sh.", file=sys.stderr)
        return 1
    print(f"  Secrets cited by the k3d renders: all provided ({len(supplied(docs, UP_SH.read_text()))} known)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
