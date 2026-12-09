#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# La preuve 2 de l'ADR 0087 : le POC AVEC graal-api, refait pour Apache Polaris 1.8.0, sur la pile A
# (compose + k3d), SANS toucher à la release `graal` du cluster partagé. Modèle : le POC Lakekeeper
# (dev/k3d/lakekeeper/poc-k3d.sh, historique, ADR 0084).
#
#   dev/verrou.sh lourd 45m  -- dev/k3d/polaris/poc-k3d.sh build      # graal-api:polaris depuis CE worktree
#   dev/verrou.sh pile-a 30m -- dev/k3d/polaris/poc-k3d.sh up         # RGW, Polaris + sa base, graal-api (register), Trino
#   dev/verrou.sh pile-a 60m -- uv run --project dev/seed python dev/k3d/polaris/poc-k3d.py --api http://localhost:8195
#   dev/verrou.sh pile-a 10m -- dev/k3d/polaris/poc-k3d.sh api rest   # graal-api dans un autre état (poc-k3d.py le fait)
#   dev/verrou.sh pile-a 10m -- dev/k3d/polaris/poc-k3d.sh down       # retire tout (le RGW du POC reste)
#
# ┌─ CE QUI TOURNE, ET COMMENT C'EST CONFIGURÉ ─────────────────────────────────────────────────────┐
# │ Tout vient du RENDU du chart (`helm template deploy/graal` avec polaris.enabled, trino en rest), │
# │ extrait par le script Python ci-dessous — rien n'est recopié à la main, aux adresses près :      │
# │  - pl-k3d-pg      PostgreSQL 17, base `polaris` dont le rôle `polaris` (NON superutilisateur)    │
# │                   est propriétaire, comme le rôle que l'opérateur Zalando crée ;                │
# │  - amorce         l'initContainer `bootstrap` du chart (outil d'administration, son script tel   │
# │                   quel), joué DEUX fois : la seconde doit dire « already bootstrapped » ;        │
# │  - pl-k3d-polaris l'env du conteneur `polaris` du chart (graal.polarisEnv + OIDC externe seul),  │
# │                   uid 10000:10001, rootfs en lecture seule, limites du chart (1 CPU, 1 Gio) ;    │
# │  - pl-k3d-trino   la ConfigMap `graal-trino-config` en mode rest (graal.trinoRestCatalog, accès  │
# │                   `file`, rules.json), certificat du Trino de la plateforme k3d (alias           │
# │                   `graal-trino`, que graal-api vérifie avec l'autorité qu'api-image.sh monte) ;  │
# │  - graal-api      l'IMAGE de la branche par dev/api-image.sh, port 8195, drapeaux de la bascule. │
# │ Polaris, Trino et graal-api sont sur le réseau du cluster k3d : les runs de `graal-run` joignent │
# │ Polaris par son nom (`pl-k3d-polaris`, posé dans les NodeHosts de CoreDNS, retiré au `down`) — le│
# │ bloc `catalog` que graal-api rend au run est donc utilisé TEL QUEL, sans adresse de rechange.    │
# └──────────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Écarts au chart, voulus et dits : PostgreSQL sans TLS (`sslmode=disable` au lieu de celui des bases
# du chart) ; pas de garde `preflight-secrets` (les deux clés sont posées par ce script) ; Trino en image
# locale `graal-rt-test/trino:483-netty4218` (même version 483 que deploy/graal, le registre n'étant pas
# joignable du démon ce jour-là).
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA="$REPO_ROOT/dev/data/polaris-k3d"
PORT="${GRAAL_PL_API_PORT:-8195}"
TAG="${GRAAL_PL_API_TAG:-polaris}"
API="graal-api-local-$PORT"
K3DNET="k3d-$K3D_CLUSTER"
PLNET=graal-polaris-poc
PL_HOST_PORT="${GRAAL_PL_PORT:-18281}"        # API de Polaris, depuis l'hôte (127.0.0.1 seulement)
PL_MGMT_PORT="${GRAAL_PL_MGMT_PORT:-18282}"   # santé Quarkus, depuis l'hôte seulement
POLARIS_IMAGE="${GRAAL_POLARIS_IMAGE:-apache/polaris:1.8.0}"
ADMIN_IMAGE="${GRAAL_POLARIS_ADMIN_IMAGE:-apache/polaris-admin-tool:1.8.0}"
PG_IMAGE="${GRAAL_PL_PG_IMAGE:-postgres:17-alpine}"
TRINO_IMAGE="${GRAAL_TRINO_IMAGE:-graal-rt-test/trino:483-netty4218}"
CONTAINERS=(pl-k3d-trino pl-k3d-polaris pl-k3d-pg)
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
k() { kubectl --context "$K3D_CONTEXT" "$@"; }

ip_on() { docker inspect "$1" -f "{{with index .NetworkSettings.Networks \"$2\"}}{{.IPAddress}}{{end}}" 2>/dev/null; }
running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }
port_libre() { [ -z "$(ss -Htln "sport = :$1" 2>/dev/null)" ]; }
python_hote() {
  # Le venv de la sonde (boto3, requests) si présent ; sinon uv (pip marche sur l'hôte).
  if [ -x "$REPO_ROOT/dev/data/catalogue-alternatives/venv/bin/python" ]; then
    "$REPO_ROOT/dev/data/catalogue-alternatives/venv/bin/python" -I "$@"
  else
    uv run -q --with boto3 python -I "$@"
  fi
}

# ── build : graal-api:<tag> depuis backend/ de CE worktree, sans lancer de conteneur ─────────────────
# Pourquoi pas `dev/api-image.sh --build` : il LANCE ensuite un conteneur sur 8080 (GRAAL_API_LOCAL_PORT
# non posé) avec l'environnement par défaut. Et le démon Docker du poste ne résout plus la base épinglée
# par digest sans registre (mesuré le 2026-10-23 : `FROM eclipse-temurin:25-jre@sha256:bb036ed6…` →
# « context canceled » après 90 s). Repli : l'image LOCALE dont la configuration a le digest de celle du
# manifeste linux/amd64 de la base (lu par crane, qui joint le registre depuis l'hôte) — mêmes octets,
# vérifiés, et un Dockerfile identique à la ligne FROM près, écrit dans dev/data/polaris-k3d/.
build() {
  verrou_attendu lourd
  need docker crane python3
  mkdir -p "$DATA"
  local base df=() cfgd local_tag
  base="$(sed -n 's/^FROM \([^ ]*@sha256:[0-9a-f]\{64\}\).*/\1/p' "$REPO_ROOT/backend/Dockerfile" | head -1)"
  [ -n "$base" ] || die "ligne FROM épinglée introuvable dans backend/Dockerfile"
  if ! docker image inspect "$base" >/dev/null 2>&1; then
    cfgd="$(crane manifest --platform linux/amd64 "$base" | python3 -c 'import json,sys; print(json.load(sys.stdin)["config"]["digest"])')" \
      || die "crane ne lit pas le manifeste de $base"
    docker image inspect "$cfgd" >/dev/null 2>&1 \
      || die "base $base absente du démon (config $cfgd) : crane pull --platform linux/amd64 $base <tar> && docker load -i <tar>"
    local_tag="graal-poc-base/temurin:${cfgd:7:12}"
    docker tag "$cfgd" "$local_tag"
    sed "s|$base|$local_tag|g" "$REPO_ROOT/backend/Dockerfile" > "$DATA/Dockerfile.base-locale"
    df=(-f "$DATA/Dockerfile.base-locale")
    log "base $base résolue LOCALEMENT : image $cfgd (digest de config du manifeste amd64, lu par crane) → $local_tag"
  fi
  log "construction du jar (mvnw -T1C clean -DskipTests package)…"
  (cd "$REPO_ROOT/backend" && ./mvnw -T1C clean -DskipTests package -q)
  log "construction de l'image graal-api:$TAG…"
  docker build -q "${df[@]}" -t "graal-api:$TAG" "$REPO_ROOT/backend" >/dev/null
  ok "graal-api:$TAG construite ($(docker image inspect "graal-api:$TAG" -f '{{.Id}}' | cut -c8-19), worktree $(git -C "$REPO_ROOT" rev-parse --short HEAD)$(git -C "$REPO_ROOT" diff --quiet -- backend || echo ' + modifications non commitées'))"
}

secrets() {
  mkdir -p "$DATA"
  chmod 700 "$DATA"
  if [ ! -s "$DATA/secrets.env" ]; then
    ( umask 077
      local sk
      sk="$(openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 2>/dev/null | base64 -w0)"
      {
        echo "PL_SIGNING=${sk}"
        echo "PL_TRINO=$(openssl rand -hex 24)"
        echo "PL_PG=$(openssl rand -hex 24)"
        echo "PL_PG_ADMIN=$(openssl rand -hex 24)"
        echo "PL_TRINO_SHARED=$(openssl rand -hex 24)"
      } > "$DATA/secrets.env" )
  fi
  chmod 600 "$DATA/secrets.env"
  # shellcheck disable=SC1091
  . "$DATA/secrets.env"
  # shellcheck disable=SC1091
  . "$REPO_ROOT/dev/data/rgw-poc/keys.env"
  # La clé de signature en PEM, pour que poc-k3d.py signe le jeton `root` du critère 5 (openssl).
  ( umask 077; printf '%s' "$PL_SIGNING" | base64 -d > "$DATA/signing.pem" )
}

# ── Le rendu du chart, et ce qu'on en extrait ─────────────────────────────────────────────────────────
render() {
  local rgw="$1" vals="$DATA/valeurs-chart.yaml"
  cat > "$vals" <<YAML
# Surcharges du rendu (celles de dev/api-image.sh, plus Polaris et Trino en mode rest). Généré par poc-k3d.sh.
# DP-1 (2026-11-12) : values.yaml ne porte plus de registre ; celui des images de la boucle locale.
global: { imageRegistry: registry.example.com }
domain: "graal.localhost"
hostPrefix: ""
imagePullSecrets: []
api:
  image: { repository: graal-api, tag: local, pullPolicy: IfNotPresent }
  s3: { adminType: "minio" }
lowcode:
  image: { repository: graal-lowcode, tag: local }
console:
  image: { repository: graal-console, tag: local }
llm:
  enabled: false
polaris:
  enabled: true
trino:
  enabled: true
  catalog:
    type: rest
    s3Endpoint: "http://$rgw:7480"
YAML
  helm template graal "$REPO_ROOT/deploy/graal" -n graal -f "$vals" > "$DATA/rendu.yaml" \
    || die "le rendu du chart a échoué (helm template, polaris.enabled=true, trino.catalog.type=rest)"
  # Extraction : env NON secret de Polaris (les valueFrom sont remplacés par ce script, à part), script de
  # l'amorce, fichiers de Trino. Seules les ADRESSES changent (Service → conteneur) ; tout est journalisé.
  ISS="http://$API:8080/iceberg/oidc" PLDB="jdbc:postgresql://pl-k3d-pg:5432/polaris" python3 - "$DATA" <<'PY'
import os, re, sys, yaml
data = sys.argv[1]
docs = [d for d in yaml.safe_load_all(open(os.path.join(data, "rendu.yaml"))) if d]
dep = next(d for d in docs if d["kind"] == "Deployment" and d["metadata"]["name"] == "graal-polaris")
cm = next(d for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-trino-config")
pod = dep["spec"]["template"]["spec"]
init = {c["name"]: c for c in pod["initContainers"]}
main = next(c for c in pod["containers"] if c["name"] == "polaris")
iss, pldb = os.environ["ISS"], os.environ["PLDB"]
chart_iss = "http://graal-api-svc.graal.svc/iceberg/oidc"
chart_polaris = "http://graal-polaris.graal.svc:8181"
changes = []
def adresse(nom, v):
    if nom == "QUARKUS_DATASOURCE_JDBC_URL":
        n = re.sub(r"^jdbc:postgresql://[^/]+/polaris", pldb, v)
        n = re.sub(r"sslmode=[a-z-]+", "sslmode=disable", n)
    else:
        n = v.replace(chart_iss, iss)
    if n != v:
        changes.append(f"{nom} : {v} → {n}")
    return n
def env_file(c, chemin):
    secrets = []
    with open(chemin, "w") as f:
        for e in c.get("env", []):
            if "value" in e:
                f.write(f"{e['name']}={adresse(e['name'], str(e['value']))}\n")
            else:
                secrets.append(f"{e['name']}<-{e['valueFrom']['secretKeyRef']['key']}")
    return secrets
s1 = env_file(main, os.path.join(data, "polaris.env"))
s2 = env_file(init["bootstrap"], os.path.join(data, "amorce.env"))
assert init["bootstrap"]["command"] == ["/usr/bin/bash", "-c"], init["bootstrap"]["command"]
open(os.path.join(data, "amorce.sh"), "w").write(init["bootstrap"]["args"][0])
sc = pod["securityContext"]
open(os.path.join(data, "polaris-uid"), "w").write(f"{sc['runAsUser']}:{sc['runAsGroup']}\n")
lim = main["resources"]["limits"]
open(os.path.join(data, "polaris-limites"), "w").write(f"{lim['cpu']} {lim['memory']}\n")
etc = os.path.join(data, "trino", "etc")
os.makedirs(os.path.join(etc, "catalog"), exist_ok=True)
for cle in ("config.properties", "node.properties", "jvm.config", "log.properties", "access-control.properties", "rules.json"):
    open(os.path.join(etc, cle), "w").write(cm["data"][cle])
cat = cm["data"]["catalog.properties"]
n = cat.replace(chart_polaris, "http://pl-k3d-polaris:8181").replace(chart_iss, iss)
changes.append("catalog/iceberg.properties : " + ", ".join(l for l in n.splitlines() if l.startswith(("iceberg.rest-catalog.uri", "iceberg.rest-catalog.oauth2.server-uri", "s3.endpoint"))))
open(os.path.join(etc, "catalog", "iceberg.properties"), "w").write(n)
print("rendu du chart : env Polaris (secrets posés par le script : " + ", ".join(s1) + ") ; amorce (" + ", ".join(s2) + ")")
for c in changes:
    print("  adresse : " + c)
PY
}

# ── graal-api de la branche, dans l'un des trois états de la bascule (ADR 0084 §5, ADR 0087 §7) ──────
#   register : catalogue jdbc, enregistrement d'ombre (étape 2) — la passe périodique enregistre ;
#   rest     : Polaris maître (étape 4), Trino du POC — le contrôle EXPLAIN reste actif (ADR 0087 §5) ;
#   reverse  : catalogue jdbc, réconciliation inverse (retour arrière).
# Réconciliation toutes les minutes ; son élection est la sienne (verrou « polaris ») : aucune autre
# instance de la base partagée ne porte ce code, ce graal-api en est donc le leader.
api_start() {
  local mode="$1" rgw plip subnet gw kc s3 egress flags
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"
  plip="$(cat "$DATA/polaris-ip")"
  compose_load
  kc="$(cfg '.services.keycloak.environment.KC_HTTP_PORT')"
  s3="$(cfg '.services.seaweedfs.ports[0].published')"
  subnet="$(docker network inspect "$K3DNET" -f '{{(index .IPAM.Config 0).Subnet}}')"
  gw="$(host_gateway_ip "$K3DNET")"
  # Celui d'api-image.sh (graal-api, Keycloak et S3 de l'hôte), plus le RGW du POC et Polaris, PORT 8181
  # SEUL (le port de gestion 8182 reste fermé aux runs, comme la NetworkPolicy de run en cluster).
  egress="$subnet:8080,$gw/32:$kc+$s3,$rgw/32:7480,$plip/32:8181"
  case "$mode" in
    register) flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_POLARIS_SHADOW_REGISTER=true" ;;
    rest)     flags="GRAAL_ICEBERG_CATALOG=rest GRAAL_DATAWAREHOUSE_TRINO_URL=https://graal-trino:8443" ;;
    reverse)  flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_POLARIS_REVERSE=true" ;;
    *) die "mode de graal-api inconnu : $mode (register|rest|reverse)" ;;
  esac
  docker image inspect "graal-api:$TAG" >/dev/null 2>&1 || die "image graal-api:$TAG absente (dev/verrou.sh lourd 45m -- $0 build)"
  GRAAL_API_LOCAL_PORT="$PORT" GRAAL_API_EXTRA_ENV="$flags \
GRAAL_ICEBERG_POLARIS_URL=http://pl-k3d-polaris:8181 \
GRAAL_ICEBERG_POLARIS_CATALOG=graal \
GRAAL_ICEBERG_POLARIS_REALM=POLARIS \
GRAAL_ICEBERG_POLARIS_RECONCILE_INTERVAL=PT1M \
GRAAL_ICEBERG_OIDC_ISSUER=http://$API:8080/iceberg/oidc \
GRAAL_ICEBERG_CATALOG_SIGNING_KEY=${PL_SIGNING} \
GRAAL_ICEBERG_TRINO_CLIENT_SECRET=${PL_TRINO} \
GRAAL_ICEBERG_POLARIS_STORAGE_BUCKET=graal-iceberg \
GRAAL_ICEBERG_POLARIS_STORAGE_ENDPOINT=http://$rgw:7480 \
GRAAL_ICEBERG_POLARIS_STORAGE_STS_ENDPOINT=http://$rgw:7480 \
GRAAL_ICEBERG_POLARIS_STORAGE_REGION=us-east-1 \
GRAAL_ICEBERG_POLARIS_STORAGE_STS_ROLE_ARN=arn:aws:iam:::role/graal-iceberg-tenant \
GRAAL_ICEBERG_POLARIS_S3_ACCESS_KEY=${POC_S3_ACCESS_KEY} \
GRAAL_ICEBERG_POLARIS_S3_SECRET_KEY=${POC_S3_SECRET_KEY} \
GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS=$egress" "$REPO_ROOT/dev/api-image.sh" --tag "$TAG"
  for _ in $(seq 1 90); do curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null && break; sleep 2; done
  curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null || die "émetteur OIDC de graal-api muet (docker logs $API)"
  printf '%s\n' "$mode" > "$DATA/mode-api"
  ok "graal-api:$TAG ($mode) sur 127.0.0.1:$PORT, émetteur http://$API:8080/iceberg/oidc, egress des runs $egress"
}

# NodeHosts de CoreDNS (k3d) : `pl-k3d-polaris` → son IP sur le réseau du cluster, comme api-image.sh le
# fait pour graal-api. Retiré au `down`.
coredns_hote() {
  local ip="$1" nom=pl-k3d-polaris hotes
  hotes="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}')"
  if [ -n "$ip" ]; then
    grep -qxF "$ip $nom" <<<"$hotes" && return 0
    hotes="$(grep -vE " $nom\$" <<<"$hotes"; printf '%s %s' "$ip" "$nom")"
  else
    grep -qE " $nom\$" <<<"$hotes" || return 0
    hotes="$(grep -vE " $nom\$" <<<"$hotes")"
  fi
  k -n kube-system patch cm coredns --type merge -p "$(jq -n --arg v "$hotes" '{data:{NodeHosts:$v}}')" >/dev/null
  log "CoreDNS k3d : ${ip:-(retiré)} $nom"
}

# Les images de runtime du run du critère 4 (toolbox de l'init `pull-secrets-and-files`, python), telles que le
# chart les rend : `harbor…/<image>:<commit>@sha256:…`. Le nœud k3d ne résout pas Harbor ce jour-là (mesuré le
# 2026-10-23 : « lookup registry.example.com: Try again », ImagePullBackOff, run arrêté par son délai), et une
# image importée par `k3d image import` perd son digest de manifeste. D'où : crane (depuis l'hôte, qui joint Harbor)
# en layout OCI, puis `ctr images import --digests` dans le nœud — les MÊMES octets, sous le même digest.
runtime_images() {
  local var ref nom fichier noeud="k3d-$K3D_CLUSTER-server-0"
  for var in GRAAL_RUNTIME_IMAGE_TOOLBOX GRAAL_RUNTIME_IMAGE_PYTHON; do
    ref="$(python3 -c 'import sys, yaml
for d in yaml.safe_load_all(open(sys.argv[1])):
    if d and d["kind"] == "ConfigMap" and d["metadata"]["name"].endswith("api-config"):
        print(d["data"][sys.argv[2]])' "$DATA/rendu.yaml" "$var")"
    [[ "$ref" == *@sha256:* ]] || continue
    if docker exec "$noeud" ctr -n k8s.io images ls -q 2>/dev/null | grep -qxF "${ref%%:*}@${ref##*@}"; then
      log "image de runtime déjà dans le nœud (par digest) : $ref"; continue
    fi
    need crane
    nom="$(basename "${ref%%:*}")"
    fichier="$DATA/images/oci-$nom.tar"
    mkdir -p "$DATA/images/oci-$nom"
    crane pull --platform linux/amd64 --format oci "$ref" "$DATA/images/oci-$nom" || die "crane pull $ref"
    tar -C "$DATA/images/oci-$nom" -cf "$fichier" .
    docker cp "$fichier" "$noeud:/tmp/oci-$nom.tar"
    docker exec "$noeud" ctr -n k8s.io images import --digests --base-name "${ref%%:*}" "/tmp/oci-$nom.tar" >/dev/null
    docker exec "$noeud" rm -f "/tmp/oci-$nom.tar"
    rm -f "$fichier"
    docker exec "$noeud" ctr -n k8s.io images ls -q | grep -qxF "${ref%%:*}@${ref##*@}" \
      || die "image $ref importée mais introuvable par digest dans le nœud"
    ok "image de runtime importée dans le nœud k3d par digest : $ref"
  done
}

# `host.k3d.internal` (S3 et Keycloak de la stack compose, vus des pods) dans les NodeHosts de CoreDNS doit être
# l'IP de host-gateway sous Docker Desktop (lib/common.sh, host_gateway_ip) — celle que le nœud a dans son
# /etc/hosts et que l'egress des runs autorise. Mesuré le 2026-10-23 : CoreDNS la donnait à 192.168.48.1 (la
# passerelle, qui ne relaie pas les ports publiés), le run ne joignait pas S3 (« Could not connect to the endpoint
# URL: http://host.k3d.internal:8333/energie-demo-libraries »), et dev/k3d/up.sh ne contrôle que la PRÉSENCE de
# l'entrée. Corrigée le temps du POC ; la ligne d'origine est remise au `down` (pile A laissée comme trouvée).
hote_k3d() {
  local gw hotes ligne
  hotes="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}')"
  ligne="$(grep -E ' host\.k3d\.internal$' <<<"$hotes" | head -1)"
  if [ "${1:-}" = restaure ]; then
    [ -s "$DATA/coredns-hote-k3d.origine" ] || return 0
    hotes="$(grep -vE ' host\.k3d\.internal$' <<<"$hotes"; cat "$DATA/coredns-hote-k3d.origine")"
    k -n kube-system patch cm coredns --type merge -p "$(jq -n --arg v "$hotes" '{data:{NodeHosts:$v}}')" >/dev/null
    log "CoreDNS k3d : ligne d'origine remise ($(cat "$DATA/coredns-hote-k3d.origine"))"
    rm -f "$DATA/coredns-hote-k3d.origine"
    return 0
  fi
  gw="$(host_gateway_ip "$K3DNET")"
  [ "$ligne" = "$gw host.k3d.internal" ] && return 0
  [ -s "$DATA/coredns-hote-k3d.origine" ] || printf '%s\n' "$ligne" > "$DATA/coredns-hote-k3d.origine"
  hotes="$(grep -vE ' host\.k3d\.internal$' <<<"$hotes"; printf '%s host.k3d.internal' "$gw")"
  k -n kube-system patch cm coredns --type merge -p "$(jq -n --arg v "$hotes" '{data:{NodeHosts:$v}}')" >/dev/null
  warn "CoreDNS k3d : « ${ligne:-(absente)} » → « $gw host.k3d.internal » le temps du POC (remise au down)"
}

up() {
  verrou_attendu pile-a
  need docker openssl kubectl curl helm python3 jq ss
  local img
  for img in "graal-api:$TAG" "$POLARIS_IMAGE" "$ADMIN_IMAGE" "$PG_IMAGE" "$TRINO_IMAGE"; do
    docker image inspect "$img" >/dev/null 2>&1 || die "image $img absente du démon (graal-api : $0 build ; les autres : crane pull --platform linux/amd64 <img> <tar> && docker load -i <tar>)"
  done
  docker network inspect "$K3DNET" >/dev/null 2>&1 || die "réseau $K3DNET absent : cluster k3d non créé (dev/k3d/up.sh)"
  k -n graal get secret graal-trino-tls >/dev/null 2>&1 || die "Secret graal-trino-tls absent du namespace graal (Trino de la plateforme k3d)"
  running pl-k3d-polaris || { port_libre "$PL_HOST_PORT" && port_libre "$PL_MGMT_PORT"; } || die "port $PL_HOST_PORT ou $PL_MGMT_PORT occupé (GRAAL_PL_PORT, GRAAL_PL_MGMT_PORT)"
  running "$API" || port_libre "$PORT" || die "port $PORT occupé (GRAAL_PL_API_PORT)"

  "$REPO_ROOT/dev/k3d/lakekeeper/rgw.sh" --k3d
  secrets
  local rgw
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"
  render "$rgw"
  runtime_images
  hote_k3d

  # 1. Les tables de la pile A, recopiées CLÉ POUR CLÉ du SeaweedFS vers le RGW : les metadata_location
  #    du catalogue JDBC (s3://graal-iceberg/…) désignent alors les mêmes objets sur l'un et l'autre.
  python_hote "$REPO_ROOT/dev/k3d/lakekeeper/miroir-bucket.py" \
    --source "http://127.0.0.1:$(setting GRAAL_S3_PORT 8333)" --source-key "$(setting S3_ACCESS_KEY "$(setting S3_ACCESS_KEY_ID graal-dev)")" \
    --source-secret "$(setting S3_SECRET_KEY "$(setting S3_SECRET_ACCESS_KEY graal-dev-secret)")" \
    --cible http://127.0.0.1:7480 --bucket graal-iceberg --compte "$DATA/objets-avant"

  # 2. La base de Polaris : rôle `polaris` NON superutilisateur, propriétaire de la base `polaris` (donc du
  #    schéma `public`, pg_database_owner depuis PostgreSQL 15) — ce que l'opérateur Zalando pose.
  docker network inspect "$PLNET" >/dev/null 2>&1 || docker network create "$PLNET" >/dev/null
  ( umask 077; printf 'POSTGRES_PASSWORD=%s\n' "$PL_PG_ADMIN" > "$DATA/pg.env" )
  if ! running pl-k3d-pg; then
    docker rm -f -v pl-k3d-pg >/dev/null 2>&1 || true
    docker run -d --name pl-k3d-pg --network "$PLNET" --env-file "$DATA/pg.env" --memory 512m "$PG_IMAGE" >/dev/null
  fi
  for _ in $(seq 1 30); do docker exec pl-k3d-pg pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break; sleep 1; done
  docker exec -i pl-k3d-pg psql -q -v ON_ERROR_STOP=1 -U postgres -h 127.0.0.1 -v pw="$PL_PG" >/dev/null <<'SQL'
SELECT format('CREATE ROLE polaris LOGIN PASSWORD %L', :'pw') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'polaris') \gexec
SELECT 'CREATE DATABASE polaris OWNER polaris' WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'polaris') \gexec
SQL
  ok "PostgreSQL $(docker exec pl-k3d-pg postgres --version | awk '{print $3}') : base polaris, rôle polaris (superutilisateur : $(docker exec pl-k3d-pg psql -At -U postgres -h 127.0.0.1 -c "select rolsuper from pg_roles where rolname='polaris'"))"

  # 3. Les identifiants que le chart lit dans des Secrets (Zalando, graal-app-secrets), posés ici.
  ( umask 077; {
      echo "QUARKUS_DATASOURCE_USERNAME=polaris"
      echo "QUARKUS_DATASOURCE_PASSWORD=${PL_PG}"
      echo "AWS_ACCESS_KEY_ID=${POC_S3_ACCESS_KEY}"
      echo "AWS_SECRET_ACCESS_KEY=${POC_S3_SECRET_KEY}"
    } > "$DATA/polaris-secrets.env"
    grep '^QUARKUS_DATASOURCE_' "$DATA/polaris-secrets.env" > "$DATA/amorce-secrets.env" )
  local uid lim_cpu lim_mem
  uid="$(cat "$DATA/polaris-uid")"
  read -r lim_cpu lim_mem < "$DATA/polaris-limites"
  lim_mem="${lim_mem/Gi/g}"; lim_mem="${lim_mem/Mi/m}"

  # 4. L'amorce : le script de l'initContainer `bootstrap`, tel que rendu, deux fois (idempotence).
  local passe sortie
  : > "$DATA/amorce.log"
  for passe in 1 2; do
    sortie="$(docker run --rm --network "$PLNET" --user "$uid" --read-only --tmpfs /tmp:size=16m \
      --env-file "$DATA/amorce.env" --env-file "$DATA/amorce-secrets.env" --memory "$lim_mem" --cpus "$lim_cpu" \
      --entrypoint /usr/bin/bash "$ADMIN_IMAGE" -c "$(cat "$DATA/amorce.sh")" 2>&1)" || { printf '%s\n' "$sortie" | tail -20 >&2; die "amorce $passe en échec"; }
    # Le secret de root, tiré puis jeté, ne doit apparaître NULLE PART dans la sortie (le chart passe par -f).
    printf '%s\n' "$sortie" | grep -aiE 'bootstrap|realm' | grep -avE 'client-secret|POLARIS,root,' | tail -3 | sed "s/^/amorce $passe : /" | tee -a "$DATA/amorce.log"
    printf '%s\n' "$sortie" | grep -aqE 'POLARIS,root,|client-secret' && die "amorce $passe : la sortie porte le secret de root"
  done

  # 5. Polaris : l'env du conteneur du chart, adresses du POC. Créé, branché au réseau k3d, puis démarré.
  if ! running pl-k3d-polaris; then
    docker rm -f -v pl-k3d-polaris >/dev/null 2>&1 || true
    docker create --name pl-k3d-polaris --network "$PLNET" --user "$uid" --read-only --tmpfs /tmp:size=64m \
      --memory "$lim_mem" --cpus "$lim_cpu" -p "127.0.0.1:$PL_HOST_PORT:8181" -p "127.0.0.1:$PL_MGMT_PORT:8182" \
      --env-file "$DATA/polaris.env" --env-file "$DATA/polaris-secrets.env" "$POLARIS_IMAGE" >/dev/null
    docker network connect "$K3DNET" pl-k3d-polaris
    docker start pl-k3d-polaris >/dev/null
  fi
  local i code=000
  for i in $(seq 1 60); do
    code="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PL_MGMT_PORT/q/health/ready" || true)"
    [ "$code" = 200 ] && break; sleep 2
  done
  [ "$code" = 200 ] || { docker logs --tail 40 pl-k3d-polaris >&2; die "Polaris pas prêt (/q/health/ready = $code)"; }
  local plip
  plip="$(ip_on pl-k3d-polaris "$K3DNET")"
  [[ "$plip" =~ ^[0-9.]+$ ]] || die "Polaris sans adresse sur $K3DNET"
  printf '%s\n' "$plip" > "$DATA/polaris-ip"
  coredns_hote "$plip"
  ok "Polaris $(docker logs pl-k3d-polaris 2>&1 | grep -aoE 'polaris-server [0-9][^ ]* on JVM \(powered by Quarkus [0-9.]+\) started in [0-9.]+s' | tail -1) http://$plip:8181 (k3d), 127.0.0.1:$PL_HOST_PORT (hôte) ; prêt (/q/health/ready) en $((i * 2)) s au plus"

  # 6. graal-api de la branche, en mode `register` (étape 2 : enregistrement d'ombre, Trino en JDBC).
  api_start register

  # 7. Trino 483 en mode rest : la ConfigMap du chart, le keystore du Trino de k3d, la clé JWT de graal-api.
  mkdir -p "$DATA/trino/tls" "$DATA/trino/secrets"
  ( umask 077
    k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.key}' | base64 -d > "$DATA/trino/tls/keystore.pem"
    k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.crt}' | base64 -d >> "$DATA/trino/tls/keystore.pem"
    env_get TRINO_JWT_KEY > "$DATA/trino/secrets/jwt.key"   # le texte tel quel, comme la clé du Secret montée par le chart
    { echo "TRINO_SHARED_SECRET=${PL_TRINO_SHARED}"; echo "TRINO_CATALOG_CREDENTIAL=trino-catalog:${PL_TRINO}"; } > "$DATA/trino.env" )
  [ -s "$DATA/trino/secrets/jwt.key" ] || die "TRINO_JWT_KEY absente de dev/.env (clé que graal-api signe pour Trino)"
  docker rm -f -v pl-k3d-trino >/dev/null 2>&1 || true
  docker run -d --name pl-k3d-trino --network "$K3DNET" --network-alias graal-trino --memory 2g --cpus 1 --user 1000:1000 \
    --read-only --tmpfs /tmp:exec --tmpfs /data/trino:uid=1000,gid=1000,mode=0750 --env-file "$DATA/trino.env" \
    -v "$DATA/trino/etc:/etc/trino:ro" -v "$DATA/trino/tls:/etc/trino-tls:ro" -v "$DATA/trino/secrets:/etc/trino-secrets:ro" \
    "$TRINO_IMAGE" >/dev/null
  for _ in $(seq 1 60); do docker exec pl-k3d-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3; done
  docker exec pl-k3d-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' \
    || { docker logs --tail 40 pl-k3d-trino >&2; die "Trino du POC pas démarré"; }
  ok "Trino $(docker exec pl-k3d-trino curl -s http://localhost:8080/v1/info | jq -r .nodeVersion.version) (rest sur Polaris, OAuth2 trino-catalog, identifiants vendus) — graal-trino:8443"
  ok "critères : dev/verrou.sh pile-a 60m -- uv run --project dev/seed python dev/k3d/polaris/poc-k3d.py --api http://localhost:$PORT"
}

down() {
  docker rm -f -v "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  docker network rm "$PLNET" >/dev/null 2>&1 || true
  GRAAL_API_LOCAL_PORT="$PORT" "$REPO_ROOT/dev/api-image.sh" --stop || true
  # Les lignes que la réconciliation inverse du critère 6 a pu écrire dans le JDBC de k3d (elles désignent le RGW du
  # POC), retirées graal-api ARRÊTÉ : en mode reverse, chaque passe les remettrait.
  k -n graal exec graal-postgres-cluster-0 -- psql -U postgres -d iceberg -Atc \
    "delete from iceberg_tables where table_namespace = 't_energie_demo' and table_name in ('preuve_polaris_run', 'vol_polaris_run', 'vol_polaris_register')" \
    | sed 's/^/JDBC de k3d : /' >&2 || warn "JDBC de k3d : lignes du POC non retirées"
  coredns_hote "" || warn "CoreDNS : entrée pl-k3d-polaris non retirée"
  hote_k3d restaure || warn "CoreDNS : ligne host.k3d.internal d'origine non remise ($DATA/coredns-hote-k3d.origine)"
  rm -f "$DATA/signing.pem" "$DATA/polaris-secrets.env" "$DATA/amorce-secrets.env" "$DATA/pg.env" "$DATA/trino.env" \
        "$DATA/trino/tls/keystore.pem" "$DATA/trino/secrets/jwt.key" "$DATA/mode-api"
  ok "POC Polaris retiré : conteneurs, base, réseau $PLNET, entrée CoreDNS (RGW du POC et $DATA/secrets.env intacts)"
}

case "${1:-}" in
  build) build ;;
  up) up ;;
  down) down ;;
  api) secrets; api_start "${2:?mode : register|rest|reverse}" ;;
  *) die "usage : $0 build|up|down|api register|rest|reverse" ;;
esac
