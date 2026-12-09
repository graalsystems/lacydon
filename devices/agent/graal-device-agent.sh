#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Agent d'enrôlement d'un device graal (ADR 0027). POSIX sh : tourne sous dash, busybox ash, bash.
#
#   graal-device-agent.sh [run]                  enrôle le device s'il ne l'est pas, puis (re)pose sa cible
#   graal-device-agent.sh enroll                 POST /devices avec le certificat d'enrôlement (PKCS#12)
#   graal-device-agent.sh set-target             PATCH signé : nom, kubeconfig, types d'instance
#   graal-device-agent.sh status                 GET signé de la fiche du device
#   graal-device-agent.sh request <MÉTHODE> <CHEMIN> [<fichier du corps>]   requête signée quelconque
#   graal-device-agent.sh kubeconfig             fabrique le kubeconfig du ServiceAccount graal-api du k3s local
#
# Porté de team/client/itx/usb/2-startup-script/2-register.sh (legacy), SANS ce qui n'avait rien à y
# faire : aucun identifiant (Loki, MinIO) n'est lu ni envoyé, aucun jeton d'amorçage lié à
# cluster-admin (le legacy créait `clusterrolebinding --clusterrole=cluster-admin`), aucun `set -x` ni
# `curl -vvv` (la clé privée et la signature sortaient dans le journal), et chaque requête est signée
# au format v2 (méthode, chemin, date, nonce, empreinte du corps) — la signature du legacy, sur
# "<id>\n", est refusée par graal-api.
#
# Variables (aucune n'est un secret versionné ; la clé privée n'existe que dans l'état local) :
#   GRAAL_API                 URL de l'API (origine, sans chemin), ex. https://api.graal.example.
#                             Défaut : l'extension 2.5.4.87 du certificat d'enrôlement.
#   GRAAL_DEVICE_P12          certificat d'enrôlement (PKCS#12, mot de passe vide), celui de POST /enrollments
#                             (champ device_certificate, décodé du base64). Défaut /etc/graal/device.p12
#   GRAAL_DEVICE_STATE_DIR    état local : device.id, device.key (0600), tenant, api. Défaut /var/lib/graal-device
#   GRAAL_DEVICE_KUBECONFIG   kubeconfig que graal-api utilisera pour joindre CE cluster. Défaut $STATE/kubeconfig
#   GRAAL_DEVICE_NAME         nom affiché dans la console. Défaut : le nom d'hôte
#   GRAAL_DEVICE_INSTANCE_TYPES  types d'instance autorisés, séparés par des virgules (facultatif)
#   GRAAL_DEVICE_CURL_OPTS    options curl supplémentaires, ex. "--cacert /etc/graal/ca.pem"
#   Pour `kubeconfig` : GRAAL_DEVICE_APISERVER (ex. https://10.75.0.2:6443, l'adresse WireGuard),
#   GRAAL_DEVICE_SA_NAMESPACE (graal), GRAAL_DEVICE_SA (graal-api), GRAAL_DEVICE_RUN_NAMESPACE (graal-run),
#   GRAAL_DEVICE_SA_DURATION (720h : renouvelé à chaque `run`, donc chaque jour par graal-device-agent.timer), KUBECTL (kubectl ; « k3s kubectl » sur une appliance k3s).
set -eu

P12="${GRAAL_DEVICE_P12:-/etc/graal/device.p12}"
STATE="${GRAAL_DEVICE_STATE_DIR:-/var/lib/graal-device}"
KUBECONFIG_OUT="${GRAAL_DEVICE_KUBECONFIG:-$STATE/kubeconfig}"
CURL_OPTS="${GRAAL_DEVICE_CURL_OPTS:-}"
VND="application/vnd.graal.systems.v1.device+json"
EMPTY_SHA256="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
PEM_LABEL="PRIVATE KEY"

log() { printf '%s [graal-device-agent] %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >&2; }
die() { log "ÉCHEC : $*"; exit 1; }
need() { for c in "$@"; do command -v "$c" >/dev/null 2>&1 || die "commande requise introuvable : $c"; done; }

need curl openssl jq sed awk base64 date fold

umask 077
mkdir -p "$STATE"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/graal-device.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT INT TERM

# --- le certificat d'enrôlement ------------------------------------------------------------------

# Le certificat (PEM) contenu dans le PKCS#12. BouncyCastle chiffre les sacs de certificats en
# RC2-40 : OpenSSL 3 exige alors -legacy ; on essaie sans, puis avec.
p12_certificate() {
  [ -f "$P12" ] || die "certificat d'enrôlement absent : $P12 (GRAAL_DEVICE_P12)"
  openssl pkcs12 -in "$P12" -nokeys -passin pass: -out "$TMP/cert.pem" 2>/dev/null \
    || openssl pkcs12 -legacy -in "$P12" -nokeys -passin pass: -out "$TMP/cert.pem" 2>/dev/null \
    || die "PKCS#12 illisible : $P12 (mot de passe vide attendu)"
}

# cert_extension <oid> → valeur UTF-8 de l'extension, vide si absente. Lecture par asn1parse (la
# sortie texte d'openssl préfixe les valeurs de deux octets de DER : le legacy les coupait à la main).
cert_extension() {
  openssl asn1parse -in "$TMP/cert.pem" > "$TMP/asn1" 2>/dev/null || return 0
  _off="$(awk -v oid="$1" '
    index($0, ":" oid) || (oid == "2.5.4.97" && index($0, ":organizationIdentifier")) \
      || (oid == "2.5.4.45" && index($0, ":x500UniqueIdentifier")) { hit = 1; next }
    hit && /OCTET STRING/ { sub(/:.*/, "", $1); print $1; exit }' "$TMP/asn1")"
  [ -n "$_off" ] || return 0
  openssl asn1parse -in "$TMP/cert.pem" -strparse "$_off" 2>/dev/null | sed -n 's/.*UTF8STRING *://p' | head -n 1
}

# --- état local ----------------------------------------------------------------------------------

state_get() { if [ -f "$STATE/$1" ]; then cat "$STATE/$1"; fi; }
state_set() { printf '%s' "$2" > "$STATE/$1"; chmod 600 "$STATE/$1"; }

api() {
  _api="${GRAAL_API:-$(state_get api)}"
  [ -n "$_api" ] || die "URL de l'API inconnue : poser GRAAL_API (le certificat ne porte pas l'extension 2.5.4.87)"
  printf '%s' "${_api%/}"
}

# --- requête signée (format GRAAL-DEVICE-V2, ADR 0027) --------------------------------------------

# signed <MÉTHODE> <CHEMIN> [<fichier du corps>] → corps de la réponse sur stdout ; code HTTP dans
# $TMP/code. La signature couvre méthode, chemin, locataire, date, nonce et empreinte du corps :
# rejouée, ou avec un autre corps, elle est refusée.
signed() {
  _method="$1"; _path="$2"; _body="${3:-}"
  _id="$(state_get device.id)"; _tenant="$(state_get tenant)"
  { [ -n "$_id" ] && [ -f "$STATE/device.key" ]; } || die "device non enrôlé (état absent dans $STATE) : lancer « enroll »"
  _date="$(date +%s)"
  _nonce="$(openssl rand -hex 16)"
  if [ -n "$_body" ]; then
    _sha="$(openssl dgst -sha256 -r "$_body" | awk '{print $1}')"
  else
    _sha="$EMPTY_SHA256"
  fi
  printf 'GRAAL-DEVICE-V2\n%s\n%s\n%s\n%s\n%s\n%s' "$_method" "$_path" "$_tenant" "$_date" "$_nonce" "$_sha" > "$TMP/payload"
  _sig="$(openssl dgst -sha256 -sign "$STATE/device.key" "$TMP/payload" | openssl base64 -A)"
  # Pour qui veut prouver l'anti-rejeu (dev/devices/simulate.sh) : la requête telle qu'envoyée.
  if [ -n "${GRAAL_DEVICE_DUMP_REQUEST:-}" ]; then
    printf '%s\n%s\n%s\n%s\n%s\n' "$_sig" "$_tenant" "$_date" "$_nonce" "$_sha" > "$GRAAL_DEVICE_DUMP_REQUEST"
  fi
  # shellcheck disable=SC2086  # CURL_OPTS est une liste d'options, découpée à dessein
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

# --- sous-commandes ------------------------------------------------------------------------------

cmd_enroll() {
  p12_certificate
  _tenant="$(cert_extension 2.5.4.97)"
  [ -n "$_tenant" ] || die "le certificat ne porte pas de locataire (2.5.4.97)"
  _api_cert="$(cert_extension 2.5.4.87)"
  [ -n "${GRAAL_API:-}" ] || [ -n "$_api_cert" ] || die "URL de l'API inconnue : ni GRAAL_API ni extension 2.5.4.87"
  state_set tenant "$_tenant"
  state_set api "${GRAAL_API:-$_api_cert}"
  log "enrôlement auprès de $(api) pour le locataire $_tenant"
  # shellcheck disable=SC2086
  _code="$(curl -sS $CURL_OPTS -o "$TMP/response" -w '%{http_code}' -X POST \
    -H "Accept: $VND" -H "X-Tenant: $_tenant" -F "certificate=@$P12" "$(api)/api/v1/devices")" || _code=000
  case "$_code" in
    2??) ;;
    *) die "POST /devices : HTTP $_code — $(http_error)" ;;
  esac
  _id="$(jq -r '.id // empty' "$TMP/response")"
  [ -n "$_id" ] || die "POST /devices n'a pas rendu d'identifiant"
  # La clé privée n'est rendue QU'UNE fois : on la range avant toute autre chose. Le PEM reçu tient
  # sur une ligne ; on le replie à 64 colonnes pour tous les lecteurs d'OpenSSL.
  jq -r '.private_key // empty' "$TMP/response" \
    | sed -e "s/-----BEGIN $PEM_LABEL-----//" -e "s/-----END $PEM_LABEL-----//" | tr -d ' \n\r' \
    | fold -w 64 > "$TMP/key.b64"
  [ -s "$TMP/key.b64" ] || die "POST /devices n'a pas rendu de clé privée"
  { printf -- '-----BEGIN %s-----\n' "$PEM_LABEL"; cat "$TMP/key.b64"; printf '\n-----END %s-----\n' "$PEM_LABEL"; } > "$STATE/device.key"
  chmod 600 "$STATE/device.key"
  rm -f "$TMP/response" "$TMP/key.b64"
  openssl pkey -in "$STATE/device.key" -noout 2>/dev/null || die "clé privée reçue illisible"
  state_set device.id "$_id"
  log "device enrôlé : $_id (clé privée dans $STATE/device.key, 0600). Le certificat d'enrôlement est consommé."
}

cmd_set_target() {
  [ -f "$KUBECONFIG_OUT" ] || die "kubeconfig absent : $KUBECONFIG_OUT (GRAAL_DEVICE_KUBECONFIG, ou « kubeconfig » pour le fabriquer)"
  _name="${GRAAL_DEVICE_NAME:-$(hostname 2>/dev/null || cat /etc/hostname)}"
  _context="$(sed -n 's/^current-context: *//p' "$KUBECONFIG_OUT" | head -n 1)"
  if [ -n "${GRAAL_DEVICE_INSTANCE_TYPES:-}" ]; then
    _types="$(printf '%s' "$GRAAL_DEVICE_INSTANCE_TYPES" | jq -R -c 'split(",") | map(select(length > 0))')"
  else
    _types="null"
  fi
  # Le kubeconfig ne passe jamais par la ligne de commande (visible dans ps) : jq le lit sur stdin.
  base64 < "$KUBECONFIG_OUT" | tr -d '\n' | jq -R -c --arg name "$_name" --arg ctx "${_context:-default}" --argjson types "$_types" '
    [ {op: "replace", path: "/name", value: $name},
      {op: "add", path: "/target", value: {type: "kubernetes", subtype: "baremetal", mode: "kubeconfig",
                                            context: $ctx, kubeconfig: ("base64:" + .)}} ]
    + (if $types == null then [] else [{op: "add", path: "/allowed_instance_types", value: $types}] end)' > "$TMP/patch.json"
  signed PATCH "/api/v1/devices/$(state_get device.id)" "$TMP/patch.json" > /dev/null
  if [ -n "${GRAAL_DEVICE_KEEP_PATCH:-}" ]; then cp "$TMP/patch.json" "$GRAAL_DEVICE_KEEP_PATCH"; fi
  rm -f "$TMP/patch.json"
  http_ok || die "PATCH /devices/$(state_get device.id) : HTTP $(cat "$TMP/code") — $(http_error)"
  log "cible posée : device $(state_get device.id), nom « $_name », contexte ${_context:-default}"
}

cmd_status() {
  signed GET "/api/v1/devices/$(state_get device.id)"
  printf '\n'
  http_ok || die "GET /devices/$(state_get device.id) : HTTP $(cat "$TMP/code") — $(http_error)"
}

cmd_request() {
  [ $# -ge 2 ] || die "usage : request <MÉTHODE> <CHEMIN> [<fichier du corps>]"
  signed "$@"
  printf '\n'
  http_ok || die "$1 $2 : HTTP $(cat "$TMP/code") — $(http_error)"
}

# Le kubeconfig que graal-api utilisera : un jeton de ServiceAccount BORNÉ au namespace des runs
# (Role graal-scheduler, manifeste k3s/graal-device-rbac.yaml), jamais cluster-admin.
cmd_kubeconfig() {
  _kubectl="${KUBECTL:-kubectl}"
  _server="${GRAAL_DEVICE_APISERVER:?GRAAL_DEVICE_APISERVER requis, ex. https://<adresse WireGuard>:6443}"
  _ns="${GRAAL_DEVICE_SA_NAMESPACE:-graal}"; _sa="${GRAAL_DEVICE_SA:-graal-api}"
  _runns="${GRAAL_DEVICE_RUN_NAMESPACE:-graal-run}"
  # shellcheck disable=SC2086
  _sajwt="$($_kubectl -n "$_ns" create token "$_sa" --duration="${GRAAL_DEVICE_SA_DURATION:-720h}")" \
    || die "impossible d'émettre un jeton pour $_ns/$_sa (manifeste k3s/graal-device-rbac.yaml appliqué ?)"
  # shellcheck disable=SC2086
  _ca="$($_kubectl config view --minify --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')"
  [ -n "$_ca" ] || die "certificate-authority-data introuvable dans la configuration locale"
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
  log "kubeconfig écrit : $KUBECONFIG_OUT (SA $_ns/$_sa, serveur $_server)"
}

case "${1:-run}" in
  run)
    # À chaque démarrage : enrôlement s'il n'a pas eu lieu, jeton du kubeconfig renouvelé si
    # l'adresse de l'apiserver est connue, puis cible reposée (idempotent).
    if [ -z "$(state_get device.id)" ]; then cmd_enroll; fi
    if [ -n "${GRAAL_DEVICE_APISERVER:-}" ]; then cmd_kubeconfig; fi
    cmd_set_target ;;
  enroll) cmd_enroll ;;
  set-target) cmd_set_target ;;
  status) cmd_status ;;
  request) shift; cmd_request "$@" ;;
  kubeconfig) cmd_kubeconfig ;;
  -h|--help|help) sed -n '2,9p' "$0" ;;
  *) die "sous-commande inconnue : $1 (help)" ;;
esac
