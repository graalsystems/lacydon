#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# dev/airgap/proof.sh: the OFFLINE installation of deploy/airgap/, run for real on a
# cluster WITHOUT outbound access (register F9.4, 2026-10-10).
#
#   dev/lock.sh stack-a 60m -- dev/airgap/proof.sh [--keep] [--workdir <dir>]
#
# `stack-a` lock and not `heavy`: no image build here, but the script READS the `graal` k3d (the
# application Secret to copy, the pause and CoreDNS of its containerd) and brings up a second cluster.
#
# Topology, all disposable (prefix `graal-airgap`, nothing else is touched):
#   docker network `graal-airgap-net`, created `--internal`: NO way out (neither NAT nor gateway);
#   `graal-airgap-registry` registry (registry:2): on this network (seen by the nodes under this name) AND
#     published on 127.0.0.1 of the workstation: this is where `install.sh --step push` pushes;
#   k3s node `graal-airgap-k3s` (rancher/k3s, 1 server, no traefik, servicelb, metrics-server or
#     local-path) on this network ONLY, with `--system-default-registry graal-airgap-registry:5000`:
#     even pause and CoreDNS come from the local registry;
#   tool container (alpine/k8s: helm + kubectl) on this network for `install.sh --step helm`: the
#     workstation cannot reach the API of a node with no outbound network.
#
# A1  the network is `Internal` and the node reaches NEITHER Docker Hub NOR Harbor (resolution and HTTPS)
# A2  bundle.sh: charts packaged, images exported, manifest.tsv + SHA256SUMS
# A3  install.sh --step push: SHA256SUMS verified, images pushed, overlays written
# A4  install.sh --step helm (from the isolated network): PostgreSQL ("external" database), Keycloak,
#     graal-api, the console and the low-code engine Ready
# A5  each bundled runtime image is PULLED from the local registry by a pod that starts and exits 0
# A6  no pull outside the local registry: all pod images, all `Pulling` events
#     and all containerd content on the node carry the `graal-airgap-registry:5000` prefix
#
# Images: those of the workstation (`graal-*:bringup`, runtime under their Harbor name), bundled through the
# `--from-docker` table. Runtime images ABSENT from the workstation (spark, python-ml, dbt, dask, ray,
# liquibase) are emptied in the proof overlay: their type would answer 501, and we do not bundle
# several GiB to prove nothing more about the images' PATH.
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"
wait_for_lock stack-a
need docker crane helm python3 openssl kubectl

NET=graal-airgap-net REG=graal-airgap-registry NODE=graal-airgap-k3s
PORT="${GRAAL_AIRGAP_REGISTRY_PORT:-5123}"
PULL="$REG:5000"
K3S_IMAGE="${GRAAL_AIRGAP_K3S_IMAGE:-rancher/k3s:v1.31.14-k3s1}"
TOOL_IMAGE="alpine/k8s:1.31.0"
KEEP=0 WORKDIR_PATH=""
while [ $# -gt 0 ]; do
  case "$1" in
    --keep) KEEP=1; shift ;;
    --workdir) WORKDIR_PATH=$2; shift 2 ;;
    *) die "unknown option: $1" ;;
  esac
done
WORKDIR_PATH="${WORKDIR_PATH:-$(mktemp -d)}"
mkdir -p "$WORKDIR_PATH"; WORKDIR_PATH="$(cd "$WORKDIR_PATH" && pwd)"
BUNDLE="$WORKDIR_PATH/bundle"
CHARTS="$REPO_ROOT/deploy"

PASSES=0 FAILURE_COUNT=0
verdict() {
  if [ "$1" = 0 ]; then PASSES=$((PASSES + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}
tear_down() {
  docker rm -f "$NODE" "$REG" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
}
end_at() {
  if [ "$KEEP" = 0 ]; then tear_down; rm -rf "$WORKDIR_PATH"; log "disposable cluster deleted"; else log "kept: $NODE, $REG, $NET, $WORKDIR_PATH"; fi
}
trap end_at EXIT
kn() { docker exec -i "$NODE" kubectl "$@"; }

tear_down   # the leftovers of a previous run (--keep), BEFORE judging the port
[ -z "$(ss -Htln "sport = :$PORT")" ] || die "port $PORT in use (GRAAL_AIRGAP_REGISTRY_PORT)"

# ── Workstation images to bundle (target → daemon image table) ───────────────────────────────────
H=registry.example.com
# Pause and CoreDNS of the node: present in the containerd of the `graal` k3d, not necessarily in docker.
for img in rancher/mirrored-pause:3.6 rancher/mirrored-coredns-coredns:1.13.1; do
  # (`ctr export` of a multi-platform index fails when containerd only holds part of it, measured
  # for pause: then `docker pull`, 300 KiB, on the connected WORKSTATION, never from the node.)
  docker image inspect "$img" >/dev/null 2>&1 \
    || { docker exec k3d-graal-server-0 ctr -n k8s.io images export --platform linux/amd64 - "docker.io/$img" 2>/dev/null | docker load >/dev/null 2>&1; } \
    || docker pull -q "$img" >/dev/null \
    || die "system image $img not found (neither in docker, nor in k3d-graal, nor pullable)"
done
cat > "$WORKDIR_PATH/table.tsv" <<EOF
$H/graal/graal-api:bringup graal-api:bringup
$H/graal/graal-console:bringup graal-console:bringup
$H/graal/graal-lowcode:bringup graal-lowcode:bringup
$H/quay-proxy/keycloak/keycloak:26.7.4 quay.io/keycloak/keycloak:26.7.4
$H/graal-runtime/python:3.11 $H/graal-runtime/python:3.11
$H/graal-runtime/toolbox:3.21 $H/graal-runtime/toolbox:3.21
$H/graal-runtime/lowcode:d9e1269421d8deda8ad9a2e058878ccf689fcf0a $H/graal-runtime/lowcode:d9e1269421d8deda8ad9a2e058878ccf689fcf0a
postgres:16-alpine postgres:16-alpine
rancher/mirrored-pause:3.6 rancher/mirrored-pause:3.6
rancher/mirrored-coredns-coredns:1.13.1 rancher/mirrored-coredns-coredns:1.13.1
EOF
Z=sha256:0000000000000000000000000000000000000000000000000000000000000000
cat > "$WORKDIR_PATH/graal-proof.yaml" <<EOF
# PROOF overlay, stacked on values-vanilla.example.yaml (nothing secret).
# DP-1 (2026-11-12): the SOURCE registry of the bundle images (that of the table above), not that of the example.
global: { imageRegistry: registry.example.com }
domain: airgap.localhost
imagePullSecrets: []
database:
  external:
    host: postgres.graal.svc
    sslMode: disable
api:
  # The digest is a FAKE one: install.sh replaces it with that of the local registry.
  image: {tag: bringup, digest: "$Z"}
  runtimeImages: {spark: "", tensorflow: "", pytorch: "", xgboost: "", dbt: "", dask: "", ray: "", liquibase: ""}
lowcode:
  image: {tag: bringup, digest: "$Z"}
console:
  image: {tag: bringup, digest: "$Z"}
EOF
cat > "$WORKDIR_PATH/keycloak-proof.yaml" <<EOF
hostname: identity.airgap.localhost
urls: {console: https://app.airgap.localhost, identity: https://identity.airgap.localhost}
global:
  graal:
    identityUrl: https://identity.airgap.localhost
    database:
      external: {host: postgres.graal.svc, jdbcParams: ""}
keycloakx:
  image: { repository: registry.example.com/graal-runtime/keycloak }
  imagePullSecrets: []
EOF

# ── A2: the bundle ──────────────────────────────────────────────────────────────────────────────
t0=$SECONDS
rc=0
"$CHARTS/airgap/bundle.sh" --output "$BUNDLE" \
  --values-graal "$CHARTS/graal/values-vanilla.example.yaml" --values-graal "$WORKDIR_PATH/graal-proof.yaml" \
  --values-keycloak "$CHARTS/keycloak/values-vanilla.example.yaml" --values-keycloak "$WORKDIR_PATH/keycloak-proof.yaml" \
  --image postgres:16-alpine --image rancher/mirrored-pause:3.6 --image rancher/mirrored-coredns-coredns:1.13.1 \
  --from-docker "$WORKDIR_PATH/table.tsv" || rc=$?
verdict "$rc" "A2 bundle.sh: $(grep -vc '^#' "$BUNDLE/manifest.tsv" 2>/dev/null || echo 0) images, $(ls "$BUNDLE/charts" 2>/dev/null | tr '\n' ' '), $(du -sh "$BUNDLE" 2>/dev/null | cut -f1) in $((SECONDS - t0)) s"
[ "$rc" = 0 ] || die "bundle failed"
sed 's/^/    /' "$BUNDLE/manifest.tsv" | cut -c1-200

# ── Isolated network, registry, node ────────────────────────────────────────────────────────────
docker network create --internal "$NET" >/dev/null
docker run -d --name "$REG" -p "127.0.0.1:$PORT:5000" registry:2 >/dev/null
docker network connect --alias "$REG" "$NET" "$REG"

# ── A3 : pousser ────────────────────────────────────────────────────────────────────────────────
t0=$SECONDS; rc=0
# Empty DOCKER_CONFIG for crane: the local registry is anonymous, and Docker Desktop's
# credential helper (docker-credential-desktop.exe, through WSL) fails intermittently; measured on
# 2026-10-10: "error getting credentials" on the 2nd push. Nothing to read, nothing to fail.
mkdir -p "$WORKDIR_PATH/docker-config"; printf '{}\n' > "$WORKDIR_PATH/docker-config/config.json"
DOCKER_CONFIG="$WORKDIR_PATH/docker-config" "$CHARTS/airgap/install.sh" --bundle "$BUNDLE" --step push --push-registry "127.0.0.1:$PORT" --registry "$PULL" --insecure || rc=$?
verdict "$rc" "A3 install.sh --step push: $(wc -l < "$BUNDLE/generated/pushed.tsv" 2>/dev/null || echo 0) images in $PULL in $((SECONDS - t0)) s"
[ "$rc" = 0 ] || die "push failed"

cat > "$WORKDIR_PATH/registries.yaml" <<EOF
mirrors:
  "$PULL":
    endpoint: ["http://$PULL"]
EOF
# Two gestures before k3s, those k3d does for its nodes and that we redo here without k3d:
#   - nested cgroup v2: move the processes into a subgroup and delegate the controllers
#     (otherwise "device or resource busy" on cgroup.subtree_control): k3d's entry script;
#   - a default route ON THE LINK: an `--internal` network has no gateway, and k3s stops
#     on "no default routes found in /proc/net/route". The route leads nowhere (no
#     router, no NAT on an internal network): A1 verifies that nothing gets out.
docker run -d --privileged --name "$NODE" --hostname "$NODE" --network "$NET" \
  --tmpfs /run --tmpfs /var/run \
  -v "$WORKDIR_PATH/registries.yaml:/etc/rancher/k3s/registries.yaml:ro" \
  --entrypoint /bin/sh "$K3S_IMAGE" -c '
    if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
      mkdir -p /sys/fs/cgroup/init
      xargs -rn1 < /sys/fs/cgroup/cgroup.procs > /sys/fs/cgroup/init/cgroup.procs 2>/dev/null || :
      sed -e "s/ / +/g" -e "s/^/+/" < /sys/fs/cgroup/cgroup.controllers > /sys/fs/cgroup/cgroup.subtree_control || :
    fi
    ip route add default dev eth0 2>/dev/null || :
    exec /bin/k3s server --disable traefik,servicelb,metrics-server,local-storage \
      --system-default-registry '"$PULL"' --tls-san '"$NODE"' --write-kubeconfig-mode 644' >/dev/null
log "waiting for the k3s node…"
for _ in $(seq 1 90); do kn get nodes 2>/dev/null | grep -q ' Ready' && break; sleep 2; done
kn get nodes --no-headers 2>/dev/null | grep -q ' Ready' || die "k3s node not ready"

# ── A1: no way out ──────────────────────────────────────────────────────────────────────────────
internal="$(docker network inspect "$NET" --format '{{.Internal}}')"
output=""
docker exec "$NODE" sh -c 'wget -q -T 5 -O /dev/null https://registry-1.docker.io/v2/' >/dev/null 2>&1 && output+=" docker.io"
docker exec "$NODE" sh -c 'wget -q -T 5 -O /dev/null https://registry.example.com/v2/' >/dev/null 2>&1 && output+=" harbor"
docker exec "$NODE" sh -c 'wget -q -T 5 -O /dev/null https://1.1.1.1/' >/dev/null 2>&1 && output+=" 1.1.1.1"
verdict "$([ "$internal" = true ] && [ -z "$output" ] && echo 0 || echo 1)" \
  "A1 network $NET Internal=$internal; from the node: docker.io, harbor, 1.1.1.1 unreachable${output:+ — REACHED:$output}"

# ── Namespaces, Secrets, base "external" ───────────────────────────────────────────────────────
for ns in graal graal-run; do
  kn create namespace "$ns" >/dev/null
  kn label namespace "$ns" pod-security.kubernetes.io/enforce=restricted pod-security.kubernetes.io/enforce-version=latest >/dev/null
done
# Application secrets: COPIED from the `graal` k3d (no new value, none displayed).
kubectl --context k3d-graal -n graal get secret graal-app-secrets -o json | python3 -c '
import sys, json
s = json.load(sys.stdin)
print(json.dumps({"apiVersion": "v1", "kind": "Secret", "type": "Opaque", "metadata": {"name": "graal-secrets", "namespace": "graal"}, "data": s["data"]}))' \
  | kn apply -f - >/dev/null
umask 077
for r in graal keycloak; do
  printf 'username=%s\npassword=%s\n' "$r" "$(openssl rand -hex 16)" > "$WORKDIR_PATH/db-$r.env"
  docker cp "$WORKDIR_PATH/db-$r.env" "$NODE:/tmp/db-$r.env"
  kn -n graal create secret generic "graal-db-$r" --from-env-file="/tmp/db-$r.env" >/dev/null
  docker exec "$NODE" rm -f "/tmp/db-$r.env"
done
openssl req -x509 -nodes -newkey rsa:2048 -days 2 -subj "/CN=airgap.localhost" \
  -addext "subjectAltName=DNS:app.airgap.localhost,DNS:identity.airgap.localhost" \
  -keyout "$WORKDIR_PATH/tls.key" -out "$WORKDIR_PATH/tls.crt" >/dev/null 2>&1
docker cp "$WORKDIR_PATH/tls.crt" "$NODE:/tmp/tls.crt"; docker cp "$WORKDIR_PATH/tls.key" "$NODE:/tmp/tls.key"
kn -n graal create secret tls graal-tls --cert=/tmp/tls.crt --key=/tmp/tls.key >/dev/null
docker exec "$NODE" rm -f /tmp/tls.crt /tmp/tls.key
kn -n graal apply -f - >/dev/null <<EOF
apiVersion: v1
kind: ConfigMap
metadata: {name: pg-init}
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
  selector: {matchLabels: {app: postgres}}
  template:
    metadata: {labels: {app: postgres}}
    spec:
      securityContext: {runAsNonRoot: true, runAsUser: 70, runAsGroup: 70, fsGroup: 70, seccompProfile: {type: RuntimeDefault}}
      containers:
        - name: postgres
          image: $PULL/postgres:16-alpine
          securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
          env:
            - {name: PGDATA, value: /var/lib/postgresql/data/pgdata}
            - name: POSTGRES_PASSWORD
              valueFrom: {secretKeyRef: {name: graal-db-graal, key: password}}
            - name: GRAAL_PW
              valueFrom: {secretKeyRef: {name: graal-db-graal, key: password}}
            - name: KC_PW
              valueFrom: {secretKeyRef: {name: graal-db-keycloak, key: password}}
          readinessProbe: {exec: {command: [pg_isready, -U, postgres]}, periodSeconds: 3}
          resources: {requests: {cpu: 50m, memory: 128Mi}, limits: {cpu: 500m, memory: 512Mi}}
          volumeMounts:
            - {name: data, mountPath: /var/lib/postgresql/data}
            - {name: run, mountPath: /var/run/postgresql}
            - {name: init, mountPath: /docker-entrypoint-initdb.d}
      volumes:
        - {name: data, emptyDir: {}}
        - {name: run, emptyDir: {}}
        - {name: init, configMap: {name: pg-init, defaultMode: 0555}}
---
apiVersion: v1
kind: Service
metadata: {name: postgres}
spec: {selector: {app: postgres}, ports: [{port: 5432}]}
EOF
kn -n graal rollout status deploy/postgres --timeout=180s >/dev/null || die "PostgreSQL not ready"

# ── A4: helm, from the isolated network ─────────────────────────────────────────────────────────
docker exec "$NODE" cat /etc/rancher/k3s/k3s.yaml | sed "s#https://127.0.0.1:6443#https://$NODE:6443#" > "$WORKDIR_PATH/kubeconfig"
chmod 644 "$WORKDIR_PATH/kubeconfig"
t0=$SECONDS; rc=0
docker run --rm --network "$NET" -e KUBECONFIG=/kube/config -e HOME=/tmp \
  -v "$WORKDIR_PATH/kubeconfig:/kube/config:ro" -v "$BUNDLE:/bundle" -v "$CHARTS/airgap:/airgap:ro" \
  -v "$CHARTS/graal/values-vanilla.example.yaml:/v/graal-vanilla.yaml:ro" -v "$WORKDIR_PATH/graal-proof.yaml:/v/graal-proof.yaml:ro" \
  -v "$CHARTS/keycloak/values-vanilla.example.yaml:/v/kc-vanilla.yaml:ro" -v "$WORKDIR_PATH/keycloak-proof.yaml:/v/kc-proof.yaml:ro" \
  --entrypoint bash "$TOOL_IMAGE" /airgap/install.sh --bundle /bundle --step helm -n graal \
    --values-graal /v/graal-vanilla.yaml --values-graal /v/graal-proof.yaml \
    --values-keycloak /v/kc-vanilla.yaml --values-keycloak /v/kc-proof.yaml || rc=$?
verdict "$rc" "A4 install.sh --step helm (container $TOOL_IMAGE on $NET) in $((SECONDS - t0)) s"
log "waiting for the pods (Keycloak, then graal-api)…"
kn -n graal wait --for=condition=Ready pod -l app.kubernetes.io/name=keycloakx --timeout=480s >/dev/null 2>&1 || true
for d in graal-api graal-console graal-lowcode; do kn -n graal rollout status "deploy/$d" --timeout=480s >/dev/null 2>&1 || true; done
for salt in app=postgres app.kubernetes.io/name=keycloakx app=graal-api app=graal-console app=graal-lowcode; do
  l="$(kn -n graal get pods -l "$salt" -o jsonpath='{range .items[*]}{.metadata.name}={.status.containerStatuses[0].ready} {.spec.containers[0].image}{"\n"}{end}' 2>/dev/null)"
  ok=1; grep -q '=true ' <<<"$l" && ok=0
  verdict "$ok" "A4 $salt : $(tr '\n' ' ' <<<"$l")"
  [ "$ok" = 0 ] || kn -n graal logs -l "$salt" --all-containers --tail=15 2>/dev/null | sed 's/^/    │ /' || true
done
# Probe from the isolated cluster (toolbox image of the local registry): a pod that exits, its log read.
# MANAGEMENT port of the Service (api.managementPort, 8081): on port 80, /actuator/** answers 401.
MANAGEMENT_SVC="graal-api-svc.graal.svc:8081"
kn -n graal apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Pod
metadata: {name: probe-api}
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext: {runAsNonRoot: true, runAsUser: 10001, seccompProfile: {type: RuntimeDefault}}
  containers:
    - name: probe
      image: $PULL/graal-runtime/toolbox:3.21
      command: ["sh", "-c", "curl -s -o /dev/null -w '%{http_code}' http://${MANAGEMENT_SVC}/actuator/health"]
      securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
      resources: {limits: {cpu: 100m, memory: 64Mi}}
EOF
for _ in $(seq 1 60); do ph="$(kn -n graal get pod probe-api -o jsonpath='{.status.phase}' 2>/dev/null)"; [ "$ph" = Succeeded ] || [ "$ph" = Failed ] && break; sleep 2; done
code="$(kn -n graal logs probe-api 2>/dev/null | tail -c 3)"
verdict "$([ "$code" = 200 ] && echo 0 || echo 1)" "A4 /actuator/health of graal-api, from a pod of the isolated cluster: ${code:-no response}"

# ── A5: each bundled runtime image starts from the local registry ───────────────────────────────
# Read through descriptor 3: `kn` is a `docker exec -i`, which would swallow the rest of the file
# on standard input (measured: only one image out of three was tested).
while IFS=$'\t' read -r target file_or_url_path digest keys <&3; do
  [ "$keys" = - ] && continue
  ref="$PULL/$file_or_url_path@$digest" item_name="rt-$(printf '%s' "${keys%%,*}" | tr -c 'a-z0-9-' '-' | cut -c1-30)"
  kn -n graal-run apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Pod
metadata: {name: $item_name}
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext: {runAsNonRoot: true, runAsUser: 10001, seccompProfile: {type: RuntimeDefault}}
  containers:
    - name: rt
      image: $ref
      command: ["sh", "-c", "echo graal-airgap-runtime-ok"]
      securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
      resources: {limits: {cpu: 200m, memory: 128Mi}}
EOF
  ph=""
  for _ in $(seq 1 60); do ph="$(kn -n graal-run get pod "$item_name" -o jsonpath='{.status.phase}' 2>/dev/null)"; [ "$ph" = Succeeded ] || [ "$ph" = Failed ] && break; sleep 2; done
  verdict "$([ "$ph" = Succeeded ] && echo 0 || echo 1)" "A5 runtime $keys : $ref → $ph"
done 3< "$BUNDLE/generated/pushed.tsv"

# ── A6: nothing other than the local registry ───────────────────────────────────────────────────
images="$(kn get pods -A -o jsonpath='{range .items[*]}{range .spec.containers[*]}{.image}{"\n"}{end}{range .spec.initContainers[*]}{.image}{"\n"}{end}{end}' | sort -u)"
other_pods="$(grep -v "^$PULL/" <<<"$images" || true)"
pulls="$(kn get events -A --field-selector reason=Pulling -o jsonpath='{range .items[*]}{.message}{"\n"}{end}')"
other_pulls="$(grep -v "\"$PULL/" <<<"$pulls" | grep . || true)"
# Tags AND digests: an image pulled by digest has no tag in containerd.
ctr="$(docker exec "$NODE" crictl images -o json | python3 -c 'import sys,json; print("\n".join(t for i in json.load(sys.stdin)["images"] for t in (i.get("repoTags") or []) + (i.get("repoDigests") or [])))')"
other_ctr="$(grep -v "^$PULL/" <<<"$ctr" || true)"
verdict "$([ -z "$other_pods$other_pulls$other_ctr" ] && echo 0 || echo 1)" \
  "A6 $(grep -c . <<<"$images") pod images, $(grep -c . <<<"$pulls") Pulling events, $(grep -c . <<<"$ctr") images in containerd: all under $PULL/${other_pods:+ — PODS OUTSIDE: $other_pods}${other_pulls:+ — PULLS OUTSIDE: $other_pulls}${other_ctr:+ — CONTAINERD OUTSIDE: $other_ctr}"
failed="$(kn get events -A --field-selector reason=Failed -o jsonpath='{range .items[*]}{.message}{"\n"}{end}' | grep -i pull || true)"
[ -z "$failed" ] || printf '    pull failures recorded:\n%s\n' "$(sed 's/^/      /' <<<"$failed" | head -5)"

printf '\n%s green, %s red\n' "$PASSES" "$FAILURE_COUNT"
[ "$FAILURE_COUNT" -eq 0 ]
