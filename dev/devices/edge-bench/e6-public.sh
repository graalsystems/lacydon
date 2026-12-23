#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# E6 proof through the PUBLIC PATH: an edge site on a machine OUTSIDE our network, which only reaches the
# platform through its public DNS and entry point (WSS 443). Complements e6.sh (workstation, squid, VPN).
#
# The "site" is an isolated systemd container (its own k3s) started by nerdctl on the remote host,
# in a SEPARATE containerd namespace (graal-edge-test) and bounded in CPU and memory: if the host already
# carries a k3s (that of another project), we do not touch it: install.sh runs INSIDE the container.
#
# Usage: dev/devices/edge-bench/e6-public.sh up|install|test|cleanup|down|all     (bash)
# Variables: E6P_HOST (ssh, mandatory: disposable host outside our network), E6_ORIGIN, E6_TENANT, E6_REFRESH_TOKEN_FILE
#   (console session: console-token.mjs), E6_CUT_S (outage, default 60).
set -euo pipefail

HOST_SSH="${E6P_HOST:?E6P_HOST: ssh host of the site (e.g. root@disposable-host)}"
ORIGIN="${E6_ORIGIN:-https://app.graal.systems}"
HOST="${ORIGIN#https://}"
TENANT="${E6_TENANT:-graal-admin}"
CUT_S="${E6_CUT_S:-60}"
W="${E6_WORK:-$HOME/.cache/graal-edge-e6p/work}"
V="application/vnd.graal.systems.v1"
NS=graal-edge-test VM=edge-public-vm VM_IMAGE=graal-edge-test/vm:ubuntu-24.04-systemd
# nerdctl on k3s's containerd, separate namespace, k3s's CNI plugins.
# CNI plugins: k3s does not ship "tuning", which nerdctl requires. The official plugins are placed in a
# DEDICATED, disposable folder (removed by down), never in those of k3s.
CNI_VERSION=v1.6.2
CNI_DIR=/opt/graal-edge-test/cni-bin
N="nerdctl --address /run/k3s/containerd/containerd.sock --namespace $NS --cni-path $CNI_DIR"
SITE_NAME="Site public E6 ($(date +%Y%m%d-%H%M))"
FAILURES=0

mkdir -p "$W"; chmod 700 "$W"
JOURNAL="$W/journal.md"
ts() { date '+%Y-%m-%dT%H:%M:%S%z'; }
log() { printf '[%s] %s\n' "$(ts)" "$*" | tee -a "$JOURNAL" >&2; }
die() { log "FAILED: $*"; exit 1; }
ok() { printf '| %s | %s | %s | GREEN | %s |\n' "$(ts)" "$1" "$2" "$3" | tee -a "$JOURNAL"; }
ko() { printf '| %s | %s | %s | RED | %s |\n' "$(ts)" "$1" "$2" "$3" | tee -a "$JOURNAL"; FAILURES=$((FAILURES + 1)); }
st() { sed -n "s/^$1=//p" "$W/state" 2>/dev/null | tail -1; }
st_set() { touch "$W/state"; sed -i "/^$1=/d" "$W/state"; printf '%s=%s\n' "$1" "$2" >> "$W/state"; }
now() { date +%s; }

remote() { ssh -o BatchMode=yes -o ConnectTimeout=15 "$HOST_SSH" "$@"; }
# An sh script run INSIDE the VM (through stdin: no quoting across ssh).
vm_sh() { remote "$N exec -i $VM sh -s" <<<"$1"; }
K() { vm_sh "k3s kubectl $*"; }
agent_logs() { K -n graal-edge logs deploy/graal-edge-agent --tail=-1 2>/dev/null || true; }

# --------------------------------------------------------------------------- platform (API)
TOKEN="" TOKEN_T=0
token() {
  if [ -z "$TOKEN" ] || [ $(( $(now) - TOKEN_T )) -gt 120 ]; then
    [ -n "${E6_REFRESH_TOKEN_FILE:-}" ] || die "E6_REFRESH_TOKEN_FILE required (console-token.mjs)"
    local realm r
    realm="$(curl -s --max-time 15 -H "Accept: $V.tenant+json" "$ORIGIN/api/v1/tenants/$TENANT?attribute=realm" | jq -r '.realm // empty')"
    r="$(curl -s --max-time 20 "https://identity.${HOST#app.}/realms/$realm/protocol/openid-connect/token" -d grant_type=refresh_token \
      -d client_id=graal-ui --data-urlencode "refresh_token@$E6_REFRESH_TOKEN_FILE")"
    TOKEN="$(jq -r '.access_token // empty' <<<"$r")"
    [ -n "$TOKEN" ] || die "session refused (refresh token expired? rerun console-token.mjs)"
    (umask 077; jq -r '.refresh_token' <<<"$r" > "$E6_REFRESH_TOKEN_FILE")
    TOKEN_T=$(now)
  fi
}
call() {
  token
  local args=(-sS --max-time 60 -o "$W/body" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" -H "Accept: $3")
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

# --------------------------------------------------------------------------- steps
cmd_up() {
  log "host $HOST_SSH: $(remote 'hostname; getent ahostsv4 '"$HOST"' | head -1' | tr '\n' ' ')"
  # nerdctl stores the network configuration of each namespace under /etc/cni/net.d/<namespace>/ and sets a
  # .nerdctl.lock lock: we note what existed, so that the teardown removes ONLY what this bench created.
  [ -n "$(st CNI_BEFORE)" ] || st_set CNI_BEFORE "$(remote 'ls -A /etc/cni/net.d 2>/dev/null | tr "\n" " "')."
  remote "test -x $CNI_DIR/tuning" || remote "set -e; mkdir -p $CNI_DIR; cd /opt/graal-edge-test; \
    u=https://github.com/containernetworking/plugins/releases/download/$CNI_VERSION/cni-plugins-linux-amd64-$CNI_VERSION.tgz; \
    curl -fsSL -o cni.tgz \$u; curl -fsSL -o cni.tgz.sha256 \$u.sha256; \
    echo \"\$(cut -d' ' -f1 cni.tgz.sha256)  cni.tgz\" | sha256sum -c - >/dev/null; tar -xzf cni.tgz -C $CNI_DIR; rm -f cni.tgz cni.tgz.sha256" \
    || die "plugins CNI $CNI_VERSION"
  if ! remote "$N image inspect $VM_IMAGE >/dev/null 2>&1"; then
    log "VM image: ubuntu 24.04 + systemd (disposable container then commit, namespace $NS)"
    remote "$N rm -f edge-public-build >/dev/null 2>&1; $N run --name edge-public-build docker.io/library/ubuntu:24.04 sh -c 'apt-get update -q >/dev/null && DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends systemd systemd-sysv dbus curl ca-certificates sudo iptables kmod iproute2 openssl >/dev/null && rm -rf /var/lib/apt/lists/* && rm -f /etc/machine-id && touch /etc/machine-id' && $N commit --change 'CMD [\"/sbin/init\"]' edge-public-build $VM_IMAGE >/dev/null && $N rm -f edge-public-build >/dev/null" \
      || die "preparation of the VM image"
  fi
  remote "$N inspect $VM >/dev/null 2>&1 || $N run -d --name $VM --hostname site-public-e6 --stop-signal SIGRTMIN+3 --privileged --cgroupns private \
    --cpus 3 --memory 6g --tmpfs /run --tmpfs /run/lock -v graal-edge-test-rancher:/var/lib/rancher -v graal-edge-test-kubelet:/var/lib/kubelet $VM_IMAGE >/dev/null"
  local i
  for i in $(seq 1 60); do case "$(vm_sh 'systemctl is-system-running' 2>/dev/null || true)" in running|degraded) break ;; esac; sleep 2; done
  local direct; direct="$(vm_sh "getent ahostsv4 $HOST | head -1 | cut -d' ' -f1; curl -s -o /dev/null -w '%{http_code}' --max-time 10 $ORIGIN/api/v1/edge/install.sh" | tr '\n' ' ')"
  log "VM ready; from the VM: $HOST → $direct"
}

cmd_install() {
  local code cmd
  call POST /projects "$V.project+json" "$(jq -nc --arg n "edge-e6p-$(date +%Y%m%d-%H%M)" '{name: $n, description: "dev/devices/edge-bench/e6-public.sh — throwaway project"}')" >/dev/null
  st_set PROJECT "$(body | jq -r '.id // empty')"
  [ -n "$(st PROJECT)" ] || die "throwaway project: $(err)"
  code="$(call POST /enrollments "$V.enrollment+json" "$(jq -nc --arg n "$SITE_NAME" '{description: "public E6 proof", metadata: {name: $n, location: "outside the network (public DNS and entry point)", country: "DE"}}')")"
  cmd="$(body | jq -r '.install_command // empty')"; st_set ENROLLMENT "$(body | jq -r '.id // empty')"
  [[ "$code" =~ ^20[01]$ ]] && [ -n "$cmd" ] || die "POST /enrollments → $code $(err)"
  log "enrollment created (code not logged); command pasted as is, WITHOUT a proxy: real Internet egress"
  local t0; t0=$(now)
  vm_sh "$cmd" > "$W/install.log" 2>&1 || { tail -20 "$W/install.log" | sed 's/[A-HJ-NP-Z2-9]\{4\}-[A-HJ-NP-Z2-9]\{4\}/****-****/g' >&2; die "install.sh failed"; }
  local dev="" i
  for i in $(seq 1 120); do
    call GET /devices "$V.device+json" >/dev/null
    dev="$(body | items | jq -c --arg n "$SITE_NAME" '[.[] | select(.name == $n and .online == true)] | last // empty')"
    [ -n "$dev" ] && break; sleep 2
  done
  st_set DEVICE "$(jq -r '.id // empty' <<<"${dev:-null}" 2>/dev/null)"
  local mqtt; mqtt="$(K -n graal-edge get configmap -o yaml 2>/dev/null | grep -oE 'wss://[^"[:space:]]+' | head -1)"
  if [ -n "$(st DEVICE)" ]; then
    ok 1 "Installation through the PUBLIC entry point, site online" "install.sh + going online in $(( $(now) - t0 )) s; device $(st DEVICE | cut -c1-8); broker $mqtt; $(vm_sh 'k3s --version | head -1')"
  else ko 1 "Installation through the public entry point" "device absent; agent: $(agent_logs | tail -3 | cut -c1-300)"; fi
}

job_create() { call POST "/projects/$(st PROJECT)/jobs" "$V.job+json" "$1" >/dev/null; body | jq -r '.id // empty'; }

cmd_test() {
  local D; D="$(st DEVICE)"; [ -n "$D" ] || die "no device (run install)"
  local J R RQ r t0 dt line code
  J="$(job_create '{"name":"edge-e6p-python","description":"dev/devices/edge-bench/e6-public.sh","timeout_seconds":900,"max_retries":0,
        "parameters":["-n","1","-r","1","import platform, socket; print(\"graal-edge-e6p python\", platform.python_version(), \"host\", socket.gethostname()); print(\"GRAAL_RUN_RESULTS {\\\"ok\\\": 1}\")"],
        "options":{"type":"python","module":"timeit","instance_type":"Standard_Development_D0_v1"}}')"
  st_set J "$J"
  # ---- 2. python run through the public broker
  t0=$(now); code="$(call POST "/jobs/$J/runs" "$V.jobrun+json" "$(jq -nc --arg d "$D" '{name: "edge-e6p", device_id: $d}')")"; R="$(body | jq -r '.id // empty')"
  r="$(wait_run "$J" "$R" '.status == "complete" or .status == "failed"' 900 || true)"; dt=$(( $(now) - t0 ))
  call GET "/jobs/$J/runs/$R/logs" "$V.log+json" >/dev/null
  line="$(jq -r '[.[]?.message // empty] | map(select(test("graal-edge-e6p python"))) | first // empty' "$W/body" 2>/dev/null)"
  if [ "$(jq -r .status <<<"$r")" = complete ] && [ -n "$line" ]; then
    ok 2 "Python run delivered by the public broker: complete, logs reread" "POST → $code; complete in $dt s, delivery $(jq -c '.delivery | {state}' <<<"$r"); log '${line:0:90}'"
  else ko 2 "Run python" "POST → $code $(err) ; run=$(jq -c '{status, delivery}' <<<"$r" 2>/dev/null) log=[$line]"; fi

  # ---- 3. outage: the site's outbound 443 refused (VM and pods), a run started during it, delivered on return
  log "OUTAGE of $CUT_S s: outbound 443 dropped in the VM (raw table: container and pods)"
  # `raw` table: k3s (kube-router, flannel) does not manage it. In `filter`, it reinserts its ACCEPTs for the pod
  # network at the head of FORWARD: on 2026-10-28, the agent stayed online 240 s and received a run "during" an
  # outage set in filter, while the container's curl failed. The outage is therefore PROVEN from the
  # agent's POD, not only from the container.
  # `! -d 10.42.0.0/15`: in `raw`, the port is read BEFORE address translation; without this exclusion, the
  # outage also dropped pod → local apiserver (10.43.0.1:443): the agent lost its k3s, and on 2026-10-30
  # the probe's exec no longer returned (pass frozen 20 min). We only cut the site's egress.
  # The exec into the pod is bounded (`timeout` in the VM): the pass can no longer freeze.
  local cut; cut="$(vm_sh "iptables -t raw -I PREROUTING -p tcp ! -d 10.42.0.0/15 --dport 443 -j DROP && iptables -t raw -I OUTPUT -p tcp --dport 443 -j DROP \
    && iptables -t raw -S | grep -c 'dport 443 -j DROP'; curl -s -o /dev/null -w '%{http_code}' --max-time 5 $ORIGIN/ || echo ' container-cut'" 2>&1 | tr '\n' ' ')"
  cut="$cut $(vm_sh "timeout 30 k3s kubectl -n graal-edge exec --request-timeout=25s deploy/graal-edge-agent -- python3 -c \"import socket
try:
    socket.create_connection(('$HOST', 443), 5); print('pod-joint')
except OSError:
    print('pod-cut')\"" 2>&1 | tail -1)"
  log "outage set: $cut"
  case "$cut" in *container-cut*pod-cut*) ;; *) ko 3 "Outage" "rule without effect: $cut" ;; esac
  local cut_t0 off=""; cut_t0=$(now)
  wait_online "$D" false 240 && off=$(( $(now) - cut_t0 ))
  code="$(call POST "/jobs/$J/runs" "$V.jobrun+json" "$(jq -nc --arg d "$D" '{name: "edge-e6p-coupure", device_id: $d}')")"; RQ="$(body | jq -r '.id // empty')"
  sleep 20
  local during; during="$(run_get "$J" "$RQ" | jq -c '{status, delivery: .delivery.state}')"
  local left=$(( CUT_S - ($(now) - cut_t0) )); [ "$left" -le 0 ] || sleep "$left"
  vm_sh 'iptables -t raw -D PREROUTING -p tcp ! -d 10.42.0.0/15 --dport 443 -j DROP; iptables -t raw -D OUTPUT -p tcp --dport 443 -j DROP' \
    || log "WARNING: removing the outage rules failed"
  log "agent during the outage: $(agent_logs | tail -4 | cut -c1-200 | tr '\n' ' ')"
  local back_t0 on=""; back_t0=$(now)
  wait_online "$D" true 300 && on=$(( $(now) - back_t0 ))
  r="$(wait_run "$J" "$RQ" '.status == "complete" or .status == "failed"' 900 || true)"; dt=$(( $(now) - back_t0 ))
  if [ -n "$off" ] && [ "$(jq -r .status <<<"$during")" = pending ] && [ -n "$on" ] && [ "$(jq -r .status <<<"$r")" = complete ]; then
    ok 3 "Outage: run started during it, kept queued, delivered on return" "offline $off s after the outage (Will); during it: $during; return → online in $on s, complete in $dt s"
  else ko 3 "Outage" "off=[$off] during=$during on=[$on] after=$(jq -c '{status, delivery}' <<<"$r" 2>/dev/null)"; fi

  # ---- 4. revocation: connection cut, reconnection refused
  local rev_t0 rc lost="" refused="" since after; rev_t0=$(now)
  rc="$(call DELETE "/devices/$D" "$V.device+json")"; since="$(date -u -d "@$rev_t0" +%Y-%m-%dT%H:%M:%S)"
  while [ $(( $(now) - rev_t0 )) -lt 180 ]; do
    after="$(agent_logs | awk -v t="$since" -F'"ts": "' 'NF > 1 && substr($2, 1, 19) >= t')"
    [ -z "$lost" ] && grep -q 'MQTT link lost' <<<"$after" && lost=$(( $(now) - rev_t0 ))
    [ -n "$lost" ] && grep -q 'connection refused by the broker' <<<"$after" && { refused=$(( $(now) - rev_t0 )); break; }
    sleep 3
  done
  if [[ "$rc" =~ ^20[024]$ ]] && [ -n "$lost" ] && [ -n "$refused" ]; then
    ok 4 "Revocation: connection cut, reconnection refused" "DELETE → $rc; link lost $lost s later, reconnection refused at $refused s"
  else ko 4 "Revocation" "DELETE → $rc; lost=[$lost] refused=[$refused]"; fi
  log "agent: $(agent_logs | grep -c '"level": *"ERROR"' || true) ERROR line(s) (the refusals after revocation count here)"
  cleanup_platform
  log "public E6: $FAILURES red check(s)"
  [ "$FAILURES" -eq 0 ]
}

cleanup_platform() {
  [ -n "$(st J)" ] && log "deleting job $(st J | cut -c1-8) → $(call DELETE "/jobs/$(st J)" "$V.job+json")"
  [ -n "$(st DEVICE)" ] && log "deleting device $(st DEVICE | cut -c1-8) → $(call DELETE "/devices/$(st DEVICE)" "$V.device+json") (404 = already revoked)"
  [ -n "$(st ENROLLMENT)" ] && log "deleting the enrollment → $(call DELETE "/enrollments/$(st ENROLLMENT)" "$V.enrollment+json") (404 = consumed)"
  [ -n "$(st PROJECT)" ] && log "deleting project $(st PROJECT | cut -c1-8) → $(call DELETE "/projects/$(st PROJECT)" "$V.project+json")"
  return 0
}

cmd_down() {
  # Stop first: an `rm -f` while systemd is shutting down kills the container without removing it (measured 2026-10-28).
  remote "$N stop -t 30 $VM >/dev/null 2>&1; for i in 1 2 3 4 5; do $N rm -f $VM >/dev/null 2>&1; $N inspect $VM >/dev/null 2>&1 || break; sleep 3; done; $N volume rm graal-edge-test-rancher graal-edge-test-kubelet >/dev/null 2>&1; $N image rm $VM_IMAGE docker.io/library/ubuntu:24.04 >/dev/null 2>&1; nerdctl --address /run/k3s/containerd/containerd.sock namespace remove $NS >/dev/null 2>&1; true"
  local before e; before="$(st CNI_BEFORE)"
  for e in "$NS" default; do
    case " $before " in *" $e "*) ;; *) remote "rm -r /etc/cni/net.d/$e 2>/dev/null; true" ;; esac
  done
  case " $before " in *" .nerdctl.lock "*) ;; *) remote 'rm -f /etc/cni/net.d/.nerdctl.lock' ;; esac
  case " $before " in *" nerdctl-bridge.conflist "*) ;; *) remote 'rm -f /etc/cni/net.d/nerdctl-bridge.conflist' ;; esac
  remote 'ip link del nerdctl0 2>/dev/null; rm -r /opt/graal-edge-test 2>/dev/null; true'
  log "site torn down on $HOST_SSH (container, volumes, images, namespace $NS): $(remote "nerdctl --address /run/k3s/containerd/containerd.sock namespace ls 2>/dev/null | grep -c $NS || true") namespace(s) remaining"
}

case "${1:-}" in
  up) cmd_up ;;
  install) cmd_install ;;
  test) cmd_test ;;
  cleanup) cleanup_platform ;;
  down) cmd_down ;;
  all)
    printf '\n# Public E6 proof — %s\n\n| Time | # | Check | Result | Proof |\n|---|---|---|---|---|\n' "$(ts)" >> "$JOURNAL"
    trap 'cleanup_platform; cmd_down' EXIT
    cmd_up; cmd_install; cmd_test ;;
  *) echo "usage : $0 up|install|test|cleanup|down|all" >&2; exit 2 ;;
esac
