#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# OpenShift SIMULÉ sur k3d (registre F9.5, 2026-10-10) : les charts rendus avec la surcouche
# `values-openshift.example.yaml`, les pods lancés sous un UID ARBITRAIRE et le GID 0, dans un
# namespace PSA `restricted` à part.
#
#   dev/verrou.sh pile-a 40m -- dev/k3d/platform/checks/openshift-uid-arbitraire.sh [--garder]
#
# Ce que fait la SCC `restricted-v2`, et comment c'est reproduit ici : elle REFUSE un pod qui fixe
# un UID / fsGroup hors de la plage du namespace, et ATTRIBUE elle-même un UID et un fsGroup de la
# plage (le GID primaire reste 0). k3d n'a pas de SCC : `scc-restricted-v2.py`, en post-renderer
# Helm, fait les deux sur le rendu. L'UID est tiré au hasard à chaque run dans une plage à la
# OpenShift (1000650000 + n × 10000).
#
# O1  le rendu OpenShift ne fixe aucune identité (le post-renderer refuserait sinon) — et le rendu
#     vanilla, lui, est REFUSÉ par le même filtre (contrôle témoin)
# O2  Keycloak, graal-api, la console, le moteur low-code et le serveur MCP Ready sous l'UID tiré
#     (lu dans le pod : `id -u` = UID, `id -g` = 0 là où l'image a un shell)
# O3  image de runtime python (runtime-images/python, convention 10001:0 + g=u) : un Job sous
#     l'UID tiré écrit dans /workspace, dans $HOME et dans /tmp, et se termine `Complete`
# O4  témoin : la MÊME vérification avec l'image python d'AVANT la convention échoue
#     (PermissionError sur $HOME, /home/graal en 10001:10001 0755 ; cette image n'a pas même de
#     /workspace) — sans ce témoin, O3 ne prouverait rien
#
# Base de données : un PostgreSQL 16 jetable DANS le namespace (base « externe » du profil vanilla).
# Les secrets applicatifs sont COPIÉS du Secret `graal-app-secrets` du namespace `graal` (aucune
# valeur nouvelle, aucune affichée) ; les mots de passe PostgreSQL du namespace sont tirés à la
# volée et ne quittent pas le cluster. `--garder` laisse le namespace en place ; sinon il est
# supprimé à la fin. Contexte k3d-graal seul.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
verrou_attendu pile-a
need kubectl helm openssl python3 docker k3d

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS="${GRAAL_OPENSHIFT_NS:-graal-openshift-sim}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHARTS="$REPO_ROOT/deploy"
GARDER=0
[ "${1:-}" = "--garder" ] && GARDER=1
# Images : celles de la plateforme k3d (déjà dans containerd) ; l'image python de la convention et
# son témoin sont surchargeables.
PY_NOUVELLE="${GRAAL_OPENSHIFT_PY:-graal-runtime-python:openshift-sim}"
PY_TEMOIN="${GRAAL_OPENSHIFT_PY_TEMOIN:-registry.example.com/graal-runtime/python:3.11}"
PG_IMAGE="postgres:16-alpine"
KC_IMAGE="quay.io/keycloak/keycloak:26.7.4"

kx() { kubectl --context "$K3D_CONTEXT" "$@"; }
h() { helm --kube-context "$K3D_CONTEXT" "$@"; }
TMP="$(mktemp -d)"
nettoyer() {
  rm -rf "$TMP"
  if [ "$GARDER" = 0 ]; then
    h -n "$NS" uninstall graal graal-keycloak >/dev/null 2>&1 || true
    kx delete namespace "$NS" --wait=false >/dev/null 2>&1 || true
  fi
}
trap nettoyer EXIT

VERTS=0 ROUGES=0
verdict() {
  if [ "$1" = 0 ]; then VERTS=$((VERTS + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else ROUGES=$((ROUGES + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}

export SCC_UID=$((1000650000 + (RANDOM % 50) * 10000)) SCC_UID_TAILLE=10000
log "UID tiré : $SCC_UID (plage $SCC_UID/$SCC_UID_TAILLE), namespace $NS"

# ── Images dans containerd ──────────────────────────────────────────────────────────────────────
present="$(docker exec k3d-graal-server-0 crictl images -o json 2>/dev/null || echo '{}')"
manque=()
for img in "$PG_IMAGE" "$PY_NOUVELLE" "$PY_TEMOIN" "$KC_IMAGE" graal-api:bringup graal-console:bringup graal-lowcode:bringup graal-mcp:bringup; do
  printf '%s' "$present" | python3 -c '
import sys, json
img = sys.argv[1]; d = json.load(sys.stdin)
tags = {t for i in d.get("images") or [] for t in i.get("repoTags") or []}
sys.exit(0 if img in tags or "docker.io/library/" + img in tags or "docker.io/" + img in tags else 1)' "$img" || manque+=("$img")
done
if [ ${#manque[@]} -gt 0 ]; then
  log "import dans k3d : ${manque[*]}"
  k3d image import -c "$K3D_CLUSTER" "${manque[@]}" >/dev/null
fi

# ── Namespace PSA restricted ────────────────────────────────────────────────────────────────────
kx delete namespace "$NS" --wait=true --timeout=120s >/dev/null 2>&1 || true
kx create namespace "$NS" >/dev/null
kx label namespace "$NS" pod-security.kubernetes.io/enforce=restricted \
  pod-security.kubernetes.io/enforce-version=latest pod-security.kubernetes.io/warn=restricted >/dev/null

# ── Secrets (copiés ou tirés, jamais affichés) ──────────────────────────────────────────────────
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

# ── PostgreSQL jetable (la base « externe » du profil vanilla) ───────────────────────────────────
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
kx -n "$NS" rollout status deploy/postgres --timeout=180s >/dev/null || die "PostgreSQL du namespace non prêt"

# ── O1 : le filtre SCC refuse le rendu vanilla, accepte le rendu OpenShift ───────────────────────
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
  # Le namespace de simulation n'a ni S3 ni droits sur graal-run : on ne prouve que le démarrage.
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
rc=0; h template graal "$CHARTS/graal" -n "$NS" "${GV[@]}" -f "$TMP/sim.yaml" "${PR[@]}" >/dev/null 2>"$TMP/refus" && rc=1
verdict "$rc" "O1 témoin : le rendu VANILLA (uid fixés) est refusé par le filtre restricted-v2 ($(grep -c 'hors' "$TMP/refus" || true) refus, ex. : $(grep -m1 hors "$TMP/refus" | sed 's/^ *//'))"
rc=0
h template graal "$CHARTS/graal" -n "$NS" "${GV[@]}" "${GO[@]}" "${PR[@]}" >/dev/null 2>"$TMP/e1" || rc=1
h template graal-keycloak "$CHARTS/keycloak" -n "$NS" "${KV[@]}" "${KO[@]}" "${PR[@]}" >/dev/null 2>>"$TMP/e1" || rc=1
verdict "$rc" "O1 le rendu OPENSHIFT (graal + keycloak) passe le filtre restricted-v2$( [ "$rc" = 0 ] || printf ' : %s' "$(head -3 "$TMP/e1")")"

# ── O2 : les charges, sous l'UID tiré ───────────────────────────────────────────────────────────
h upgrade --install graal-keycloak "$CHARTS/keycloak" -n "$NS" "${KV[@]}" "${KO[@]}" "${PR[@]}" >/dev/null
h upgrade --install graal "$CHARTS/graal" -n "$NS" "${GV[@]}" "${GO[@]}" "${PR[@]}" >/dev/null
log "attente des pods (Keycloak, puis graal-api : JVM + Liquibase)…"
kx -n "$NS" wait --for=condition=Ready pod -l app.kubernetes.io/name=keycloakx --timeout=480s >/dev/null || true
for d in graal-api graal-console graal-lowcode graal-mcp; do
  kx -n "$NS" rollout status "deploy/$d" --timeout=480s >/dev/null 2>&1 || true
done
identite() { # <pod> → « uid:gid » vu DANS le conteneur (vide sans shell)
  kx -n "$NS" exec "$1" -- sh -c 'printf "%s:%s" "$(id -u)" "$(id -g)"' 2>/dev/null || true
}
for sel in app.kubernetes.io/name=keycloakx app=graal-api app=graal-console app=graal-lowcode app=graal-mcp; do
  pod="$(kx -n "$NS" get pods -l "$sel" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)"
  pret="$(kx -n "$NS" get pod "$pod" -o jsonpath='{.status.containerStatuses[0].ready}' 2>/dev/null || true)"
  spec_uid="$(kx -n "$NS" get pod "$pod" -o jsonpath='{.spec.securityContext.runAsUser}' 2>/dev/null || true)"
  vu="$(identite "$pod")"
  ok=1
  [ "$pret" = true ] && [ "$spec_uid" = "$SCC_UID" ] && ok=0
  [ -n "$vu" ] && [ "$vu" != "$SCC_UID:0" ] && ok=1
  verdict "$ok" "O2 $sel : Ready=$pret, runAsUser du pod=$spec_uid, id dans le conteneur=${vu:-(pas de shell : image distroless)}"
  if [ "$ok" != 0 ] && [ -n "$pod" ]; then
    kx -n "$NS" logs "$pod" --all-containers --tail=15 2>/dev/null | sed 's/^/    │ /' || true
  fi
done

# ── O3 / O4 : l'image de runtime python ─────────────────────────────────────────────────────────
job() { # <nom> <image> → statut final (Complete / Failed) ; journal dans $TMP/<nom>.log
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
              pathlib.Path("/workspace/sortie.txt").write_text("ok")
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
st="$(job py-convention "$PY_NOUVELLE")"
verdict "$([ "${st#*Complete}" != "$st" ] && grep -q graal-openshift-sim-ok "$TMP/py-convention.log" && echo 0 || echo 1)" \
  "O3 python ($PY_NOUVELLE) sous uid $SCC_UID : $st — $(tr '\n' ' ' < "$TMP/py-convention.log" | cut -c1-160)"
st="$(job py-temoin "$PY_TEMOIN")"
verdict "$([ "${st#*Failed}" != "$st" ] && grep -q 'PermissionError' "$TMP/py-temoin.log" && echo 0 || echo 1)" \
  "O4 témoin ($PY_TEMOIN, fichiers 10001:10001) sous uid $SCC_UID : $st, attendu Failed — $(grep -m1 -o 'PermissionError.*' "$TMP/py-temoin.log" | cut -c1-120)"

printf '\n%s verts, %s rouges (UID %s)\n' "$VERTS" "$ROUGES" "$SCC_UID"
[ "$ROUGES" -eq 0 ]
