#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Observabilité FACULTATIVE sur le k3d local : la même image que le profil compose `observability`
# (grafana/otel-lgtm : Grafana, Prometheus, Tempo, Loki, collecteur OTel), dans un namespace à part,
# `graal-observability`. Outil de DÉVELOPPEMENT : il n'existe dans aucun chart de deploy/ et ne va
# jamais sur un cluster de l'exploitant (là, c'est la chaîne d'observabilité de la plateforme).
#
#   dev/verrou.sh pile-a 30m -- dev/k3d/observability/up.sh          # poser / mettre à jour
#   dev/verrou.sh pile-a 10m -- dev/k3d/observability/up.sh --down   # tout retirer (le namespace)
#
# Ce qu'il pose, et rien d'autre : le namespace, trois ConfigMaps tirés des MÊMES fichiers que le
# profil compose (dev/observability/otelcol-config.yaml, dev/observability/grafana/*.yaml et les
# tableaux de bord DU CHART, deploy/graal/dashboards/*.json), un Deployment, un Service. Il ne
# touche ni à `graal`, ni à `graal-run`, ni aux releases Helm de la pile A.
#
# Ce que le collecteur scrape (par DNS de Service, aucun droit sur l'API Kubernetes) :
#   graal-api   graal-api-svc.graal.svc, port nommé `management` s'il existe, sinon 80 (`http`) —
#               par le SERVICE : avec deux répliques, chaque scrape tombe sur l'une OU l'autre
#               (séries mêlées) ; pour une réplique précise, son IP de pod ;
#   low-code    graal-lowcode-svc.graal.svc:80 ;
#   MCP         l'IP du POD sur son port `metrics` (le Service ne le publie pas, à dessein) — figée
#               au moment du lancement : relancer ce script après un redémarrage du pod MCP.
#
# L'image : publique (Docker Hub), épinglée par tag ET digest, lue dans dev/compose.yaml (une seule
# source). Le nœud k3d la tire lui-même (~0,9 Go compressé) au premier lancement. Elle tourne en
# ROOT : le namespace est donc en PodSecurity `baseline` (avertissement `restricted`), jamais les
# namespaces de graal.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
verrou_attendu pile-a

NS=graal-observability
OBS="$REPO_ROOT/dev/observability"
DASH="$REPO_ROOT/deploy/graal/dashboards"

need kubectl sha256sum
k() { kubectl --context "$K3D_CONTEXT" "$@"; }
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

k cluster-info >/dev/null 2>&1 || die "cluster $K3D_CONTEXT injoignable : dev/k3d/up.sh d'abord"

if [ "${1:-}" = "--down" ]; then
  k delete namespace "$NS" --ignore-not-found --wait=true --timeout=180s
  ok "namespace $NS retiré"
  exit 0
fi
[ $# -eq 0 ] || die "usage : $0 [--down]"

IMAGE="$(sed -n 's/^ *image: \(grafana\/otel-lgtm:[^ ]*@sha256:[0-9a-f]\{64\}\) *$/\1/p' "$REPO_ROOT/dev/compose.yaml")"
[ -n "$IMAGE" ] || die "image grafana/otel-lgtm épinglée (tag@sha256) introuvable dans dev/compose.yaml"

# ── Les cibles ────────────────────────────────────────────────────────────────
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
  warn "serveur MCP sans port \`metrics\` (ou pas de pod) : cible ${MCP_TARGET}, qui restera DOWN (up=0)"
fi
log "cibles : api=$API_TARGET lowcode=$LOWCODE_TARGET mcp=$MCP_TARGET"

# ── Namespace et ConfigMaps (mêmes fichiers que le profil compose) ────────────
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

cm() { # <nom> <--from-file…>
  local name="$1"; shift
  k -n "$NS" create configmap "$name" "$@" --dry-run=client -o yaml | k apply -f - >/dev/null
}
cm lgtm-otelcol --from-file=otelcol-config.yaml="$OBS/otelcol-config.yaml"
cm lgtm-provisioning --from-file=dashboards-graal.yaml="$OBS/grafana/dashboards-graal.yaml" \
                     --from-file=datasources-graal.yaml="$OBS/grafana/datasources-graal.yaml"
dash_args=()
for f in "$DASH"/*.json; do dash_args+=(--from-file="$(basename "$f")=$f"); done
[ ${#dash_args[@]} -gt 0 ] || die "aucun tableau de bord dans $DASH"
cm lgtm-dashboards "${dash_args[@]}"
# Les fichiers montés par subPath ne se rafraîchissent pas : une empreinte du contenu dans le
# gabarit du pod force le redémarrage quand un fichier change.
checksum="$(cat "$OBS/otelcol-config.yaml" "$OBS"/grafana/*.yaml "$DASH"/*.json | sha256sum | cut -c1-16)"
ok "ConfigMaps posés (collecteur, provisioning, ${#dash_args[@]} tableau(x) de bord ; empreinte $checksum)"

# ── Deployment et Service ─────────────────────────────────────────────────────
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
          # run-all.sh de l'image crée /tmp/ready quand tous les composants répondent.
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
            # zz- : lu APRÈS le fichier de l'image (voir dev/observability/grafana/datasources-graal.yaml).
            - { name: provisioning, mountPath: /otel-lgtm/grafana/conf/provisioning/datasources/zz-graal.yaml, subPath: datasources-graal.yaml }
            - { name: dashboards, mountPath: /otel-lgtm/graal-dashboards, readOnly: true }
            - { name: data, mountPath: /data }
      volumes:
        - { name: otelcol, configMap: { name: lgtm-otelcol } }
        - { name: provisioning, configMap: { name: lgtm-provisioning } }
        - { name: dashboards, configMap: { name: lgtm-dashboards } }
        # Éphémère : un outil de dev, pas une base de séries à conserver.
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
log "attente du pod lgtm (premier lancement : le nœud tire ~0,9 Go)…"
k -n "$NS" rollout status deploy/lgtm --timeout=900s >/dev/null || die "lgtm pas prêt : k -n $NS describe pod -l app=lgtm"
ok "lgtm prêt dans $NS ($IMAGE)"

cat >&2 <<EOF

  Grafana  : kubectl --context $K3D_CONTEXT -n $NS port-forward svc/lgtm ${GRAAL_GRAFANA_PORT:-3000}:3000
             puis http://localhost:${GRAAL_GRAFANA_PORT:-3000} → dossier « graal »
  Traces   : graal-api du k3d → http://lgtm.$NS.svc:4318
             (helm upgrade de la release graal avec --set api.otel.endpoint=http://lgtm.$NS.svc:4318)
  Retirer  : dev/verrou.sh pile-a 10m -- $0 --down
EOF
