#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Enrollment agent of a graal device (ADR 0027). POSIX sh: runs under dash, busybox ash, bash.
#
#   graal-device-agent.sh [run]                  enrolls the device if it is not, then (re)sets its target
#   graal-device-agent.sh enroll                 POST /devices with the enrollment certificate (PKCS#12)
#   graal-device-agent.sh set-target             signed PATCH: name, kubeconfig, instance types
#   graal-device-agent.sh status                 signed GET of the device record
#   graal-device-agent.sh request <METHOD> <PATH> [<body file>]   any signed request
#   graal-device-agent.sh kubeconfig             builds the kubeconfig of the graal-api ServiceAccount of the local k3s
#
# Ported from team/client/itx/usb/2-startup-script/2-register.sh (legacy), WITHOUT what had no business
# there: no credential (Loki, MinIO) is read or sent, no bootstrap token tied to
# cluster-admin (the legacy created `clusterrolebinding --clusterrole=cluster-admin`), no `set -x` nor
# `curl -vvv` (the private key and the signature ended up in the log), and every request is signed
# in the v2 format (method, path, date, nonce, body digest) — the legacy signature, over
# "<id>\n", is refused by graal-api.
#
# Variables (none is a versioned secret; the private key only exists in the local state):
#   GRAAL_API                 API URL (origin, without path), e.g. https://api.graal.example.
#                             Default: extension 2.5.4.87 of the enrollment certificate.
#   GRAAL_DEVICE_P12          enrollment certificate (PKCS#12, empty password), that of POST /enrollments
#                             (device_certificate field, decoded from base64). Default /etc/graal/device.p12
#   GRAAL_DEVICE_STATE_DIR    local state: device.id, device.key (0600), tenant, api. Default /var/lib/graal-device
#   GRAAL_DEVICE_KUBECONFIG   kubeconfig that graal-api will use to reach THIS cluster. Default $STATE/kubeconfig
#   GRAAL_DEVICE_NAME         name shown in the console. Default: the host name
#   GRAAL_DEVICE_INSTANCE_TYPES  allowed instance types, comma separated (optional)
#   GRAAL_DEVICE_CURL_OPTS    additional curl options, e.g. "--cacert /etc/graal/ca.pem"
#   For `kubeconfig`: GRAAL_DEVICE_APISERVER (e.g. https://10.75.0.2:6443, the WireGuard address),
#   GRAAL_DEVICE_SA_NAMESPACE (graal), GRAAL_DEVICE_SA (graal-api), GRAAL_DEVICE_RUN_NAMESPACE (graal-run),
#   GRAAL_DEVICE_SA_DURATION (720h: renewed at every `run`, hence every day by graal-device-agent.timer), KUBECTL (kubectl; "k3s kubectl" on a k3s appliance).
set -eu

P12="${GRAAL_DEVICE_P12:-/etc/graal/device.p12}"
STATE="${GRAAL_DEVICE_STATE_DIR:-/var/lib/graal-device}"
KUBECONFIG_OUT="${GRAAL_DEVICE_KUBECONFIG:-$STATE/kubeconfig}"
CURL_OPTS="${GRAAL_DEVICE_CURL_OPTS:-}"
VND="application/vnd.graal.systems.v1.device+json"
EMPTY_SHA256="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
PEM_LABEL="PRIVATE KEY"

log() { printf '%s [graal-device-agent] %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >&2; }
die() { log "FAILED: $*"; exit 1; }
need() { for c in "$@"; do command -v "$c" >/dev/null 2>&1 || die "required command not found: $c"; done; }

need curl openssl jq sed awk base64 date fold

umask 077
mkdir -p "$STATE"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/graal-device.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT INT TERM

# --- the enrollment certificate ------------------------------------------------------------------

# The certificate (PEM) contained in the PKCS#12. BouncyCastle encrypts the certificate bags with
# RC2-40: OpenSSL 3 then requires -legacy; we try without, then with.
p12_certificate() {
  [ -f "$P12" ] || die "enrollment certificate missing: $P12 (GRAAL_DEVICE_P12)"
  openssl pkcs12 -in "$P12" -nokeys -passin pass: -out "$TMP/cert.pem" 2>/dev/null \
    || openssl pkcs12 -legacy -in "$P12" -nokeys -passin pass: -out "$TMP/cert.pem" 2>/dev/null \
    || die "unreadable PKCS#12: $P12 (empty password expected)"
}

# cert_extension <oid> → UTF-8 value of the extension, empty if absent. Read with asn1parse (the
# openssl text output prefixes the values with two DER bytes: the legacy cut them by hand).
cert_extension() {
  openssl asn1parse -in "$TMP/cert.pem" > "$TMP/asn1" 2>/dev/null || return 0
  _off="$(awk -v oid="$1" '
    index($0, ":" oid) || (oid == "2.5.4.97" && index($0, ":organizationIdentifier")) \
      || (oid == "2.5.4.45" && index($0, ":x500UniqueIdentifier")) { hit = 1; next }
    hit && /OCTET STRING/ { sub(/:.*/, "", $1); print $1; exit }' "$TMP/asn1")"
  [ -n "$_off" ] || return 0
  openssl asn1parse -in "$TMP/cert.pem" -strparse "$_off" 2>/dev/null | sed -n 's/.*UTF8STRING *://p' | head -n 1
}

# --- local state ---------------------------------------------------------------------------------

state_get() { if [ -f "$STATE/$1" ]; then cat "$STATE/$1"; fi; }
state_set() { printf '%s' "$2" > "$STATE/$1"; chmod 600 "$STATE/$1"; }

api() {
  _api="${GRAAL_API:-$(state_get api)}"
  [ -n "$_api" ] || die "unknown API URL: set GRAAL_API (the certificate does not carry extension 2.5.4.87)"
  printf '%s' "${_api%/}"
}

# --- signed request (GRAAL-DEVICE-V2 format, ADR 0027) -------------------------------------------

# signed <METHOD> <PATH> [<body file>] → response body on stdout; HTTP code in
# $TMP/code. The signature covers method, path, tenant, date, nonce and body digest:
# replayed, or with another body, it is refused.
signed() {
  _method="$1"; _path="$2"; _body="${3:-}"
  _id="$(state_get device.id)"; _tenant="$(state_get tenant)"
  { [ -n "$_id" ] && [ -f "$STATE/device.key" ]; } || die "device not enrolled (state missing in $STATE): run 'enroll'"
  _date="$(date +%s)"
  _nonce="$(openssl rand -hex 16)"
  if [ -n "$_body" ]; then
    _sha="$(openssl dgst -sha256 -r "$_body" | awk '{print $1}')"
  else
    _sha="$EMPTY_SHA256"
  fi
  printf 'GRAAL-DEVICE-V2\n%s\n%s\n%s\n%s\n%s\n%s' "$_method" "$_path" "$_tenant" "$_date" "$_nonce" "$_sha" > "$TMP/payload"
  _sig="$(openssl dgst -sha256 -sign "$STATE/device.key" "$TMP/payload" | openssl base64 -A)"
  # For whoever wants to prove the anti-replay (dev/devices/simulate.sh): the request as sent.
  if [ -n "${GRAAL_DEVICE_DUMP_REQUEST:-}" ]; then
    printf '%s\n%s\n%s\n%s\n%s\n' "$_sig" "$_tenant" "$_date" "$_nonce" "$_sha" > "$GRAAL_DEVICE_DUMP_REQUEST"
  fi
  # shellcheck disable=SC2086  # CURL_OPTS is a list of options, split on purpose
  if [ -n "$_body" ]; then
    curl -sS $CURL_OPTS -o "$TMP/response" -w '%{http_code}' -X "$_method" \
      -H "Authorization: GRAAL-HMAC-SHA256 $_sig" -H "X-Tenant: $_tenant" \
      -H "X-Graal-Date: $_date" -H "X-Graal-Nonce: $_nonce" -H "X-Graal-Content-SHA256: $_sha" \
      -H "Accept: $VND" -H "Content-Type: application/json-patch+json;charset=UTF-8" \
      --data-binary "@$_body" "$(api)$_path" > "$TMP/code" || printf '000' > "$TMP/code"
  else
    curl -sS $CURL_OPTS -o "$TMP/response" -w '%{http_code}' -X "$_method" \
      -H "Authorization: GRAAL-HMAC-SHA256 $_sig" -H "X-Tenant: $_tenant" \
      -H "X-Graal-Date: $_date" -H "X-Graal-Nonce: $_nonce" -H "Accept: $VND" \
      "$(api)$_path" > "$TMP/code" || printf '000' > "$TMP/code"
  fi
  cat "$TMP/response"
}

http_ok() { case "$(cat "$TMP/code")" in 2??) return 0 ;; *) return 1 ;; esac; }
http_error() { jq -r '(.code // "") + " " + (.message // "")' "$TMP/response" 2>/dev/null || head -c 300 "$TMP/response"; }

# --- subcommands -------------------------------------------------------------------------------

cmd_enroll() {
  p12_certificate
  _tenant="$(cert_extension 2.5.4.97)"
  [ -n "$_tenant" ] || die "the certificate carries no tenant (2.5.4.97)"
  _api_cert="$(cert_extension 2.5.4.87)"
  [ -n "${GRAAL_API:-}" ] || [ -n "$_api_cert" ] || die "unknown API URL: neither GRAAL_API nor extension 2.5.4.87"
  state_set tenant "$_tenant"
  state_set api "${GRAAL_API:-$_api_cert}"
  log "enrolling with $(api) for tenant $_tenant"
  # shellcheck disable=SC2086
  _code="$(curl -sS $CURL_OPTS -o "$TMP/response" -w '%{http_code}' -X POST \
    -H "Accept: $VND" -H "X-Tenant: $_tenant" -F "certificate=@$P12" "$(api)/api/v1/devices")" || _code=000
  case "$_code" in
    2??) ;;
    *) die "POST /devices: HTTP $_code — $(http_error)" ;;
  esac
  _id="$(jq -r '.id // empty' "$TMP/response")"
  [ -n "$_id" ] || die "POST /devices returned no identifier"
  # The private key is returned ONLY once: we store it before anything else. The received PEM fits
  # on one line; we wrap it at 64 columns for all OpenSSL readers.
  jq -r '.private_key // empty' "$TMP/response" \
    | sed -e "s/-----BEGIN $PEM_LABEL-----//" -e "s/-----END $PEM_LABEL-----//" | tr -d ' \n\r' \
    | fold -w 64 > "$TMP/key.b64"
  [ -s "$TMP/key.b64" ] || die "POST /devices returned no private key"
  { printf -- '-----BEGIN %s-----\n' "$PEM_LABEL"; cat "$TMP/key.b64"; printf '\n-----END %s-----\n' "$PEM_LABEL"; } > "$STATE/device.key"
  chmod 600 "$STATE/device.key"
  rm -f "$TMP/response" "$TMP/key.b64"
  openssl pkey -in "$STATE/device.key" -noout 2>/dev/null || die "received private key unreadable"
  state_set device.id "$_id"
  log "device enrolled: $_id (private key in $STATE/device.key, 0600). The enrollment certificate is consumed."
}

cmd_set_target() {
  [ -f "$KUBECONFIG_OUT" ] || die "kubeconfig missing: $KUBECONFIG_OUT (GRAAL_DEVICE_KUBECONFIG, or 'kubeconfig' to build it)"
  _name="${GRAAL_DEVICE_NAME:-$(hostname 2>/dev/null || cat /etc/hostname)}"
  _context="$(sed -n 's/^current-context: *//p' "$KUBECONFIG_OUT" | head -n 1)"
  if [ -n "${GRAAL_DEVICE_INSTANCE_TYPES:-}" ]; then
    _types="$(printf '%s' "$GRAAL_DEVICE_INSTANCE_TYPES" | jq -R -c 'split(",") | map(select(length > 0))')"
  else
    _types="null"
  fi
  # The kubeconfig never goes through the command line (visible in ps): jq reads it on stdin.
  base64 < "$KUBECONFIG_OUT" | tr -d '\n' | jq -R -c --arg name "$_name" --arg ctx "${_context:-default}" --argjson types "$_types" '
    [ {op: "replace", path: "/name", value: $name},
      {op: "add", path: "/target", value: {type: "kubernetes", subtype: "baremetal", mode: "kubeconfig",
                                            context: $ctx, kubeconfig: ("base64:" + .)}} ]
    + (if $types == null then [] else [{op: "add", path: "/allowed_instance_types", value: $types}] end)' > "$TMP/patch.json"
  signed PATCH "/api/v1/devices/$(state_get device.id)" "$TMP/patch.json" > /dev/null
  if [ -n "${GRAAL_DEVICE_KEEP_PATCH:-}" ]; then cp "$TMP/patch.json" "$GRAAL_DEVICE_KEEP_PATCH"; fi
  rm -f "$TMP/patch.json"
  http_ok || die "PATCH /devices/$(state_get device.id): HTTP $(cat "$TMP/code") — $(http_error)"
  log "target set: device $(state_get device.id), name '$_name', context ${_context:-default}"
}

cmd_status() {
  signed GET "/api/v1/devices/$(state_get device.id)"
  printf '\n'
  http_ok || die "GET /devices/$(state_get device.id): HTTP $(cat "$TMP/code") — $(http_error)"
}

cmd_request() {
  [ $# -ge 2 ] || die "usage: request <METHOD> <PATH> [<body file>]"
  signed "$@"
  printf '\n'
  http_ok || die "$1 $2: HTTP $(cat "$TMP/code") — $(http_error)"
}

# The kubeconfig graal-api will use: a ServiceAccount token BOUNDED to the run namespace
# (Role graal-scheduler, manifest k3s/graal-device-rbac.yaml), never cluster-admin.
cmd_kubeconfig() {
  _kubectl="${KUBECTL:-kubectl}"
  _server="${GRAAL_DEVICE_APISERVER:?GRAAL_DEVICE_APISERVER required, ex. https://<address WireGuard>:6443}"
  _ns="${GRAAL_DEVICE_SA_NAMESPACE:-graal}"; _sa="${GRAAL_DEVICE_SA:-graal-api}"
  _runns="${GRAAL_DEVICE_RUN_NAMESPACE:-graal-run}"
  # shellcheck disable=SC2086
  _sajwt="$($_kubectl -n "$_ns" create token "$_sa" --duration="${GRAAL_DEVICE_SA_DURATION:-720h}")" \
    || die "cannot issue a token for $_ns/$_sa (manifest k3s/graal-device-rbac.yaml applied?)"
  # shellcheck disable=SC2086
  _ca="$($_kubectl config view --minify --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')"
  [ -n "$_ca" ] || die "certificate-authority-data not found in the local configuration"
  cat > "$KUBECONFIG_OUT" <<EOF
apiVersion: v1
kind: Config
clusters:
  - name: device
    cluster:
      server: $_server
      certificate-authority-data: $_ca
users:
  - name: $_sa
    user:
      token: $_sajwt
contexts:
  - name: device
    context:
      cluster: device
      user: $_sa
      namespace: $_runns
current-context: device
EOF
  chmod 600 "$KUBECONFIG_OUT"
  log "kubeconfig written: $KUBECONFIG_OUT (SA $_ns/$_sa, server $_server)"
}

case "${1:-run}" in
  run)
    # At every startup: enrollment if it has not happened, kubeconfig token renewed if
    # the apiserver address is known, then target set again (idempotent).
    if [ -z "$(state_get device.id)" ]; then cmd_enroll; fi
    if [ -n "${GRAAL_DEVICE_APISERVER:-}" ]; then cmd_kubeconfig; fi
    cmd_set_target ;;
  enroll) cmd_enroll ;;
  set-target) cmd_set_target ;;
  status) cmd_status ;;
  request) shift; cmd_request "$@" ;;
  kubeconfig) cmd_kubeconfig ;;
  -h|--help|help) sed -n '2,9p' "$0" ;;
  *) die "unknown subcommand: $1 (help)" ;;
esac
