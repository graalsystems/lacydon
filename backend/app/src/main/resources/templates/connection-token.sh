# ADR 0112 : l'init-container `connection-token` de la plateforme obtient le jeton OAuth de chaque connexion http LIEE
# au job (oauth2-client-credentials, oauth2-jwt-bearer) et l'ecrit dans le volume en memoire /graal-tokens, que le
# conteneur principal monte en lecture seule. Script FIXE (inclus tel quel par job.yaml.ftl, sans interpolation) : tout
# arrive par l'environnement, GRAAL_OAUTH_COUNT puis, pour n = 0..COUNT-1, GRAAL_OAUTH_<n>_{GRANT,URL,CLIENT,SCOPE,NAME,
# HEADER,EXPIRES} en clair et GRAAL_OAUTH_<n>_PROOF (secret client ou assertion signee par graal-api) par secretKeyRef
# du Secret du run, lu par CE conteneur seul. La preuve passe a curl par l'entree standard, jamais en argument ; ni
# trace d'execution du shell, ni corps de reponse, ni jeton dans le journal : en cas d'echec, le nom de la variable, le statut HTTP et le
# code d'erreur OAuth filtre. Un echec fait echouer le run avant le conteneur principal.
# Outils : bash, curl, jq (image toolbox). Joue en vrai bash par ConnectionTokenScriptTest.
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

  # -q en PREMIER : aucun ~/.curlrc ne s'ajoute aux options ; --globoff : ni [] ni {} interprétés dans l'URL.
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
    # Panne reseau, 429 ou 5xx : deux nouvelles tentatives, rien d'autre (un 4xx ne change pas en reessayant).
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

  jeton=$(jq -r 'if (.access_token|type) == "string" then .access_token else empty end' "$RESPONSE" 2>/dev/null) || jeton=''
  kind=$(jq -r 'if (.token_type|type) == "string" then .token_type else empty end' "$RESPONSE" 2>/dev/null) || kind=''
  ttl=$(jq -r 'if (.expires_in|type) == "number" then (.expires_in|floor|tostring) elif (.expires_in|type) == "string" then .expires_in else empty end' "$RESPONSE" 2>/dev/null) || ttl=''
  rm -f "$RESPONSE"
  [[ "$jeton" =~ ^[A-Za-z0-9._~+/-]+=*$ ]] || fail "$name" "the token endpoint answered no usable bearer access token"
  if [ -n "$kind" ] && [ "${kind,,}" != bearer ]; then fail "$name" "the token endpoint answered a token of type $(printf '%s' "$kind" | tr -cd 'A-Za-z_-' | head -c 32), not a bearer token"; fi

  printf '%s' "$jeton" > "$OUT/$name"
  printf 'Bearer %s' "$jeton" > "$OUT/$header"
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
