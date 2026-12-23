#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Helm post-renderer that PLAYS the admission of the OpenShift `restricted-v2` SCC (register F9.5).

k3d has no SCC. This filter does, on the rendered YAML, the two things that `restricted-v2` does at
pod admission, and nothing else:

  1. it REFUSES a pod that itself sets `runAsUser`, `runAsGroup` or `fsGroup` outside the range of
     the namespace (MustRunAsRange) — a chart that sets `runAsUser: 10001` would be refused by OpenShift;
  2. it ASSIGNS the UID and the fsGroup of the range (first UID of the range, as OpenShift does when
     the pod asks for none), at pod level. It does NOT set `runAsGroup`: neither does OpenShift, and
     the process then runs with GID 0 (the UID is in no image's /etc/passwd).

Usage:  helm template|install … --post-renderer dev/k3d/platform/checks/scc-restricted-v2.py
        (SCC_UID=<first UID of the range>, SCC_UID_SIZE=<size of the range>, default 10000)
"""
import os
import sys

import yaml

UID = int(os.environ["SCC_UID"])
RANGE_SIZE = int(os.environ.get("SCC_UID_SIZE", "10000"))
UID_RANGE = range(UID, UID + RANGE_SIZE)
PARENTS = {"Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "Job"}

docs = [d for d in yaml.safe_load_all(sys.stdin) if d is not None]
refusal = []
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
    item_name = f"{kind}/{d.get('metadata', {}).get('name')}"
    psc = spec.setdefault("securityContext", {})
    for k in ("runAsUser", "runAsGroup", "fsGroup"):
        if k in psc and psc[k] not in UID_RANGE:
            refusal.append(f"{item_name}: securityContext.{k}={psc[k]} outside the range {UID}/{RANGE_SIZE}")
    for key in ("initContainers", "containers"):
        for c in spec.get(key) or []:
            csc = c.get("securityContext") or {}
            for k in ("runAsUser", "runAsGroup"):
                if k in csc and csc[k] not in UID_RANGE:
                    refusal.append(f"{item_name} {key}/{c.get('name')}: securityContext.{k}={csc[k]} out of range")
    psc.setdefault("runAsUser", UID)
    psc.setdefault("fsGroup", UID)

if refusal:
    print("restricted-v2 WOULD REFUSE:", *refusal, sep="\n  ", file=sys.stderr)
    sys.exit(1)
yaml.safe_dump_all(docs, sys.stdout, sort_keys=False)
