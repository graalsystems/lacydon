#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Does the sum of limits fit in the namespace ResourceQuota?

`check-rendered.py` verifies the **LimitRange**: `limits.cpu ≤ 2` and
`limits.memory ≤ 4Gi` **per container**. That is a per-container constraint, and
it says nothing about the total. The namespace **ResourceQuota**, for its part, bounds
the SUM: host platform defaults, `limits.cpu 8` and `limits.memory 16Gi`
(`requests` 4 / 8Gi).

Exceeding a ResourceQuota does not break the render and does not break the sync: the
last pod requested is **refused at admission** with
`exceeded quota: <namespace quota>`. ArgoCD shows the Application
`Synced`, the Deployment exists, and **the pod never appears**. It is the most
discreet failure of the lot, and it is only discovered at deployment.

Measured on 2026-09-26, before this check: **prod was requesting `limits.cpu` 9.40 for
a cap of 8**. dev was within it (4.20).

## How the quota counts, and the init-container trap

Kubernetes does not do the naive sum: for a pod, the consumption retained is

    max( sum of `containers` , max of `initContainers` )

because init-containers run one after the other, **before** the others.
A `preflight-secrets` at 200m therefore costs nothing as long as a normal container
exceeds 200m. Counting init-containers in the sum (which is what one does
naturally) overestimates, and doing the opposite underestimates: both give a
wrong verdict. That is why this formula is written here rather than guessed.

    helm template <les 3 charts> | deploy/check-quota.py --env prod
"""
from __future__ import annotations

import argparse
import sys

import yaml

# Defaults of the reference host platform ("cpu 4/8, memory 8Gi/16Gi").
# The tenant's `namespace.quota` can raise them; the infra's `values-graal-*.yaml`
# does not do so today (`quota: {}`).
CAPS = {
    "limits.cpu": 8.0,
    "limits.memory": 16.0,      # Gi
    "requests.cpu": 4.0,
    "requests.memory": 8.0,     # Gi
}


def cpu(value) -> float:
    v = str(value)
    if v.endswith("m"):
        return float(v[:-1]) / 1000
    return float(v or 0)


def gio(value) -> float:
    v = str(value)
    for suffix, factor in (("Ki", 1 / 1048576), ("Mi", 1 / 1024), ("Gi", 1.0),
                             ("M", 0.000931), ("G", 0.954), ("Ti", 1024.0)):
        if v.endswith(suffix):
            return float(v[: -len(suffix)]) * factor
    return float(v or 0) / 1073741824


def totals(docs) -> tuple[dict[str, float], list[str]]:
    total = {key_name: 0.0 for key_name in CAPS}
    details: list[str] = []

    for doc in docs:
        if not doc:
            continue
        kind = doc.get("kind")
        item_name = (doc.get("metadata") or {}).get("name", "?")

        if kind in ("Deployment", "StatefulSet", "DaemonSet"):
            replicas = (doc.get("spec") or {}).get("replicas", 1)
            spec = ((doc.get("spec") or {}).get("template") or {}).get("spec") or {}
            amount_sum = {key_name: 0.0 for key_name in CAPS}
            for ct in spec.get("containers") or []:
                res = ct.get("resources") or {}
                amount_sum["limits.cpu"] += cpu((res.get("limits") or {}).get("cpu", 0))
                amount_sum["limits.memory"] += gio((res.get("limits") or {}).get("memory", 0))
                amount_sum["requests.cpu"] += cpu((res.get("requests") or {}).get("cpu", 0))
                amount_sum["requests.memory"] += gio((res.get("requests") or {}).get("memory", 0))
            # max(sum of containers, max of inits) — see the docstring.
            for ct in spec.get("initContainers") or []:
                res = ct.get("resources") or {}
                amount_sum["limits.cpu"] = max(amount_sum["limits.cpu"], cpu((res.get("limits") or {}).get("cpu", 0)))
                amount_sum["limits.memory"] = max(amount_sum["limits.memory"], gio((res.get("limits") or {}).get("memory", 0)))
                amount_sum["requests.cpu"] = max(amount_sum["requests.cpu"], cpu((res.get("requests") or {}).get("cpu", 0)))
                amount_sum["requests.memory"] = max(amount_sum["requests.memory"], gio((res.get("requests") or {}).get("memory", 0)))
            for key_name in total:
                total[key_name] += amount_sum[key_name] * replicas
            details.append(f"    {item_name:<26} x{replicas}  limits cpu={amount_sum['limits.cpu'] * replicas:.2f} "
                           f"mem={amount_sum['limits.memory'] * replicas:.2f}Gi")

        elif kind == "postgresql":
            # The CR of the Zalando operator: IT is what will produce the StatefulSet,
            # so its resources count, but no `helm template` renders them
            # as a pod. Without this case, the biggest consumer of the
            # namespace is invisible — 4 CPU of limits out of 8 in prod.
            instances = (doc.get("spec") or {}).get("numberOfInstances", 1)
            res = (doc.get("spec") or {}).get("resources") or {}
            total["limits.cpu"] += cpu((res.get("limits") or {}).get("cpu", 0)) * instances
            total["limits.memory"] += gio((res.get("limits") or {}).get("memory", 0)) * instances
            total["requests.cpu"] += cpu((res.get("requests") or {}).get("cpu", 0)) * instances
            total["requests.memory"] += gio((res.get("requests") or {}).get("memory", 0)) * instances
            details.append(f"    {item_name:<26} x{instances}  limits cpu="
                           f"{cpu((res.get('limits') or {}).get('cpu', 0)) * instances:.2f} "
                           f"mem={gio((res.get('limits') or {}).get('memory', 0)) * instances:.2f}Gi (spilo)")

    return total, details


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--name", default="")
    parser.add_argument("--quota-cpu", type=float, default=CAPS["limits.cpu"],
                        help="limits.cpu cap of the namespace (quota waiver set by the host platform)")
    parser.add_argument("--quota-memory", type=float, default=CAPS["limits.memory"],
                        help="limits.memory cap in Gi")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    caps = dict(CAPS)
    caps["limits.cpu"] = args.quota_cpu
    caps["limits.memory"] = args.quota_memory
    caps["requests.cpu"] = args.quota_cpu / 2
    caps["requests.memory"] = args.quota_memory / 2

    total, details = totals(yaml.safe_load_all(sys.stdin))
    prefix_value = f"{args.name} : " if args.name else ""

    if args.verbose:
        for line in details:
            print(line)

    exceeds = [key_name for key_name in caps if total[key_name] > caps[key_name] + 1e-9]
    if exceeds:
        for key_name in exceeds:
            unite = "" if key_name.endswith("cpu") else " Gi"
            print(f"{prefix_value}✗ {key_name} = {total[key_name]:.2f}{unite} for a cap of "
                  f"{caps[key_name]:.2f}{unite}: the LAST pod requested will be refused at admission "
                  f"(`exceeded quota`), the Application will stay `Synced`, "
                  f"and the pod will never appear.", file=sys.stderr)
        for line in details:
            print(line, file=sys.stderr)
        print(f"{prefix_value}  → reduce the limits, or request a namespace quota "
              f"waiver, on the host platform side.",
              file=sys.stderr)
        return 1

    print(f"{prefix_value}limits cpu={total['limits.cpu']:.2f}/{caps['limits.cpu']:.0f}, "
          f"mem={total['limits.memory']:.1f}/{caps['limits.memory']:.0f} Gi; "
          f"requests cpu={total['requests.cpu']:.2f}/{caps['requests.cpu']:.0f}, "
          f"mem={total['requests.memory']:.1f}/{caps['requests.memory']:.0f} Gi — fits within the quota.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
