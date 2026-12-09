#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Lot E0 du chantier « edge événementiel » (ADR 0085) — go/no-go du broker RabbitMQ 4, rejouable de zéro.
#
#   dev/devices/edge-bench/bench.sh [all]   down → up → test → down (défaut) ; code 0 si tout est VERT
#   dev/devices/edge-bench/bench.sh up      monte le banc (repart de zéro)
#   dev/devices/edge-bench/bench.sh test    les contrôles 0–8 (environ 15 min, dont la coupure)
#   dev/devices/edge-bench/bench.sh down    supprime TOUT ce que le banc a créé, et seulement ça
#   option --garder (avec all) : ne démonte pas à la fin. E0_CUT_S : durée de la coupure (défaut 600).
#
#   réseau edge-e0-plat (10.77.40.0/24)                réseau edge-e0-site (10.77.30.0/24, --internal)
#   ┌───────────────────────────────────────┐          ┌──────────────────────────────────────────────┐
#   │ edge-e0-platform (pika) ──AMQP 5672─┐ │          │ k3d edge-e0-device (k3s, AUCUN port publié)  │
#   │ edge-e0-rabbitmq 10.77.40.10 ◄──────┘ │          │   pods python (paho-mqtt 2.1, MQTT 5, WSS)   │
#   │   broker.edge.graal.internal:443 WSS ◄┼── CONNECT ┼─ edge-e0-squid 10.77.30.20 / 10.77.40.20   │
#   │   │ auth_backend_http (POST)          │          │   (CONNECT broker.edge.graal.internal:443)   │
#   │ edge-e0-auth « graal-api »:80, stdlib │          └──────────────────────────────────────────────┘
#   └───────────────────────────────────────┘
#
# Le site n'a AUCUNE route vers l'extérieur : sa seule sortie est squid, qui n'autorise que
# CONNECT broker.edge.graal.internal:443. Rien de commun avec les clusters `graal`, `graal-rt` ni la pile A.
# Variables : E0_WORK (état et secrets générés, 0700, défaut ~/.cache/graal-edge-e0/work, supprimé par
# down). Aucun secret n'est écrit hors de E0_WORK ; aucun ne passe sur une ligne de commande.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../../lib/common.sh
. "$HERE/../../lib/common.sh"

RABBIT_IMAGE=docker.io/library/rabbitmq:4.3.6@sha256:3e5cc23235b0eb850f604e8ace10d9a9b6d05be3e36730e53522ee9ead707a9e
PY_BASE=docker.io/library/python:3.12-slim-bookworm@sha256:54c85f3c47607a77f32adec749d3c81d1348bf25833671f512b26a9b6d778cb3
SQUID_IMAGE=docker.io/ubuntu/squid:6.6-24.04_beta
K3S_IMAGE=rancher/k3s:v1.31.14-k3s1
AIRGAP_IMAGES=(docker.io/rancher/mirrored-pause:3.6 docker.io/rancher/mirrored-coredns-coredns:1.13.1)
PY_TAG="$(sha256sum "$HERE/py.Dockerfile" | cut -c1-12)"
PY_IMAGE="edge-e0/py:$PY_TAG"

CLUSTER=edge-e0-device
NODE="k3d-$CLUSTER-server-0"
NET_SITE=edge-e0-site; SUBNET_SITE=10.77.30.0/24
NET_PLAT=edge-e0-plat; SUBNET_PLAT=10.77.40.0/24
RABBIT=edge-e0-rabbitmq; RABBIT_IP=10.77.40.10; BROKER_HOST=broker.edge.graal.internal
AUTH=edge-e0-auth; AUTH_IP=10.77.40.11; AUTH_HOST=graal-api
PLATFORM=edge-e0-platform; PLATFORM_IP=10.77.40.12
SQUID=edge-e0-squid; SQUID_PLAT_IP=10.77.40.20; SQUID_SITE_IP=10.77.30.20
TENANT=t-e0bench
NS=graal-edge
DEVICES=(dev-a dev-b dev-w dev-c dev-p dev-x)
SWARM_N=20
E0_CUT_S="${E0_CUT_S:-600}"
E0_WORK="${E0_WORK:-${XDG_CACHE_HOME:-$HOME/.cache}/graal-edge-e0/work}"

K()  { docker exec "$NODE" kubectl "$@"; }      # kubectl SUR le device (jamais -i sans redirection)
Ki() { docker exec -i "$NODE" kubectl "$@"; }   # manifeste sur stdin
plat() { docker exec "$PLATFORM" python3 -I /code/plat.py "$@" 2>>"$E0_WORK/plat.err"; }
dev() { K -n "$NS" exec edge-tools -- python3 -I /code/device.py "$@" 2>>"$E0_WORK/device.err"; }
now_ms() { echo $(( $(date +%s%N) / 1000000 )); }   # %3N : ignoré par le `date` (uutils) du poste

ok() { printf '| %s | %s | VERT | %s |\n' "$1" "$2" "$3"; }
ko() { printf '| %s | %s | ROUGE | %s |\n' "$1" "$2" "$3"; ECHECS=$((ECHECS + 1)); }
ECHECS=0

all_devices() { local i; printf '%s\n' "${DEVICES[@]}"; for i in $(seq -w 1 "$SWARM_N"); do printf 'sw-%s\n' "$i"; done; }

# ------------------------------------------------------------------------------------------- down
cmd_down() {
  docker rm -f -v "$PLATFORM" "$AUTH" "$RABBIT" "$SQUID" >/dev/null 2>&1 || true
  if k3d cluster list -o json 2>/dev/null | jq -e --arg c "$CLUSTER" 'any(.[]; .name == $c)' >/dev/null; then
    k3d cluster delete "$CLUSTER" >/dev/null 2>&1
  fi
  docker network rm "$NET_SITE" "$NET_PLAT" >/dev/null 2>&1 || true
  rm -rf "$E0_WORK"
  log "banc démonté (cluster $CLUSTER, $RABBIT, $AUTH, $PLATFORM, $SQUID, réseaux, $E0_WORK)"
}

# --------------------------------------------------------------------------------------------- up
build_py() {
  docker image inspect "$PY_IMAGE" >/dev/null 2>&1 && return 0
  # Pas de `docker build` (verrou « lourd » du poste, file d'attente de plusieurs verify Maven) : un
  # pip install de quatre roues dans un conteneur jetable, puis `docker commit`. Mêmes versions que
  # py.Dockerfile (qui reste la recette de référence, et dont l'empreinte fait l'étiquette).
  local pins; pins="$(sed -n 's/^RUN pip install --no-cache-dir //p' "$HERE/py.Dockerfile")"
  [ -n "$pins" ] || die "py.Dockerfile : ligne pip install introuvable"
  docker rm -f edge-e0-py-build >/dev/null 2>&1 || true
  # shellcheck disable=SC2086  # liste de paquets épinglés, découpage voulu
  docker run --name edge-e0-py-build "$PY_BASE" pip install -q --no-cache-dir --root-user-action=ignore --disable-pip-version-check $pins >/dev/null
  docker commit --change 'USER 65532:65532' --change 'CMD ["python3"]' edge-e0-py-build "$PY_IMAGE" >/dev/null
  docker rm -f edge-e0-py-build >/dev/null
}

gen_secrets() {
  local d k="$E0_WORK/keys" t="$E0_WORK/pki/tls"
  mkdir -p "$k/priv" "$k/pub" "$t"
  # PKI du banc : CA jetable, certificat du broker au nom broker.edge.graal.internal (vérifié par le device).
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj '/CN=edge-e0 bench CA' \
    -keyout "$E0_WORK/pki/ca.key" -out "$t/ca.crt" 2>/dev/null
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$BROKER_HOST" \
    -keyout "$t/broker.key" -out "$E0_WORK/pki/broker.csr" 2>/dev/null
  printf 'subjectAltName=DNS:%s\nextendedKeyUsage=serverAuth\n' "$BROKER_HOST" > "$E0_WORK/pki/ext.cnf"
  openssl x509 -req -in "$E0_WORK/pki/broker.csr" -CA "$t/ca.crt" -CAkey "$E0_WORK/pki/ca.key" -CAcreateserial \
    -days 2 -extfile "$E0_WORK/pki/ext.cnf" -out "$t/broker.crt" 2>/dev/null
  # Lisibles par l'utilisateur rabbitmq (uid 999) du conteneur ; E0_WORK reste 0700 sur l'hôte.
  chmod 755 "$E0_WORK/pki" "$t"; chmod 644 "$t"/*
  # Clés P-256 : la plateforme (signe les commandes) et chaque device (jeton broker, événements).
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$k/platform.pem" 2>/dev/null
  openssl pkey -in "$k/platform.pem" -pubout -out "$k/platform.pub.pem" 2>/dev/null
  while read -r d; do
    openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$k/priv/$d.pem" 2>/dev/null
    openssl pkey -in "$k/priv/$d.pem" -pubout -out "$k/pub/$d.pub.pem" 2>/dev/null
  done < <(all_devices)
  # Registre du serveur d'auth (clés PUBLIQUES seulement), comme la table des devices de graal-api.
  while read -r d; do
    jq -n --arg d "$d" --arg t "$TENANT" --rawfile p "$k/pub/$d.pub.pem" '{($d): {tenant: $t, public_key_pem: $p}}'
  done < <(all_devices) | jq -s '{devices: add}' > "$E0_WORK/registry.json"
  openssl rand -hex 24 > "$E0_WORK/amqp.pw"
}

wait_rabbit() {
  local i
  for i in $(seq 1 90); do
    docker exec -u rabbitmq "$RABBIT" rabbitmq-diagnostics -q check_port_listener 443 >/dev/null 2>&1 && return 0
    sleep 2
  done
  docker logs --tail 40 "$RABBIT" >&2 || true
  die "RabbitMQ ne s'est pas mis à écouter sur 443"
}

pod_json() { # <nom> [<mode et arguments de device.py…>] ; sans argument : pod outil (sleep)
  local name=$1; shift
  jq -nc --arg n "$name" --arg ns "$NS" --arg img "$PY_IMAGE" --arg t "$TENANT" --arg bh "$BROKER_HOST" \
    --arg bip "$RABBIT_IP" --arg px "$SQUID_SITE_IP:3128" '$ARGS.positional as $a | {
    apiVersion: "v1", kind: "Pod", metadata: {name: $n, namespace: $ns, labels: {app: "edge-e0"}},
    spec: {restartPolicy: "Never", automountServiceAccountToken: false, enableServiceLinks: false,
      terminationGracePeriodSeconds: 5,
      securityContext: {runAsNonRoot: true, runAsUser: 65532, runAsGroup: 65532, fsGroup: 65532,
        seccompProfile: {type: "RuntimeDefault"}},
      containers: [{name: "d", image: $img, imagePullPolicy: "Never",
        command: (if ($a | length) == 0 then ["sleep", "infinity"] else ["python3", "-I", "/code/device.py"] + $a end),
        env: [{name: "EDGE_TENANT", value: $t}, {name: "EDGE_BROKER_HOST", value: $bh}, {name: "EDGE_BROKER_PORT", value: "443"},
              {name: "EDGE_BROKER_IP", value: $bip}, {name: "EDGE_WS_PATH", value: "/mqtt"}, {name: "EDGE_PROXY", value: $px},
              {name: "EDGE_CA", value: "/code/ca.crt"}, {name: "EDGE_KEYS", value: "/keys"},
              {name: "EDGE_PLATFORM_PUB", value: "/code/platform.pub.pem"},
              {name: "EDGE_DEVICE", value: "dev-a"}, {name: "EDGE_OTHER", value: "dev-b"}],
        securityContext: {allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: {drop: ["ALL"]}},
        resources: {requests: {cpu: "10m", memory: "32Mi"}, limits: {cpu: "500m", memory: "256Mi"}},
        volumeMounts: [{name: "code", mountPath: "/code", readOnly: true}, {name: "keys", mountPath: "/keys", readOnly: true}]}],
      volumes: [{name: "code", configMap: {name: "edge-code"}},
                {name: "keys", ("secret"): {("secretName"): "edge-keys", defaultMode: 288}}]}}' --args "$@"
}

cmd_up() {
  need docker k3d jq openssl sha256sum
  cmd_down
  mkdir -p "$E0_WORK"; chmod 700 "$E0_WORK"
  umask 077

  log "images (RabbitMQ 4.3.6, squid, k3s, python du banc $PY_IMAGE)"
  local img
  for img in "${AIRGAP_IMAGES[@]}" "$RABBIT_IMAGE" "$SQUID_IMAGE" "$K3S_IMAGE" "$PY_BASE"; do
    docker image inspect "$img" >/dev/null 2>&1 || docker pull -q "$img" >/dev/null
  done
  build_py
  mkdir -p "$E0_WORK/images"
  docker save -o "$E0_WORK/images/e0.tar" "${AIRGAP_IMAGES[@]}" "$PY_IMAGE"
  chmod 755 "$E0_WORK/images"; chmod 644 "$E0_WORK/images/e0.tar"

  log "secrets du banc (générés, dans $E0_WORK seulement)"
  gen_secrets

  log "réseaux : $NET_PLAT (plateforme), $NET_SITE (site, interne)"
  docker network create --label edge-e0 --subnet "$SUBNET_PLAT" "$NET_PLAT" >/dev/null
  docker network create --label edge-e0 --internal --subnet "$SUBNET_SITE" "$NET_SITE" >/dev/null

  log "serveur d'auth HTTP ($AUTH_HOST:80 = route interne de graal-api, bibliothèque standard, image python de base)"
  docker run -d --name "$AUTH" --label edge-e0 --network "$NET_PLAT" --ip "$AUTH_IP" --network-alias "$AUTH_HOST" \
    --user "$(id -u):$(id -g)" --read-only --cap-drop ALL --security-opt no-new-privileges \
    -v "$HERE/authsrv.py:/app/authsrv.py:ro" -v "$E0_WORK/registry.json:/etc/edge/devices.json:ro" \
    "$PY_BASE" python3 -I -u /app/authsrv.py /etc/edge/devices.json 80 >/dev/null

  log "RabbitMQ ($BROKER_HOST : AMQP 5672, WSS 443 /mqtt)"
  docker run -d --name "$RABBIT" --label edge-e0 --hostname "$RABBIT" --network "$NET_PLAT" --ip "$RABBIT_IP" \
    --network-alias "$BROKER_HOST" \
    -v "$HERE/rabbitmq.conf:/etc/rabbitmq/rabbitmq.conf:ro" -v "$HERE/enabled_plugins:/etc/rabbitmq/enabled_plugins:ro" \
    -v "$E0_WORK/pki/tls:/etc/rabbitmq/tls:ro" "$RABBIT_IMAGE" >/dev/null
  wait_rabbit
  docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q delete_user guest >/dev/null 2>&1 || true
  # Compte interne graal-api (§5 : jamais délégué). `add_user` sans mot de passe attend un TTY : on
  # importe des définitions par stdin, avec l'empreinte rabbit_password_hashing_sha256
  # (base64(sel 4 octets ‖ SHA-256(sel ‖ mot de passe))) — le mot de passe ne passe sur aucune ligne de commande.
  python3 -I -c 'import base64,hashlib,os,sys; p=open(sys.argv[1],"rb").read().strip(); s=os.urandom(4)
print(base64.b64encode(s+hashlib.sha256(s+p).digest()).decode(), end="")' "$E0_WORK/amqp.pw" > "$E0_WORK/amqp.hash"
  jq -n --rawfile h "$E0_WORK/amqp.hash" '{
      users: [{name: "graal-api", password_hash: $h, hashing_algorithm: "rabbit_password_hashing_sha256", tags: []}],
      permissions: [{user: "graal-api", vhost: "/", configure: "^graal\\.edge\\.",
                     write: "^(amq\\.topic|graal\\.edge\\..*)$", read: "^(amq\\.topic|graal\\.edge\\..*)$"}]}' \
    | docker exec -i -u rabbitmq "$RABBIT" rabbitmqctl import_definitions >/dev/null
  # ⚠️ `rabbitmqctl -q` + lecture de stdin ne rend JAMAIS la main (4.3.6, mesuré) ; l'import est asynchrone.
  local i
  for i in $(seq 1 30); do
    docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q list_users --formatter json | jq -e 'any(.[]; .user == "graal-api")' >/dev/null && break
    sleep 1
  done

  log "plateforme ($PLATFORM : pika, clé de signature des commandes, clés publiques des devices)"
  mkdir -p "$E0_WORK/plat"
  cp "$E0_WORK/amqp.pw" "$E0_WORK/keys/platform.pem" "$E0_WORK/plat/"
  cp -r "$E0_WORK/keys/pub" "$E0_WORK/plat/pubs"
  docker run -d --name "$PLATFORM" --label edge-e0 --network "$NET_PLAT" --ip "$PLATFORM_IP" \
    --user "$(id -u):$(id -g)" --read-only --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges \
    -v "$HERE:/code:ro" -v "$E0_WORK/plat:/plat:ro" \
    -e EDGE_TENANT="$TENANT" -e EDGE_AMQP_HOST="$BROKER_HOST" -e EDGE_AMQP_PASSWORD_FILE=/plat/amqp.pw \
    -e EDGE_PLATFORM_KEY=/plat/platform.pem -e EDGE_DEVICE_PUBS=/plat/pubs \
    "$PY_IMAGE" sleep infinity >/dev/null
  plat setup >/dev/null

  log "squid du site (CONNECT $BROKER_HOST:443 seulement)"
  docker run -d --name "$SQUID" --label edge-e0 --network "$NET_PLAT" --ip "$SQUID_PLAT_IP" \
    -v "$HERE/squid.conf:/etc/squid/squid.conf:ro" "$SQUID_IMAGE" >/dev/null
  docker network connect --ip "$SQUID_SITE_IP" "$NET_SITE" "$SQUID"

  log "device : k3d $CLUSTER sur le réseau interne"
  # Réseau interne = aucune passerelle ; k3s refuse de démarrer sans route par défaut. Les scripts
  # /bin/k3d-entrypoint-*.sh passent avant k3s : route par défaut SANS passerelle (on-link).
  printf '#!/bin/sh\nip route show default | grep -q . || ip route add default dev eth0\n' > "$E0_WORK/k3d-entrypoint-e0route.sh"
  chmod 755 "$E0_WORK/k3d-entrypoint-e0route.sh"
  k3d cluster create "$CLUSTER" --image "$K3S_IMAGE" --network "$NET_SITE" --no-lb --servers 1 --agents 0 \
    --volume "$E0_WORK/images:/var/lib/rancher/k3s/agent/images@server:0" \
    --volume "$E0_WORK/k3d-entrypoint-e0route.sh:/bin/k3d-entrypoint-e0route.sh@server:0" \
    --k3s-arg '--disable=traefik,metrics-server,local-storage,servicelb@server:0' \
    --kubeconfig-update-default=false --kubeconfig-switch-context=false --wait --timeout 180s >/dev/null
  local i
  for i in $(seq 1 60); do K get sa default -n default >/dev/null 2>&1 && break; sleep 2; done
  K wait --for=condition=Ready node --all --timeout=120s >/dev/null

  log "device : namespace $NS (PSA restricted), code, clés privées des devices, pod outil"
  Ki apply -f - >/dev/null <<EOF
apiVersion: v1
kind: Namespace
metadata:
  name: $NS
  labels:
    pod-security.kubernetes.io/enforce: restricted
    pod-security.kubernetes.io/enforce-version: latest
EOF
  local d args=()
  jq -n --arg ns "$NS" --rawfile dev "$HERE/device.py" --rawfile lib "$HERE/edgelib.py" \
       --rawfile ca "$E0_WORK/pki/tls/ca.crt" --rawfile pp "$E0_WORK/keys/platform.pub.pem" \
    '{apiVersion: "v1", kind: "ConfigMap", metadata: {name: "edge-code", namespace: $ns},
      data: {"device.py": $dev, "edgelib.py": $lib, "ca.crt": $ca, "platform.pub.pem": $pp}}' \
    | Ki apply -f - >/dev/null
  # Les clés privées ne passent ni par la ligne de commande ni par un fichier du dépôt : jq compose le Secret.
  while read -r d; do args+=(--rawfile "$d.pem" "$E0_WORK/keys/priv/$d.pem"); done < <(all_devices)
  jq -n "${args[@]}" --arg ns "$NS" \
    '{apiVersion: "v1", kind: "Secret", metadata: {name: "edge-keys", namespace: $ns}, stringData: ($ARGS.named | del(.ns))}' \
    | Ki apply -f - >/dev/null
  pod_json edge-tools | Ki apply -f - >/dev/null
  K -n "$NS" wait --for=condition=Ready pod/edge-tools --timeout=120s >/dev/null
  log "banc prêt"
}

# ------------------------------------------------------------------------------------- utilitaires
hold_start() { # <device> [<keep alive s> [<durée du jeton s>]]
  K -n "$NS" delete pod "edge-hold-$1" --ignore-not-found --wait=true >/dev/null
  pod_json "edge-hold-$1" hold "$1" | jq --arg ka "${2:-60}" --arg ttl "${3:-900}" \
      '.spec.containers[0].env += [{name: "EDGE_KEEPALIVE", value: $ka}, {name: "EDGE_TOKEN_TTL", value: $ttl}]' \
    | Ki apply -f - >/dev/null
  K -n "$NS" wait --for=condition=Ready "pod/edge-hold-$1" --timeout=60s >/dev/null
}
hold_logs() { K -n "$NS" logs "edge-hold-$1" 2>/dev/null | grep '^{' || true; }
wait_hold() { # <device> <filtre jq> <timeout s> : attend une ligne du pod hold qui satisfait le filtre
  local i l
  for i in $(seq 1 "$3"); do
    l="$(hold_logs "$1" | jq -c "select($2)" 2>/dev/null | head -1)"
    [ -n "$l" ] && { printf '%s\n' "$l"; return 0; }
    sleep 1
  done
  return 1
}
# Un consommateur AMQP lancé AVANT l'événement (détaché dans le conteneur plateforme) : son heure de
# réception est celle de la livraison, pas celle d'une lecture tardive.
waiter_start() { # <nom> <args de plat.py wait…>
  local n=$1; shift
  docker exec -d "$PLATFORM" sh -c 'n=$1; shift; exec python3 -I /code/plat.py wait "$@" > "/tmp/$n.json" 2>&1' sh "$n" "$@"
  local i
  for i in $(seq 1 60); do
    docker exec "$PLATFORM" grep -qE "READY|\"found\"" "/tmp/$n.json" 2>/dev/null && return 0
    sleep 0.5
  done
  die "consommateur AMQP $n pas prêt"
}
waiter_result() { # <nom> <timeout s>
  local i l
  for i in $(seq 1 "$2"); do
    l="$(docker exec "$PLATFORM" cat "/tmp/$1.json" 2>/dev/null | grep '^{' | tail -1 || true)"
    [ -n "$l" ] && { printf '%s\n' "$l"; return 0; }
    sleep 1
  done
  return 1
}
rabbit_sample() { # moyenne CPU %, mémoire (Mio) du conteneur sur 5 relevés
  local i
  for i in 1 2 3 4 5; do
    docker stats --no-stream --format '{{.CPUPerc}} {{.MemUsage}}' "$RABBIT"
    sleep 1
  done | awk '{gsub("%","",$1); c+=$1; m=$2; u=m; gsub("[0-9.]","",u); gsub("[A-Za-z]","",m); if (u=="GiB") m*=1024; s+=m}
              END {printf "CPU %.1f %% · mémoire %.0f Mio", c/NR, s/NR}'
}
squid_tunnels() { docker exec "$SQUID" cat /var/log/squid/access.log 2>/dev/null | grep -c "CONNECT $BROKER_HOST:443" || true; }
ms_between() { jq -rn --argjson a "$1" --argjson b "$2" '(($a - $b) | floor)'; }   # <ms> <ms>

# ------------------------------------------------------------------------------------------- test
cmd_test() {
  [ -f "$E0_WORK/registry.json" ] || die "banc absent : $0 up"
  : > "$E0_WORK/plat.err"; : > "$E0_WORK/device.err"
  echo
  echo "| # | Contrôle | Résultat | Preuve |"
  echo "|---|---|---|---|"
  local out x y

  # ---- 0. réseau du site
  local ports; ports="$(docker port "$NODE" 2>/dev/null || true)"
  out="$(dev probe)"
  if [ -z "$ports" ] && jq -e '(.direct | startswith("fermé")) and .connect_broker_443 == "200" and .connect_broker_5672 == "403" and .connect_internet == "403"' <<<"$out" >/dev/null; then
    ok 0 "Site isolé : aucun port publié, broker injoignable en direct, squid ne permet que CONNECT broker:443" \
      "$(jq -r '"direct \(.direct) ; CONNECT broker:443 → \(.connect_broker_443), broker:5672 → \(.connect_broker_5672), 1.1.1.1:443 → \(.connect_internet)"' <<<"$out")"
  else ko 0 "Site isolé" "ports=[$ports] $out"; fi

  # ---- 8a. broker au repos (avant toute connexion device)
  local rest; rest="$(rabbit_sample)"

  # ---- 1. connexion
  local c res="" bad=0 why
  for c in valid badsig expired toolong otherdev clientid anonymous unknown; do
    out="$(dev connect "$c" | tail -1)"
    x="$(jq -r '.connected' <<<"$out")"
    why="$(docker logs "$AUTH" 2>&1 | jq -r 'select(.route=="user") | .why' 2>/dev/null | tail -1)"
    [ "$c" = anonymous ] && why="—"
    res+="$c → $( [ "$x" = true ] && echo connecté || echo refusé) ($(jq -r '.reason' <<<"$out" | cut -c1-48) ; auth : $why) ; "
    if [ "$c" = valid ]; then [ "$x" = true ] || bad=1; else [ "$x" = false ] || bad=1; fi
  done
  local tunnels; tunnels="$(squid_tunnels)"
  if [ "$bad" -eq 0 ] && [ "$tunnels" -ge 1 ]; then ok 1 "MQTT 5 sur WSS via squid, TLS vérifié : jeton valide accepté, tous les autres refusés" "$res squid : $tunnels tunnel(s) CONNECT $BROKER_HOST:443"
  else ko 1 "Connexion et refus" "$res squid=$tunnels"; fi

  # ---- 2. ACL par sujet (+ une Will posée sur le sujet d'un autre device, puis coupure brutale)
  plat purge >/dev/null
  out="$(dev acl)"
  local will_b; will_b="$(plat count "graal.v1.$TENANT.dev-b.evt" 5 | jq -r '.count')"
  local will_deny; will_deny="$(docker logs "$AUTH" 2>&1 | jq -r --arg rk "graal.v1.$TENANT.dev-b.evt" 'select(.route=="topic" and .routing_key==$rk and .decision=="deny") | .permission' | sort | uniq -c | tr -s ' ' | tr '\n' ' ')"
  x="$(jq -rs 'map(select(.op != "subscribe propre cmd" and .op != "publish propre evt") | select(.outcome == "accordé")) | length' <<<"$out")"
  y="$(jq -rs 'map(select(.op == "subscribe propre cmd" or .op == "publish propre evt") | select(.outcome == "accordé")) | length' <<<"$out")"
  if [ "$x" = 0 ] && [ "$y" = 2 ] && [ "$will_b" = 0 ]; then
    ok 2 "ACL : seuls subscribe <t>/<d>/cmd et publish <t>/<d>/evt passent ; une Will sur le sujet d'un autre n'est pas publiée" \
      "$(jq -rs 'map("\(.op) → \(.outcome)") | join(" ; ")' <<<"$out") ; messages arrivés sur la clé de dev-b : $will_b ; refus topic du backend sur cette clé : ${will_deny:-aucun}"
  else ko 2 "ACL par sujet" "$(jq -rs 'map("\(.op) → \(.outcome)") | join(" ; ")' <<<"$out") ; will sur dev-b : $will_b"; fi

  # ---- 3. MQTT evt → file quorum ; AMQP cmd → device
  plat purge >/dev/null
  out="$(dev publish-evt dev-a 1)"
  local evt_id; evt_id="$(jq -r '.sent[0].id' <<<"$out")"
  y="$(plat wait dev-a run 20 || true)"
  local qtype; qtype="$(docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q list_queues name type --formatter json | jq -r '.[] | select(.name=="graal.edge.events") | .type')"
  hold_start dev-w
  wait_hold dev-w '.event=="suback"' 30 >/dev/null || true
  out="$(plat publish dev-w 1 86400000)"
  local cmd_id t_pub; cmd_id="$(jq -r '.ids[0]' <<<"$out")"; t_pub="$(jq -r '.t_pub[0] * 1000' <<<"$out")"
  x="$(wait_hold dev-w ".event==\"message\" and .id==\"$cmd_id\"" 20 || true)"
  if [ "$(jq -r '.id' <<<"$y" 2>/dev/null)" = "$evt_id" ] && [ "$qtype" = quorum ] && [ -n "$x" ] && [ "$(jq -r .sig <<<"$x")" = ok ]; then
    ok 3 "evt MQTT QoS1 → file quorum AMQP ; cmd AMQP → device" \
      "evt ${evt_id:0:8} reçu sur $(jq -r .routing_key <<<"$y") (file $qtype, signature device vérifiée) ; cmd ${cmd_id:0:8} livrée en $(ms_between "$(jq '.recv * 1000' <<<"$x")" "$t_pub") ms, QoS $(jq -r .qos <<<"$x"), signature plateforme vérifiée, MessageExpiryInterval=$(jq -c '.props.MessageExpiryInterval // "absent"' <<<"$x") (expiration AMQP 86400000 ms)"
  else ko 3 "evt → AMQP, cmd → device" "evt=[$y] file=$qtype cmd=[$x]"; fi

  # ---- 4a. Will sur kill -9 de l'agent (aucun DISCONNECT MQTT)
  waiter_start w4a dev-w presence 60 online=false
  local cid pid t_kill
  cid="$(docker exec "$NODE" crictl ps -q --name d --label io.kubernetes.pod.name=edge-hold-dev-w | head -1)"
  pid="$(docker exec "$NODE" crictl inspect -o go-template --template '{{.info.pid}}' "$cid")"
  t_kill="$(now_ms)"; docker exec "$NODE" kill -9 "$pid"
  x="$(waiter_result w4a 70 || true)"
  local closed; closed="$(docker logs --since "$(( t_kill / 1000 - 1 ))" "$RABBIT" 2>&1 | sed 's/\x1b\[[0-9;]*m//g' | grep -m1 'Web MQTT closing connection' | cut -c12-23 || true)"
  if [ "$(jq -r '.found' <<<"$x" 2>/dev/null)" = true ]; then
    ok 4a "Will sur kill -9 du processus de l'agent → presence online:false dans la file AMQP" \
      "délai kill → livraison AMQP : $(ms_between "$(jq '.recv * 1000' <<<"$x")" "$t_kill") ms (kill à $(date -u -d "@$(( t_kill / 1000 ))" +%T).$(printf '%03d' $(( t_kill % 1000 ))) UTC, « Web MQTT closing connection » à ${closed:-?}) ; will signée par le device (vérifiée)"
  else ko 4a "Will sur kill -9" "$x"; fi
  K -n "$NS" delete pod edge-hold-dev-w --ignore-not-found --wait=false >/dev/null

  # ---- 5. session persistante
  dev session-sub dev-p >/dev/null
  out="$(plat publish dev-p 3 86400000)"
  local ids; ids="$(jq -c '.ids' <<<"$out")"
  x="$(dev session-recv dev-p 20 3)"
  y="$(dev session-recv dev-p 6)"
  dev session-end dev-p >/dev/null
  if [ "$(jq -c '[.messages[].id]' <<<"$x")" = "$ids" ] && [ "$(jq -r '[.messages[] | select(.dup)] | length' <<<"$x")" = 0 ] \
     && [ "$(jq -r '.session_present' <<<"$x")" = true ] && [ "$(jq -r '.messages | length' <<<"$y")" = 0 ]; then
    ok 5 "Session persistante (clean_start=false, expiry 7 j) : 3 commandes hors ligne reçues dans l'ordre, une fois" \
      "session_present=true ; reçus $(jq -c '[.messages[] | .id[0:8]]' <<<"$x") = publiés $(jq -c 'map(.[0:8])' <<<"$ids") ; 0 dup ; 2e reconnexion : 0 message"
  else ko 5 "Session persistante" "publiés=$ids reçus=$x puis=$y"; fi

  # ---- 6. expiration
  dev session-sub dev-x >/dev/null
  local l1 s1 l2
  l1="$(plat publish dev-x 1 120000 | jq -r '.ids[0]')"
  s1="$(plat publish dev-x 1 3000 | jq -r '.ids[0]')"
  l2="$(plat publish dev-x 1 120000 | jq -r '.ids[0]')"
  sleep 10
  x="$(dev session-recv dev-x 10 2)"
  dev session-end dev-x >/dev/null
  local got mei
  got="$(jq -c '[.messages[].id]' <<<"$x")"
  mei="$(jq -c '[.messages[] | .props.MessageExpiryInterval // "absent"]' <<<"$x")"
  if [ "$got" = "$(jq -nc --arg a "$l1" --arg b "$l2" '[$a,$b]')" ]; then
    ok 6 "Expiration : commande AMQP expiration=3000 ms (entre deux à 120 s) non livrée après 10 s hors ligne" \
      "reçus $(jq -c 'map(.[0:8])' <<<"$got") ; ${s1:0:8} (3 s) jamais livrée ; MessageExpiryInterval vu par le device : $mei (publiées avec 120 s, lues 10 s plus tard)"
  else ko 6 "Expiration" "L1=$l1 S=$s1 L2=$l2 reçus=$x"; fi

  # ---- 8b. 20 devices simulés connectés (une seule pod, 20 clients, chacun sa clé et sa session)
  K -n "$NS" delete pod edge-swarm --ignore-not-found --wait=true >/dev/null
  pod_json edge-swarm swarm sw "$SWARM_N" 90 | jq '.spec.containers[0].resources.limits.cpu = "1"' | Ki apply -f - >/dev/null
  local i n_conn=0
  for i in $(seq 1 90); do
    K -n "$NS" logs edge-swarm 2>/dev/null | grep -q SWARM-READY && break; sleep 1
  done
  sleep 10
  local busy; busy="$(rabbit_sample)"
  # ⚠️ list_mqtt_connections / list_connections ne listent PAS les connexions web_mqtt (4.3.6, mesuré) :
  # le compte vient de `status` (Connection count).
  n_conn="$(docker exec -u rabbitmq "$RABBIT" rabbitmq-diagnostics -q status 2>/dev/null | sed -n 's/^Connection count: //p')"
  local nq; nq="$(docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q list_queues name --formatter json | jq '[.[] | select(.name | startswith("mqtt-subscription-graal-sw-"))] | length')"
  K -n "$NS" delete pod edge-swarm --ignore-not-found --wait=false >/dev/null
  if [ "${n_conn:-0}" -ge "$SWARM_N" ]; then
    ok 8 "Charge du broker (docker stats, moyenne de 5 relevés)" "au repos : $rest ; $n_conn connexions MQTT/WSS ($nq files de session QoS1) : $busy"
  else ko 8 "Charge avec $SWARM_N devices" "connexions=$n_conn ; repos : $rest ; charge : $busy ; $(K -n "$NS" logs edge-swarm 2>&1 | tail -3)"; fi

  # ---- 7. (+ 4b) coupure réseau du device, commandes en attente, livraison au retour
  hold_start dev-c
  # Témoin : keep alive 90 s (au-delà du délai d'inactivité WebSocket par défaut, ~60 s) et jeton de 60 s
  # (une connexion ouverte survit-elle à l'échéance de son jeton ?).
  hold_start dev-b 90 60
  wait_hold dev-c '.event=="suback"' 30 >/dev/null || true
  log "7 : 150 s de connexion inactive (keep alive 60 s, et 90 s pour le témoin dev-b) avant la coupure"
  sleep 150
  local idle_disc; idle_disc="$(hold_logs dev-c | jq -s '[.[] | select(.event=="disconnected")] | length')"
  local idle_b; idle_b="$(hold_logs dev-b | jq -s '[.[] | select(.event=="disconnected")] | length')"
  K -n "$NS" delete pod edge-hold-dev-b --ignore-not-found --wait=false >/dev/null
  if [ "$idle_disc" = 0 ] && [ "$idle_b" = 0 ]; then
    ok 7a "Connexion inactive tenue 150 s (WebSocket idle_timeout 180 s > keep alive) ; le jeton n'est vérifié qu'au CONNECT" "déconnexions : keep alive 60 s → $idle_disc ; keep alive 90 s avec un jeton de 60 s (échu depuis 90 s) → $idle_b"
  else ko 7a "Connexion inactive tenue 150 s" "déconnexions : keep alive 60 s → $idle_disc, keep alive 90 s → $idle_b (web_mqtt.ws_opts.idle_timeout ?)"; fi
  local ip; ip="$(K -n "$NS" get pod edge-hold-dev-c -o jsonpath='{.status.podIP}')"
  waiter_start w4b dev-c presence 300 online=false
  local t_cut t_restore
  t_cut="$(now_ms)"
  docker exec "$NODE" iptables -I FORWARD 1 -s "$ip" -j DROP
  docker exec "$NODE" iptables -I FORWARD 1 -d "$ip" -j DROP
  log "7 : coupure de $E0_CUT_S s du pod $ip (iptables FORWARD DROP sur le nœud) ; 3 commandes pendant la coupure"
  x="$(waiter_result w4b 300 || true)"
  local will_ms="absente"
  [ "$(jq -r '.found' <<<"$x" 2>/dev/null)" = true ] && will_ms="$(ms_between "$(jq '.recv * 1000' <<<"$x")" "$t_cut")"
  local cut_ids=() k
  for k in 1 2 3; do
    while [ $(( $(now_ms) - t_cut )) -lt $(( k * E0_CUT_S * 1000 / 4 )) ]; do sleep 2; done
    cut_ids+=("$(plat publish dev-c 1 86400000 | jq -r '.ids[0]')")
  done
  while [ $(( $(now_ms) - t_cut )) -lt $(( E0_CUT_S * 1000 )) ]; do sleep 2; done
  waiter_start w7on dev-c presence 180 online=true
  t_restore="$(now_ms)"
  docker exec "$NODE" iptables -D FORWARD -d "$ip" -j DROP
  docker exec "$NODE" iptables -D FORWARD -s "$ip" -j DROP
  y="$(wait_hold dev-c ".event==\"message\" and .id==\"${cut_ids[2]}\"" 180 || true)"
  local on; on="$(waiter_result w7on 30 || true)"
  local recvd; recvd="$(hold_logs dev-c | jq -sc '[.[] | select(.event=="message") | .id]')"
  local want; want="$(printf '%s\n' "${cut_ids[@]}" | jq -Rsc 'split("\n") | map(select(length > 0))')"
  local deliv_ms="—"
  [ -n "$y" ] && deliv_ms="$(ms_between "$(jq '.recv * 1000' <<<"$y")" "$t_restore")"
  if [ "$will_ms" != absente ]; then
    ok 4b "Will sur coupure réseau (paquets jetés, aucun FIN) → presence online:false" "délai coupure → livraison AMQP : $will_ms ms (keep alive 60 s)"
  else ko 4b "Will sur coupure réseau" "$x"; fi
  if [ "$recvd" = "$want" ] && [ "$(jq -r '.found' <<<"$on" 2>/dev/null)" = true ]; then
    ok 7 "Coupure de $E0_CUT_S s : commandes en attente livrées au retour, dans l'ordre, une fois" \
      "publiées à +$((E0_CUT_S / 4)), +$((E0_CUT_S / 2)), +$((3 * E0_CUT_S / 4)) s ; reçues $(jq -c 'map(.[0:8])' <<<"$recvd") ; dernière livrée $deliv_ms ms après le retour du lien ; presence online:true revue ; $(hold_logs dev-c | jq -rs '[.[] | select(.event=="connected")] | "\(length) CONNACK, session_present \(map(.session_present))"')"
  else ko 7 "Coupure de $E0_CUT_S s" "attendues=$want reçues=$recvd online=[$on]"; fi
  K -n "$NS" delete pod edge-hold-dev-c --ignore-not-found --wait=false >/dev/null

  # ---- ce que RabbitMQ demande au backend HTTP (le contrat réel de /internal/edge/broker/*)
  echo
  echo "Requêtes accordées par le backend HTTP (distinctes) :"
  docker logs "$AUTH" 2>&1 | jq -r 'select(.route != "start" and .decision == "allow") |
      [.route, (.resource // ""), (.permission // ""),
       ((.name // "") | sub("graal-[a-z0-9-]+?(?<q>qos[01])$"; "graal-<d>\(.q)")),
       ((.routing_key // "") | sub("\\.(dev|sw)-[a-z0-9-]+\\."; ".<d>."))] | join(" ")' \
    | sort | uniq -c | sed 's/^/  /'
  echo "Paramètres reçus par route : $(docker logs "$AUTH" 2>&1 | jq -sc 'map(select(.route != "start")) | group_by(.route) | map({(.[0].route): (map(keys) | add | unique - ["t","decision","why","route"])}) | add')"
  if [ -s "$E0_WORK/device.err" ] || [ -s "$E0_WORK/plat.err" ]; then
    warn "stderr non vide : $E0_WORK/device.err, $E0_WORK/plat.err"
  fi
}

# ------------------------------------------------------------------------------------------ main
GARDER=0; CMD=all
for a in "$@"; do
  case "$a" in
    --garder) GARDER=1 ;;
    up|test|down|all) CMD=$a ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) die "argument inconnu : $a" ;;
  esac
done

case "$CMD" in
  up) cmd_up ;;
  down) cmd_down ;;
  test) cmd_test; exit $((ECHECS > 0)) ;;
  all)
    [ "$GARDER" -eq 1 ] || trap cmd_down EXIT
    cmd_up
    cmd_test
    echo
    if [ "$ECHECS" -eq 0 ]; then log "E0 : tout est VERT"; else log "E0 : $ECHECS ligne(s) ROUGE(S)"; fi
    exit $((ECHECS > 0)) ;;
esac
