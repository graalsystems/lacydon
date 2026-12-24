#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Builds the catalog of JSON schemas of the platform's CRDs, for kubeconform.

WHY THIS FILE EXISTS. Without a catalog, `kubeconform -strict -summary` SKIPS
the types it does not know — VirtualServer, InfisicalSecret, postgresql — and
still prints "0 invalid". A VirtualServer with an invented field therefore passes
the check and breaks at sync. The trap has already been paid for on the infra side
(ArgoCD, Cilium, Kyverno): we do not pay for it again here.

The schemas are generated FROM THE CLUSTER (read only) and COMMITTED: the
check must run without a cluster, without a network, and give the same verdict
tomorrow. Regenerate them after an operator upgrade:

    deploy/gen-crd-schemas.py --context dev

Layout expected by `deploy/check-charts.sh`:
    deploy/schemas/<group>/<lowercase kind>_<version>.json
(it is the convention of the datreeio/CRDs-catalog, so that a missing
schema can be taken from there without reorganizing anything).
"""
import argparse
import json
import pathlib
import subprocess
import sys

# The CRDs that graal's charts actually render. CLOSED list: one more type
# must be a decision, not a surprise (check-charts.sh verifies it).
CRDS = [
    ("virtualservers.k8s.nginx.org", "VirtualServer"),
    # ADR 0105, lot H11 (2026-10-29): the TCP exposure of the YARN bridge (RM 8032, history 10020) on a
    # dedicated NGINX listener. Initial schema taken from the datreeio/CRDs-catalog (same layout); to be
    # regenerated from dev.
    ("transportservers.k8s.nginx.org", "TransportServer"),
    ("infisicalsecrets.secrets.infisical.com", "InfisicalSecret"),
    ("postgresqls.acid.zalan.do", "postgresql"),
    # The internal TLS of the platform's Trino (deploy/graal/templates/trino.yaml).
    ("issuers.cert-manager.io", "Issuer"),
    ("certificates.cert-manager.io", "Certificate"),
    # F9.7 (ADR 0053): the VMPodScrape of graal-api. Initial schema taken from the
    # datreeio/CRDs-catalog (2026-10-10, same layout); to be regenerated from dev.
    ("vmpodscrapes.operator.victoriametrics.com", "VMPodScrape"),
    # Optional observability of the chart (2026-10-19): the alerting rules (`monitoring.rules`,
    # VMRule by default, PrometheusRule for a Prometheus Operator) and the PodMonitor of the vanilla
    # profile (`monitoring.podMonitor`). The monitoring.coreos.com CRDs exist on dev (installed
    # with the VictoriaMetrics operator, which converts them): schemas read there, like the others.
    ("vmrules.operator.victoriametrics.com", "VMRule"),
    ("prometheusrules.monitoring.coreos.com", "PrometheusRule"),
    ("podmonitors.monitoring.coreos.com", "PodMonitor"),
]

# What every Kubernetes object carries and a CRD openAPIV3Schema does not always
# describe. Without these three entries, `kubeconform -strict` (which forbids
# properties outside the schema) would refuse `apiVersion`, `kind` and `metadata` — hence
# ALL objects, which looks like a real failure and is not one.
STANDARD_PROPERTIES = {
    "apiVersion": {"type": "string"},
    "kind": {"type": "string"},
    "metadata": {"type": "object"},
}


def convert(node):
    """OpenAPI v3 (Kubernetes dialect) → JSON Schema draft-07.

    Two translations, not a mere cleanup:

    1. `x-kubernetes-preserve-unknown-fields: true` BECOMES
       `additionalProperties: true`. It is the only place where the CRD says "here,
       anything is allowed"; dropping it would amount to closing a free field.
    2. Every other object that declares `properties` and says nothing about the
       others is CLOSED (`additionalProperties: false`). That is what gives
       `kubeconform -strict` its meaning: without this closing, an invented field is
       accepted silently — verified, `hosttypo:` in a VirtualServer passed.
       kubeconform does not inject this closing itself for a local
       catalog: it relies on already strict schemas (the default registry has
       separate `-strict.json` files).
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
    # The root stays closed, but `metadata` is free: an object carries
    # labels, annotations and managed fields that the CRD does not describe.
    props["metadata"] = {"type": "object"}
    schema["additionalProperties"] = False
    schema["$schema"] = "http://json-schema.org/draft-07/schema#"
    return schema


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--context", default="dev",
                    help="kubectl context to READ (never mutated)")
    ap.add_argument("--out", default=str(pathlib.Path(__file__).parent / "schemas"))
    ap.add_argument("--only", action="append", default=[], metavar="KIND",
                    help="only regenerate this kind (repeatable) — without it, the whole catalog "
                         "is rewritten, including schemas taken from elsewhere (VMPodScrape)")
    args = ap.parse_args()
    unknown = set(args.only) - {k for _, k in CRDS}
    if unknown:
        sys.exit(f"--only: kind(s) outside the CRDS list: {', '.join(sorted(unknown))}")

    out = pathlib.Path(args.out)
    written = []
    for crd_name, kind in CRDS:
        if args.only and kind not in args.only:
            continue
        raw = subprocess.run(
            ["kubectl", "--context", args.context, "get", "crd", crd_name, "-o", "json"],
            capture_output=True, text=True)
        if raw.returncode != 0:
            sys.exit(f"{crd_name}: cannot read on context "
                     f"`{args.context}` — {raw.stderr.strip()}")
        crd = json.loads(raw.stdout)
        group = crd["spec"]["group"]
        for version in crd["spec"]["versions"]:
            if not version.get("served"):
                continue
            open_api = (version.get("schema") or {}).get("openAPIV3Schema")
            if not open_api:
                print(f"⚠️  {kind}/{version['name']}: the CRD publishes NO "
                      "schema — kubeconform will not be able to validate anything against it.",
                      file=sys.stderr)
                continue
            path = out / group / f"{kind.lower()}_{version['name']}.json"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(to_json_schema(open_api),
                                       indent=2, sort_keys=True) + "\n")
            written.append(path)
            print(f"{path} ({path.stat().st_size} bytes)")

    if not written:
        sys.exit("no schema written.")


if __name__ == "__main__":
    main()
