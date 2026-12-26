#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks the RENDERED YAML of a graal chart, on its standard input.

It is not a duplicate of `kubeconform`: kubeconform says whether an object is
WELL FORMED, this script says whether it is ADMISSIBLE — that is, whether it respects
rule 4 of CLAUDE.md and the guardrails of the tenant namespace. A chart that
fails here would be refused by the cluster admission (Kyverno, PodSecurity) or
by the `tenant-graal` AppProject (namespaceResourceBlacklist), that is, at the
worst moment: after the merge, during a sync.

Usage:  helm template … | deploy/check-rendered.py --name <chart/env>
"""
import argparse
import os
import re
import sys

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("PyYAML missing: `pip install pyyaml` or `uv run --with pyyaml`.")

# ── What a tenant chart is NOT allowed to render ───────────────────
# Secret          : secrets come from Infisical, never from the chart.
# Role/RoleBinding: namespaceResourceBlacklist of the tenant-graal AppProject;
#                   the permission of graal-api on graal-run is set by the
#                   platform (platform/graal-runtime).
# NetworkPolicy   : set by the host platform; a tenant policy would pierce its
#                   own default-deny.
# ResourceQuota / LimitRange: same, it is the cap, it is not self-declared.
FORBIDDEN_KINDS = {
    "Secret",
    "Role",
    "RoleBinding",
    "NetworkPolicy",
    "CiliumNetworkPolicy",
    "ResourceQuota",
    "LimitRange",
}

# Any non-namespaced object: the AppProject has `clusterResourceWhitelist: []`.
CLUSTER_SCOPED_KINDS = {
    "Namespace",
    "ClusterRole",
    "ClusterRoleBinding",
    "CustomResourceDefinition",
    "ClusterIssuer",
    "StorageClass",
    "PersistentVolume",
    "PriorityClass",
    "MutatingWebhookConfiguration",
    "ValidatingWebhookConfiguration",
    "APIService",
    "ValidatingAdmissionPolicy",
    "ClusterPolicy",
}

# The registry the cluster admission requires (admission rule of the host
# platform): `--registry`, the profile's `global.imageRegistry` (DP-1, 2026-11-12:
# before that, a constant naming one operator's registry). The `graal/` and
# `graal-runtime/` projects of this registry are the ones graal's CI fills: their
# images are therefore pulled by digest.
ALLOWED_REGISTRY = ""
OWN_PROJECTS: tuple[str, ...] = ()
DIGEST_RE = re.compile(r"@sha256:[0-9a-f]{64}$")

# PER-CONTAINER cap of the LimitRange that the host platform sets in each
# tenant namespace (2 CPU / 4 Gi, the current value of a multi-tenant
# platform). A container that exceeds it is REFUSED at admission — the pod is not
# left pending, it never exists, and the message lives in the event of the
# ReplicaSet. Exceeding it on purpose requires a waiver from the platform.
LIMITRANGE_MAX_CPU_MILLI = 2000
LIMITRANGE_MAX_MEMORY_BYTES = 4 * 1024 ** 3

_MEM_SUFFIXES = {
    "Ki": 1024, "Mi": 1024 ** 2, "Gi": 1024 ** 3, "Ti": 1024 ** 4,
    "k": 1000, "M": 1000 ** 2, "G": 1000 ** 3, "T": 1000 ** 4,
}


def cpu_millis(value):
    """"2", "500m", 1.5 → millicores. None if unreadable."""
    if value is None:
        return None
    v = str(value).strip()
    try:
        return int(float(v[:-1])) if v.endswith("m") else int(float(v) * 1000)
    except ValueError:
        return None


def memory_bytes(value):
    """"4Gi", "512Mi", "1G", 1024 → bytes. None if unreadable."""
    if value is None:
        return None
    v = str(value).strip()
    for suffix, factor in sorted(_MEM_SUFFIXES.items(), key=lambda kv: -len(kv[0])):
        if v.endswith(suffix):
            try:
                return int(float(v[: -len(suffix)]) * factor)
            except ValueError:
                return None
    try:
        return int(float(v))
    except ValueError:
        return None

# The kinds for which kubeconform has no upstream schema: these are CRDs
# installed on the target cluster. The LIST IS CLOSED — one more unknown kind
# must be a decision, not a surprise.
KNOWN_CRD_KINDS = {
    "VirtualServer",        # k8s.nginx.org — the platform's ingress
    "TransportServer",      # k8s.nginx.org — `yarnBridge.exposure.type: TransportServer` (ADR 0105, H11), RM and history
    "InfisicalSecret",      # secrets.infisical.com — the secrets operator
    "postgresql",           # acid.zalan.do — the Zalando PostgreSQL operator
    "Issuer",               # cert-manager.io — self-signed NAMESPACED Issuer of Trino's internal TLS
    "Certificate",          # cert-manager.io — the certificate of that TLS (never a ClusterIssuer)
    # Observability (ADR 0053; rules and PodMonitor on 2026-10-19), all OPTIONAL:
    "VMPodScrape",          # operator.victoriametrics.com — where to scrape the API, the low-code, the MCP
    "VMRule",               # operator.victoriametrics.com — `monitoring.rules`, off in the operator profile
    "PrometheusRule",       # monitoring.coreos.com — same, for a Prometheus Operator (vanilla)
    "PodMonitor",           # monitoring.coreos.com — `monitoring.podMonitor` (vanilla)
}

POD_TEMPLATE_PARENTS = {
    "Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "Job",
}


def pod_specs(doc):
    """Yields (path, podSpec) for each podSpec of the document."""
    kind = doc.get("kind")
    if kind == "Pod":
        yield "spec", doc.get("spec", {})
    elif kind in POD_TEMPLATE_PARENTS:
        spec = (doc.get("spec") or {}).get("template", {}).get("spec")
        if spec:
            yield "spec.template.spec", spec
    elif kind == "CronJob":
        spec = ((doc.get("spec") or {}).get("jobTemplate", {})
                .get("spec", {}).get("template", {}).get("spec"))
        if spec:
            yield "spec.jobTemplate.spec.template.spec", spec


# ── Probes (debt 4 of deploy/CLAUDE.md, 2026-10-06) ──────────────────────────
# Every long-running workload (Deployment, StatefulSet, DaemonSet) carries, on EVERY
# main container, the three probes: startup (waiting for the start),
# readiness (traffic), liveness (restart). Without readiness, a pod receives
# traffic before listening; without startup, a liveness probe kills a long start in
# a loop; without liveness, a frozen process is never restarted. No
# admission refuses it: it is paid for in production. The exceptions are NAMED,
# with their reason, in deploy/probes-exceptions.txt.
PROBED_KINDS = {"Deployment", "StatefulSet", "DaemonSet"}
PROBES = ("startupProbe", "readinessProbe", "livenessProbe")
PROBE_HANDLERS = ("httpGet", "tcpSocket", "exec", "grpc")
# Kubernetes defaults when the field is absent.
PROBE_DEFAULTS = {"periodSeconds": 10, "timeoutSeconds": 1, "failureThreshold": 3}
# Minimum windows (failureThreshold × periodSeconds): a more nervous
# liveness probe restarts a pod on a passing slowdown; a shorter startup
# probe kills a normal start.
MIN_LIVENESS_WINDOW_S = 30
MIN_STARTUP_WINDOW_S = 30
MIN_PERIOD_S = {"startupProbe": 1, "readinessProbe": 5, "livenessProbe": 5}
PROBE_EXCEPTIONS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "probes-exceptions.txt")


def probe_exceptions():
    """`Kind/name/container<TAB>reason` per line; `#` comments. A reason is mandatory."""
    found = {}
    try:
        with open(PROBE_EXCEPTIONS_FILE, encoding="utf-8") as f:
            for raw in f:
                line = raw.split("#", 1)[0].rstrip()
                if not line.strip():
                    continue
                key, _, reason = line.partition("\t")
                if not reason.strip():
                    sys.exit(f"{PROBE_EXCEPTIONS_FILE}: `{key}` without a reason — an exception must be justified.")
                found[key.strip()] = reason.strip()
    except FileNotFoundError:
        pass
    return found


def probe_violations(c):
    """The probe defects of ONE container, in plain words."""
    out = []
    for probe in PROBES:
        p = c.get(probe)
        if not isinstance(p, dict):
            out.append(f"`{probe}` missing")
            continue
        if not any(h in p for h in PROBE_HANDLERS):
            out.append(f"`{probe}` without action (httpGet, tcpSocket, exec, grpc)")
        v = {k: int(p.get(k, d)) for k, d in PROBE_DEFAULTS.items()}
        if v["periodSeconds"] < MIN_PERIOD_S[probe]:
            out.append(f"`{probe}.periodSeconds` {v['periodSeconds']} < {MIN_PERIOD_S[probe]}")
        if v["timeoutSeconds"] < 1 or v["timeoutSeconds"] > v["periodSeconds"]:
            out.append(f"`{probe}.timeoutSeconds` {v['timeoutSeconds']} outside [1, periodSeconds]")
        window = v["failureThreshold"] * v["periodSeconds"]
        if probe == "livenessProbe" and window < MIN_LIVENESS_WINDOW_S:
            out.append(f"`livenessProbe` kills after {window} s (< {MIN_LIVENESS_WINDOW_S} s)")
        if probe == "startupProbe" and window < MIN_STARTUP_WINDOW_S:
            out.append(f"`startupProbe` gives up after {window} s (< {MIN_STARTUP_WINDOW_S} s)")
    return out


def containers(pod_spec):
    for key in ("initContainers", "containers", "ephemeralContainers"):
        for c in pod_spec.get(key) or []:
            yield key, c


# Identities FIXED in a securityContext. The OpenShift profile (record F9.5, 2026-10-10) wants
# NONE: the `restricted-v2` SCC assigns the UID and fsGroup from the namespace range, and
# refuses a pod that fixes one outside the range (10001, 101, 1000… always are). `--without-identities`.
IDENTITY_KEYS = ("runAsUser", "runAsGroup", "fsGroup")


def check(docs, errors, without_identities=False):
    kinds_seen = set()
    for doc in docs:
        kind = doc.get("kind")
        if not kind:
            continue
        kinds_seen.add(kind)
        name = (doc.get("metadata") or {}).get("name", "<unnamed>")
        where = f"{kind}/{name}"

        if kind in FORBIDDEN_KINDS:
            errors.append(
                f"{where}: type FORBIDDEN in deploy/ (CLAUDE.md rule 4). "
                "Secret → Infisical; Role/RoleBinding → platform/graal-runtime; "
                "NetworkPolicy/ResourceQuota/LimitRange → the host platform.")
        if kind in CLUSTER_SCOPED_KINDS:
            errors.append(
                f"{where}: CLUSTER-SCOPED object. The tenant-graal AppProject has "
                "`clusterResourceWhitelist: []` — the sync would fail.")

        # An object without an explicit namespace inherits that of the Application;
        # that is accepted, but a namespace DIFFERENT from the destination is a
        # guaranteed refusal on the AppProject side.
        ns = (doc.get("metadata") or {}).get("namespace")
        if ns and ns not in ("graal",):
            errors.append(
                f"{where}: namespace `{ns}`. The tenant-graal AppProject only allows "
                "`graal` for the tenant's Applications (`graal-run` only "
                "receives what graal-api itself creates there).")

        for path, pod in pod_specs(doc):
            psc = pod.get("securityContext") or {}
            if without_identities:
                # `k: null` = absent for the apiserver. Helm 3.20 renders the `null` of
                # values-openshift.example.yaml instead of removing the key (3.16 removed it).
                for k in IDENTITY_KEYS:
                    if psc.get(k) is not None:
                        errors.append(f"{where} ({path}): `securityContext.{k}` set — the OpenShift "
                                      "`restricted-v2` SCC assigns the UID and fsGroup "
                                      "itself and refuses an out-of-range value.")
                for key, c in containers(pod):
                    for k in IDENTITY_KEYS:
                        if (c.get("securityContext") or {}).get(k) is not None:
                            errors.append(f"{where} {key}/{c.get('name')}: `securityContext.{k}` "
                                          "set (OpenShift profile).")
            if psc.get("runAsNonRoot") is not True:
                errors.append(f"{where} ({path}): `runAsNonRoot: true` missing "
                              "— PodSecurity `restricted` refuses the pod.")
            if (psc.get("seccompProfile") or {}).get("type") != "RuntimeDefault":
                errors.append(f"{where} ({path}) : `seccompProfile.type: "
                              "RuntimeDefault` missing.")
            for key, c in containers(pod):
                cname = c.get("name", "<unnamed>")
                csc = c.get("securityContext") or {}
                if csc.get("allowPrivilegeEscalation") is not False:
                    errors.append(f"{where} {key}/{cname} : "
                                  "`allowPrivilegeEscalation: false` missing.")
                drops = ((csc.get("capabilities") or {}).get("drop") or [])
                if "ALL" not in drops:
                    errors.append(f"{where} {key}/{cname} : "
                                  "`capabilities.drop: [ALL]` missing.")
                if csc.get("privileged"):
                    errors.append(f"{where} {key}/{cname} : `privileged: true`.")
                image = c.get("image", "")
                if not image.startswith(ALLOWED_REGISTRY):
                    errors.append(
                        f"{where} {key}/{cname}: image `{image}` outside the profile registry. "
                        "The platform admission refuses anything that does not "
                        f"start with `{ALLOWED_REGISTRY}`.")
                if image.endswith(":latest") or (":" not in image.rsplit("/", 1)[-1]
                                                 and "@" not in image):
                    errors.append(f"{where} {key}/{cname}: image `{image}` without "
                                  "explicit tag (or `:latest`).")
                # The images that OUR CI builds are pulled by DIGEST (review of
                # 2026-09-28 §2.4.3): a Harbor tag gets rewritten, measured on 2026-10-02.
                if image.startswith(OWN_PROJECTS) and not DIGEST_RE.search(image):
                    errors.append(f"{where} {key}/{cname}: image `{image}` pinned "
                                  "by tag only — expected `repo:tag@sha256:<64 hex>` "
                                  "(`<component>.image.digest` in values-<env>.yaml).")
                for src in c.get("envFrom") or []:
                    if "secretRef" in src:
                        errors.append(
                            f"{where} {key}/{cname}: `envFrom` gives it the WHOLE Secret "
                            f"`{(src['secretRef'] or {}).get('name')}`, the keys it has no use for "
                            "included. One `env` entry per key it reads (`secretKeyRef`).")
                limits = (c.get("resources") or {}).get("limits")
                if not limits:
                    errors.append(f"{where} {key}/{cname}: no "
                                  "`resources.limits` — the namespace "
                                  "ResourceQuota refuses the pod.")
                else:
                    cpu = cpu_millis(limits.get("cpu"))
                    if cpu is None:
                        errors.append(f"{where} {key}/{cname} : "
                                      f"`limits.cpu: {limits.get('cpu')!r}` is unreadable.")
                    elif cpu > LIMITRANGE_MAX_CPU_MILLI:
                        errors.append(
                            f"{where} {key}/{cname}: `limits.cpu` = {cpu}m > "
                            f"{LIMITRANGE_MAX_CPU_MILLI}m, the PER-CONTAINER cap "
                            "of the namespace LimitRange. The container "
                            "would be refused at admission.")
                    mem = memory_bytes(limits.get("memory"))
                    if mem is None:
                        errors.append(f"{where} {key}/{cname} : "
                                      f"`limits.memory: {limits.get('memory')!r}` is unreadable.")
                    elif mem > LIMITRANGE_MAX_MEMORY_BYTES:
                        errors.append(
                            f"{where} {key}/{cname}: `limits.memory` = "
                            f"{mem / 1024 ** 3:.2f}Gi > 4Gi, the PER-CONTAINER cap "
                            "of the namespace LimitRange.")
            if pod.get("hostNetwork") or pod.get("hostPID") or pod.get("hostIPC"):
                errors.append(f"{where} ({path}): host namespace requested.")
            if kind in PROBED_KINDS:
                for c in pod.get("containers") or []:
                    key = f"{kind}/{name}/{c.get('name')}"
                    if key in PROBE_EXCEPTIONS:
                        EXCEPTIONS_USED.add(key)
                        continue
                    for problem in probe_violations(c):
                        errors.append(f"{where} containers/{c.get('name')}: {problem} "
                                      "(or a justified line in deploy/probes-exceptions.txt).")
            for v in pod.get("volumes") or []:
                if "hostPath" in v:
                    errors.append(f"{where} ({path}) : volume hostPath "
                                  f"`{v.get('name')}`.")
    return kinds_seen


PROBE_EXCEPTIONS = probe_exceptions()
EXCEPTIONS_USED = set()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", default="<rendered>")
    ap.add_argument("--without-identities", action="store_true",
                    help="refuse any fixed runAsUser / runAsGroup / fsGroup (OpenShift profile)")
    ap.add_argument("--registry", required=True,
                    help="the registry required of EVERY image (the profile's `global.imageRegistry`, e.g. "
                         "registry.example.com); its graal/ and graal-runtime/ projects require a digest")
    args = ap.parse_args()
    global ALLOWED_REGISTRY, OWN_PROJECTS
    ALLOWED_REGISTRY = args.registry.rstrip("/") + "/"
    OWN_PROJECTS = (ALLOWED_REGISTRY + "graal/", ALLOWED_REGISTRY + "graal-runtime/")

    docs = [d for d in yaml.safe_load_all(sys.stdin) if isinstance(d, dict)]
    if not docs:
        sys.exit(f"{args.name}: the render is EMPTY — a chart that renders nothing "
                 "passes every check for the wrong reasons.")

    errors = []
    kinds = check(docs, errors, without_identities=args.without_identities)

    unknown = {k for k in kinds if k in KNOWN_CRD_KINDS}
    print(f"{args.name}: {len(docs)} objects, "
          f"{len(kinds)} types ({', '.join(sorted(kinds))}).")
    if unknown:
        print(f"{args.name}: types without an upstream schema (expected, platform "
              f"CRDs): {', '.join(sorted(unknown))}.")

    if errors:
        print(f"\n{args.name} : {len(errors)} VIOLATION(S)", file=sys.stderr)
        for e in errors:
            print(f"  ✗ {e}", file=sys.stderr)
        sys.exit(1)
    if EXCEPTIONS_USED:
        print(f"{args.name}: probes — exception(s) applied: "
              + "; ".join(f"{k} ({PROBE_EXCEPTIONS[k]})" for k in sorted(EXCEPTIONS_USED)))
    print(f"{args.name}: compliant{' (no fixed identity: OpenShift profile)' if args.without_identities else ''}.")


if __name__ == "__main__":
    main()
