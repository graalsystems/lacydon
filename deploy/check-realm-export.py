#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Contrôle le realm `admin` RENDU par deploy/keycloak (ConfigMap `graal-keycloak-realm-import`).

Deux défauts payés le 2026-11-03, invisibles de helm lint comme de kubeconform, parce que ce sont des
règles de KEYCLOAK et pas de Kubernetes :

1. une `description` de client de plus de 255 caractères : la colonne est un varchar(255). Le
   rapprochement du realm (KeycloakRealmSync) rendait 500 à chaque tour (#521), et plus rien de l'export
   n'était appliqué ;
2. un joker `*` AILLEURS qu'en fin de redirect URI : Keycloak ne le comprend qu'en fin d'URI.
   `<identity>/realms/*/broker/*/endpoint` rendait `invalid_redirect_uri`, et la connexion de
   l'administrateur de la plateforme à un tenant échouait (#520).

Usage : helm template x deploy/keycloak -f <values> | deploy/check-realm-export.py <étiquette>
        deploy/check-realm-export.py --autotest   (les deux défauts doivent être vus)
"""
import json
import sys

import yaml

MAX_DESCRIPTION = 255  # colonnes description de CLIENT et de ROLE_ENTITY (varchar(255))


def defauts(realm: dict) -> list[str]:
    found = []
    for client in realm.get("clients", []):
        cid = client.get("clientId", "?")
        description = client.get("description") or ""
        if len(description) > MAX_DESCRIPTION:
            found.append(f"client {cid} : description de {len(description)} caractères (> {MAX_DESCRIPTION})")
        for uri in client.get("redirectUris", []) + client.get("webOrigins", []):
            if "*" in uri[:-1]:
                found.append(f"client {cid} : joker hors fin d'URI, que Keycloak ne comprend pas : {uri}")
    for role in (realm.get("roles") or {}).get("realm", []):
        if len(role.get("description") or "") > MAX_DESCRIPTION:
            found.append(f"rôle {role.get('name')} : description de plus de {MAX_DESCRIPTION} caractères")
    return found


def realms_rendus(manifestes: str) -> list[dict]:
    out = []
    for doc in yaml.safe_load_all(manifestes):
        if doc and doc.get("kind") == "ConfigMap":
            for key, value in (doc.get("data") or {}).items():
                if key.startswith("realm-export") and key.endswith(".json"):
                    out.append(json.loads(value))
    return out


def autotest() -> int:
    mauvais = {"clients": [{"clientId": "a", "description": "x" * 256},
                           {"clientId": "b", "redirectUris": ["https://id/realms/*/broker/*/endpoint"]}]}
    bon = {"clients": [{"clientId": "c", "description": "x" * 255, "redirectUris": ["https://id/realms/*"]}]}
    if len(defauts(mauvais)) != 2 or defauts(bon):
        print("autotest : le vérificateur ne voit plus les deux défauts", file=sys.stderr)
        return 1
    return 0


def main() -> int:
    if sys.argv[1:] == ["--autotest"]:
        return autotest()
    label = sys.argv[1] if len(sys.argv) > 1 else "keycloak"
    realms = realms_rendus(sys.stdin.read())
    if not realms:
        print(f"  ✗ {label} : aucun realm-export*.json dans le rendu", file=sys.stderr)
        return 1
    found = [d for r in realms for d in defauts(r)]
    for d in found:
        print(f"  ✗ {label} : {d}", file=sys.stderr)
    if not found:
        print(f"  {label} : realm rendu conforme aux règles de Keycloak (descriptions ≤ {MAX_DESCRIPTION}, jokers en fin d'URI)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
