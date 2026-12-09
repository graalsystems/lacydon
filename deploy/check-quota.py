#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""La somme des limites tient-elle dans le ResourceQuota du namespace ?

`check-rendered.py` vérifie le **LimitRange** : `limits.cpu ≤ 2` et
`limits.memory ≤ 4Gi` **par conteneur**. C'est une contrainte par conteneur, et
elle ne dit rien du total. Le **ResourceQuota** du namespace, lui, borne la SOMME :
défauts de la plateforme hôte, `limits.cpu 8` et `limits.memory 16Gi`
(`requests` 4 / 8Gi).

Dépasser un ResourceQuota ne casse pas le rendu et ne casse pas le sync : le
dernier pod demandé est **refusé à l'admission** avec
`exceeded quota: <quota du namespace>`. ArgoCD montre l'Application
`Synced`, le Deployment existe, et **le pod n'apparaît jamais**. C'est la panne la
plus discrète du lot, et elle ne se découvre qu'au déploiement.

Mesuré le 2026-09-26, avant ce contrôle : **prod demandait `limits.cpu` 9,40 pour
un plafond de 8**. dev tenait (4,20).

## Comment le quota compte, et le piège des init-containers

Kubernetes ne fait pas la somme naïve : pour un pod, la consommation retenue est

    max( somme des `containers` , max des `initContainers` )

parce que les init-containers tournent l'un après l'autre, **avant** les autres.
Un `preflight-secrets` à 200m ne coûte donc rien tant qu'un conteneur normal
dépasse 200m. Compter les init-containers dans la somme (ce qu'on fait
naturellement) surestime, et faire l'inverse sous-estime : les deux donnent un
verdict faux. C'est pourquoi cette formule est écrite ici plutôt que devinée.

    helm template <les 3 charts> | deploy/check-quota.py --env prod
"""
from __future__ import annotations

import argparse
import sys

import yaml

# Défauts de la plateforme hôte de référence (« cpu 4/8, mémoire 8Gi/16Gi »).
# `namespace.quota` du locataire peut les relever ; `values-graal-*.yaml` d'infra
# ne le fait pas aujourd'hui (`quota: {}`).
PLAFONDS = {
    "limits.cpu": 8.0,
    "limits.memory": 16.0,      # Gi
    "requests.cpu": 4.0,
    "requests.memory": 8.0,     # Gi
}


def cpu(valeur) -> float:
    v = str(valeur)
    if v.endswith("m"):
        return float(v[:-1]) / 1000
    return float(v or 0)


def gio(valeur) -> float:
    v = str(valeur)
    for suffixe, facteur in (("Ki", 1 / 1048576), ("Mi", 1 / 1024), ("Gi", 1.0),
                             ("M", 0.000931), ("G", 0.954), ("Ti", 1024.0)):
        if v.endswith(suffixe):
            return float(v[: -len(suffixe)]) * facteur
    return float(v or 0) / 1073741824


def totaux(docs) -> tuple[dict[str, float], list[str]]:
    total = {cle: 0.0 for cle in PLAFONDS}
    details: list[str] = []

    for doc in docs:
        if not doc:
            continue
        kind = doc.get("kind")
        nom = (doc.get("metadata") or {}).get("name", "?")

        if kind in ("Deployment", "StatefulSet", "DaemonSet"):
            replicas = (doc.get("spec") or {}).get("replicas", 1)
            spec = ((doc.get("spec") or {}).get("template") or {}).get("spec") or {}
            somme = {cle: 0.0 for cle in PLAFONDS}
            for ct in spec.get("containers") or []:
                res = ct.get("resources") or {}
                somme["limits.cpu"] += cpu((res.get("limits") or {}).get("cpu", 0))
                somme["limits.memory"] += gio((res.get("limits") or {}).get("memory", 0))
                somme["requests.cpu"] += cpu((res.get("requests") or {}).get("cpu", 0))
                somme["requests.memory"] += gio((res.get("requests") or {}).get("memory", 0))
            # max(somme des containers, max des init) — voir le docstring.
            for ct in spec.get("initContainers") or []:
                res = ct.get("resources") or {}
                somme["limits.cpu"] = max(somme["limits.cpu"], cpu((res.get("limits") or {}).get("cpu", 0)))
                somme["limits.memory"] = max(somme["limits.memory"], gio((res.get("limits") or {}).get("memory", 0)))
                somme["requests.cpu"] = max(somme["requests.cpu"], cpu((res.get("requests") or {}).get("cpu", 0)))
                somme["requests.memory"] = max(somme["requests.memory"], gio((res.get("requests") or {}).get("memory", 0)))
            for cle in total:
                total[cle] += somme[cle] * replicas
            details.append(f"    {nom:<26} x{replicas}  limits cpu={somme['limits.cpu'] * replicas:.2f} "
                           f"mem={somme['limits.memory'] * replicas:.2f}Gi")

        elif kind == "postgresql":
            # Le CR de l'opérateur Zalando : c'est LUI qui produira le StatefulSet,
            # donc ses ressources comptent, mais aucun `helm template` ne les rend
            # sous forme de pod. Sans ce cas, le plus gros consommateur du
            # namespace est invisible — 4 CPU de limites sur 8 en prod.
            instances = (doc.get("spec") or {}).get("numberOfInstances", 1)
            res = (doc.get("spec") or {}).get("resources") or {}
            total["limits.cpu"] += cpu((res.get("limits") or {}).get("cpu", 0)) * instances
            total["limits.memory"] += gio((res.get("limits") or {}).get("memory", 0)) * instances
            total["requests.cpu"] += cpu((res.get("requests") or {}).get("cpu", 0)) * instances
            total["requests.memory"] += gio((res.get("requests") or {}).get("memory", 0)) * instances
            details.append(f"    {nom:<26} x{instances}  limits cpu="
                           f"{cpu((res.get('limits') or {}).get('cpu', 0)) * instances:.2f} "
                           f"mem={gio((res.get('limits') or {}).get('memory', 0)) * instances:.2f}Gi (spilo)")

    return total, details


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--name", default="")
    parser.add_argument("--quota-cpu", type=float, default=PLAFONDS["limits.cpu"],
                        help="plafond limits.cpu du namespace (dérogation de quota posée par la plateforme hôte)")
    parser.add_argument("--quota-memory", type=float, default=PLAFONDS["limits.memory"],
                        help="plafond limits.memory en Gi")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    plafonds = dict(PLAFONDS)
    plafonds["limits.cpu"] = args.quota_cpu
    plafonds["limits.memory"] = args.quota_memory
    plafonds["requests.cpu"] = args.quota_cpu / 2
    plafonds["requests.memory"] = args.quota_memory / 2

    total, details = totaux(yaml.safe_load_all(sys.stdin))
    prefixe = f"{args.name} : " if args.name else ""

    if args.verbose:
        for ligne in details:
            print(ligne)

    depasse = [cle for cle in plafonds if total[cle] > plafonds[cle] + 1e-9]
    if depasse:
        for cle in depasse:
            unite = "" if cle.endswith("cpu") else " Gi"
            print(f"{prefixe}✗ {cle} = {total[cle]:.2f}{unite} pour un plafond de "
                  f"{plafonds[cle]:.2f}{unite} : le DERNIER pod demandé sera refusé à l'admission "
                  f"(`exceeded quota`), l'Application restera `Synced`, "
                  f"et le pod n'apparaîtra jamais.", file=sys.stderr)
        for ligne in details:
            print(ligne, file=sys.stderr)
        print(f"{prefixe}  → réduire les limites, ou demander une dérogation "
              f"quota du namespace, côté plateforme hôte.",
              file=sys.stderr)
        return 1

    print(f"{prefixe}limits cpu={total['limits.cpu']:.2f}/{plafonds['limits.cpu']:.0f}, "
          f"mem={total['limits.memory']:.1f}/{plafonds['limits.memory']:.0f} Gi ; "
          f"requests cpu={total['requests.cpu']:.2f}/{plafonds['requests.cpu']:.0f}, "
          f"mem={total['requests.memory']:.1f}/{plafonds['requests.memory']:.0f} Gi — tient dans le quota.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
