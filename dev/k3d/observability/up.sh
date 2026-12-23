#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# OPTIONAL observability on the local k3d: the same image as the compose `observability` profile
# (grafana/otel-lgtm: Grafana, Prometheus, Tempo, Loki, OTel collector), in a separate namespace,
# `graal-observability`. A DEVELOPMENT tool: it exists in no chart of deploy/ and never goes
# on an operator's cluster (there, it is the platform's observability chain).
#
#   dev/lock.sh stack-a 30m -- dev/k3d/observability/up.sh          # set up / update
#   dev/lock.sh stack-a 10m -- dev/k3d/observability/up.sh --down   # remove everything (the namespace)
#
# What it sets up, and nothing else: the namespace, three ConfigMaps drawn from the SAME files as the
# compose profile (dev/observability/otelcol-config.yaml, dev/observability/grafana/*.yaml and the
# dashboards OF THE CHART, deploy/graal/dashboards/*.json), a Deployment, a Service. It
# touches neither `graal`, nor `graal-run`, nor the Helm releases of stack A.
#
# What the collector scrapes (by Service DNS, no right on the Kubernetes API):
#   graal-api   graal-api-svc.graal.svc, port named `management` if it exists, otherwise 80 (`http`):
#               through the SERVICE: with two replicas, each scrape lands on one OR the other
#               (mixed series); for a specific replica, its pod IP;
#   low-code    graal-lowcode-svc.graal.svc:80;
#   MCP         the IP of the POD on its `metrics` port (the Service deliberately does not publish it), frozen
#               at launch time: rerun this script after a restart of the MCP pod.
#
# The image: public (Docker Hub), pinned by tag AND digest, read from dev/compose.yaml (a single
# source). The k3d node pulls it itself (~0.9 GB compressed) at first launch. It runs as
# ROOT: the namespace is therefore in PodSecurity `baseline` (`restricted` warning), never the
# graal namespaces.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
wait_for_lock stack-a

NS=graal-observability
OBS="$REPO_ROOT/dev/observability"
DASH="$REPO_ROOT/deploy/graal/dashboards"

need kubectl sha256sum
k() { kubectl --context "$K3D_CONTEXT" "$@"; }
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

k cluster-info >/dev/null 2>&1 || die "cluster $K3D_CONTEXT unreachable : dev/k3d/up.sh d'abord"

if [ "${1:-}" = "--down" ]; then
  k delete namespace "$NS" --ignore-not-found --wait=true --timeout=180s
  ok "namespace $NS removed"
  exit 0
fi
[ $# -eq 0 ] || die "usage : $0 [--down]"

IMAGE="$(sed -n 's/^ *image: \(grafana\/otel-lgtm:[^ ]*@sha256:[0-9a-f]\{64\}\) *$/\1/p' "$REPO_ROOT/dev/compose.yaml")"
[ -n "$IMAGE" ] || die "pinned grafana/otel-lgtm image (tag@sha256) not found in dev/compose.yaml"

# ── The targets ───────────────────────────────────────────────────────────────
api_port="$(k -n graal get svc graal-api-svc -o jsonpath='{.spec.ports[?(@.name=="management")].port}' 2>/dev/null || true)"
API_TARGET="graal-api-svc.graal.svc:${api_port:-80}"
LOWCODE_TARGET="graal-lowcode-svc.graal.svc:80"
mcp_ip="$(k -n graal get pods -l app=graal-mcp --field-selector=status.phase=Running \
            -o jsonpath='{.items[0].status.podIP}' 2>/dev/null || true)"
mcp_port="$(k -n graal get pods -l app=graal-mcp -o jsonpath='{.items[0].spec.containers[0].ports[?(@.name=="metrics")].containerPort}' 2>/dev/null || true)"
if [ -n "$mcp_ip" ] && [ -n "$mcp_port" ]; then
  MCP_TARGET="$mcp_ip:$mcp_port"
else
  MCP_TARGET="graal-mcp-svc.graal.svc:9464"
  warn "MCP server without a \`metrics\` port (or no pod): target ${MCP_TARGET}, which will stay DOWN (up=0)"
fi
log "targets : api=$API_TARGET lowcode=$LOWCODE_TARGET mcp=$MCP_TARGET"

# ── Namespace and ConfigMaps (same files as the compose profile) ────────────
k apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Namespace
metadata:
  name: $NS
  labels:
    app.kubernetes.io/part-of: graal-dev-tools
    pod-security.kubernetes.io/enforce: baseline
    pod-security.kubernetes.io/warn: restricted
EOF

cm() { # <name> <--from-file…>
  local name="$1"; shift
  k -n "$NS" create configmap "$name" "$@" --dry-run=client -o yaml | k apply -f - >/dev/null
}
cm lgtm-otelcol --from-file=otelcol-config.yaml="$OBS/otelcol-config.yaml"
cm lgtm-provisioning --from-file=dashboards-graal.yaml="$OBS/grafana/dashboards-graal.yaml" \
                     --from-file=datasources-graal.yaml="$OBS/grafana/datasources-graal.yaml"
dash_args=()
for f in "$DASH"/*.json; do dash_args+=(--from-file="$(basename "$f")=$f"); done
[ ${#dash_args[@]} -gt 0 ] || die "no dashboard in $DASH"
cm lgtm-dashboards "${dash_args[@]}"
# Files mounted by subPath do not refresh: a digest of the content in the
# pod template forces the restart when a file changes.
checksum="$(cat "$OBS/otelcol-config.yaml" "$OBS"/grafana/*.yaml "$DASH"/*.json | sha256sum | cut -c1-16)"
ok "ConfigMaps set (collector, provisioning, ${#dash_args[@]} dashboard(s); digest $checksum)"

# ── Deployment and Service ─────────────────────────────────────────────────────
k apply -f - >/dev/null <<EOF
apiVersion: apps/v1
kind: Deployment
metadata:
  name: lgtm
  namespace: $NS
  labels: { app: lgtm }
spec:
  replicas: 1
  strategy: { type: Recreate }
  selector:
    matchLabels: { app: lgtm }
  template:
    metadata:
      labels: { app: lgtm }
      annotations:
        graal.dev/config-checksum: "$checksum"
    spec:
      automountServiceAccountToken: false
      containers:
        - name: lgtm
          image: $IMAGE
          imagePullPolicy: IfNotPresent
          env:
            - { name: GRAAL_OBS_API_TARGET, value: "$API_TARGET" }
            - { name: GRAAL_OBS_LOWCODE_TARGET, value: "$LOWCODE_TARGET" }
            - { name: GRAAL_OBS_MCP_TARGET, value: "$MCP_TARGET" }
          ports:
            - { name: grafana, containerPort: 3000 }
            - { name: otlp-grpc, containerPort: 4317 }
            - { name: otlp-http, containerPort: 4318 }
          # The image's run-all.sh creates /tmp/ready when all components answer.
          readinessProbe:
            exec: { command: ["test", "-f", "/tmp/ready"] }
            periodSeconds: 5
            failureThreshold: 3
          startupProbe:
            exec: { command: ["test", "-f", "/tmp/ready"] }
            periodSeconds: 5
            failureThreshold: 60
          resources:
            requests: { cpu: 200m, memory: 1Gi }
            limits: { cpu: "2", memory: 3Gi }
          volumeMounts:
            - { name: otelcol, mountPath: /otel-lgtm/otelcol-config.yaml, subPath: otelcol-config.yaml }
            - { name: provisioning, mountPath: /otel-lgtm/grafana/conf/provisioning/dashboards/graal.yaml, subPath: dashboards-graal.yaml }
            # zz-: read AFTER the image's file (see dev/observability/grafana/datasources-graal.yaml).
            - { name: provisioning, mountPath: /otel-lgtm/grafana/conf/provisioning/datasources/zz-graal.yaml, subPath: datasources-graal.yaml }
            - { name: dashboards, mountPath: /otel-lgtm/graal-dashboards, readOnly: true }
            - { name: data, mountPath: /data }
      volumes:
        - { name: otelcol, configMap: { name: lgtm-otelcol } }
        - { name: provisioning, configMap: { name: lgtm-provisioning } }
        - { name: dashboards, configMap: { name: lgtm-dashboards } }
        # Ephemeral: a dev tool, not a series database to keep.
        - { name: data, emptyDir: { sizeLimit: 4Gi } }
---
apiVersion: v1
kind: Service
metadata:
  name: lgtm
  namespace: $NS
  labels: { app: lgtm }
spec:
  selector: { app: lgtm }
  ports:
    - { name: grafana, port: 3000, targetPort: grafana }
    - { name: otlp-grpc, port: 4317, targetPort: otlp-grpc }
    - { name: otlp-http, port: 4318, targetPort: otlp-http }
EOF
log "waiting for the lgtm pod (first launch: the node pulls ~0.9 GB)…"
k -n "$NS" rollout status deploy/lgtm --timeout=900s >/dev/null || die "lgtm not ready: k -n $NS describe pod -l app=lgtm"
ok "lgtm ready in $NS ($IMAGE)"

cat >&2 <<EOF

  Grafana  : kubectl --context $K3D_CONTEXT -n $NS port-forward svc/lgtm ${GRAAL_GRAFANA_PORT:-3000}:3000
             then http://localhost:${GRAAL_GRAFANA_PORT:-3000} → folder "graal"
  Traces   : graal-api du k3d → http://lgtm.$NS.svc:4318
             (helm upgrade of the graal release with --set api.otel.endpoint=http://lgtm.$NS.svc:4318)
  Remove   : dev/lock.sh stack-a 10m -- $0 --down
EOF
