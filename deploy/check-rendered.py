#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Contrôle du YAML RENDU d'un chart de graal, sur son entrée standard.

Ce n'est pas un doublon de `kubeconform` : kubeconform dit si un objet est
BIEN FORMÉ, ce script dit s'il est ADMISSIBLE — c'est-à-dire s'il respecte la
règle 4 de CLAUDE.md et les garde-fous du namespace locataire. Un chart qui
échoue ici serait refusé par l'admission du cluster (Kyverno, PodSecurity) ou
par l'AppProject `tenant-graal` (namespaceResourceBlacklist), c'est-à-dire au
pire moment : après le merge, pendant un sync.

Usage :  helm template … | deploy/check-rendered.py --name <chart/env>
"""
import argparse
import os
import re
import sys

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("PyYAML manquant : `pip install pyyaml` ou `uv run --with pyyaml`.")

# ── Ce qu'un chart de locataire n'a PAS le droit de rendre ───────────────────
# Secret          : les secrets viennent d'Infisical, jamais du chart.
# Role/RoleBinding: namespaceResourceBlacklist de l'AppProject tenant-graal ;
#                   le droit de graal-api sur graal-run est posé par la
#                   plateforme (platform/graal-runtime).
# NetworkPolicy   : posée par la plateforme hôte ; une policy du locataire percerait sa
#                   propre default-deny.
# ResourceQuota / LimitRange : idem, c'est le plafond, il ne s'auto-déclare pas.
FORBIDDEN_KINDS = {
    "Secret",
    "Role",
    "RoleBinding",
    "NetworkPolicy",
    "CiliumNetworkPolicy",
    "ResourceQuota",
    "LimitRange",
}

# Tout objet non namespacé : l'AppProject a `clusterResourceWhitelist: []`.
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

# Le registre que l'admission du cluster exige (règle d'admission de la plateforme
# hôte) : `--registre`, le `global.imageRegistry` du profil (DP-1, 2026-11-12 :
# avant, une constante qui nommait le registre d'un exploitant). Les projets `graal/`
# et `graal-runtime/` de ce registre sont ceux que la CI de graal remplit : leurs
# images se tirent donc par digest.
ALLOWED_REGISTRY = ""
OWN_PROJECTS: tuple[str, ...] = ()
DIGEST_RE = re.compile(r"@sha256:[0-9a-f]{64}$")

# Plafond PAR CONTENEUR du LimitRange que la plateforme hôte pose dans chaque
# namespace locataire (2 CPU / 4 Gi, valeur courante d'une plateforme multi-
# locataire). Un conteneur qui dépasse est REFUSÉ à l'admission — le pod n'est pas
# mis en attente, il n'existe jamais, et le message vit dans l'événement du
# ReplicaSet. Le dépasser volontairement demande une dérogation à la plateforme.
LIMITRANGE_MAX_CPU_MILLI = 2000
LIMITRANGE_MAX_MEMORY_BYTES = 4 * 1024 ** 3

_MEM_SUFFIXES = {
    "Ki": 1024, "Mi": 1024 ** 2, "Gi": 1024 ** 3, "Ti": 1024 ** 4,
    "k": 1000, "M": 1000 ** 2, "G": 1000 ** 3, "T": 1000 ** 4,
}


def cpu_millis(value):
    """« 2 », « 500m », 1.5 → millicores. None si illisible."""
    if value is None:
        return None
    v = str(value).strip()
    try:
        return int(float(v[:-1])) if v.endswith("m") else int(float(v) * 1000)
    except ValueError:
        return None


def memory_bytes(value):
    """« 4Gi », « 512Mi », « 1G », 1024 → octets. None si illisible."""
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

# Les kinds pour lesquels kubeconform n'a pas de schéma amont : ce sont des CRD
# installées sur le cluster cible. La LISTE EST FERMÉE — un kind inconnu
# de plus doit être une décision, pas une surprise.
KNOWN_CRD_KINDS = {
    "VirtualServer",        # k8s.nginx.org — l'ingress de la plateforme
    "TransportServer",      # k8s.nginx.org — `yarnBridge.exposure.type: TransportServer` (ADR 0105, H11), RM et historique
    "InfisicalSecret",      # secrets.infisical.com — l'opérateur de secrets
    "postgresql",           # acid.zalan.do — l'opérateur PostgreSQL Zalando
    "Issuer",               # cert-manager.io — Issuer NAMESPACÉ auto-signé du TLS interne de Trino
    "Certificate",          # cert-manager.io — le certificat de ce TLS (jamais un ClusterIssuer)
    # Observabilité (ADR 0053 ; règles et PodMonitor le 2026-10-19), toutes FACULTATIVES :
    "VMPodScrape",          # operator.victoriametrics.com — où scraper l'API, le low-code, le MCP
    "VMRule",               # operator.victoriametrics.com — `monitoring.rules`, coupé dans le profil de l'exploitant
    "PrometheusRule",       # monitoring.coreos.com — idem, pour un Prometheus Operator (vanilla)
    "PodMonitor",           # monitoring.coreos.com — `monitoring.podMonitor` (vanilla)
}

POD_TEMPLATE_PARENTS = {
    "Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "Job",
}


def pod_specs(doc):
    """Rend (chemin, podSpec) pour chaque podSpec du document."""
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


# ── Sondes (dette 4 de deploy/CLAUDE.md, 2026-10-06) ──────────────────────────
# Toute charge longue (Deployment, StatefulSet, DaemonSet) porte, sur CHAQUE
# conteneur principal, les trois sondes : startup (l'attente du démarrage),
# readiness (le trafic), liveness (le redémarrage). Sans readiness, un pod reçoit
# du trafic avant d'écouter ; sans startup, une liveness tue un démarrage long en
# boucle ; sans liveness, un processus figé n'est jamais relancé. Aucune
# admission ne le refuse : ça se paie en production. Les exceptions sont NOMMÉES,
# avec leur motif, dans deploy/probes-exceptions.txt.
PROBED_KINDS = {"Deployment", "StatefulSet", "DaemonSet"}
PROBES = ("startupProbe", "readinessProbe", "livenessProbe")
PROBE_HANDLERS = ("httpGet", "tcpSocket", "exec", "grpc")
# Défauts de Kubernetes quand le champ est absent.
PROBE_DEFAULTS = {"periodSeconds": 10, "timeoutSeconds": 1, "failureThreshold": 3}
# Fenêtres minimales (failureThreshold × periodSeconds) : une liveness plus
# nerveuse redémarre un pod sur un ralentissement passager ; une startup plus
# courte tue un démarrage normal.
MIN_LIVENESS_WINDOW_S = 30
MIN_STARTUP_WINDOW_S = 30
MIN_PERIOD_S = {"startupProbe": 1, "readinessProbe": 5, "livenessProbe": 5}
PROBE_EXCEPTIONS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "probes-exceptions.txt")


def probe_exceptions():
    """`Kind/nom/conteneur<TAB>motif` par ligne ; `#` commente. Un motif est obligatoire."""
    found = {}
    try:
        with open(PROBE_EXCEPTIONS_FILE, encoding="utf-8") as f:
            for raw in f:
                line = raw.split("#", 1)[0].rstrip()
                if not line.strip():
                    continue
                key, _, reason = line.partition("\t")
                if not reason.strip():
                    sys.exit(f"{PROBE_EXCEPTIONS_FILE} : `{key}` sans motif — une exception se justifie.")
                found[key.strip()] = reason.strip()
    except FileNotFoundError:
        pass
    return found


def probe_violations(c):
    """Les défauts de sondes d'UN conteneur, en clair."""
    out = []
    for probe in PROBES:
        p = c.get(probe)
        if not isinstance(p, dict):
            out.append(f"`{probe}` absente")
            continue
        if not any(h in p for h in PROBE_HANDLERS):
            out.append(f"`{probe}` sans action (httpGet, tcpSocket, exec, grpc)")
        v = {k: int(p.get(k, d)) for k, d in PROBE_DEFAULTS.items()}
        if v["periodSeconds"] < MIN_PERIOD_S[probe]:
            out.append(f"`{probe}.periodSeconds` {v['periodSeconds']} < {MIN_PERIOD_S[probe]}")
        if v["timeoutSeconds"] < 1 or v["timeoutSeconds"] > v["periodSeconds"]:
            out.append(f"`{probe}.timeoutSeconds` {v['timeoutSeconds']} hors de [1, periodSeconds]")
        window = v["failureThreshold"] * v["periodSeconds"]
        if probe == "livenessProbe" and window < MIN_LIVENESS_WINDOW_S:
            out.append(f"`livenessProbe` tue après {window} s (< {MIN_LIVENESS_WINDOW_S} s)")
        if probe == "startupProbe" and window < MIN_STARTUP_WINDOW_S:
            out.append(f"`startupProbe` abandonne après {window} s (< {MIN_STARTUP_WINDOW_S} s)")
    return out


def containers(pod_spec):
    for key in ("initContainers", "containers", "ephemeralContainers"):
        for c in pod_spec.get(key) or []:
            yield key, c


# Identités FIXÉES dans un securityContext. Le profil OpenShift (registre F9.5, 2026-10-10) n'en
# veut AUCUNE : la SCC `restricted-v2` attribue l'UID et le fsGroup de la plage du namespace, et
# refuse un pod qui en fixe un hors plage (10001, 101, 1000… le sont toujours). `--sans-identites`.
IDENTITY_KEYS = ("runAsUser", "runAsGroup", "fsGroup")


def check(docs, errors, sans_identites=False):
    kinds_seen = set()
    for doc in docs:
        kind = doc.get("kind")
        if not kind:
            continue
        kinds_seen.add(kind)
        name = (doc.get("metadata") or {}).get("name", "<sans nom>")
        where = f"{kind}/{name}"

        if kind in FORBIDDEN_KINDS:
            errors.append(
                f"{where} : type INTERDIT dans deploy/ (CLAUDE.md règle 4). "
                "Secret → Infisical ; Role/RoleBinding → platform/graal-runtime ; "
                "NetworkPolicy/ResourceQuota/LimitRange → la plateforme hôte.")
        if kind in CLUSTER_SCOPED_KINDS:
            errors.append(
                f"{where} : objet CLUSTER-SCOPED. L'AppProject tenant-graal a "
                "`clusterResourceWhitelist: []` — le sync échouerait.")

        # Un objet sans namespace explicite hérite de celui de l'Application ;
        # c'est accepté, mais un namespace DIFFÉRENT de la destination est un
        # refus garanti côté AppProject.
        ns = (doc.get("metadata") or {}).get("namespace")
        if ns and ns not in ("graal",):
            errors.append(
                f"{where} : namespace `{ns}`. L'AppProject tenant-graal n'autorise "
                "que `graal` pour les Applications du locataire (`graal-run` ne "
                "reçoit que ce que graal-api y crée lui-même).")

        for path, pod in pod_specs(doc):
            psc = pod.get("securityContext") or {}
            if sans_identites:
                # `k: null` = absent pour l'apiserver. Helm 3.20 rend le `null` de
                # values-openshift.example.yaml au lieu de retirer la clé (3.16 la retirait).
                for k in IDENTITY_KEYS:
                    if psc.get(k) is not None:
                        errors.append(f"{where} ({path}) : `securityContext.{k}` fixé — la SCC "
                                      "OpenShift `restricted-v2` attribue l'UID et le fsGroup "
                                      "elle-même et refuse une valeur hors plage.")
                for key, c in containers(pod):
                    for k in IDENTITY_KEYS:
                        if (c.get("securityContext") or {}).get(k) is not None:
                            errors.append(f"{where} {key}/{c.get('name')} : `securityContext.{k}` "
                                          "fixé (profil OpenShift).")
            if psc.get("runAsNonRoot") is not True:
                errors.append(f"{where} ({path}) : `runAsNonRoot: true` manquant "
                              "— PodSecurity `restricted` refuse le pod.")
            if (psc.get("seccompProfile") or {}).get("type") != "RuntimeDefault":
                errors.append(f"{where} ({path}) : `seccompProfile.type: "
                              "RuntimeDefault` manquant.")
            for key, c in containers(pod):
                cname = c.get("name", "<sans nom>")
                csc = c.get("securityContext") or {}
                if csc.get("allowPrivilegeEscalation") is not False:
                    errors.append(f"{where} {key}/{cname} : "
                                  "`allowPrivilegeEscalation: false` manquant.")
                drops = ((csc.get("capabilities") or {}).get("drop") or [])
                if "ALL" not in drops:
                    errors.append(f"{where} {key}/{cname} : "
                                  "`capabilities.drop: [ALL]` manquant.")
                if csc.get("privileged"):
                    errors.append(f"{where} {key}/{cname} : `privileged: true`.")
                image = c.get("image", "")
                if not image.startswith(ALLOWED_REGISTRY):
                    errors.append(
                        f"{where} {key}/{cname} : image `{image}` hors du registre du profil. "
                        "L'admission de la plateforme refuse tout ce qui ne "
                        f"commence pas par `{ALLOWED_REGISTRY}`.")
                if image.endswith(":latest") or (":" not in image.rsplit("/", 1)[-1]
                                                 and "@" not in image):
                    errors.append(f"{where} {key}/{cname} : image `{image}` sans "
                                  "tag explicite (ou `:latest`).")
                # Les images que NOTRE CI construit se tirent par DIGEST (revue du
                # 2026-09-28 §2.4.3) : un tag Harbor se réécrit, mesuré le 2026-10-02.
                if image.startswith(OWN_PROJECTS) and not DIGEST_RE.search(image):
                    errors.append(f"{where} {key}/{cname} : image `{image}` épinglée "
                                  "par tag seul — attendu `repo:tag@sha256:<64 hex>` "
                                  "(`<composant>.image.digest` dans values-<env>.yaml).")
                limits = (c.get("resources") or {}).get("limits")
                if not limits:
                    errors.append(f"{where} {key}/{cname} : pas de "
                                  "`resources.limits` — le ResourceQuota du "
                                  "namespace refuse le pod.")
                else:
                    cpu = cpu_millis(limits.get("cpu"))
                    if cpu is None:
                        errors.append(f"{where} {key}/{cname} : "
                                      f"`limits.cpu: {limits.get('cpu')!r}` illisible.")
                    elif cpu > LIMITRANGE_MAX_CPU_MILLI:
                        errors.append(
                            f"{where} {key}/{cname} : `limits.cpu` = {cpu}m > "
                            f"{LIMITRANGE_MAX_CPU_MILLI}m, le plafond PAR CONTENEUR "
                            "du LimitRange du namespace. Le conteneur "
                            "serait refusé à l'admission.")
                    mem = memory_bytes(limits.get("memory"))
                    if mem is None:
                        errors.append(f"{where} {key}/{cname} : "
                                      f"`limits.memory: {limits.get('memory')!r}` illisible.")
                    elif mem > LIMITRANGE_MAX_MEMORY_BYTES:
                        errors.append(
                            f"{where} {key}/{cname} : `limits.memory` = "
                            f"{mem / 1024 ** 3:.2f}Gi > 4Gi, le plafond PAR CONTENEUR "
                            "du LimitRange du namespace.")
            if pod.get("hostNetwork") or pod.get("hostPID") or pod.get("hostIPC"):
                errors.append(f"{where} ({path}) : host namespace demandé.")
            if kind in PROBED_KINDS:
                for c in pod.get("containers") or []:
                    key = f"{kind}/{name}/{c.get('name')}"
                    if key in PROBE_EXCEPTIONS:
                        EXCEPTIONS_USED.add(key)
                        continue
                    for problem in probe_violations(c):
                        errors.append(f"{where} containers/{c.get('name')} : {problem} "
                                      "(ou une ligne motivée dans deploy/probes-exceptions.txt).")
            for v in pod.get("volumes") or []:
                if "hostPath" in v:
                    errors.append(f"{where} ({path}) : volume hostPath "
                                  f"`{v.get('name')}`.")
    return kinds_seen


PROBE_EXCEPTIONS = probe_exceptions()
EXCEPTIONS_USED = set()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", default="<rendu>")
    ap.add_argument("--sans-identites", action="store_true",
                    help="refuser tout runAsUser / runAsGroup / fsGroup fixé (profil OpenShift)")
    ap.add_argument("--registre", required=True,
                    help="le registre exigé de TOUTE image (le `global.imageRegistry` du profil, ex. "
                         "registry.example.com) ; ses projets graal/ et graal-runtime/ exigent un digest")
    args = ap.parse_args()
    global ALLOWED_REGISTRY, OWN_PROJECTS
    ALLOWED_REGISTRY = args.registre.rstrip("/") + "/"
    OWN_PROJECTS = (ALLOWED_REGISTRY + "graal/", ALLOWED_REGISTRY + "graal-runtime/")

    docs = [d for d in yaml.safe_load_all(sys.stdin) if isinstance(d, dict)]
    if not docs:
        sys.exit(f"{args.name} : le rendu est VIDE — un chart qui ne rend rien "
                 "passe tous les contrôles pour de mauvaises raisons.")

    errors = []
    kinds = check(docs, errors, sans_identites=args.sans_identites)

    unknown = {k for k in kinds if k in KNOWN_CRD_KINDS}
    print(f"{args.name} : {len(docs)} objets, "
          f"{len(kinds)} types ({', '.join(sorted(kinds))}).")
    if unknown:
        print(f"{args.name} : types sans schéma amont (attendus, CRD de la "
              f"plateforme) : {', '.join(sorted(unknown))}.")

    if errors:
        print(f"\n{args.name} : {len(errors)} VIOLATION(S)", file=sys.stderr)
        for e in errors:
            print(f"  ✗ {e}", file=sys.stderr)
        sys.exit(1)
    if EXCEPTIONS_USED:
        print(f"{args.name} : sondes — exception(s) appliquée(s) : "
              + "; ".join(f"{k} ({PROBE_EXCEPTIONS[k]})" for k in sorted(EXCEPTIONS_USED)))
    print(f"{args.name} : conforme{' (aucune identité fixée : profil OpenShift)' if args.sans_identites else ''}.")


if __name__ == "__main__":
    main()
