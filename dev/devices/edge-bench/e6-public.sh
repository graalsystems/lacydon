#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Preuve E6 par le CHEMIN PUBLIC : un site edge sur une machine HORS de notre réseau, qui ne joint la
# plateforme que par son DNS et son entrée publics (WSS 443). Complète e6.sh (poste, squid, VPN).
#
# Le « site » est un conteneur systemd isolé (son propre k3s) lancé par nerdctl sur l'hôte distant,
# dans un namespace containerd À PART (graal-edge-test) et borné en CPU et mémoire : si l'hôte porte
# déjà un k3s (celui d'un autre projet), on n'y touche pas — install.sh tourne DANS le conteneur.
#
# Usage : dev/devices/edge-bench/e6-public.sh up|install|test|cleanup|down|all     (bash)
# Variables : E6P_HOST (ssh, obligatoire : hôte jetable hors de notre réseau), E6_ORIGIN, E6_TENANT, E6_REFRESH_TOKEN_FILE
#   (session de la console : console-token.mjs), E6_CUT_S (coupure, défaut 60).
set -euo pipefail

HOST_SSH="${E6P_HOST:?E6P_HOST : hôte ssh du site (ex. root@hote-jetable)}"
ORIGIN="${E6_ORIGIN:-https://app.graal.systems}"
HOST="${ORIGIN#https://}"
TENANT="${E6_TENANT:-graal-admin}"
CUT_S="${E6_CUT_S:-60}"
W="${E6_WORK:-$HOME/.cache/graal-edge-e6p/work}"
V="application/vnd.graal.systems.v1"
NS=graal-edge-test VM=edge-public-vm VM_IMAGE=graal-edge-test/vm:ubuntu-24.04-systemd
# nerdctl sur le containerd de k3s, namespace à part, greffons CNI de k3s.
# Greffons CNI : k3s n'embarque pas « tuning », que nerdctl exige. Les greffons officiels sont posés dans un
# dossier DÉDIÉ et jetable (retiré par down), jamais dans ceux de k3s.
CNI_VERSION=v1.6.2
CNI_DIR=/opt/graal-edge-test/cni-bin
N="nerdctl --address /run/k3s/containerd/containerd.sock --namespace $NS --cni-path $CNI_DIR"
SITE_NAME="Site public E6 ($(date +%Y%m%d-%H%M))"
ECHECS=0

mkdir -p "$W"; chmod 700 "$W"
JOURNAL="$W/journal.md"
ts() { date '+%Y-%m-%dT%H:%M:%S%z'; }
log() { printf '[%s] %s\n' "$(ts)" "$*" | tee -a "$JOURNAL" >&2; }
die() { log "ÉCHEC : $*"; exit 1; }
ok() { printf '| %s | %s | %s | VERT | %s |\n' "$(ts)" "$1" "$2" "$3" | tee -a "$JOURNAL"; }
ko() { printf '| %s | %s | %s | ROUGE | %s |\n' "$(ts)" "$1" "$2" "$3" | tee -a "$JOURNAL"; ECHECS=$((ECHECS + 1)); }
st() { sed -n "s/^$1=//p" "$W/state" 2>/dev/null | tail -1; }
st_set() { touch "$W/state"; sed -i "/^$1=/d" "$W/state"; printf '%s=%s\n' "$1" "$2" >> "$W/state"; }
now() { date +%s; }

remote() { ssh -o BatchMode=yes -o ConnectTimeout=15 "$HOST_SSH" "$@"; }
# Un script sh exécuté DANS la VM (par stdin : aucune citation à travers ssh).
vm_sh() { remote "$N exec -i $VM sh -s" <<<"$1"; }
K() { vm_sh "k3s kubectl $*"; }
agent_logs() { K -n graal-edge logs deploy/graal-edge-agent --tail=-1 2>/dev/null || true; }

# --------------------------------------------------------------------------- plateforme (API)
JETON="" JETON_T=0
token() {
  if [ -z "$JETON" ] || [ $(( $(now) - JETON_T )) -gt 120 ]; then
    [ -n "${E6_REFRESH_TOKEN_FILE:-}" ] || die "E6_REFRESH_TOKEN_FILE requis (console-token.mjs)"
    local realm r
    realm="$(curl -s --max-time 15 -H "Accept: $V.tenant+json" "$ORIGIN/api/v1/tenants/$TENANT?attribute=realm" | jq -r '.realm // empty')"
    r="$(curl -s --max-time 20 "https://identity.${HOST#app.}/realms/$realm/protocol/openid-connect/token" -d grant_type=refresh_token \
      -d client_id=graal-ui --data-urlencode "refresh_token@$E6_REFRESH_TOKEN_FILE")"
    JETON="$(jq -r '.access_token // empty' <<<"$r")"
    [ -n "$JETON" ] || die "session refusée (refresh token expiré ? relancer console-token.mjs)"
    (umask 077; jq -r '.refresh_token' <<<"$r" > "$E6_REFRESH_TOKEN_FILE")
    JETON_T=$(now)
  fi
}
call() {
  token
  local args=(-sS --max-time 60 -o "$W/body" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $JETON" -H "X-Tenant: $TENANT" -H "Accept: $3")
  [ -z "${4:-}" ] || args+=(-H "Content-Type: ${5:-$3}" --data-binary "$4")
  curl "${args[@]}" "$ORIGIN/api/v1$2" 2>/dev/null || printf '000'
}
body() { cat "$W/body" 2>/dev/null; }
err() { jq -r '(.code // "") + " " + ((.message // "") | .[0:160])' "$W/body" 2>/dev/null | head -c 220; }
items() { jq -c 'if type == "array" then . else (.content // []) end'; }
run_get() { call GET "/jobs/$1/runs/$2" "$V.jobrun+json" >/dev/null; body; }
device_get() { call GET "/devices/$1" "$V.device+json" >/dev/null; body; }
wait_run() {
  local t0 r=""; t0=$(now)
  while [ $(( $(now) - t0 )) -lt "$4" ]; do
    r="$(run_get "$1" "$2")"
    if jq -e "$3" <<<"$r" >/dev/null 2>&1; then printf '%s\n' "$r"; return 0; fi
    sleep 3
  done
  printf '%s\n' "$r"; return 1
}
wait_online() {
  local t0; t0=$(now)
  while [ $(( $(now) - t0 )) -lt "$3" ]; do [ "$(device_get "$1" | jq -r '.online')" = "$2" ] && return 0; sleep 2; done
  return 1
}

# --------------------------------------------------------------------------- étapes
cmd_up() {
  log "hôte $HOST_SSH : $(remote 'hostname; getent ahostsv4 '"$HOST"' | head -1' | tr '\n' ' ')"
  # nerdctl range la configuration réseau de chaque namespace sous /etc/cni/net.d/<namespace>/ et pose un
  # verrou .nerdctl.lock : on note ce qui existait, pour ne retirer au démontage QUE ce que ce banc a créé.
  [ -n "$(st CNI_BEFORE)" ] || st_set CNI_BEFORE "$(remote 'ls -A /etc/cni/net.d 2>/dev/null | tr "\n" " "')."
  remote "test -x $CNI_DIR/tuning" || remote "set -e; mkdir -p $CNI_DIR; cd /opt/graal-edge-test; \
    u=https://github.com/containernetworking/plugins/releases/download/$CNI_VERSION/cni-plugins-linux-amd64-$CNI_VERSION.tgz; \
    curl -fsSL -o cni.tgz \$u; curl -fsSL -o cni.tgz.sha256 \$u.sha256; \
    echo \"\$(cut -d' ' -f1 cni.tgz.sha256)  cni.tgz\" | sha256sum -c - >/dev/null; tar -xzf cni.tgz -C $CNI_DIR; rm -f cni.tgz cni.tgz.sha256" \
    || die "greffons CNI $CNI_VERSION"
  if ! remote "$N image inspect $VM_IMAGE >/dev/null 2>&1"; then
    log "image de la VM : ubuntu 24.04 + systemd (conteneur jetable puis commit, namespace $NS)"
    remote "$N rm -f edge-public-build >/dev/null 2>&1; $N run --name edge-public-build docker.io/library/ubuntu:24.04 sh -c 'apt-get update -q >/dev/null && DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends systemd systemd-sysv dbus curl ca-certificates sudo iptables kmod iproute2 openssl >/dev/null && rm -rf /var/lib/apt/lists/* && rm -f /etc/machine-id && touch /etc/machine-id' && $N commit --change 'CMD [\"/sbin/init\"]' edge-public-build $VM_IMAGE >/dev/null && $N rm -f edge-public-build >/dev/null" \
      || die "préparation de l'image de la VM"
  fi
  remote "$N inspect $VM >/dev/null 2>&1 || $N run -d --name $VM --hostname site-public-e6 --stop-signal SIGRTMIN+3 --privileged --cgroupns private \
    --cpus 3 --memory 6g --tmpfs /run --tmpfs /run/lock -v graal-edge-test-rancher:/var/lib/rancher -v graal-edge-test-kubelet:/var/lib/kubelet $VM_IMAGE >/dev/null"
  local i
  for i in $(seq 1 60); do case "$(vm_sh 'systemctl is-system-running' 2>/dev/null || true)" in running|degraded) break ;; esac; sleep 2; done
  local direct; direct="$(vm_sh "getent ahostsv4 $HOST | head -1 | cut -d' ' -f1; curl -s -o /dev/null -w '%{http_code}' --max-time 10 $ORIGIN/api/v1/edge/install.sh" | tr '\n' ' ')"
  log "VM prête ; depuis la VM : $HOST → $direct"
}

cmd_install() {
  local code cmd
  call POST /projects "$V.project+json" "$(jq -nc --arg n "edge-e6p-$(date +%Y%m%d-%H%M)" '{name: $n, description: "dev/devices/edge-bench/e6-public.sh — projet jetable"}')" >/dev/null
  st_set PROJECT "$(body | jq -r '.id // empty')"
  [ -n "$(st PROJECT)" ] || die "projet jetable : $(err)"
  code="$(call POST /enrollments "$V.enrollment+json" "$(jq -nc --arg n "$SITE_NAME" '{description: "preuve E6 publique", metadata: {name: $n, location: "hors réseau (DNS et entrée publics)", country: "DE"}}')")"
  cmd="$(body | jq -r '.install_command // empty')"; st_set ENROLLMENT "$(body | jq -r '.id // empty')"
  [[ "$code" =~ ^20[01]$ ]] && [ -n "$cmd" ] || die "POST /enrollments → $code $(err)"
  log "enrôlement créé (code non journalisé) ; commande collée telle quelle, SANS proxy : sortie Internet réelle"
  local t0; t0=$(now)
  vm_sh "$cmd" > "$W/install.log" 2>&1 || { tail -20 "$W/install.log" | sed 's/[A-HJ-NP-Z2-9]\{4\}-[A-HJ-NP-Z2-9]\{4\}/****-****/g' >&2; die "install.sh a échoué"; }
  local dev="" i
  for i in $(seq 1 120); do
    call GET /devices "$V.device+json" >/dev/null
    dev="$(body | items | jq -c --arg n "$SITE_NAME" '[.[] | select(.name == $n and .online == true)] | last // empty')"
    [ -n "$dev" ] && break; sleep 2
  done
  st_set DEVICE "$(jq -r '.id // empty' <<<"${dev:-null}" 2>/dev/null)"
  local mqtt; mqtt="$(K -n graal-edge get configmap -o yaml 2>/dev/null | grep -oE 'wss://[^"[:space:]]+' | head -1)"
  if [ -n "$(st DEVICE)" ]; then
    ok 1 "Installation par l'entrée PUBLIQUE, site en ligne" "install.sh + mise en ligne en $(( $(now) - t0 )) s ; device $(st DEVICE | cut -c1-8) ; broker $mqtt ; $(vm_sh 'k3s --version | head -1')"
  else ko 1 "Installation par l'entrée publique" "device absent ; agent : $(agent_logs | tail -3 | cut -c1-300)"; fi
}

job_create() { call POST "/projects/$(st PROJECT)/jobs" "$V.job+json" "$1" >/dev/null; body | jq -r '.id // empty'; }

cmd_test() {
  local D; D="$(st DEVICE)"; [ -n "$D" ] || die "pas de device (lancer install)"
  local J R RQ r t0 dt line code
  J="$(job_create '{"name":"edge-e6p-python","description":"dev/devices/edge-bench/e6-public.sh","timeout_seconds":900,"max_retries":0,
        "parameters":["-n","1","-r","1","import platform, socket; print(\"graal-edge-e6p python\", platform.python_version(), \"hote\", socket.gethostname()); print(\"GRAAL_RUN_RESULTS {\\\"ok\\\": 1}\")"],
        "options":{"type":"python","module":"timeit","instance_type":"Standard_Development_D0_v1"}}')"
  st_set J "$J"
  # ---- 2. run python par le broker public
  t0=$(now); code="$(call POST "/jobs/$J/runs" "$V.jobrun+json" "$(jq -nc --arg d "$D" '{name: "edge-e6p", device_id: $d}')")"; R="$(body | jq -r '.id // empty')"
  r="$(wait_run "$J" "$R" '.status == "complete" or .status == "failed"' 900 || true)"; dt=$(( $(now) - t0 ))
  call GET "/jobs/$J/runs/$R/logs" "$V.log+json" >/dev/null
  line="$(jq -r '[.[]?.message // empty] | map(select(test("graal-edge-e6p python"))) | first // empty' "$W/body" 2>/dev/null)"
  if [ "$(jq -r .status <<<"$r")" = complete ] && [ -n "$line" ]; then
    ok 2 "Run python livré par le broker public : complete, logs relus" "POST → $code ; complete en $dt s, delivery $(jq -c '.delivery | {state}' <<<"$r") ; log « ${line:0:90} »"
  else ko 2 "Run python" "POST → $code $(err) ; run=$(jq -c '{status, delivery}' <<<"$r" 2>/dev/null) log=[$line]"; fi

  # ---- 3. coupure : le 443 sortant du site refusé (VM et pods), un run lancé pendant, livré au retour
  log "COUPURE de $CUT_S s : 443 sortant jeté dans la VM (table raw : conteneur et pods)"
  # Table `raw` : k3s (kube-router, flannel) ne la gère pas. En `filter`, il réinsère ses ACCEPT du réseau des
  # pods en tête de FORWARD : le 2026-10-28, l'agent est resté en ligne 240 s et a reçu un run « pendant » une
  # coupure posée en filter, alors que le curl du conteneur échouait. La coupure est donc PROUVÉE depuis le
  # POD de l'agent, pas seulement depuis le conteneur.
  # `! -d 10.42.0.0/15` : en `raw`, le port est lu AVANT la traduction d'adresse ; sans cette exclusion, la
  # coupure jetait aussi pod → apiserver local (10.43.0.1:443) — l'agent perdait son k3s, et le 2026-10-30
  # l'exec de la sonde ne rendait plus la main (passe figée 20 min). On ne coupe que la sortie du site.
  # L'exec vers le pod est borné (`timeout` dans la VM) : la passe ne peut plus se figer.
  local cut; cut="$(vm_sh "iptables -t raw -I PREROUTING -p tcp ! -d 10.42.0.0/15 --dport 443 -j DROP && iptables -t raw -I OUTPUT -p tcp --dport 443 -j DROP \
    && iptables -t raw -S | grep -c 'dport 443 -j DROP'; curl -s -o /dev/null -w '%{http_code}' --max-time 5 $ORIGIN/ || echo ' conteneur-coupé'" 2>&1 | tr '\n' ' ')"
  cut="$cut $(vm_sh "timeout 30 k3s kubectl -n graal-edge exec --request-timeout=25s deploy/graal-edge-agent -- python3 -c \"import socket
try:
    socket.create_connection(('$HOST', 443), 5); print('pod-joint')
except OSError:
    print('pod-coupé')\"" 2>&1 | tail -1)"
  log "coupure posée : $cut"
  case "$cut" in *conteneur-coupé*pod-coupé*) ;; *) ko 3 "Coupure" "règle sans effet : $cut" ;; esac
  local cut_t0 off=""; cut_t0=$(now)
  wait_online "$D" false 240 && off=$(( $(now) - cut_t0 ))
  code="$(call POST "/jobs/$J/runs" "$V.jobrun+json" "$(jq -nc --arg d "$D" '{name: "edge-e6p-coupure", device_id: $d}')")"; RQ="$(body | jq -r '.id // empty')"
  sleep 20
  local during; during="$(run_get "$J" "$RQ" | jq -c '{status, delivery: .delivery.state}')"
  local left=$(( CUT_S - ($(now) - cut_t0) )); [ "$left" -le 0 ] || sleep "$left"
  vm_sh 'iptables -t raw -D PREROUTING -p tcp ! -d 10.42.0.0/15 --dport 443 -j DROP; iptables -t raw -D OUTPUT -p tcp --dport 443 -j DROP' \
    || log "ATTENTION : retrait des règles de coupure en échec"
  log "agent pendant la coupure : $(agent_logs | tail -4 | cut -c1-200 | tr '\n' ' ')"
  local back_t0 on=""; back_t0=$(now)
  wait_online "$D" true 300 && on=$(( $(now) - back_t0 ))
  r="$(wait_run "$J" "$RQ" '.status == "complete" or .status == "failed"' 900 || true)"; dt=$(( $(now) - back_t0 ))
  if [ -n "$off" ] && [ "$(jq -r .status <<<"$during")" = pending ] && [ -n "$on" ] && [ "$(jq -r .status <<<"$r")" = complete ]; then
    ok 3 "Coupure : run lancé pendant, gardé en file, livré au retour" "hors ligne $off s après la coupure (Will) ; pendant : $during ; retour → en ligne en $on s, complete en $dt s"
  else ko 3 "Coupure" "off=[$off] pendant=$during on=[$on] après=$(jq -c '{status, delivery}' <<<"$r" 2>/dev/null)"; fi

  # ---- 4. révocation : connexion coupée, reconnexion refusée
  local rev_t0 rc lost="" refused="" since after; rev_t0=$(now)
  rc="$(call DELETE "/devices/$D" "$V.device+json")"; since="$(date -u -d "@$rev_t0" +%Y-%m-%dT%H:%M:%S)"
  while [ $(( $(now) - rev_t0 )) -lt 180 ]; do
    after="$(agent_logs | awk -v t="$since" -F'"ts": "' 'NF > 1 && substr($2, 1, 19) >= t')"
    [ -z "$lost" ] && grep -q 'lien MQTT perdu' <<<"$after" && lost=$(( $(now) - rev_t0 ))
    [ -n "$lost" ] && grep -q 'connexion refusée par le broker' <<<"$after" && { refused=$(( $(now) - rev_t0 )); break; }
    sleep 3
  done
  if [[ "$rc" =~ ^20[024]$ ]] && [ -n "$lost" ] && [ -n "$refused" ]; then
    ok 4 "Révocation : connexion coupée, reconnexion refusée" "DELETE → $rc ; lien perdu $lost s après, reconnexion refusée à $refused s"
  else ko 4 "Révocation" "DELETE → $rc ; perdu=[$lost] refusée=[$refused]"; fi
  log "agent : $(agent_logs | grep -c '"level": *"ERROR"' || true) ligne(s) ERROR (les refus après révocation y comptent)"
  cleanup_platform
  log "E6 publique : $ECHECS contrôle(s) rouge(s)"
  [ "$ECHECS" -eq 0 ]
}

cleanup_platform() {
  [ -n "$(st J)" ] && log "suppression du job $(st J | cut -c1-8) → $(call DELETE "/jobs/$(st J)" "$V.job+json")"
  [ -n "$(st DEVICE)" ] && log "suppression du device $(st DEVICE | cut -c1-8) → $(call DELETE "/devices/$(st DEVICE)" "$V.device+json") (404 = déjà révoqué)"
  [ -n "$(st ENROLLMENT)" ] && log "suppression de l'enrôlement → $(call DELETE "/enrollments/$(st ENROLLMENT)" "$V.enrollment+json") (404 = consommé)"
  [ -n "$(st PROJECT)" ] && log "suppression du projet $(st PROJECT | cut -c1-8) → $(call DELETE "/projects/$(st PROJECT)" "$V.project+json")"
  return 0
}

cmd_down() {
  # Arrêt d'abord : un `rm -f` pendant l'arrêt de systemd tue le conteneur sans le retirer (mesuré le 2026-10-28).
  remote "$N stop -t 30 $VM >/dev/null 2>&1; for i in 1 2 3 4 5; do $N rm -f $VM >/dev/null 2>&1; $N inspect $VM >/dev/null 2>&1 || break; sleep 3; done; $N volume rm graal-edge-test-rancher graal-edge-test-kubelet >/dev/null 2>&1; $N image rm $VM_IMAGE docker.io/library/ubuntu:24.04 >/dev/null 2>&1; nerdctl --address /run/k3s/containerd/containerd.sock namespace remove $NS >/dev/null 2>&1; true"
  local before e; before="$(st CNI_BEFORE)"
  for e in "$NS" default; do
    case " $before " in *" $e "*) ;; *) remote "rm -r /etc/cni/net.d/$e 2>/dev/null; true" ;; esac
  done
  case " $before " in *" .nerdctl.lock "*) ;; *) remote 'rm -f /etc/cni/net.d/.nerdctl.lock' ;; esac
  case " $before " in *" nerdctl-bridge.conflist "*) ;; *) remote 'rm -f /etc/cni/net.d/nerdctl-bridge.conflist' ;; esac
  remote 'ip link del nerdctl0 2>/dev/null; rm -r /opt/graal-edge-test 2>/dev/null; true'
  log "site démonté sur $HOST_SSH (conteneur, volumes, images, namespace $NS) : $(remote "nerdctl --address /run/k3s/containerd/containerd.sock namespace ls 2>/dev/null | grep -c $NS || true") namespace restant"
}

case "${1:-}" in
  up) cmd_up ;;
  install) cmd_install ;;
  test) cmd_test ;;
  cleanup) cleanup_platform ;;
  down) cmd_down ;;
  all)
    printf '\n# Preuve E6 publique — %s\n\n| Heure | # | Contrôle | Résultat | Preuve |\n|---|---|---|---|---|\n' "$(ts)" >> "$JOURNAL"
    trap 'cleanup_platform; cmd_down' EXIT
    cmd_up; cmd_install; cmd_test ;;
  *) echo "usage : $0 up|install|test|cleanup|down|all" >&2; exit 2 ;;
esac
