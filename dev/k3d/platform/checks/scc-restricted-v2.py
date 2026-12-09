#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Post-renderer Helm qui JOUE l'admission de la SCC OpenShift `restricted-v2` (registre F9.5).

k3d n'a pas de SCC. Ce filtre fait, sur le YAML rendu, les deux choses que `restricted-v2` fait à
l'admission d'un pod, et rien d'autre :

  1. il REFUSE un pod qui fixe lui-même `runAsUser`, `runAsGroup` ou `fsGroup` hors de la plage du
     namespace (MustRunAsRange) — un chart qui pose `runAsUser: 10001` serait refusé par OpenShift ;
  2. il ATTRIBUE l'UID et le fsGroup de la plage (premier UID de la plage, comme OpenShift quand le
     pod n'en demande pas), au niveau du pod. Il ne pose PAS `runAsGroup` : OpenShift non plus, et le
     processus tourne alors avec le GID 0 (l'UID n'est dans aucun /etc/passwd d'image).

Usage :  helm template|install … --post-renderer dev/k3d/platform/checks/scc-restricted-v2.py
         (SCC_UID=<premier UID de la plage>, SCC_UID_TAILLE=<taille de la plage>, défaut 10000)
"""
import os
import sys

import yaml

UID = int(os.environ["SCC_UID"])
TAILLE = int(os.environ.get("SCC_UID_TAILLE", "10000"))
PLAGE = range(UID, UID + TAILLE)
PARENTS = {"Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "Job"}

docs = [d for d in yaml.safe_load_all(sys.stdin) if d is not None]
refus = []
for d in docs:
    if not isinstance(d, dict):
        continue
    kind = d.get("kind")
    if kind == "Pod":
        spec = d.setdefault("spec", {})
    elif kind in PARENTS:
        spec = d.setdefault("spec", {}).setdefault("template", {}).setdefault("spec", {})
    elif kind == "CronJob":
        spec = (d["spec"]["jobTemplate"].setdefault("spec", {}).setdefault("template", {})
                .setdefault("spec", {}))
    else:
        continue
    nom = f"{kind}/{d.get('metadata', {}).get('name')}"
    psc = spec.setdefault("securityContext", {})
    for k in ("runAsUser", "runAsGroup", "fsGroup"):
        if k in psc and psc[k] not in PLAGE:
            refus.append(f"{nom} : securityContext.{k}={psc[k]} hors de la plage {UID}/{TAILLE}")
    for key in ("initContainers", "containers"):
        for c in spec.get(key) or []:
            csc = c.get("securityContext") or {}
            for k in ("runAsUser", "runAsGroup"):
                if k in csc and csc[k] not in PLAGE:
                    refus.append(f"{nom} {key}/{c.get('name')} : securityContext.{k}={csc[k]} hors plage")
    psc.setdefault("runAsUser", UID)
    psc.setdefault("fsGroup", UID)

if refus:
    print("restricted-v2 REFUSERAIT :", *refus, sep="\n  ", file=sys.stderr)
    sys.exit(1)
yaml.safe_dump_all(docs, sys.stdout, sort_keys=False)
