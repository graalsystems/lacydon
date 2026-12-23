#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SIMULATED OpenShift on k3d (register F9.5, 2026-10-10): the charts rendered with the
# `values-openshift.example.yaml` overlay, the pods started under an ARBITRARY UID and GID 0, in a
# separate PSA `restricted` namespace.
#
#   dev/lock.sh stack-a 40m -- dev/k3d/platform/checks/openshift-arbitrary-uid.sh [--keep]
#
# What the `restricted-v2` SCC does, and how it is reproduced here: it REFUSES a pod that sets
# a UID / fsGroup outside the namespace range, and ASSIGNS itself a UID and an fsGroup from the
# range (the primary GID stays 0). k3d has no SCC: `scc-restricted-v2.py`, as a Helm
# post-renderer, does both on the rendered output. The UID is drawn at random on each run from an
# OpenShift-style range (1000650000 + n × 10000).
#
# O1  the OpenShift rendering sets no identity (otherwise the post-renderer would refuse) — and the
#     vanilla rendering, on the other hand, is REFUSED by the same filter (control experiment)
# O2  Keycloak, graal-api, the console, the low-code engine and the MCP server are Ready under the
#     drawn UID (read in the pod: `id -u` = UID, `id -g` = 0 where the image has a shell)
# O3  python runtime image (runtime-images/python, 10001:0 + g=u convention): a Job under
#     the drawn UID writes to /workspace, to $HOME and to /tmp, and ends `Complete`
# O4  control: the SAME verification with the python image from BEFORE the convention fails
#     (PermissionError on $HOME, /home/graal as 10001:10001 0755; that image does not even have
#     /workspace) — without this control, O3 would prove nothing
#
# Database: a disposable PostgreSQL 16 INSIDE the namespace (the "external" database of the vanilla
# profile). The application secrets are COPIED from the `graal-app-secrets` Secret of the `graal`
# namespace (no new value, none printed); the PostgreSQL passwords of the namespace are generated on
# the fly and do not leave the cluster. `--keep` leaves the namespace in place; otherwise it is
# deleted at the end. k3d-graal context only.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
wait_for_lock stack-a
need kubectl helm openssl python3 docker k3d

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS="${GRAAL_OPENSHIFT_NS:-graal-openshift-sim}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHARTS="$REPO_ROOT/deploy"
KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1
# Images: those of the k3d platform (already in containerd); the python image of the convention and
# its control can be overridden.
PY_NEW="${GRAAL_OPENSHIFT_PY:-graal-runtime-python:openshift-sim}"
PY_CONTROL="${GRAAL_OPENSHIFT_PY_CONTROL:-registry.example.com/graal-runtime/python:3.11}"
PG_IMAGE="postgres:16-alpine"
KC_IMAGE="quay.io/keycloak/keycloak:26.7.4"

kx() { kubectl --context "$K3D_CONTEXT" "$@"; }
h() { helm --kube-context "$K3D_CONTEXT" "$@"; }
TMP="$(mktemp -d)"
clean_up() {
  rm -rf "$TMP"
  if [ "$KEEP" = 0 ]; then
    h -n "$NS" uninstall graal graal-keycloak >/dev/null 2>&1 || true
    kx delete namespace "$NS" --wait=false >/dev/null 2>&1 || true
  fi
}
trap clean_up EXIT

PASSES=0 FAILURE_COUNT=0
verdict() {
  if [ "$1" = 0 ]; then PASSES=$((PASSES + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}

export SCC_UID=$((1000650000 + (RANDOM % 50) * 10000)) SCC_UID_SIZE=10000
log "drawn UID: $SCC_UID (range $SCC_UID/$SCC_UID_SIZE), namespace $NS"

# ── Images in containerd ────────────────────────────────────────────────────────────────────────
present="$(docker exec k3d-graal-server-0 crictl images -o json 2>/dev/null || echo '{}')"
missing_item=()
for img in "$PG_IMAGE" "$PY_NEW" "$PY_CONTROL" "$KC_IMAGE" graal-api:bringup graal-console:bringup graal-lowcode:bringup graal-mcp:bringup; do
  printf '%s' "$present" | python3 -c '
import sys, json
img = sys.argv[1]; d = json.load(sys.stdin)
tags = {t for i in d.get("images") or [] for t in i.get("repoTags") or []}
sys.exit(0 if img in tags or "docker.io/library/" + img in tags or "docker.io/" + img in tags else 1)' "$img" || missing_item+=("$img")
done
if [ ${#missing_item[@]} -gt 0 ]; then
  log "import into k3d: ${missing_item[*]}"
  k3d image import -c "$K3D_CLUSTER" "${missing_item[@]}" >/dev/null
fi

# ── Namespace PSA restricted ────────────────────────────────────────────────────────────────────
kx delete namespace "$NS" --wait=true --timeout=120s >/dev/null 2>&1 || true
kx create namespace "$NS" >/dev/null
kx label namespace "$NS" pod-security.kubernetes.io/enforce=restricted \
  pod-security.kubernetes.io/enforce-version=latest pod-security.kubernetes.io/warn=restricted >/dev/null

# ── Secrets (copied or generated, never printed) ────────────────────────────────────────────────
kx -n graal get secret graal-app-secrets -o json | python3 -c '
import sys, json
s = json.load(sys.stdin)
print(json.dumps({"apiVersion": "v1", "kind": "Secret", "type": "Opaque",
                  "metadata": {"name": "graal-secrets", "namespace": sys.argv[1]}, "data": s["data"]}))' "$NS" \
  | kx apply -f - >/dev/null
umask 077
for r in graal keycloak; do
  printf 'username=%s\npassword=%s\n' "$r" "$(openssl rand -hex 16)" > "$TMP/db-$r.env"
  kx -n "$NS" create secret generic "graal-db-$r" --from-env-file="$TMP/db-$r.env" >/dev/null
done
openssl req -x509 -nodes -newkey rsa:2048 -days 2 -subj "/CN=openshift-sim.localhost" \
  -addext "subjectAltName=DNS:app.openshift-sim.localhost,DNS:identity.openshift-sim.localhost" \
  -keyout "$TMP/tls.key" -out "$TMP/tls.crt" >/dev/null 2>&1
kx -n "$NS" create secret tls graal-tls --cert="$TMP/tls.crt" --key="$TMP/tls.key" >/dev/null

# ── Disposable PostgreSQL (the "external" database of the vanilla profile) ───────────────────────
kx -n "$NS" apply -f - >/dev/null <<EOF
apiVersion: v1
kind: ConfigMap
metadata: {name: pg-sim-init}
data:
  10-roles.sh: |
    #!/bin/sh
    set -eu
    psql -v ON_ERROR_STOP=1 -U postgres <<SQL
    CREATE ROLE graal LOGIN PASSWORD '\$GRAAL_PW';
    CREATE DATABASE graal OWNER graal;
    CREATE ROLE keycloak LOGIN PASSWORD '\$KC_PW';
    CREATE DATABASE keycloak OWNER keycloak;
    SQL
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: postgres}
spec:
  selector: {matchLabels: {app: pg-sim}}
  template:
    metadata: {labels: {app: pg-sim}}
    spec:
      securityContext: {runAsNonRoot: true, runAsUser: 70, runAsGroup: 70, fsGroup: 70, seccompProfile: {type: RuntimeDefault}}
      containers:
        - name: postgres
          image: $PG_IMAGE
          imagePullPolicy: IfNotPresent
          securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
          env:
            - {name: POSTGRES_HOST_AUTH_METHOD, value: scram-sha-256}
            - {name: POSTGRES_INITDB_ARGS, value: --auth=scram-sha-256}
            - {name: PGDATA, value: /var/lib/postgresql/data/pgdata}
            - name: POSTGRES_PASSWORD
              valueFrom: {secretKeyRef: {name: graal-db-graal, key: password}}
            - name: GRAAL_PW
              valueFrom: {secretKeyRef: {name: graal-db-graal, key: password}}
            - name: KC_PW
              valueFrom: {secretKeyRef: {name: graal-db-keycloak, key: password}}
          ports: [{containerPort: 5432}]
          readinessProbe: {exec: {command: [pg_isready, -U, postgres]}, periodSeconds: 3}
          resources: {requests: {cpu: 50m, memory: 128Mi}, limits: {cpu: 500m, memory: 512Mi}}
          volumeMounts:
            - {name: data, mountPath: /var/lib/postgresql/data}
            - {name: run, mountPath: /var/run/postgresql}
            - {name: init, mountPath: /docker-entrypoint-initdb.d}
      volumes:
        - {name: data, emptyDir: {}}
        - {name: run, emptyDir: {}}
        - {name: init, configMap: {name: pg-sim-init, defaultMode: 0555}}
---
apiVersion: v1
kind: Service
metadata: {name: postgres}
spec: {selector: {app: pg-sim}, ports: [{port: 5432, targetPort: 5432}]}
EOF
kx -n "$NS" rollout status deploy/postgres --timeout=180s >/dev/null || die "PostgreSQL of the namespace not ready"

# ── O1: the SCC filter refuses the vanilla rendering, accepts the OpenShift rendering ────────────
cat > "$TMP/sim.yaml" <<EOF
namespace: $NS
domain: openshift-sim.localhost
imagePullSecrets: []
database:
  external:
    host: postgres.$NS.svc
    sslMode: disable
api:
  image: {repository: graal-api, tag: bringup, digest: ""}
  # The simulation namespace has neither S3 nor permissions on graal-run: only startup is proven.
  ingressNamespace: nginx-ingress
lowcode:
  image: {repository: graal-lowcode, tag: bringup, digest: ""}
console:
  image: {repository: graal-console, tag: bringup, digest: ""}
mcp:
  enabled: true
  image: {repository: graal-mcp, tag: bringup, digest: ""}
EOF
cat > "$TMP/sim-kc.yaml" <<EOF
namespace: $NS
hostname: identity.openshift-sim.localhost
urls: {console: https://app.openshift-sim.localhost, identity: https://identity.openshift-sim.localhost}
global:
  graal:
    identityUrl: https://identity.openshift-sim.localhost
    database:
      external: {host: postgres.$NS.svc, jdbcParams: ""}
keycloakx:
  image: {repository: quay.io/keycloak/keycloak, tag: "26.7.4"}
  imagePullSecrets: []
EOF
GV=(-f "$CHARTS/graal/values-vanilla.example.yaml")
GO=(-f "$CHARTS/graal/values-openshift.example.yaml" -f "$TMP/sim.yaml")
KV=(-f "$CHARTS/keycloak/values-vanilla.example.yaml")
KO=(-f "$CHARTS/keycloak/values-openshift.example.yaml" -f "$TMP/sim-kc.yaml")
PR=(--post-renderer "$HERE/scc-restricted-v2.py")
rc=0; h template graal "$CHARTS/graal" -n "$NS" "${GV[@]}" -f "$TMP/sim.yaml" "${PR[@]}" >/dev/null 2>"$TMP/refusal" && rc=1
verdict "$rc" "O1 control: the VANILLA rendering (fixed uids) is refused by the restricted-v2 filter ($(grep -c 'outside' "$TMP/refusal" || true) refusals, e.g.: $(grep -m1 outside "$TMP/refusal" | sed 's/^ *//'))"
rc=0
h template graal "$CHARTS/graal" -n "$NS" "${GV[@]}" "${GO[@]}" "${PR[@]}" >/dev/null 2>"$TMP/e1" || rc=1
h template graal-keycloak "$CHARTS/keycloak" -n "$NS" "${KV[@]}" "${KO[@]}" "${PR[@]}" >/dev/null 2>>"$TMP/e1" || rc=1
verdict "$rc" "O1 the OPENSHIFT rendering (graal + keycloak) passes the restricted-v2 filter$( [ "$rc" = 0 ] || printf ': %s' "$(head -3 "$TMP/e1")")"

# ── O2: the workloads, under the drawn UID ──────────────────────────────────────────────────────
h upgrade --install graal-keycloak "$CHARTS/keycloak" -n "$NS" "${KV[@]}" "${KO[@]}" "${PR[@]}" >/dev/null
h upgrade --install graal "$CHARTS/graal" -n "$NS" "${GV[@]}" "${GO[@]}" "${PR[@]}" >/dev/null
log "waiting for the pods (Keycloak, then graal-api: JVM + Liquibase)…"
kx -n "$NS" wait --for=condition=Ready pod -l app.kubernetes.io/name=keycloakx --timeout=480s >/dev/null || true
for d in graal-api graal-console graal-lowcode graal-mcp; do
  kx -n "$NS" rollout status "deploy/$d" --timeout=480s >/dev/null 2>&1 || true
done
identity() { # <pod> → "uid:gid" seen INSIDE the container (empty without a shell)
  kx -n "$NS" exec "$1" -- sh -c 'printf "%s:%s" "$(id -u)" "$(id -g)"' 2>/dev/null || true
}
for salt in app.kubernetes.io/name=keycloakx app=graal-api app=graal-console app=graal-lowcode app=graal-mcp; do
  pod="$(kx -n "$NS" get pods -l "$salt" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)"
  ready="$(kx -n "$NS" get pod "$pod" -o jsonpath='{.status.containerStatuses[0].ready}' 2>/dev/null || true)"
  spec_uid="$(kx -n "$NS" get pod "$pod" -o jsonpath='{.spec.securityContext.runAsUser}' 2>/dev/null || true)"
  vu="$(identity "$pod")"
  ok=1
  [ "$ready" = true ] && [ "$spec_uid" = "$SCC_UID" ] && ok=0
  [ -n "$vu" ] && [ "$vu" != "$SCC_UID:0" ] && ok=1
  verdict "$ok" "O2 $salt: Ready=$ready, pod runAsUser=$spec_uid, id inside the container=${vu:-(no shell: distroless image)}"
  if [ "$ok" != 0 ] && [ -n "$pod" ]; then
    kx -n "$NS" logs "$pod" --all-containers --tail=15 2>/dev/null | sed 's/^/    │ /' || true
  fi
done

# ── O3 / O4: the python runtime image ───────────────────────────────────────────────────────────
job() { # <name> <image> → final status (Complete / Failed); log in $TMP/<name>.log
  kx -n "$NS" apply -f - >/dev/null <<EOF
apiVersion: batch/v1
kind: Job
metadata: {name: $1}
spec:
  backoffLimit: 0
  ttlSecondsAfterFinished: 600
  template:
    spec:
      restartPolicy: Never
      automountServiceAccountToken: false
      securityContext: {runAsNonRoot: true, runAsUser: $SCC_UID, fsGroup: $SCC_UID, seccompProfile: {type: RuntimeDefault}}
      containers:
        - name: run
          image: $2
          imagePullPolicy: IfNotPresent
          securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
          command: ["python3", "-c"]
          args:
            - |
              import os, pathlib, tempfile
              print("id", os.getuid(), os.getgid(), "HOME", os.environ.get("HOME"))
              pathlib.Path(os.path.expanduser("~/.cache/graal")).mkdir(parents=True, exist_ok=True)
              pathlib.Path(os.path.expanduser("~/.cache/graal/x")).write_text("ok")
              pathlib.Path("/workspace/output.txt").write_text("ok")
              with tempfile.NamedTemporaryFile(dir="/tmp") as f: f.write(b"ok")
              import pandas
              print("graal-openshift-sim-ok", "pandas", pandas.__version__)
          resources: {requests: {cpu: 50m, memory: 128Mi}, limits: {cpu: 500m, memory: 512Mi}}
          volumeMounts: [{name: tmp, mountPath: /tmp}]
      volumes: [{name: tmp, emptyDir: {}}]
EOF
  local i st=""
  for i in $(seq 1 90); do
    st="$(kx -n "$NS" get job "$1" -o jsonpath='{range .status.conditions[?(@.status=="True")]}{.type}{end}' 2>/dev/null || true)"
    case "$st" in *Complete*|*Failed*) break ;; esac
    sleep 2
  done
  kx -n "$NS" logs "job/$1" > "$TMP/$1.log" 2>&1 || true
  printf '%s' "${st:-Timeout}"
}
st="$(job py-convention "$PY_NEW")"
verdict "$([ "${st#*Complete}" != "$st" ] && grep -q graal-openshift-sim-ok "$TMP/py-convention.log" && echo 0 || echo 1)" \
  "O3 python ($PY_NEW) sub uid $SCC_UID : $st — $(tr '\n' ' ' < "$TMP/py-convention.log" | cut -c1-160)"
st="$(job py-temoin "$PY_CONTROL")"
verdict "$([ "${st#*Failed}" != "$st" ] && grep -q 'PermissionError' "$TMP/py-temoin.log" && echo 0 || echo 1)" \
  "O4 control ($PY_CONTROL, files 10001:10001) under uid $SCC_UID: $st, expected Failed — $(grep -m1 -o 'PermissionError.*' "$TMP/py-temoin.log" | cut -c1-120)"

printf '\n%s green, %s red (UID %s)\n' "$PASSES" "$FAILURE_COUNT" "$SCC_UID"
[ "$FAILURE_COUNT" -eq 0 ]
