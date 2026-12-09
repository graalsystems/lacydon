#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Toute clé Infisical OBLIGATOIRE est-elle gardée par le preflight ?

Le garde `preflight-secrets` (ADR 0005) existe parce que l'opérateur Infisical
**n'échoue pas** sur une clé absente du coffre : il matérialise la chaîne
littérale `<no value>` et se déclare `Ready`. Le pod démarre, l'objet est vert, et
la valeur est fausse.

Ce contrôle ferme le trou du garde lui-même : `api.requiredSecretKeys` est une
liste **écrite à la main** dans `deploy/graal/values.yaml`, alors que les clés du
coffre sont consommées par **les trois charts**. Une clé ajoutée dans
`deploy/keycloak` n'apparaît nulle part dans cette liste, et rien ne le dit.

Mesuré le 2026-09-26, c'était déjà le cas de **deux** clés :

    GRAAL_SEED_CLIENT_SECRET   consommée SANS `optional` par deploy/keycloak
    PLATFORM_ADMIN_PASSWORD    idem

Absentes du coffre, Keycloak importait donc le realm `admin` avec la chaîne
`<no value>` comme secret du client `graal-seed` et comme mot de passe de
`platform-admin`. Le pod est `Ready`, le realm est « importé », et **le seed comme
le smoke ne peuvent plus obtenir un seul jeton** — sans que rien n'ait échoué.

Règle appliquée : une référence `secretKeyRef` vers le Secret d'application
(`graal-app-secrets`) **sans `optional: true`** est une dépendance dure ; elle doit
figurer dans la liste du preflight. Avec `optional: true`, elle doit en être
absente — sinon on rend obligatoire ce qu'on a déclaré dégradable.

    helm template … | deploy/check-vault-keys.py --preflight-from deploy/graal/values.yaml
"""
from __future__ import annotations

import argparse
import re
import sys

import yaml


def refs(docs, secret: str) -> tuple[set[str], set[str]]:
    """Les clés du Secret d'application, séparées en obligatoires / optionnelles."""
    obligatoires: set[str] = set()
    optionnelles: set[str] = set()

    def visiter(noeud, secret_attendu: str) -> None:
        if isinstance(noeud, dict):
            ref = noeud.get("secretKeyRef")
            if isinstance(ref, dict) and ref.get("name") == secret_attendu and ref.get("key"):
                (optionnelles if ref.get("optional") else obligatoires).add(str(ref["key"]))
            # Une clé montée en FICHIER (volume `secret` avec `items`, ex. la clé JWT de
            # Trino) est une consommation au même titre qu'un `secretKeyRef`.
            vol = noeud.get("secret")
            if isinstance(vol, dict) and vol.get("secretName") == secret_attendu:
                for item in vol.get("items") or []:
                    if isinstance(item, dict) and item.get("key"):
                        (optionnelles if vol.get("optional") else obligatoires).add(str(item["key"]))
            for valeur in noeud.values():
                visiter(valeur, secret_attendu)
        elif isinstance(noeud, list):
            for valeur in noeud:
                visiter(valeur, secret_attendu)

    for doc in docs:
        if doc:
            visiter(doc, secret)
    return obligatoires, optionnelles


def preflight_keys(chemin: str, trino_rest: bool = False) -> list[str]:
    """La liste `api.requiredSecretKeys` telle qu'elle est ÉCRITE dans les values.

    On lit les values et non le rendu : le rendu ne porte que le script shell du
    garde, et en extraire la liste par une expression régulière casserait au
    premier changement de formulation. Les clés ajoutées CONDITIONNELLEMENT par le
    gabarit (les deux clés SMTP quand `api.smtp.auth` vaut `true`) sont donc
    absentes d'ici : elles sont traitées à part, plus bas.
    """
    with open(chemin, encoding="utf-8") as f:
        values = yaml.safe_load(f)
    # Un garde par charge qui lit le coffre, même helper `graal.secretPreflightFor` : l'API
    # (`api.requiredSecretKeys`), le Trino de la plateforme (`trino.requiredSecretKeys`, ou
    # `trino.restRequiredSecretKeys` quand le rendu est en mode `trino.catalog.type: rest`) et le
    # catalogue Iceberg REST, Polaris (`polaris.requiredSecretKeys`) — ADR 0084, ADR 0087.
    v = values or {}
    trino = v.get("trino") or {}
    return list((v.get("api") or {}).get("requiredSecretKeys") or []) \
        + list(trino.get("restRequiredSecretKeys" if trino_rest else "requiredSecretKeys") or []) \
        + list((v.get("polaris") or {}).get("requiredSecretKeys") or [])


SECRET = "graal-app-secrets"

# Ajoutées par `_helpers.tpl` quand le relais de courrier est authentifié, donc
# absentes de `requiredSecretKeys`. Le gabarit les rend obligatoires exactement
# quand `api.smtp.auth` vaut "true" ; ce contrôle ne peut pas savoir avec quelles
# values il a été rendu, alors il les accepte des deux côtés.
CONDITIONNELLES = {"SMTP_USERNAME", "SMTP_PASSWORD",
                   # Consommées par le seul pod MLflow (`mlflow.enabled`), qui porte SON
                   # garde `preflight-secrets` sur ces deux clés (templates/mlflow.yaml) : le
                   # garde de graal-api ne tourne pas dans ce pod et ne doit pas les exiger.
                   "MLFLOW_S3_ACCESS_KEY_ID", "MLFLOW_S3_SECRET_ACCESS_KEY"}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--preflight-from", default="deploy/graal/values.yaml")
    parser.add_argument("--name", default="")
    # Le NOM du Secret applicatif : `graal-app-secrets` dans le profil de l'exploitant (Infisical),
    # celui de `existingSecret` dans le profil vanilla. Un nom faux ne trouverait
    # aucune référence et dirait « tout est gardé » pour de mauvaises raisons :
    # d'où le refus d'un rendu sans aucune clé obligatoire, plus bas.
    parser.add_argument("--secret", default=SECRET)
    # Rendu en mode `trino.catalog.type: rest` (ADR 0084, Polaris : ADR 0087) : la liste du garde de
    # Trino est `trino.restRequiredSecretKeys` (plus de clé S3 dans Trino, le secret du client
    # `trino-catalog`).
    parser.add_argument("--trino-rest", action="store_true")
    args = parser.parse_args()

    docs = list(yaml.safe_load_all(sys.stdin))
    obligatoires, optionnelles = refs(docs, args.secret)
    if not obligatoires:
        print(f"{args.name} : ✗ aucune référence au Secret « {args.secret} » dans le rendu — "
              "mauvais nom de Secret, ou rendu vide : rien n'a été vérifié.", file=sys.stderr)
        return 1
    # Le mode de Trino se lit dans le RENDU, par environnement : le profil de l'exploitant concatène dev et prod, qui ont
    # pu être l'un en rest, l'autre en jdbc pendant la bascule (ADR 0087). Le garde de Trino exige
    # `trino.requiredSecretKeys` pour un rendu jdbc, `trino.restRequiredSecretKeys` pour un rendu rest : on prend la
    # liste des modes PRÉSENTS — pas celle du jdbc par défaut quand plus aucun rendu ne l'est (sinon les clés S3 de
    # Trino, devenues optionnelles côté graal-api, passeraient pour exigées).
    def mode_rendu(mode: str) -> bool:
        return any(isinstance(d, dict) and d.get("kind") == "ConfigMap"
                   and f"iceberg.catalog.type={mode}" in str((d.get("data") or {}).get("catalog.properties") or "")
                   for d in docs)
    rest_rendu, jdbc_rendu = args.trino_rest or mode_rendu("rest"), mode_rendu("jdbc")
    gardees: set[str] = set()
    if jdbc_rendu or not rest_rendu:
        gardees |= set(preflight_keys(args.preflight_from, False))
    if rest_rendu:
        gardees |= set(preflight_keys(args.preflight_from, True))
    # Étape 3 de la bascule (ADR 0087, `trino.catalog.restShadow`) : le gabarit ajoute au garde de Trino le secret
    # du client `trino-catalog` quand il rend le catalogue d'ombre `iceberg_rest` — même condition, lue dans le rendu.
    if any(isinstance(d, dict) and d.get("kind") == "ConfigMap" and "iceberg_rest.properties" in (d.get("data") or {}) for d in docs):
        gardees.add("POLARIS_TRINO_CLIENT_SECRET")

    prefixe = f"{args.name} : " if args.name else ""
    constats: list[str] = []

    non_gardees = sorted(obligatoires - gardees - CONDITIONNELLES)
    if non_gardees:
        constats.append(
            "clés consommées SANS `optional` et ABSENTES du preflight — absentes du coffre, "
            "elles vaudront la chaîne « <no value> » et le pod démarrera quand même : "
            + " ".join(non_gardees)
        )

    gardees_optionnelles = sorted((optionnelles - obligatoires) & gardees)
    if gardees_optionnelles:
        constats.append(
            "clés déclarées `optional: true` ET exigées par le preflight — on rend obligatoire "
            "ce qu'on a déclaré dégradable, il faut choisir : " + " ".join(gardees_optionnelles)
        )

    fantomes = sorted(gardees - obligatoires - optionnelles)
    if fantomes:
        constats.append(
            "clés exigées par le preflight et consommées par AUCUN chart — le garde surveille "
            "des clés qui ne servent à rien, ce qui rassure sans rien garder : " + " ".join(fantomes)
        )

    if constats:
        for constat in constats:
            print(f"{prefixe}✗ {constat}", file=sys.stderr)
        return 1

    print(
        f"{prefixe}{len(obligatoires)} clés obligatoires du coffre, toutes gardées par le preflight "
        f"({len(optionnelles)} optionnelles, non exigées)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
