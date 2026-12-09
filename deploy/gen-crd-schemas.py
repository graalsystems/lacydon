#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fabrique le catalogue de schémas JSON des CRD de la plateforme, pour kubeconform.

POURQUOI CE FICHIER EXISTE. Sans catalogue, `kubeconform -strict -summary` SAUTE
les types qu'il ne connaît pas — VirtualServer, InfisicalSecret, postgresql — et
affiche quand même « 0 invalid ». Un VirtualServer avec un champ inventé passe
donc le contrôle et casse au sync. Le piège a déjà été payé côté infra
(ArgoCD, Cilium, Kyverno) : on ne le repaie pas ici.

Les schémas sont générés DEPUIS LE CLUSTER (lecture seule) et COMMITÉS : le
contrôle doit tourner sans cluster, sans réseau, et donner le même verdict
demain. Les régénérer après une montée d'opérateur :

    deploy/gen-crd-schemas.py --context dev

Disposition attendue par `deploy/check-charts.sh` :
    deploy/schemas/<group>/<kind en minuscules>_<version>.json
(c'est la convention du catalogue datreeio/CRDs-catalog, pour qu'un schéma
manquant puisse être pris là-bas sans réorganiser quoi que ce soit).
"""
import argparse
import json
import pathlib
import subprocess
import sys

# Les CRD que les charts de graal rendent réellement. Liste FERMÉE : un type de
# plus doit être une décision, pas une surprise (check-charts.sh le vérifie).
CRDS = [
    ("virtualservers.k8s.nginx.org", "VirtualServer"),
    # ADR 0105, lot H11 (2026-10-29) : l'exposition TCP du pont YARN (RM 8032, historique 10020) sur un listener
    # dédié de NGINX. Schéma initial pris du catalogue datreeio/CRDs-catalog (même disposition) ; à régénérer depuis dev.
    ("transportservers.k8s.nginx.org", "TransportServer"),
    ("infisicalsecrets.secrets.infisical.com", "InfisicalSecret"),
    ("postgresqls.acid.zalan.do", "postgresql"),
    # Le TLS interne du Trino de la plateforme (deploy/graal/templates/trino.yaml).
    ("issuers.cert-manager.io", "Issuer"),
    ("certificates.cert-manager.io", "Certificate"),
    # F9.7 (ADR 0053) : le VMPodScrape de graal-api. Schéma initial pris du catalogue
    # datreeio/CRDs-catalog (2026-10-10, même disposition) ; à régénérer depuis dev.
    ("vmpodscrapes.operator.victoriametrics.com", "VMPodScrape"),
    # Observabilité facultative du chart (2026-10-19) : les règles d'alerte (`monitoring.rules`,
    # VMRule par défaut, PrometheusRule pour un Prometheus Operator) et le PodMonitor du profil
    # vanilla (`monitoring.podMonitor`). Les CRD monitoring.coreos.com existent sur dev (posées
    # avec l'opérateur VictoriaMetrics, qui les convertit) : schémas lus là, comme les autres.
    ("vmrules.operator.victoriametrics.com", "VMRule"),
    ("prometheusrules.monitoring.coreos.com", "PrometheusRule"),
    ("podmonitors.monitoring.coreos.com", "PodMonitor"),
]

# Ce que tout objet Kubernetes porte et qu'un openAPIV3Schema de CRD ne décrit
# pas toujours. Sans ces trois entrées, `kubeconform -strict` (qui interdit les
# propriétés hors schéma) refuserait `apiVersion`, `kind` et `metadata` — donc
# TOUS les objets, ce qui ressemble à un vrai échec et n'en est pas un.
STANDARD_PROPERTIES = {
    "apiVersion": {"type": "string"},
    "kind": {"type": "string"},
    "metadata": {"type": "object"},
}


def convert(node):
    """OpenAPI v3 (dialecte Kubernetes) → JSON Schema draft-07.

    Deux traductions, pas une simple épuration :

    1. `x-kubernetes-preserve-unknown-fields: true` DEVIENT
       `additionalProperties: true`. C'est le seul endroit où la CRD dit « ici,
       tout est permis » ; le jeter reviendrait à fermer un champ libre.
    2. Tout autre objet qui déclare des `properties` et ne dit rien sur les
       autres est FERMÉ (`additionalProperties: false`). C'est ce qui donne son
       sens à `kubeconform -strict` : sans cette fermeture, un champ inventé est
       accepté en silence — vérifié, `hosttypo:` dans un VirtualServer passait.
       kubeconform n'injecte pas cette fermeture lui-même pour un catalogue
       local : il compte sur des schémas déjà stricts (le registre par défaut a
       des fichiers `-strict.json` séparés).
    """
    if isinstance(node, list):
        return [convert(v) for v in node]
    if not isinstance(node, dict):
        return node

    preserve_unknown = node.get("x-kubernetes-preserve-unknown-fields") is True
    out = {k: convert(v) for k, v in node.items()
           if not k.startswith("x-kubernetes-")}

    if preserve_unknown:
        out["additionalProperties"] = True
    elif "properties" in out and "additionalProperties" not in out:
        out["additionalProperties"] = False
    return out


def to_json_schema(open_api_schema):
    schema = convert(open_api_schema) or {}
    schema.setdefault("type", "object")
    props = schema.setdefault("properties", {})
    for name, spec in STANDARD_PROPERTIES.items():
        props.setdefault(name, spec)
    # La racine reste fermée, mais `metadata` est libre : un objet porte des
    # labels, des annotations et des champs gérés que la CRD ne décrit pas.
    props["metadata"] = {"type": "object"}
    schema["additionalProperties"] = False
    schema["$schema"] = "http://json-schema.org/draft-07/schema#"
    return schema


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--context", default="dev",
                    help="contexte kubectl à LIRE (jamais muté)")
    ap.add_argument("--out", default=str(pathlib.Path(__file__).parent / "schemas"))
    ap.add_argument("--only", action="append", default=[], metavar="KIND",
                    help="ne régénérer que ce kind (répétable) — sans lui, tout le catalogue "
                         "est réécrit, y compris des schémas pris ailleurs (VMPodScrape)")
    args = ap.parse_args()
    unknown = set(args.only) - {k for _, k in CRDS}
    if unknown:
        sys.exit(f"--only : kind(s) hors de la liste CRDS : {', '.join(sorted(unknown))}")

    out = pathlib.Path(args.out)
    written = []
    for crd_name, kind in CRDS:
        if args.only and kind not in args.only:
            continue
        raw = subprocess.run(
            ["kubectl", "--context", args.context, "get", "crd", crd_name, "-o", "json"],
            capture_output=True, text=True)
        if raw.returncode != 0:
            sys.exit(f"{crd_name} : lecture impossible sur le contexte "
                     f"`{args.context}` — {raw.stderr.strip()}")
        crd = json.loads(raw.stdout)
        group = crd["spec"]["group"]
        for version in crd["spec"]["versions"]:
            if not version.get("served"):
                continue
            open_api = (version.get("schema") or {}).get("openAPIV3Schema")
            if not open_api:
                print(f"⚠️  {kind}/{version['name']} : la CRD ne publie AUCUN "
                      "schéma — kubeconform ne pourra rien valider dessus.",
                      file=sys.stderr)
                continue
            path = out / group / f"{kind.lower()}_{version['name']}.json"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(to_json_schema(open_api),
                                       indent=2, sort_keys=True) + "\n")
            written.append(path)
            print(f"{path} ({path.stat().st_size} octets)")

    if not written:
        sys.exit("aucun schéma écrit.")


if __name__ == "__main__":
    main()
