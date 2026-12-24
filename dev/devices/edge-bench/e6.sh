#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# E6 proof of the edge (ADR 0085) AGAINST DEV: a site outside the cluster whose only way out is a squid
# (CONNECT 443 to an allow list), installed by the REAL install.sh served by dev, then driven by
# dev's public API as the console would do.
#
#   ┌ edge-e6-site (docker network --internal: no route) ────┐      ┌ edge-e6-out ┐
#   │  edge-e6-vm: ubuntu 24.04 + systemd (the "VM")          │──────│ edge-e6-squid│── 443 ──▶ app.dev.graal.systems
#   │    k3s (install.sh) → graal-edge-agent → runs           │      └──────────────┘          registry.example.com
#   └─────────────────────────────────────────────────────────┘                                github (k3s), docker hub (k3s system images)
#
# Usage: dev/devices/edge-bench/e6.sh up|install|test|down|all     (bash, not zsh)
# Variables: E6_ORIGIN (default https://app.dev.graal.systems), E6_TENANT (energie-demo), E6_USER (claire),
#   E6_HARBOR_DIRECT (1; 0 = Harbor refused by squid, images through the relay only),
#   E6_RESOLVE_PUBLIC (0; 1 = squid reaches the allow list through its PUBLIC addresses, like a customer site),
#   E6_PROJECT (project name, default: the first), E6_CUT_S (outage, default 7200), E6_WORK.
# Password from GRAAL_DEMO_PASSWORD (environment, otherwise dev/.env of the main clone): never displayed,
#   never written anywhere but in the script's memory.
# Touches neither stack A (k3d graal, graal-rt) nor prod; everything created carries the edge-e6 prefix.
# What is created on dev (jobs, device) is deleted at the end of `test`; the timestamped log is in
# $E6_WORK/journal.md.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
MAIN_REPO="$(cd "$HERE" && git rev-parse --path-format=absolute --git-common-dir)/.."
ORIGIN="${E6_ORIGIN:-https://app.dev.graal.systems}"
HOST="${ORIGIN#https://}"
TENANT="${E6_TENANT:-energie-demo}"
USER_NAME="${E6_USER:-claire}"
CUT_S="${E6_CUT_S:-7200}"
W="${E6_WORK:-$HOME/.cache/graal-edge-e6/work}"
V="application/vnd.graal.systems.v1"
NET_SITE=edge-e6-site NET_OUT=edge-e6-out SQUID=edge-e6-squid VM=edge-e6-vm
VM_IMAGE=edge-e6/vm:ubuntu-24.04-systemd
SQUID_IMAGE=registry.example.com/dockerhub-proxy/ubuntu/squid@sha256:6a097f68bae708cedbabd6188d68c7e2e7a38cedd05a176e1cc0ba29e3bbe029  # 6.6-24.04_beta (= e2e.sh), through Harbor's Docker Hub proxy
SQUID_LOCAL=edge-e6/squid:6.6-24.04_beta
# The proxy by its IP on the site network: in a pod, CoreDNS does not know the name of a docker
# container (on a real site, the proxy name is in the corporate DNS). Set by cmd_up.
PROXY=""
proxy_url() { printf 'http://%s:3128' "$(docker inspect -f "{{(index .NetworkSettings.Networks \"$NET_SITE\").IPAddress}}" "$SQUID")"; }
# squid allow list: the platform (API + registry), GitHub for k3s (install.sh), Docker Hub for
# the k3s system images (pause, coredns, local-path).
ALLOW_HOSTS="$HOST registry.example.com github.com release-assets.githubusercontent.com objects.githubusercontent.com raw.githubusercontent.com registry-1.docker.io auth.docker.io production.cloudfront.docker.com"
# E6_HARBOR_DIRECT=0: Harbor OUT of the allow list, as for a real site (Harbor has no public
# address): images can then only go through the API's /v2/ relay (ADR 0099), through squid.
[ "${E6_HARBOR_DIRECT:-1}" = 1 ] || ALLOW_HOSTS="${ALLOW_HOSTS/ registry.example.com/}"
SITE_NAME="Atelier E6 ($(date +%Y%m%d-%H%M))"
SITE_LOCATION="Lyon — E6 proof (workstation of Vincent, squid 443)"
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

# --------------------------------------------------------------------------- site
vm() { docker exec "$VM" "$@"; }
K() { docker exec "$VM" k3s kubectl "$@"; }

cmd_up() {
  log "VM image ($VM_IMAGE): ubuntu 24.04 + systemd, built outside the site (pre-installed OS)"
  # No `docker build` (the workstation's heavy lock, often behind several `verify` runs): a disposable
  # container installs the packages, then `docker commit`, like bench.sh and e2e.sh.
  if ! docker image inspect "$VM_IMAGE" >/dev/null 2>&1; then
    docker rm -f edge-e6-vm-build >/dev/null 2>&1 || true
    local mirrors=() m ip
    for m in archive.ubuntu.com security.ubuntu.com; do   # container DNS intermittent (Docker Desktop)
      ip="$(getent ahostsv4 "$m" | awk 'NR == 1 {print $1}')"; [ -z "$ip" ] || mirrors+=(--add-host "$m:$ip")
    done
    docker run --name edge-e6-vm-build "${mirrors[@]}" ubuntu:24.04 sh -c 'apt-get update -q >/dev/null \
      && DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends \
           systemd systemd-sysv dbus curl ca-certificates sudo iptables kmod iproute2 openssl >/dev/null \
      && rm -rf /var/lib/apt/lists/* && rm -f /etc/machine-id && touch /etc/machine-id' \
      || die "preparation of the VM image"
    docker commit --change 'STOPSIGNAL SIGRTMIN+3' --change 'CMD ["/sbin/init"]' edge-e6-vm-build "$VM_IMAGE" >/dev/null
    docker rm -f edge-e6-vm-build >/dev/null
  fi
  # The Docker daemon (Docker Desktop) does not reliably reach Docker Hub or Harbor from this workstation:
  # crane pulls from WSL, docker loads the archive.
  if ! docker image inspect "$SQUID_LOCAL" >/dev/null 2>&1; then
    crane pull --platform linux/amd64 "$SQUID_IMAGE" "$W/squid.tar" && docker load -q -i "$W/squid.tar" | sed -n 's/^Loaded image[^:]*: //p' \
      | head -1 | xargs -I{} docker tag {} "$SQUID_LOCAL"; rm -f "$W/squid.tar"
    docker image inspect "$SQUID_LOCAL" >/dev/null 2>&1 || die "squid image not found"
  fi
  docker network inspect "$NET_SITE" >/dev/null 2>&1 || docker network create --internal --label edge-e6 "$NET_SITE" >/dev/null
  docker network inspect "$NET_OUT" >/dev/null 2>&1 || docker network create --label edge-e6 "$NET_OUT" >/dev/null

  mkdir -p "$W/squid"; chmod 755 "$W/squid"
  cat > "$W/squid/squid.conf" <<EOF
# Egress proxy of the E6 SITE: its only way out. CONNECT 443 to the allow list only.
http_port 3128
acl list_blanche dstdomain $ALLOW_HOSTS
acl tls_port port 443
acl CONNECT method CONNECT
http_access allow CONNECT list_blanche tls_port
http_access deny all
cache deny all
access_log daemon:/var/log/squid/access.log squid
EOF
  chmod 644 "$W/squid/squid.conf"
  if ! docker ps -a -q --filter "name=^$SQUID\$" | grep -q .; then
    # The bridge containers of this workstation (WSL) resolve no name, and the dev host is a private
    # address (operator VPN): squid receives the addresses of its allow list, resolved on the host now.
    local h a hosts=()
    for h in $ALLOW_HOSTS; do
      # E6_RESOLVE_PUBLIC=1: through a public DNS, like a customer site. The VPN DNS returns the INTERNAL address of
      # the entry point (172.16.1.2), whose throughput is ~40 times lower for large transfers (measured on
      # 2026-10-30: 0.69 MB/s against 28 MB/s through the public IP): image layers did not get through.
      if [ "${E6_RESOLVE_PUBLIC:-0}" = 1 ]; then
        a="$(dig +short A "$h" @1.1.1.1 | grep -E '^[0-9]+(\.[0-9]+){3}$' | head -1)"
      else
        a="$(getent ahostsv4 "$h" | awk 'NR == 1 {print $1}')"
      fi
      [ -n "$a" ] || die "cannot resolve $h on the host"
      hosts+=(--add-host "$h:$a")
    done
    docker run -d --name "$SQUID" --label edge-e6 --network "$NET_OUT" "${hosts[@]}" \
      -v "$W/squid/squid.conf:/etc/squid/squid.conf:ro" "$SQUID_LOCAL" >/dev/null
    docker network connect "$NET_SITE" "$SQUID"
  fi
  if ! docker ps -a -q --filter "name=^$VM\$" | grep -q .; then
    docker run -d --name "$VM" --hostname atelier-e6 --label edge-e6 --network "$NET_SITE" \
      --privileged --cgroupns=private --tmpfs /run --tmpfs /run/lock \
      -v edge-e6-rancher:/var/lib/rancher -v edge-e6-kubelet:/var/lib/kubelet "$VM_IMAGE" >/dev/null
  fi
  PROXY="$(proxy_url)"; st_set PROXY "$PROXY"
  local i
  for i in $(seq 1 60); do
    case "$(vm systemctl is-system-running 2>/dev/null || true)" in running|degraded) break ;; esac; sleep 1
  done
  log "VM ready: systemd $(vm systemctl is-system-running 2>/dev/null || true)"
  # An isolated site has a default route, to a firewall that drops everything (k3s requires one): here the
  # gateway of the --internal network, which Docker isolates from the outside. Check 0 verifies it.
  local gw; gw="$(docker network inspect "$NET_SITE" -f '{{(index .IPAM.Config 0).Gateway}}')"
  vm ip route show default | grep -q . || vm ip route add default via "$gw"

  # Check 0: the VM has NO direct way out; through squid, only the allow list passes.
  local direct via_app via_other
  # By IP (the VM has no DNS: a failure by name would prove nothing).
  local ip; ip="$(getent ahostsv4 "$HOST" | awk 'NR == 1 {print $1}')"
  direct="$(vm curl -s -o /dev/null -w '%{http_code}' --max-time 8 --resolve "$HOST:443:$ip" "$ORIGIN/api/v1/edge/install.sh" 2>/dev/null || true)"
  via_app="$(vm curl -s -o /dev/null -w '%{http_code}' --max-time 15 --proxy "$PROXY" "$ORIGIN/api/v1/edge/install.sh" 2>/dev/null || true)"
  via_other="$(vm curl -s -o /dev/null -w '%{http_code}' --max-time 15 --proxy "$PROXY" https://www.wikipedia.org/ 2>/dev/null || true)"
  if [ "${direct:-000}" = 000 ] && [ "$via_app" = 200 ] && [ "${via_other:-000}" = 000 ]; then
    ok 0 "Isolated site: no direct way out; squid only lets the allow list through on 443" \
      "direct, even by IP ($ip) → no response; through squid: $HOST → 200, www.wikipedia.org → refused (CONNECT 403)"
  else ko 0 "Isolated site" "direct=$direct via squid: app=$via_app other=$via_other"; fi
}

# --------------------------------------------------------------------------- platform (dev API)
TOKEN="" TOKEN_T=0
password() {
  if [ -z "${GRAAL_DEMO_PASSWORD:-}" ] && [ -f "$MAIN_REPO/dev/.env" ]; then
    read -r GRAAL_DEMO_PASSWORD < <(sed -n 's/^GRAAL_DEMO_PASSWORD=//p' "$MAIN_REPO/dev/.env" | tail -n 1) || true
  fi
  [ -n "${GRAAL_DEMO_PASSWORD:-}" ] || die "GRAAL_DEMO_PASSWORD not found (environment or dev/.env of the main clone)"
}
token() {
  if [ -z "$TOKEN" ] || [ $(( $(now) - TOKEN_T )) -gt 120 ]; then
    local realm kc
    realm="$(curl -s --max-time 15 -H "Accept: $V.tenant+json" "$ORIGIN/api/v1/tenants/$TENANT?attribute=realm" | jq -r '.realm // empty')"
    [ -n "$realm" ] || die "public lookup of the realm of $TENANT: empty"
    kc="https://identity.${HOST#app.}"
    if [ -n "${E6_REFRESH_TOKEN_FILE:-}" ]; then
      # Prod: the "password" grant is closed there (uiDirectAccessGrants false). The session comes from a
      # login through the console (console-token.mjs); it is extended with its refresh token, renewed here.
      local r
      r="$(curl -s --max-time 20 "$kc/realms/$realm/protocol/openid-connect/token" -d grant_type=refresh_token \
        -d client_id=graal-ui --data-urlencode "refresh_token@$E6_REFRESH_TOKEN_FILE")"
      TOKEN="$(jq -r '.access_token // empty' <<<"$r")"
      if [ -n "$TOKEN" ]; then (umask 077; jq -r '.refresh_token' <<<"$r" > "$E6_REFRESH_TOKEN_FILE"); fi
    else
      password
      TOKEN="$(curl -s --max-time 20 "$kc/realms/$realm/protocol/openid-connect/token" \
        -d grant_type=password -d client_id=graal-ui -d "username=$USER_NAME" \
        --data-urlencode "password@-" < <(printf '%s' "$GRAAL_DEMO_PASSWORD") | jq -r '.access_token // empty')"
    fi
    TOKEN_T=$(now)
    [ -n "$TOKEN" ] || die "token of $USER_NAME refused by $kc"
  fi
}
# call <method> <path /api/v1…> <accept> [body] [content-type] → HTTP code; body in $W/body
call() {
  token
  local args=(-sS --max-time 60 -o "$W/body" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOKEN"
              -H "X-Tenant: $TENANT" -H "Accept: $3")
  [ -z "${4:-}" ] || args+=(-H "Content-Type: ${5:-$3}" --data-binary "$4")
  curl "${args[@]}" "$ORIGIN/api/v1$2" 2>/dev/null || printf '000'
}
body() { cat "$W/body" 2>/dev/null; }
err() { jq -r '(.code // "") + " " + ((.message // "") | .[0:160])' "$W/body" 2>/dev/null | head -c 220; }
items() { jq -c 'if type == "array" then . else (.content // []) end'; }
run_get() { call GET "/jobs/$1/runs/$2" "$V.jobrun+json" >/dev/null; body; }
run_kill() { call PATCH "/jobs/$1/runs/$2" "$V.jobrun+json" '[{"op":"replace","path":"/status","value":"killed"}]' "application/json-patch+json;charset=UTF-8"; }
device_get() { call GET "/devices/$1" "$V.device+json" >/dev/null; body; }
wait_run() { # <job> <run> <filter jq> <timeout s>
  local t0 r=""; t0=$(now)
  while [ $(( $(now) - t0 )) -lt "$4" ]; do
    r="$(run_get "$1" "$2")"
    if jq -e "$3" <<<"$r" >/dev/null 2>&1; then printf '%s\n' "$r"; return 0; fi
    sleep 3
  done
  printf '%s\n' "$r"; return 1
}
wait_online() { # <device> <true|false> <timeout s>
  local t0; t0=$(now)
  while [ $(( $(now) - t0 )) -lt "$3" ]; do
    [ "$(device_get "$1" | jq -r '.online')" = "$2" ] && return 0
    sleep 2
  done
  return 1
}
job_create() { call POST "/projects/$(st PROJECT)/jobs" "$V.job+json" "$1" >/dev/null; body | jq -r '.id // empty'; }
run_create() { call POST "/jobs/$1/runs" "$V.jobrun+json" "$(jq -nc --arg d "$2" '{name: "edge-e6", device_id: $d}')"; }
k_runobj() { K -n graal-run get "$1" -l "graal.systems/run-id=${2,,}" -o name 2>/dev/null || true; }
site_cut() { docker stop -t 1 "$SQUID" >/dev/null; }
site_restore() { docker start "$SQUID" >/dev/null; }
agent_logs() { K -n graal-edge logs deploy/graal-edge-agent --tail=-1 2>/dev/null || true; }

cmd_install() {
  local code
  PROXY="$(st PROXY)"; [ -n "$PROXY" ] || die "no proxy (run up)"
  if [ "${E6_PROJECT_CREATE:-0}" = 1 ]; then
    # A DISPOSABLE project (prod): deleted by cleanup_platform, never anyone else's.
    call POST /projects "$V.project+json" "$(jq -nc --arg n "edge-e6-$(date +%Y%m%d-%H%M)" \
      '{name: $n, description: "dev/devices/edge-bench/e6.sh — disposable project, deleted at the end of the test"}')" >/dev/null
    st_set PROJECT "$(body | jq -r '.id // empty')"; st_set PROJECT_CREATED "$(st PROJECT)"
  else
    call GET "/projects?size=100" "$V.project+json" >/dev/null
    st_set PROJECT "$(body | items | jq -r --arg n "${E6_PROJECT:-}" '[.[] | select($n == "" or .name == $n)][0].id // empty')"
  fi
  [ -n "$(st PROJECT)" ] || die "no project in $TENANT: $(err)"
  log "tenant $TENANT, user $USER_NAME, project $(st PROJECT)"

  # ---- 1. enrollment: what "Add an edge site" does (POST /enrollments), then the pasted command
  code="$(call POST /enrollments "$V.enrollment+json" "$(jq -nc --arg n "$SITE_NAME" --arg l "$SITE_LOCATION" \
           '{description: "proof E6", metadata: {name: $n, location: $l, country: "FR"}}')")"
  local enroll_code cmd; enroll_code="$(body | jq -r '.code // empty')"; cmd="$(body | jq -r '.install_command // empty')"
  st_set ENROLLMENT "$(body | jq -r '.id // empty')"
  [[ "$code" =~ ^20[01]$ ]] && [ -n "$cmd" ] || die "POST /enrollments → $code $(err)"
  log "enrollment created (single-use code, not logged); command: ${cmd% --code *} --code ****-****"
  local t0; t0=$(now)
  # The command as the console shows it, pasted on a workstation whose egress goes through a proxy:
  # https_proxy for the curl, --proxy for install.sh (sudo erases the environment).
  vm sh -c "export https_proxy=$PROXY; $cmd --proxy $PROXY" > "$W/install.log" 2>&1 || {
    tail -30 "$W/install.log" | sed 's/[A-HJ-NP-Z2-9]\{4\}-[A-HJ-NP-Z2-9]\{4\}/****-****/g' >&2; die "install.sh failed"; }
  log "install.sh finished in $(( $(now) - t0 )) s; last lines: $(tail -3 "$W/install.log" | tr '\n' ' ' | cut -c1-300)"
  log "NO_PROXY of k3s: $(vm sed -n 's/^NO_PROXY=//p' /etc/systemd/system/k3s.service.env | tr -d "'")"
  if [ "${E6_BYPASS_NO_PROXY:-0}" = 1 ]; then
    # Defect found by E6 (fixed in install.sh since): without the node address in NO_PROXY, the apiserver
    # sends its calls to the kubelet (logs) into the proxy. Explicit WORKAROUND, for an earlier install.sh.
    local nip; nip="$(vm ip -o -4 addr show dev eth0 | awk '{sub(/\/.*/, "", $4); print $4}')"
    vm sed -i "s|^NO_PROXY='\(.*\)'\$|NO_PROXY='\1,$nip'|; s|^no_proxy='\(.*\)'\$|no_proxy='\1,$nip'|" /etc/systemd/system/k3s.service.env
    vm systemctl restart k3s
    log "WORKAROUND: $nip added to k3s's NO_PROXY, k3s restarted"
  fi
  local dev="" i
  for i in $(seq 1 120); do
    call GET /devices "$V.device+json" >/dev/null
    dev="$(body | items | jq -c --arg n "$SITE_NAME" '[.[] | select(.name == $n and .online == true)] | last // empty')"
    [ -n "$dev" ] && break; sleep 2
  done
  local dt=$(( $(now) - t0 ))
  st_set DEVICE "$(jq -r '.id // empty' <<<"${dev:-null}" 2>/dev/null)"
  local k3s; k3s="$(vm k3s --version 2>/dev/null | head -1)"
  if [ -n "$(st DEVICE)" ] && jq -e '.mode == "agent" and .online == true' <<<"$dev" >/dev/null; then
    ok 1 "Add an edge site: command pasted on the VM (443 proxy), k3s installed, agent enrolled, device online" \
      "POST /enrollments → $code; install.sh + going online in $dt s; device $(st DEVICE | cut -c1-8) agent mode, '$(jq -r .name <<<"$dev")', $k3s; squid tunnels: $(docker exec "$SQUID" cat /var/log/squid/access.log 2>/dev/null | awk '{print $7}' | sort | uniq -c | tr -s ' ' | tr '\n' ',' | cut -c1-300)"
  else ko 1 "Enrollment and going online" "device=[$(jq -c '{name,mode,online}' <<<"${dev:-null}" 2>/dev/null)] after $dt s; agent: $(agent_logs | tail -3 | cut -c1-300)"; fi
}

cmd_test() {
  local D; D="$(st DEVICE)"; [ -n "$D" ] || die "no device (run install)"
  local api_log; api_log="$(K -n graal-edge logs deploy/graal-edge-agent --tail=1 2>&1 | head -c 200)"
  case "$api_log" in *"proxy error"*|*"Bad Gateway"*) ko L "Pod logs readable by the apiserver (NO_PROXY)" "$api_log" ;; esac
  # The dev python runtime image (values-dev), pulled without credentials by the site.
  local run_image="${E6_RUN_IMAGE:-registry.example.com/graal-runtime/python:245e5eaa1f1515d7ae719945f90cbb47927bd211@sha256:cf32593435857c9fa1d78172befaf812f05e16fb3771f0fd111a67fb2ba8cc46}"
  local J_OK J_LONG J_SVC R RL RS RQ r code t0 dt
  J_OK="$(job_create '{"name":"edge-e6-python","description":"dev/devices/edge-bench/e6.sh","timeout_seconds":900,"max_retries":0,
          "parameters":["-n","1","-r","1","import os, platform, socket; print(\"graal-edge-e6 python\", platform.python_version(), \"uid\", os.getuid(), \"host\", socket.gethostname()); print(\"GRAAL_RUN_RESULTS {\\\"ok\\\": 1}\")"],
          "options":{"type":"python","module":"timeit","instance_type":"Standard_Development_D0_v1"}}')"
  J_LONG="$(job_create '{"name":"edge-e6-long","description":"dev/devices/edge-bench/e6.sh","timeout_seconds":1800,"max_retries":0,
          "parameters":["-n","1","-r","1","import time; print(\"graal-edge-e6 long\", flush=True); time.sleep(900)"],
          "options":{"type":"python","module":"timeit","instance_type":"Standard_Development_D0_v1"}}')"
  J_SVC="$(job_create "$(jq -nc --arg i "$run_image" '{name: "edge-e6-service", description: "dev/devices/edge-bench/e6.sh", continuous: true, max_retries: 0,
      options: {type: "docker", image: $i, instance_type: "Standard_Development_D0_v1", command: "while true; do echo graal-edge-e6-tick $(date +%s); sleep 5; done"}}')")"
  st_set J_OK "$J_OK"; st_set J_LONG "$J_LONG"; st_set J_SVC "$J_SVC"
  [ -n "$J_OK" ] && [ -n "$J_LONG" ] && [ -n "$J_SVC" ] || die "job creation: $(err)"

  # ---- 2. python run: delivered, complete, logs reread, results
  t0=$(now); code="$(run_create "$J_OK" "$D")"; R="$(body | jq -r '.id // empty')"
  r="$(wait_run "$J_OK" "$R" '.status == "complete" or .status == "failed"' 900 || true)"; dt=$(( $(now) - t0 ))
  call GET "/jobs/$J_OK/runs/$R/logs" "$V.log+json" >/dev/null; cp "$W/body" "$W/logs-ok.json"
  local line results
  line="$(jq -r '[.[]?.message // empty] | map(select(test("graal-edge-e6 python"))) | first // empty' "$W/logs-ok.json" 2>/dev/null)"
  results="$(jq -c '.metadata.results // empty' <<<"$r" 2>/dev/null)"
  if [ "$(jq -r .status <<<"$r")" = complete ] && [ -n "$line" ]; then
    ok 2 "Python run on the device: delivered, complete, logs reread, results" \
      "POST /jobs/{id}/runs (device_id) → $code; complete in $dt s (first run: runtime image pull through squid), delivery $(jq -c '.delivery | {state}' <<<"$r"); log '${line:0:100}'; results ${results:-absent}"
  else ko 2 "Run python" "POST → $code $(err) ; run=$(jq -c '{status, delivery}' <<<"$r" 2>/dev/null) log=[${line:0:80}]; agent: $(agent_logs | grep -iE 'refusal|error' | tail -2 | cut -c1-300)"; fi

  # ---- 3. cancellation of a long run
  code="$(run_create "$J_LONG" "$D")"; RL="$(body | jq -r '.id // empty')"
  local job=""
  t0=$(now); while [ -z "$job" ] && [ $(( $(now) - t0 )) -lt 300 ]; do job="$(k_runobj jobs "$RL")"; sleep 2; done
  wait_run "$J_LONG" "$RL" '.status == "running"' 120 >/dev/null || true
  local kc; kc="$(run_kill "$J_LONG" "$RL")"
  t0=$(now); local gone=""
  while [ $(( $(now) - t0 )) -lt 120 ]; do [ -z "$(k_runobj jobs "$RL")" ] && { gone=$(( $(now) - t0 )); break; }; sleep 1; done
  r="$(run_get "$J_LONG" "$RL")"
  if [ -n "$job" ] && [ "$kc" = 200 ] && [ -n "$gone" ] && [ "$(jq -r .status <<<"$r")" = killed ]; then
    ok 3 "Cancellation of a long run: killed, Job removed from the site" "Job ${job#job.batch/} present; PATCH killed → 200; removed in $gone s"
  else ko 3 "Cancellation" "job=[$job] PATCH=$kc removed=[$gone] status=$(jq -r .status <<<"$r")"; fi

  # ---- 4. continuous service, then long outage with a queued run
  code="$(run_create "$J_SVC" "$D")"; RS="$(body | jq -r '.id // empty')"; st_set RS "$RS"
  local dep="" ready="" uid0 i
  t0=$(now); while [ $(( $(now) - t0 )) -lt 600 ]; do
    dep="$(k_runobj deployments "$RS")"
    [ -n "$dep" ] && ready="$(K -n graal-run get "$dep" -o jsonpath='{.status.readyReplicas}' 2>/dev/null)"
    [ "${ready:-0}" = 1 ] && break; sleep 3
  done
  uid0="$(K -n graal-run get pod -l "graal.systems/run-id=${RS,,}" -o jsonpath='{.items[0].metadata.uid}' 2>/dev/null)"
  [ "${ready:-0}" = 1 ] || ko 4 "Continuous service ready" "POST → $code $(err); dep=[$dep] ready=[$ready]"

  log "OUTAGE of the link for $CUT_S s (squid stopped) — a run is started during the outage"
  local cut_t0; cut_t0=$(now); site_cut
  local off=""; wait_online "$D" false 120 && off=$(( $(now) - cut_t0 ))
  sleep 30
  code="$(run_create "$J_OK" "$D")"; RQ="$(body | jq -r '.id // empty')"; st_set RQ "$RQ"
  sleep 60
  local during; during="$(run_get "$J_OK" "$RQ" | jq -c '{status, delivery: .delivery.state}')"
  local ghost; ghost="$(k_runobj jobs "$RQ")"
  log "during the outage: device online=$(device_get "$D" | jq -r .online); queued run $during; Job on the site: [${ghost:-none}]"
  local left=$(( CUT_S - ($(now) - cut_t0) ))
  [ "$left" -le 0 ] || sleep "$left"
  local ticks; ticks="$(K -n graal-run logs "${dep/deployment.apps\//deploy/}" --since="$((CUT_S - 10))s" 2>/dev/null | grep -c graal-edge-e6-tick || true)"
  log "link BACK after $(( $(now) - cut_t0 )) s"
  local back_t0; back_t0=$(now); site_restore
  local on=""; wait_online "$D" true 300 && on=$(( $(now) - back_t0 ))
  r="$(wait_run "$J_OK" "$RQ" '.status == "complete" or .status == "failed"' 900 || true)"; dt=$(( $(now) - back_t0 ))
  local uid1 restarts
  uid1="$(K -n graal-run get pod -l "graal.systems/run-id=${RS,,}" -o jsonpath='{.items[0].metadata.uid}' 2>/dev/null)"
  restarts="$(K -n graal-run get pod -l "graal.systems/run-id=${RS,,}" -o jsonpath='{.items[0].status.containerStatuses[0].restartCount}' 2>/dev/null)"
  if [ -n "$off" ] && [ "$(jq -r .status <<<"$during")" = pending ] && [ -z "$ghost" ] && [ -n "$on" ] && [ "$(jq -r .status <<<"$r")" = complete ]; then
    ok 5 "Outage of $CUT_S s: run started during the outage kept queued, delivered and complete on return" \
      "online:false $off s after squid stopped; during it: $during, no Job on the site; return → online in $on s, complete in $dt s, delivery $(jq -c '.delivery | {state}' <<<"$r")"
  else ko 5 "Long outage" "off=[$off] during=$during ghost=[$ghost] on=[$on] after=$(jq -c '{status, delivery}' <<<"$r" 2>/dev/null)"; fi
  if [ "${ready:-0}" = 1 ] && [ -n "$uid0" ] && [ "$uid0" = "$uid1" ] && [ "${restarts:-1}" = 0 ] && [ "${ticks:-0}" -gt $(( CUT_S / 10 )) ]; then
    ok 6 "Continuous service: runs DURING the whole outage, without restart" "$dep; same pod (uid ${uid0:0:8}), 0 restarts, $ticks 'tick' lines written during the $CUT_S s"
  else ko 6 "Service during the outage" "ready=[$ready] uid ${uid0:0:8}→${uid1:0:8} restarts=[$restarts] ticks=[$ticks]"; fi

  # ---- 7. service stop, then cleanup on dev
  local kp; kp="$(run_kill "$J_SVC" "$RS")"
  t0=$(now); gone=""
  while [ $(( $(now) - t0 )) -lt 180 ]; do [ -z "$(k_runobj deployments "$RS")" ] && { gone=$(( $(now) - t0 )); break; }; sleep 2; done
  if [ "$kp" = 200 ] && [ -n "$gone" ]; then ok 7 "Service stop: removed from the site by the desired state" "PATCH killed → 200; Deployment removed in $gone s"
  else ko 7 "Service stop" "PATCH → $kp; removed=[$gone]"; fi

  # ---- 8. revocation (debt 61): DELETE /devices/{id} → the open connection drops, reconnection is refused
  local errs_before; errs_before="$(agent_logs | grep -c '"level": *"ERROR"' || true)"
  local rev_t0 rc lost="" refused=""; rev_t0=$(now)
  rc="$(call DELETE "/devices/$D" "$V.device+json")"
  local since; since="$(date -u -d "@$rev_t0" +%Y-%m-%dT%H:%M:%S)"
  while [ $(( $(now) - rev_t0 )) -lt 180 ]; do
    local after; after="$(agent_logs | awk -v t="$since" -F'"ts": "' 'NF > 1 && substr($2, 1, 19) >= t')"
    [ -z "$lost" ] && grep -q 'MQTT link lost' <<<"$after" && lost=$(( $(now) - rev_t0 ))
    [ -n "$lost" ] && grep -q 'connection refused by the broker' <<<"$after" && { refused=$(( $(now) - rev_t0 )); break; }
    sleep 3
  done
  if [[ "$rc" =~ ^20[024]$ ]] && [ -n "$lost" ] && [ -n "$refused" ]; then
    ok 8 "Revocation: DELETE /devices/{id} cuts the agent's open connection, its reconnection is refused" \
      "DELETE → $rc; link lost $lost s later (MQTT session queues deleted by graal-api), reconnection refused at $refused s"
  else ko 8 "Revocation" "DELETE → $rc; link lost=[$lost] reconnection refused=[$refused]; agent: $(agent_logs | tail -3 | cut -c1-300)"; fi
  [ "${E6_ISOLATION:-1}" = 1 ] && cmd_isolation
  # The agent's ERRORs AFTER revocation are expected (refused reconnections): we count those from before.
  log "agent: $errs_before ERROR line(s) before revocation; graal-api (${E6_KUBE_CONTEXT:-dev}, 3 h): $(kubectl --context "${E6_KUBE_CONTEXT:-dev}" -n graal logs deploy/graal-api --since=3h 2>/dev/null | grep '"level":"ERROR"' | grep -ci edge || true) ERROR edge"
  cleanup_platform
  log "E6: $FAILURES red check(s)"
  [ "$FAILURES" -eq 0 ]
}

# ---- 9. broker isolation seen from USER CODE (a real job, on the platform's infrastructure,
# graal-run namespace): the broker's AMQP and graal-api's hook closed; the API open (control).
cmd_isolation() {
  local ns="${E6_PLATFORM_NAMESPACE:-graal}" J_NET RN rn r infra
  # A non-device run goes to a platform infrastructure: the first one, or E6_INFRA (name).
  call GET "/infrastructures?size=50" "$V.infrastructure+json" >/dev/null
  infra="$(body | items | jq -r --arg n "${E6_INFRA:-}" '[.[] | select($n == "" or .name == $n)][0].id // empty')"
  J_NET="$(job_create "$(jq -nc --arg ns "$ns" '{name: "edge-e6-isolation", description: "dev/devices/edge-bench/e6.sh", timeout_seconds: 300, max_retries: 0,
    parameters: ["-n", "1", "-r", "1", ("import socket\nfor h, p in ((\"graal-edge-svc." + $ns + ".svc\", 5672), (\"graal-api-svc." + $ns + ".svc\", 8082), (\"graal-api-svc." + $ns + ".svc\", 80)):\n  s = socket.socket(); s.settimeout(4)\n  try:\n    s.connect((h, p)); print(\"graal-edge-e6-net\", h, p, \"OPEN\")\n  except Exception as e:\n    print(\"graal-edge-e6-net\", h, p, \"CLOSED\", type(e).__name__)\n  finally:\n    s.close()")],
    options: {type: "python", module: "timeit", instance_type: "Standard_Development_D0_v1"}}')")"
  st_set J_NET "$J_NET"
  rn="$(call POST "/jobs/$J_NET/runs" "$V.jobrun+json" "$(jq -nc --arg i "$infra" '{name: "edge-e6-isolation", infrastructure_id: $i}')")"
  RN="$(body | jq -r '.id // empty')"
  if [[ ! "$rn" =~ ^20[01]$ ]]; then ko 9 "Broker isolation as seen from user code" "POST run (infrastructure ${infra:-none}) → $rn $(err)"; return 0; fi
  r="$(wait_run "$J_NET" "$RN" '.status == "complete" or .status == "failed"' 600 || true)"
  call GET "/jobs/$J_NET/runs/$RN/logs" "$V.log+json" >/dev/null
  local net; net="$(jq -r '[.[]?.message // empty] | map(select(test("graal-edge-e6-net"))) | join(" ; ")' "$W/body" 2>/dev/null)"
  # Closed = packets dropped by Cilium (TimeoutError); a name not found (gaierror) would prove nothing.
  if grep -q "5672 CLOSED TimeoutError" <<<"$net" && grep -q "8082 CLOSED TimeoutError" <<<"$net" && grep -q " 80 OPEN" <<<"$net"; then
    ok 9 "Broker isolation seen from user code (job in graal-run): AMQP and hook closed, API open" "${net//graal-edge-e6-net /}"
  else ko 9 "Broker isolation as seen from user code" "POST run → $rn ; run=$(jq -c '{status}' <<<"$r" 2>/dev/null) ; probes=[$net]"; fi
}

cleanup_platform() {
  local j
  for j in "$(st J_OK)" "$(st J_LONG)" "$(st J_SVC)" "$(st J_NET)"; do
    [ -n "$j" ] && log "DELETE /jobs/${j:0:8} → $(call DELETE "/jobs/$j" "$V.job+json")"
  done
  [ -n "$(st DEVICE)" ] && log "DELETE /devices/$(st DEVICE | cut -c1-8) → $(call DELETE "/devices/$(st DEVICE)" "$V.device+json") (404 = already revoked by check 8)"
  [ -n "$(st PROJECT_CREATED)" ] && log "DELETE /projects/$(st PROJECT_CREATED | cut -c1-8) → $(call DELETE "/projects/$(st PROJECT_CREATED)" "$V.project+json")"
  return 0
}

cmd_down() {
  docker rm -f "$VM" "$SQUID" >/dev/null 2>&1 || true
  docker network rm "$NET_SITE" "$NET_OUT" >/dev/null 2>&1 || true
  docker volume rm edge-e6-rancher edge-e6-kubelet >/dev/null 2>&1 || true
  log "E6 site torn down (containers, networks, edge-e6* volumes)"
}

case "${1:-}" in
  up) cmd_up ;;
  install) cmd_install ;;
  test) cmd_test ;;
  down) cmd_down ;;
  # The platform-side cleanup (jobs, device, disposable project) of a pass interrupted before the end of `test`.
  cleanup) cleanup_platform ;;
  # Check 9 alone, without a site: a disposable project if E6_PROJECT_CREATE=1, then cleanup.
  isolation)
    if [ "${E6_PROJECT_CREATE:-0}" = 1 ]; then
      call POST /projects "$V.project+json" "$(jq -nc --arg n "edge-e6-$(date +%Y%m%d-%H%M)" \
        '{name: $n, description: "dev/devices/edge-bench/e6.sh — disposable project, deleted at the end of the test"}')" >/dev/null
      st_set PROJECT "$(body | jq -r '.id // empty')"; st_set PROJECT_CREATED "$(st PROJECT)"
    fi
    trap cleanup_platform EXIT
    cmd_isolation; [ "$FAILURES" -eq 0 ] ;;
  all)
    printf '\n# E6 proof — %s\n\n| Time | # | Check | Result | Proof |\n|---|---|---|---|---|\n' "$(ts)" >> "$JOURNAL"
    trap 'cleanup_platform; cmd_down' EXIT
    cmd_up; cmd_install; cmd_test ;;
  *) echo "usage : $0 up|install|test|down|all" >&2; exit 2 ;;
esac
