#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks the `admin` realm RENDERED by deploy/keycloak (ConfigMap `graal-keycloak-realm-import`).

Two defects paid for on 2026-11-03, invisible to helm lint and kubeconform alike, because they are
KEYCLOAK rules and not Kubernetes ones:

1. a client `description` longer than 255 characters: the column is a varchar(255). The
   realm reconciliation (KeycloakRealmSync) returned 500 on every round (#521), and nothing of the export
   was applied any more;
2. a `*` wildcard ELSEWHERE than at the end of a redirect URI: Keycloak only understands it at the end of
the URI.
   `<identity>/realms/*/broker/*/endpoint` returned `invalid_redirect_uri`, and the platform
   administrator's login to a tenant failed (#520).

Usage: helm template x deploy/keycloak -f <values> | deploy/check-realm-export.py <label>
        deploy/check-realm-export.py --autotest   (both defects must be seen)
"""
import json
import sys

import yaml

MAX_DESCRIPTION = 255  # description columns of CLIENT and ROLE_ENTITY (varchar(255))


def defaults(realm: dict) -> list[str]:
    found = []
    for client in realm.get("clients", []):
        cid = client.get("clientId", "?")
        description = client.get("description") or ""
        if len(description) > MAX_DESCRIPTION:
            found.append(f"client {cid}: description of {len(description)} characters (> {MAX_DESCRIPTION})")
        for uri in client.get("redirectUris", []) + client.get("webOrigins", []):
            if "*" in uri[:-1]:
                found.append(f"client {cid}: wildcard not at the end of the URI, which Keycloak does not understand: {uri}")
    for role in (realm.get("roles") or {}).get("realm", []):
        if len(role.get("description") or "") > MAX_DESCRIPTION:
            found.append(f"role {role.get('name')}: description of more than {MAX_DESCRIPTION} characters")
    return found


def rendered_realms(manifests: str) -> list[dict]:
    out = []
    for doc in yaml.safe_load_all(manifests):
        if doc and doc.get("kind") == "ConfigMap":
            for key, value in (doc.get("data") or {}).items():
                if key.startswith("realm-export") and key.endswith(".json"):
                    out.append(json.loads(value))
    return out


def autotest() -> int:
    bad = {"clients": [{"clientId": "a", "description": "x" * 256},
                           {"clientId": "b", "redirectUris": ["https://id/realms/*/broker/*/endpoint"]}]}
    good = {"clients": [{"clientId": "c", "description": "x" * 255, "redirectUris": ["https://id/realms/*"]}]}
    if len(defaults(bad)) != 2 or defaults(good):
        print("self-test: the checker no longer sees the two defects", file=sys.stderr)
        return 1
    return 0


def main() -> int:
    if sys.argv[1:] == ["--autotest"]:
        return autotest()
    label = sys.argv[1] if len(sys.argv) > 1 else "keycloak"
    realms = rendered_realms(sys.stdin.read())
    if not realms:
        print(f"  ✗ {label}: no realm-export*.json in the render", file=sys.stderr)
        return 1
    found = [d for r in realms for d in defaults(r)]
    for d in found:
        print(f"  ✗ {label} : {d}", file=sys.stderr)
    if not found:
        print(f"  {label}: rendered realm compliant with Keycloak rules (descriptions ≤ {MAX_DESCRIPTION}, wildcards at URI end)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
