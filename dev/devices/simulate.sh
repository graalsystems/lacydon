#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SIMULATES a device on the local loop (ADR 0027), from enrollment to finished run:
#
#   dev/devices/simulate.sh [API_URL] [--keep]
#     API_URL   default http://localhost:8080 (dev/api-image.sh)
#     --keep  deletes neither the device, nor the project, nor the job at the end (for the console)
#
# The "device" is the k3d cluster of the loop: its kubeconfig is that of the graal-api SA
# (dev/k3d/graal-api.kubeconfig, graal-scheduler Role bounded to graal-run), read without being displayed.
#
#   1. POST /enrollments (platform-admin token, graal-admin tenant) → enrollment certificate;
#   2. a certificate FORGED by openssl (same 2.5.4.97 / 2.5.4.45 extensions, another key) → refused;
#   3. the repository's AGENT (devices/agent/graal-device-agent.sh) enrolls (POST /devices, public) and
#      sets its kubeconfig (signed PATCH, v2 format); the same certificate reposted is refused;
#   4. the same signed request, REPLAYED → refused (anti-replay); signed GET → 200;
#   5. a project, a python job, a run with device_id → expected `complete`, logs reread;
#   6. a run WITH identity: refused as long as the device is not trusted (DEVICE_NOT_TRUSTED), then
#      the platform administrator marks it `trusted`; the run Secret (ADR 0025) is then
#      created on the device's cluster, owned by its Job, without an RGW key → `complete`;
#   7. cleanup (unless --keep).
#
# Exit code 0 if all is green. Everything secret (token, kubeconfig, device key) stays
# in a 0700 temporary directory, deleted at the end.
set -uo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

API_URL="http://localhost:8080"; KEEP=0
for a in "$@"; do
  case "$a" in
    --keep) KEEP=1 ;;
    http*) API_URL="${a%/}" ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) die "unknown argument: $a" ;;
  esac
done
need curl jq openssl base64 sed docker
AGENT="$REPO_ROOT/devices/agent/graal-device-agent.sh"
SA_KUBECONFIG="$DEV_DIR/k3d/graal-api.kubeconfig"
TENANT="$(setting GRAAL_DEVICES_TENANT graal-admin)"
V="application/vnd.graal.systems.v1"
[ -x "$AGENT" ] || die "agent not found: $AGENT"
[ -f "$SA_KUBECONFIG" ] || die "graal-api kubeconfig missing: $SA_KUBECONFIG → dev/k3d/up.sh"

W="$(mktemp -d "${TMPDIR:-/tmp}/graal-device-sim.XXXXXX")"; chmod 700 "$W"
DEVICE_ID=""; PROJECT=""; JOB=""; JOB2=""; ENROLLMENT=""; RUN=""; IDENTITY=""; ASSIGNMENTS=()
FAILURES=0
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
ko() { printf '%s\n' "${C_RED}✘${C_OFF} $*"; FAILURES=$((FAILURES + 1)); }

TOKEN="$(user_token admin graal-ui platform-admin "$(env_get PLATFORM_ADMIN_PASSWORD)")"
[ -n "$TOKEN" ] || die "no platform-admin token (PLATFORM_ADMIN_PASSWORD in dev/.env, password grant open)"

# call <method> <path> <accept> [body] [content-type] → HTTP code; body in $W/body
call() {
  local args=(-sS --max-time 60 -o "$W/body" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOKEN"
              -H "X-Tenant: $TENANT" -H "Accept: $3")
  [ -z "${4:-}" ] || args+=(-H "Content-Type: ${5:-$3}" --data-binary "$4")
  curl "${args[@]}" "$API_URL$2" 2>/dev/null || printf '000'
}
body() { cat "$W/body" 2>/dev/null; }
err()  { jq -r '(.code // "") + " " + (.message // "")' "$W/body" 2>/dev/null | head -c 240; }

# shellcheck disable=SC2329  # called by the EXIT trap
cleanup() {
  if [ "$KEEP" -eq 1 ]; then
    log "--keep: device $DEVICE_ID, project $PROJECT, job $JOB left in place"
  else
    local a
    # `DELETE /assignments/{id}` deletes the row and answers 404 (dev/seed, steps.py): the code is not read.
    for a in "${ASSIGNMENTS[@]}"; do [ -z "$a" ] || call DELETE "/api/v1/assignments/$a" "$V.assignment+json" >/dev/null; done
    [ -z "$JOB2" ] || call DELETE "/api/v1/jobs/$JOB2" "$V.job+json" >/dev/null
    [ -z "$JOB" ] || call DELETE "/api/v1/jobs/$JOB" "$V.job+json" >/dev/null
    [ -z "$IDENTITY" ] || call DELETE "/api/v1/identities/$IDENTITY" "$V.identity+json" >/dev/null
    [ -z "$PROJECT" ] || call DELETE "/api/v1/projects/$PROJECT" "$V.project+json" >/dev/null
    [ -z "$DEVICE_ID" ] || call DELETE "/api/v1/devices/$DEVICE_ID" "$V.device+json" >/dev/null
    # A consumed enrollment no longer exists; otherwise (failure before enrollment) we remove it.
    [ -z "$ENROLLMENT" ] || call DELETE "/api/v1/enrollments/$ENROLLMENT" "$V.enrollment+json" >/dev/null
  fi
  rm -rf "$W"
}
trap cleanup EXIT

# The graal-api container must SEE the k3d cluster (same rule as smoke.sh --with-run).
port="${API_URL##*:}"; container_spec="graal-api-local-${port%%/*}"
if docker inspect "$container_spec" >/dev/null 2>&1 \
   && ! docker inspect "$container_spec" --format '{{json .NetworkSettings.Networks}}' | jq -e '."k3d-graal"' >/dev/null 2>&1; then
  docker network connect k3d-graal "$container_spec" >/dev/null 2>&1 && log "container $container_spec attached to the k3d-graal network"
fi

# graal-api refuses any device apiserver outside graal.devices.allowed-apiserver-cidrs (empty by
# default, ADR 0027 / review of 2026-10-01 point 2). On the loop, the "device" is k3d: the range of the
# k3d-graal docker network is declared EXPLICITLY when the container is started.
cidr_k3d="$(docker network inspect k3d-graal -f '{{(index .IPAM.Config 0).Subnet}}' 2>/dev/null)"
if docker inspect "$container_spec" >/dev/null 2>&1 \
   && ! docker inspect "$container_spec" --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -q '^GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS=.'; then
  die "container $container_spec does not declare GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS: restart the API with
  GRAAL_API_EXTRA_ENV=\"GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS=${cidr_k3d:-<k3d-graal subnet>}\" dev/api-image.sh"
fi

# --- 1. the enrollment -----------------------------------------------------------------------------
code="$(call POST /api/v1/enrollments "$V.enrollment+json" "{\"description\":\"simulated device $(date +%H%M%S)\"}")"
case "$code" in
  200|201) ENROLLMENT="$(body | jq -r '.id // empty')"; ok "1. POST /enrollments → $code, enrollment $ENROLLMENT" ;;
  *) ko "1. POST /enrollments → $code $(err)"; exit 1 ;;
esac
# device_certificate = the PKCS#12 (alias "device", empty password), in base64: what the
# console has you download and the installer drops on the device.
body | jq -r '.device_certificate' | base64 -d > "$W/device.p12"
openssl pkcs12 -in "$W/device.p12" -nokeys -passin pass: -out "$W/enrollment.pem" 2>/dev/null \
  || openssl pkcs12 -legacy -in "$W/device.p12" -nokeys -passin pass: -out "$W/enrollment.pem" 2>/dev/null \
  || { ko "1. enrollment certificate unreadable by openssl"; exit 1; }
ok "1. certificate readable by openssl, expiry $(openssl x509 -in "$W/enrollment.pem" -noout -enddate | cut -d= -f2)"

# --- 2. a FORGED certificate: right extensions, wrong key -------------------------------------------
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 1 -subj "/O=GraalSystems/CN=forge" \
  -keyout "$W/forge.key" -out "$W/forge.pem" \
  -addext "2.5.4.97=ASN1:UTF8String:$TENANT" -addext "2.5.4.45=ASN1:UTF8String:$ENROLLMENT" 2>/dev/null
# `-legacy -caname device`: without them, OpenSSL 3 encrypts with AES/PBKDF2 (unreadable by BouncyCastle
# with an empty password) and does not attach the `device` alias to a certificate without a key: the refusal
# would then come from the format, and this check would prove nothing about the signature.
openssl pkcs12 -export -nokeys -legacy -caname device -in "$W/forge.pem" -passout pass: -out "$W/forge.p12" 2>/dev/null
code="$(curl -sS -o "$W/body" -w '%{http_code}' -X POST -H "Accept: $V.device+json" -H "X-Tenant: $TENANT" \
  -F "certificate=@$W/forge.p12" "$API_URL/api/v1/devices")"
if [ "$code" = "400" ] && body | jq -e '.code == "ENROLLMENT_REFUSED"' >/dev/null 2>&1; then
  ok "2. forged certificate (same extensions, another key) → 400 $(err)"
else
  ko "2. forged certificate → $code $(err) (expected: 400 ENROLLMENT_REFUSED, opaque refusal; the reason 'not issued' is in the graal-api log)"
fi

# --- 3. the agent enrolls and sets its kubeconfig ---------------------------------------------------
# The server as graal-api (container attached to k3d-graal) reaches it, by its ADDRESS: graal-api
# refuses a host name for a device apiserver (DNS rebinding, check review N2). The IP of the k3d
# load balancer appears in the k3s apiserver certificate (SAN).
lb_ip="$(docker inspect k3d-graal-serverlb --format '{{(index .NetworkSettings.Networks "k3d-graal").IPAddress}}' 2>/dev/null)"
[ -n "$lb_ip" ] || die "address of k3d-graal-serverlb not found (k3d cluster up?)"
server="$(setting GRAAL_DEVICE_K3D_SERVER "https://$lb_ip:6443")"
( umask 077; sed "s|^\( *server: \).*|\1$server|" "$SA_KUBECONFIG" > "$W/kubeconfig" )
DEVICE_NAME="device-simule-$(date +%H%M%S)"
export GRAAL_API="$API_URL" GRAAL_DEVICE_P12="$W/device.p12" GRAAL_DEVICE_STATE_DIR="$W/state" \
       GRAAL_DEVICE_KUBECONFIG="$W/kubeconfig" GRAAL_DEVICE_NAME="$DEVICE_NAME" \
       GRAAL_DEVICE_INSTANCE_TYPES="Standard_Development_D0_v1" \
       GRAAL_DEVICE_DUMP_REQUEST="$W/query" GRAAL_DEVICE_KEEP_PATCH="$W/patch.json"
if "$AGENT" enroll 2>"$W/agent.log"; then
  DEVICE_ID="$(cat "$W/state/device.id")"; ENROLLMENT=""
  ok "3. agent: POST /devices (public route) → device $DEVICE_ID, private key stored with mode $(stat -c %a "$W/state/device.key")"
else
  ko "3. agent enroll : $(tail -n 1 "$W/agent.log")"; exit 1
fi
code="$(curl -sS -o "$W/body" -w '%{http_code}' -X POST -H "Accept: $V.device+json" -H "X-Tenant: $TENANT" \
  -F "certificate=@$W/device.p12" "$API_URL/api/v1/devices")"
if [ "$code" = "400" ]; then ok "3. the same certificate, reposted → 400 $(err)"; else ko "3. reposted certificate → $code (expected 400)"; fi
if "$AGENT" set-target 2>>"$W/agent.log"; then
  ok "3. agent: signed PATCH (v2) → kubeconfig, name and instance types set"
else
  ko "3. agent set-target : $(tail -n 1 "$W/agent.log")"; exit 1
fi

# --- 4. anti-replay, signed read --------------------------------------------------------------------
{ read -r sig; read -r tenant; read -r date; read -r nonce; read -r sha; } < "$W/query"
code="$(curl -sS -o "$W/body" -w '%{http_code}' -X PATCH \
  -H "Authorization: GRAAL-HMAC-SHA256 $sig" -H "X-Tenant: $tenant" -H "X-Graal-Date: $date" \
  -H "X-Graal-Nonce: $nonce" -H "X-Graal-Content-SHA256: $sha" -H "Accept: $V.device+json" \
  -H "Content-Type: application/json-patch+json;charset=UTF-8" --data-binary "@$W/patch.json" \
  "$API_URL/api/v1/devices/$DEVICE_ID")"
if [ "$code" = "400" ] && body | grep -q "replayed"; then
  ok "4. the same signed PATCH, REPLAYED → 400 $(err)"
else
  ko "4. replayed PATCH → $code $(err) (expected: 400 INVALID_SIGNATURE replayed)"
fi
unset GRAAL_DEVICE_DUMP_REQUEST GRAAL_DEVICE_KEEP_PATCH
if "$AGENT" status >"$W/status.json" 2>>"$W/agent.log" && jq -e --arg id "$DEVICE_ID" '.id == $id' "$W/status.json" >/dev/null 2>&1; then
  ok "4. signed GET of its record → 200 ('$(jq -r '.name' "$W/status.json")')"
else
  ko "4. signed GET: $(tail -n 1 "$W/agent.log")"
fi
code="$(call GET /api/v1/devices "$V.device+json")"
if [ "$code" = "200" ] && body | jq -e --arg id "$DEVICE_ID" '.content | map(.id) | index($id) != null' >/dev/null 2>&1; then
  ok "4. GET /devices (console token) → the device is listed"
else
  ko "4. GET /devices → $code, device absent from the list"
fi

# --- 5. a python run ON the device ------------------------------------------------------------------
# `bash` job on the python runtime IMAGE (python3 -c …), like R1 of smoke.sh: a `python` job
# takes its file from the tenant's S3, which graal-admin does not have.
code="$(call POST /api/v1/projects "$V.project+json" "{\"name\":\"device-sim-$(date +%s)\",\"description\":\"dev/devices/simulate.sh\"}")"
PROJECT="$(body | jq -r '.id // empty')"
[ -n "$PROJECT" ] || { ko "5. POST /projects → $code $(err)"; exit 1; }
img="$(setting GRAAL_RUNTIME_IMAGE_PYTHON "registry.example.com/graal-runtime/python:3.11")"
job="$(jq -n --arg img "$img" '{name: "device-python", description: "run on simulated device (dev/devices)", timeout_seconds: 300, max_retries: 0,
  options: {type: "bash", docker_image: $img, instance_type: "Standard_Development_D0_v1",
            lines: ["python3 -c \"import platform, os; print(\\\"graal-device-ok python=\\\" + platform.python_version() + \\\" uid=\\\" + str(os.getuid()))\""]}}')"
code="$(call POST "/api/v1/projects/$PROJECT/jobs" "$V.job+json" "$job")"
JOB="$(body | jq -r '.id // empty')"
[ -n "$JOB" ] || { ko "5. POST /projects/{id}/jobs → $code $(err)"; exit 1; }
t0="$(now_ms)"
code="$(call POST "/api/v1/jobs/$JOB/runs" "$V.jobrun+json" "{\"name\":\"on device\",\"device_id\":\"$DEVICE_ID\"}")"
RUN="$(body | jq -r '.id // empty')"
[ -n "$RUN" ] || { ko "5. POST /jobs/{id}/runs (device_id) → $code $(err)"; exit 1; }
if [ "$(body | jq -r '.device_id // empty')" = "$DEVICE_ID" ]; then
  ok "5. run $RUN created with device_id=$DEVICE_ID"
else
  ko "5. run $RUN created WITHOUT device_id"
fi
status="$(body | jq -r '.status // empty')"
while :; do
  case "$status" in complete|succeeded|failed) break ;; esac
  [ $(( $(now_ms) - t0 )) -lt 300000 ] || break
  sleep 5
  call GET "/api/v1/jobs/$JOB/runs/$RUN" "$V.jobrun+json" >/dev/null
  status="$(body | jq -r '.status // empty')"
done
dt=$(( ($(now_ms) - t0) / 1000 ))
if [ "$status" = "complete" ] || [ "$status" = "succeeded" ]; then
  ok "5. run on device '$status' in $dt s"
else
  ko "5. run on device '$status' after $dt s"
fi
code="$(call GET "/api/v1/jobs/$JOB/runs/$RUN/logs" "$V.log+json")"
if [ "$code" = "200" ] && body | jq -e '[.[].message] | join("\n") | test("graal-device-ok")' >/dev/null 2>&1; then
  ok "5. logs: '$(body | jq -r '[.[].message] | map(select(test("graal-device-ok")))[0]' | head -c 80)'"
else
  ko "5. logs → $code, expected output absent"
fi

# --- 6. a run WITH identity: the run Secret (ADR 0025) goes to the device cluster -------------------
# The job identity reads its files through the API (`pull-secrets-and-files`): it needs `/job/read`
# on the job and `/device/read` on the device (getTarget under ITS token: same rule as
# `Infrastructure Reader` for an infrastructure, debt 28 of backend/CLAUDE.md).
code="$(call POST /api/v1/identities "$V.identity+json" "{\"name\":\"device-sim-$(date +%s)\",\"description\":\"dev/devices/simulate.sh\"}")"
IDENTITY="$(body | jq -r '.id // empty')"
if [ -z "$IDENTITY" ]; then
  ko "6. POST /identities → $code $(err)"
else
  job2="$(jq -n --arg img "$img" --arg ident "$IDENTITY" '{name: "device-python-identity", description: "run on device with identity (dev/devices)",
    timeout_seconds: 300, max_retries: 0, identity_id: $ident,
    options: {type: "bash", docker_image: $img, instance_type: "Standard_Development_D0_v1",
              lines: ["test -f /workspace/secrets/unseal.properties && echo graal-device-secret-ok"]}}')"
  call POST "/api/v1/projects/$PROJECT/jobs" "$V.job+json" "$job2" >/dev/null
  JOB2="$(body | jq -r '.id // empty')"
  for assignment in "0000-0000-0000-0010 job $JOB2" "0000-0000-0000-0034 device $DEVICE_ID"; do
    read -r role type rid <<<"$assignment"
    call POST /api/v1/assignments "$V.assignment+json" \
      "{\"role_id\":\"$role\",\"principal_type\":\"client\",\"principal_id\":\"$IDENTITY\",\"resource_type\":\"$type\",\"resource_id\":\"$rid\"}" >/dev/null
    ASSIGNMENTS+=("$(body | jq -r '.id // empty')")
  done
  # ADR 0025 "external cluster": the job identity only goes to a TRUSTED device.
  code="$(call POST "/api/v1/jobs/$JOB2/runs" "$V.jobrun+json" "{\"name\":\"refused\",\"device_id\":\"$DEVICE_ID\"}")"
  if [ "$code" = "400" ] && body | jq -e '.code == "DEVICE_NOT_TRUSTED"' >/dev/null 2>&1; then
    ok "6. run with identity to a NON-trusted device → 400 DEVICE_NOT_TRUSTED"
  else
    ko "6. run with identity to a non-trusted device → $code $(err) (expected: 400 DEVICE_NOT_TRUSTED)"
  fi
  # Only the platform administrator marks a device trusted (platform-admin token of the admin realm).
  code="$(call PATCH "/api/v1/devices/$DEVICE_ID" "$V.device+json" '[{"op":"replace","path":"/trusted","value":true}]' 'application/json-patch+json;charset=UTF-8')"
  if [ "$code" = "200" ] && body | jq -e '.trusted == true' >/dev/null 2>&1; then
    ok "6. device marked trusted by the platform administrator"
  else
    ko "6. PATCH trusted → $code $(err)"
  fi
  t0="$(now_ms)"
  call POST "/api/v1/jobs/$JOB2/runs" "$V.jobrun+json" "{\"name\":\"on device, with identity\",\"device_id\":\"$DEVICE_ID\"}" >/dev/null
  RUN2="$(body | jq -r '.id // empty')"
  status="$(body | jq -r '.status // empty')"
  while [ -n "$RUN2" ]; do
    case "$status" in complete|succeeded|failed) break ;; esac
    [ $(( $(now_ms) - t0 )) -lt 300000 ] || break
    sleep 5
    call GET "/api/v1/jobs/$JOB2/runs/$RUN2" "$V.jobrun+json" >/dev/null
    status="$(body | jq -r '.status // empty')"
  done
  # The Job and its Secret, read on the device cluster (here k3d, through the host context).
  kjob="$(kubectl --context k3d-graal -n graal-run get jobs -l "run_id=$RUN2" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  owner="$(kubectl --context k3d-graal -n graal-run get secret "${kjob%-job}-run-credentials" \
    -o jsonpath='{.metadata.ownerReferences[0].kind}/{.metadata.ownerReferences[0].name}' 2>/dev/null)"
  call GET "/api/v1/jobs/$JOB2/runs/$RUN2/logs" "$V.log+json" >/dev/null
  if [ "$status" = "complete" ] && body | jq -e '[.[].message] | join("\n") | test("graal-device-secret-ok")' >/dev/null 2>&1 \
     && [ "$owner" = "Job/$kjob" ]; then
    ok "6. run $RUN2 with identity '$status' in $(( ($(now_ms) - t0) / 1000 )) s: Secret ${kjob%-job}-run-credentials on the device cluster, owned by $owner, unseal.properties dropped"
  else
    ko "6. run with identity '$status', run Secret: '${owner:-absent}' (Job ${kjob:-absent})"
  fi
fi

if [ "$FAILURES" -eq 0 ]; then
  printf '%s\n' "${C_GREEN}${C_BOLD}simulated device: all green${C_OFF} (device $DEVICE_ID, run $RUN)"
  exit 0
fi
printf '%s\n' "${C_RED}${C_BOLD}simulated device: $FAILURES failure(s)${C_OFF}"
exit 1
