#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# dev/airgap/preuve.sh — l'installation HORS LIGNE de deploy/airgap/, jouée pour de vrai sur un
# cluster SANS accès sortant (registre F9.4, 2026-10-10).
#
#   dev/verrou.sh pile-a 60m -- dev/airgap/preuve.sh [--garder] [--travail <rép>]
#
# Verrou `pile-a` et non `lourd` : aucun build d'image ici, mais le script LIT le k3d `graal` (le
# Secret applicatif à recopier, la pause et CoreDNS de son containerd) et monte un second cluster.
#
# Topologie, toute jetable (préfixe `graal-airgap`, rien d'autre n'est touché) :
#   réseau docker `graal-airgap-net`, créé `--internal` : AUCUNE sortie (ni NAT ni passerelle) ;
#   registre `graal-airgap-registry` (registry:2) : sur ce réseau (vu des nœuds sous ce nom) ET publié
#     sur 127.0.0.1 du poste — c'est par là que `install.sh --etape pousser` pousse ;
#   nœud k3s `graal-airgap-k3s` (rancher/k3s, 1 serveur, ni traefik ni servicelb ni metrics-server ni
#     local-path) sur CE SEUL réseau, avec `--system-default-registry graal-airgap-registry:5000` :
#     même pause et CoreDNS viennent du registre local ;
#   conteneur outil (alpine/k8s : helm + kubectl) sur ce réseau pour `install.sh --etape helm` — le
#     poste n'atteint pas l'API d'un nœud sans réseau de sortie.
#
# A1  le réseau est `Internal` et le nœud ne joint NI Docker Hub NI Harbor (résolution et HTTPS)
# A2  bundle.sh : charts empaquetés, images exportées, manifest.tsv + SHA256SUMS
# A3  install.sh --etape pousser : SHA256SUMS vérifié, images poussées, surcouches écrites
# A4  install.sh --etape helm (depuis le réseau isolé) : PostgreSQL (base « externe »), Keycloak,
#     graal-api, la console et le moteur low-code Ready
# A5  chaque image de runtime embarquée est TIRÉE du registre local par un pod qui démarre et sort 0
# A6  aucun pull hors du registre local : toutes les images des pods, tous les événements `Pulling`
#     et tout le contenu de containerd sur le nœud portent le préfixe `graal-airgap-registry:5000`
#
# Images : celles du poste (`graal-*:bringup`, runtime sous leur nom Harbor), embarquées par la table
# `--depuis-docker`. Les images de runtime ABSENTES du poste (spark, python-ml, dbt, dask, ray,
# liquibase) sont vidées dans la surcouche de preuve : leur type répondrait 501, et l'on n'embarque
# pas plusieurs Gio pour rien prouver de plus sur le CHEMIN des images.
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"
verrou_attendu pile-a
need docker crane helm python3 openssl kubectl

NET=graal-airgap-net REG=graal-airgap-registry NODE=graal-airgap-k3s
PORT="${GRAAL_AIRGAP_REGISTRY_PORT:-5123}"
PULL="$REG:5000"
K3S_IMAGE="${GRAAL_AIRGAP_K3S_IMAGE:-rancher/k3s:v1.31.14-k3s1}"
OUTIL_IMAGE="alpine/k8s:1.31.0"
GARDER=0 TRAVAIL=""
while [ $# -gt 0 ]; do
  case "$1" in
    --garder) GARDER=1; shift ;;
    --travail) TRAVAIL=$2; shift 2 ;;
    *) die "option inconnue : $1" ;;
  esac
done
TRAVAIL="${TRAVAIL:-$(mktemp -d)}"
mkdir -p "$TRAVAIL"; TRAVAIL="$(cd "$TRAVAIL" && pwd)"
BUNDLE="$TRAVAIL/bundle"
CHARTS="$REPO_ROOT/deploy"

VERTS=0 ROUGES=0
verdict() {
  if [ "$1" = 0 ]; then VERTS=$((VERTS + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else ROUGES=$((ROUGES + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}
demonter() {
  docker rm -f "$NODE" "$REG" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
}
fin() {
  if [ "$GARDER" = 0 ]; then demonter; rm -rf "$TRAVAIL"; log "cluster jetable supprimé"; else log "gardé : $NODE, $REG, $NET, $TRAVAIL"; fi
}
trap fin EXIT
kn() { docker exec -i "$NODE" kubectl "$@"; }

demonter   # les restes d'un run précédent (--garder), AVANT de juger le port
[ -z "$(ss -Htln "sport = :$PORT")" ] || die "port $PORT occupé (GRAAL_AIRGAP_REGISTRY_PORT)"

# ── Images du poste à embarquer (table cible → image du démon) ───────────────────────────────────
H=registry.example.com
# Pause et CoreDNS du nœud : présents dans le containerd du k3d `graal`, pas forcément dans docker.
for img in rancher/mirrored-pause:3.6 rancher/mirrored-coredns-coredns:1.13.1; do
  # (`ctr export` d'un index multi-plateforme échoue quand containerd n'en a qu'une partie, mesuré
  # pour la pause : alors `docker pull`, 300 Kio — sur le POSTE connecté, jamais depuis le nœud.)
  docker image inspect "$img" >/dev/null 2>&1 \
    || { docker exec k3d-graal-server-0 ctr -n k8s.io images export --platform linux/amd64 - "docker.io/$img" 2>/dev/null | docker load >/dev/null 2>&1; } \
    || docker pull -q "$img" >/dev/null \
    || die "image système $img introuvable (ni dans docker, ni dans k3d-graal, ni tirable)"
done
cat > "$TRAVAIL/table.tsv" <<EOF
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
cat > "$TRAVAIL/graal-preuve.yaml" <<EOF
# Surcouche de PREUVE, empilée sur values-vanilla.example.yaml (rien de secret).
# DP-1 (2026-11-12) : le registre SOURCE des images du bundle (celui de la table ci-dessus), pas celui de l'exemple.
global: { imageRegistry: registry.example.com }
domain: airgap.localhost
imagePullSecrets: []
database:
  external:
    host: postgres.graal.svc
    sslMode: disable
api:
  # Le digest est un FAUX : install.sh le remplace par celui du registre local.
  image: {tag: bringup, digest: "$Z"}
  runtimeImages: {spark: "", tensorflow: "", pytorch: "", xgboost: "", dbt: "", dask: "", ray: "", liquibase: ""}
lowcode:
  image: {tag: bringup, digest: "$Z"}
console:
  image: {tag: bringup, digest: "$Z"}
EOF
cat > "$TRAVAIL/keycloak-preuve.yaml" <<EOF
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

# ── A2 : le bundle ──────────────────────────────────────────────────────────────────────────────
t0=$SECONDS
rc=0
"$CHARTS/airgap/bundle.sh" --sortie "$BUNDLE" \
  --valeurs-graal "$CHARTS/graal/values-vanilla.example.yaml" --valeurs-graal "$TRAVAIL/graal-preuve.yaml" \
  --valeurs-keycloak "$CHARTS/keycloak/values-vanilla.example.yaml" --valeurs-keycloak "$TRAVAIL/keycloak-preuve.yaml" \
  --image postgres:16-alpine --image rancher/mirrored-pause:3.6 --image rancher/mirrored-coredns-coredns:1.13.1 \
  --depuis-docker "$TRAVAIL/table.tsv" || rc=$?
verdict "$rc" "A2 bundle.sh : $(grep -vc '^#' "$BUNDLE/manifest.tsv" 2>/dev/null || echo 0) images, $(ls "$BUNDLE/charts" 2>/dev/null | tr '\n' ' '), $(du -sh "$BUNDLE" 2>/dev/null | cut -f1) en $((SECONDS - t0)) s"
[ "$rc" = 0 ] || die "bundle en échec"
sed 's/^/    /' "$BUNDLE/manifest.tsv" | cut -c1-200

# ── Réseau isolé, registre, nœud ────────────────────────────────────────────────────────────────
docker network create --internal "$NET" >/dev/null
docker run -d --name "$REG" -p "127.0.0.1:$PORT:5000" registry:2 >/dev/null
docker network connect --alias "$REG" "$NET" "$REG"

# ── A3 : pousser ────────────────────────────────────────────────────────────────────────────────
t0=$SECONDS; rc=0
# DOCKER_CONFIG vide pour crane : le registre local est anonyme, et l'aide aux identifiants de
# Docker Desktop (docker-credential-desktop.exe, par WSL) échoue par intermittence — mesuré le
# 2026-10-10 : « error getting credentials » au 2e push. Rien à lire, rien à échouer.
mkdir -p "$TRAVAIL/docker-config"; printf '{}\n' > "$TRAVAIL/docker-config/config.json"
DOCKER_CONFIG="$TRAVAIL/docker-config" "$CHARTS/airgap/install.sh" --bundle "$BUNDLE" --etape pousser --registre-push "127.0.0.1:$PORT" --registre "$PULL" --insecure || rc=$?
verdict "$rc" "A3 install.sh --etape pousser : $(wc -l < "$BUNDLE/generated/pousse.tsv" 2>/dev/null || echo 0) images dans $PULL en $((SECONDS - t0)) s"
[ "$rc" = 0 ] || die "push en échec"

cat > "$TRAVAIL/registries.yaml" <<EOF
mirrors:
  "$PULL":
    endpoint: ["http://$PULL"]
EOF
# Deux gestes avant k3s, ceux que k3d fait pour ses nœuds et qu'on refait ici sans k3d :
#   - cgroup v2 imbriqué : déplacer les processus dans un sous-groupe et déléguer les contrôleurs
#     (sinon « device or resource busy » sur cgroup.subtree_control) — le script d'entrée de k3d ;
#   - une route par défaut SUR LE LIEN : un réseau `--internal` n'a pas de passerelle, et k3s s'arrête
#     sur « no default routes found in /proc/net/route ». La route ne mène nulle part (pas de
#     routeur, pas de NAT sur un réseau interne) : A1 vérifie que rien ne sort.
docker run -d --privileged --name "$NODE" --hostname "$NODE" --network "$NET" \
  --tmpfs /run --tmpfs /var/run \
  -v "$TRAVAIL/registries.yaml:/etc/rancher/k3s/registries.yaml:ro" \
  --entrypoint /bin/sh "$K3S_IMAGE" -c '
    if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
      mkdir -p /sys/fs/cgroup/init
      xargs -rn1 < /sys/fs/cgroup/cgroup.procs > /sys/fs/cgroup/init/cgroup.procs 2>/dev/null || :
      sed -e "s/ / +/g" -e "s/^/+/" < /sys/fs/cgroup/cgroup.controllers > /sys/fs/cgroup/cgroup.subtree_control || :
    fi
    ip route add default dev eth0 2>/dev/null || :
    exec /bin/k3s server --disable traefik,servicelb,metrics-server,local-storage \
      --system-default-registry '"$PULL"' --tls-san '"$NODE"' --write-kubeconfig-mode 644' >/dev/null
log "attente du nœud k3s…"
for _ in $(seq 1 90); do kn get nodes 2>/dev/null | grep -q ' Ready' && break; sleep 2; done
kn get nodes --no-headers 2>/dev/null | grep -q ' Ready' || die "nœud k3s non prêt"

# ── A1 : pas de sortie ──────────────────────────────────────────────────────────────────────────
interne="$(docker network inspect "$NET" --format '{{.Internal}}')"
sortie=""
docker exec "$NODE" sh -c 'wget -q -T 5 -O /dev/null https://registry-1.docker.io/v2/' >/dev/null 2>&1 && sortie+=" docker.io"
docker exec "$NODE" sh -c 'wget -q -T 5 -O /dev/null https://registry.example.com/v2/' >/dev/null 2>&1 && sortie+=" harbor"
docker exec "$NODE" sh -c 'wget -q -T 5 -O /dev/null https://1.1.1.1/' >/dev/null 2>&1 && sortie+=" 1.1.1.1"
verdict "$([ "$interne" = true ] && [ -z "$sortie" ] && echo 0 || echo 1)" \
  "A1 réseau $NET Internal=$interne ; depuis le nœud : docker.io, harbor, 1.1.1.1 injoignables${sortie:+ — JOINTS :$sortie}"

# ── Namespaces, Secrets, base « externe » ───────────────────────────────────────────────────────
for ns in graal graal-run; do
  kn create namespace "$ns" >/dev/null
  kn label namespace "$ns" pod-security.kubernetes.io/enforce=restricted pod-security.kubernetes.io/enforce-version=latest >/dev/null
done
# Secrets applicatifs : COPIÉS du k3d `graal` (aucune valeur nouvelle, aucune affichée).
kubectl --context k3d-graal -n graal get secret graal-app-secrets -o json | python3 -c '
import sys, json
s = json.load(sys.stdin)
print(json.dumps({"apiVersion": "v1", "kind": "Secret", "type": "Opaque", "metadata": {"name": "graal-secrets", "namespace": "graal"}, "data": s["data"]}))' \
  | kn apply -f - >/dev/null
umask 077
for r in graal keycloak; do
  printf 'username=%s\npassword=%s\n' "$r" "$(openssl rand -hex 16)" > "$TRAVAIL/db-$r.env"
  docker cp "$TRAVAIL/db-$r.env" "$NODE:/tmp/db-$r.env"
  kn -n graal create secret generic "graal-db-$r" --from-env-file="/tmp/db-$r.env" >/dev/null
  docker exec "$NODE" rm -f "/tmp/db-$r.env"
done
openssl req -x509 -nodes -newkey rsa:2048 -days 2 -subj "/CN=airgap.localhost" \
  -addext "subjectAltName=DNS:app.airgap.localhost,DNS:identity.airgap.localhost" \
  -keyout "$TRAVAIL/tls.key" -out "$TRAVAIL/tls.crt" >/dev/null 2>&1
docker cp "$TRAVAIL/tls.crt" "$NODE:/tmp/tls.crt"; docker cp "$TRAVAIL/tls.key" "$NODE:/tmp/tls.key"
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
kn -n graal rollout status deploy/postgres --timeout=180s >/dev/null || die "PostgreSQL non prêt"

# ── A4 : helm, depuis le réseau isolé ───────────────────────────────────────────────────────────
docker exec "$NODE" cat /etc/rancher/k3s/k3s.yaml | sed "s#https://127.0.0.1:6443#https://$NODE:6443#" > "$TRAVAIL/kubeconfig"
chmod 644 "$TRAVAIL/kubeconfig"
t0=$SECONDS; rc=0
docker run --rm --network "$NET" -e KUBECONFIG=/kube/config -e HOME=/tmp \
  -v "$TRAVAIL/kubeconfig:/kube/config:ro" -v "$BUNDLE:/bundle" -v "$CHARTS/airgap:/airgap:ro" \
  -v "$CHARTS/graal/values-vanilla.example.yaml:/v/graal-vanilla.yaml:ro" -v "$TRAVAIL/graal-preuve.yaml:/v/graal-preuve.yaml:ro" \
  -v "$CHARTS/keycloak/values-vanilla.example.yaml:/v/kc-vanilla.yaml:ro" -v "$TRAVAIL/keycloak-preuve.yaml:/v/kc-preuve.yaml:ro" \
  --entrypoint bash "$OUTIL_IMAGE" /airgap/install.sh --bundle /bundle --etape helm -n graal \
    --valeurs-graal /v/graal-vanilla.yaml --valeurs-graal /v/graal-preuve.yaml \
    --valeurs-keycloak /v/kc-vanilla.yaml --valeurs-keycloak /v/kc-preuve.yaml || rc=$?
verdict "$rc" "A4 install.sh --etape helm (conteneur $OUTIL_IMAGE sur $NET) en $((SECONDS - t0)) s"
log "attente des pods (Keycloak, puis graal-api)…"
kn -n graal wait --for=condition=Ready pod -l app.kubernetes.io/name=keycloakx --timeout=480s >/dev/null 2>&1 || true
for d in graal-api graal-console graal-lowcode; do kn -n graal rollout status "deploy/$d" --timeout=480s >/dev/null 2>&1 || true; done
for sel in app=postgres app.kubernetes.io/name=keycloakx app=graal-api app=graal-console app=graal-lowcode; do
  l="$(kn -n graal get pods -l "$sel" -o jsonpath='{range .items[*]}{.metadata.name}={.status.containerStatuses[0].ready} {.spec.containers[0].image}{"\n"}{end}' 2>/dev/null)"
  ok=1; grep -q '=true ' <<<"$l" && ok=0
  verdict "$ok" "A4 $sel : $(tr '\n' ' ' <<<"$l")"
  [ "$ok" = 0 ] || kn -n graal logs -l "$sel" --all-containers --tail=15 2>/dev/null | sed 's/^/    │ /' || true
done
# Sonde depuis le cluster isolé (image toolbox du registre local) : un pod qui sort, son journal lu.
# Port de GESTION du Service (api.managementPort, 8081) : sur le port 80, /actuator/** répond 401.
SVC_GESTION="graal-api-svc.graal.svc:8081"
kn -n graal apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Pod
metadata: {name: sonde-api}
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext: {runAsNonRoot: true, runAsUser: 10001, seccompProfile: {type: RuntimeDefault}}
  containers:
    - name: sonde
      image: $PULL/graal-runtime/toolbox:3.21
      command: ["sh", "-c", "curl -s -o /dev/null -w '%{http_code}' http://${SVC_GESTION}/actuator/health"]
      securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
      resources: {limits: {cpu: 100m, memory: 64Mi}}
EOF
for _ in $(seq 1 60); do ph="$(kn -n graal get pod sonde-api -o jsonpath='{.status.phase}' 2>/dev/null)"; [ "$ph" = Succeeded ] || [ "$ph" = Failed ] && break; sleep 2; done
code="$(kn -n graal logs sonde-api 2>/dev/null | tail -c 3)"
verdict "$([ "$code" = 200 ] && echo 0 || echo 1)" "A4 /actuator/health de graal-api, depuis un pod du cluster isolé : ${code:-aucune réponse}"

# ── A5 : chaque image de runtime embarquée démarre depuis le registre local ─────────────────────
# Lecture par le descripteur 3 : `kn` est un `docker exec -i`, qui avalerait le reste du fichier
# sur l'entrée standard (mesuré : une seule image éprouvée sur trois).
while IFS=$'\t' read -r cible chemin digest cles <&3; do
  [ "$cles" = - ] && continue
  ref="$PULL/$chemin@$digest" nom="rt-$(printf '%s' "${cles%%,*}" | tr -c 'a-z0-9-' '-' | cut -c1-30)"
  kn -n graal-run apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Pod
metadata: {name: $nom}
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
  for _ in $(seq 1 60); do ph="$(kn -n graal-run get pod "$nom" -o jsonpath='{.status.phase}' 2>/dev/null)"; [ "$ph" = Succeeded ] || [ "$ph" = Failed ] && break; sleep 2; done
  verdict "$([ "$ph" = Succeeded ] && echo 0 || echo 1)" "A5 runtime $cles : $ref → $ph"
done 3< "$BUNDLE/generated/pousse.tsv"

# ── A6 : rien d'autre que le registre local ─────────────────────────────────────────────────────
images="$(kn get pods -A -o jsonpath='{range .items[*]}{range .spec.containers[*]}{.image}{"\n"}{end}{range .spec.initContainers[*]}{.image}{"\n"}{end}{end}' | sort -u)"
autres_pods="$(grep -v "^$PULL/" <<<"$images" || true)"
pulls="$(kn get events -A --field-selector reason=Pulling -o jsonpath='{range .items[*]}{.message}{"\n"}{end}')"
autres_pulls="$(grep -v "\"$PULL/" <<<"$pulls" | grep . || true)"
# Étiquettes ET digests : une image tirée par digest n'a pas d'étiquette dans containerd.
ctr="$(docker exec "$NODE" crictl images -o json | python3 -c 'import sys,json; print("\n".join(t for i in json.load(sys.stdin)["images"] for t in (i.get("repoTags") or []) + (i.get("repoDigests") or [])))')"
autres_ctr="$(grep -v "^$PULL/" <<<"$ctr" || true)"
verdict "$([ -z "$autres_pods$autres_pulls$autres_ctr" ] && echo 0 || echo 1)" \
  "A6 $(grep -c . <<<"$images") images de pods, $(grep -c . <<<"$pulls") événements Pulling, $(grep -c . <<<"$ctr") images dans containerd : toutes sous $PULL/${autres_pods:+ — PODS HORS : $autres_pods}${autres_pulls:+ — PULLS HORS : $autres_pulls}${autres_ctr:+ — CONTAINERD HORS : $autres_ctr}"
failed="$(kn get events -A --field-selector reason=Failed -o jsonpath='{range .items[*]}{.message}{"\n"}{end}' | grep -i pull || true)"
[ -z "$failed" ] || printf '    échecs de pull relevés :\n%s\n' "$(sed 's/^/      /' <<<"$failed" | head -5)"

printf '\n%s verts, %s rouges\n' "$VERTS" "$ROUGES"
[ "$ROUGES" -eq 0 ]
