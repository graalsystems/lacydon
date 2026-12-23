# ADR 0112: the platform's `connection-token` init container obtains the OAuth token of each http connection
# LINKED to the job (oauth2-client-credentials, oauth2-jwt-bearer) and writes it into the in-memory volume
# /graal-tokens, which the main container mounts read-only. FIXED script (included as is by job.yaml.ftl,
# without interpolation): everything arrives through the environment, GRAAL_OAUTH_COUNT then, for n =
# 0..COUNT-1, GRAAL_OAUTH_<n>_{GRANT,URL,CLIENT,SCOPE,NAME,HEADER,EXPIRES} in clear text and
# GRAAL_OAUTH_<n>_PROOF (client secret or assertion signed by graal-api) by secretKeyRef of the run's Secret,
# read by THIS container alone. The proof is passed to curl through standard input, never as an argument; no
# shell execution trace, no response body, no token in the log: on failure, the variable name, the HTTP
# status and the filtered OAuth error code. A failure makes the run fail before the main container.
# Tools: bash, curl, jq (toolbox image). Run in real bash by ConnectionTokenScriptTest.
set -euo pipefail
umask 027
OUT=${GRAAL_OAUTH_OUT:-/graal-tokens}
RESPONSE="$OUT/.response"
trap 'rm -f "$RESPONSE"' EXIT

fail() {
  echo "connection-token: $1: $2" >&2
  exit 1
}

count=${GRAAL_OAUTH_COUNT:-0}
case "$count" in ''|*[!0-9]*) fail "GRAAL_OAUTH_COUNT" "not a number" ;; esac

n=0
while [ "$n" -lt "$count" ]; do
  v="GRAAL_OAUTH_${n}_NAME"; name=${!v:-}
  v="GRAAL_OAUTH_${n}_HEADER"; header=${!v:-}
  v="GRAAL_OAUTH_${n}_EXPIRES"; expires=${!v:-}
  v="GRAAL_OAUTH_${n}_GRANT"; grant=${!v:-}
  v="GRAAL_OAUTH_${n}_URL"; url=${!v:-}
  v="GRAAL_OAUTH_${n}_CLIENT"; client=${!v:-}
  v="GRAAL_OAUTH_${n}_SCOPE"; scope=${!v:-}
  v="GRAAL_OAUTH_${n}_PROOF"; proof=${!v:-}
  for x in "$name" "$header" "$expires"; do
    case "$x" in ''|[!A-Z]*|*[!A-Z0-9_]*) fail "binding $n" "invalid variable name" ;; esac
  done
  case "$url" in https://*) ;; *) fail "$name" "the token URL must be https" ;; esac
  [ -n "$proof" ] || fail "$name" "no client credential in the Secret of the run"

  # -q FIRST: no ~/.curlrc is added to the options; --globoff: neither [] nor {} interpreted in the URL.
  args=(-q --globoff --silent --show-error --proto '=https' --tlsv1.2 --connect-timeout 10 --max-time 30 --max-filesize 1048576
        --request POST --header 'Accept: application/json' --output "$RESPONSE" --write-out '%{http_code}')
  case "$grant" in
    client_credentials)
      [ -n "$client" ] || fail "$name" "no client id"
      args+=(--data-urlencode 'grant_type=client_credentials' --data-urlencode "client_id=$client")
      if [ -n "$scope" ]; then args+=(--data-urlencode "scope=$scope"); fi
      args+=(--data-urlencode 'client_secret@-')
      ;;
    urn:ietf:params:oauth:grant-type:jwt-bearer)
      args+=(--data-urlencode "grant_type=$grant" --data-urlencode 'assertion@-')
      ;;
    *) fail "$name" "unknown grant type" ;;
  esac

  attempt=1
  while :; do
    rc=0
    status=$(printf '%s' "$proof" | curl "${args[@]}" -- "$url") || rc=$?
    if [ "$rc" -eq 0 ] && [[ "$status" =~ ^2[0-9][0-9]$ ]]; then break; fi
    # Network failure, 429 or 5xx: two more attempts, nothing else (a 4xx does not change on retry).
    if [ "$attempt" -lt 3 ] && { [ "$rc" -ne 0 ] || [ "$status" = 429 ] || [ "${status:0:1}" = 5 ]; }; then
      sleep "$attempt"
      attempt=$((attempt + 1))
      continue
    fi
    if [ "$rc" -ne 0 ] && { [ -z "$status" ] || [ "$status" = 000 ]; }; then
      fail "$name" "the token endpoint is unreachable (curl exit $rc)"
    fi
    err=$(jq -r 'if (.error|type) == "string" then .error else empty end' "$RESPONSE" 2>/dev/null | tr -cd 'a-z_' | head -c 64) || err=''
    fail "$name" "the token endpoint answered HTTP $status${err:+ ($err)}"
  done

  token=$(jq -r 'if (.access_token|type) == "string" then .access_token else empty end' "$RESPONSE" 2>/dev/null) || token=''
  kind=$(jq -r 'if (.token_type|type) == "string" then .token_type else empty end' "$RESPONSE" 2>/dev/null) || kind=''
  ttl=$(jq -r 'if (.expires_in|type) == "number" then (.expires_in|floor|tostring) elif (.expires_in|type) == "string" then .expires_in else empty end' "$RESPONSE" 2>/dev/null) || ttl=''
  rm -f "$RESPONSE"
  [[ "$token" =~ ^[A-Za-z0-9._~+/-]+=*$ ]] || fail "$name" "the token endpoint answered no usable bearer access token"
  if [ -n "$kind" ] && [ "${kind,,}" != bearer ]; then fail "$name" "the token endpoint answered a token of type $(printf '%s' "$kind" | tr -cd 'A-Za-z_-' | head -c 32), not a bearer token"; fi

  printf '%s' "$token" > "$OUT/$name"
  printf 'Bearer %s' "$token" > "$OUT/$header"
  written=("$OUT/$name" "$OUT/$header")
  if [[ "$ttl" =~ ^[0-9]{1,9}$ ]]; then
    now=$(printf '%(%s)T' -1)
    printf '%s' "$((now + ttl))" > "$OUT/$expires"
    written+=("$OUT/$expires")
  else
    ttl=''
  fi
  chmod 0440 "${written[@]}"
  echo "connection-token: $name obtained${ttl:+, valid $ttl s}"
  n=$((n + 1))
done
