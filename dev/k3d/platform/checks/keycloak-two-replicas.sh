#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Keycloak with TWO replicas on k3d (register F9.3, 2026-10-10): the counterpart, for identity, of
# two-replicas.sh (graal-api). It is the proof required by `keycloakx.replicas: 2` in
# deploy/keycloak/values-{dev,prod}.yaml.
#
#   dev/k3d/platform/up.sh                     # with values-dev.yaml: keycloakx.replicas 2
#   dev/lock.sh stack-a 30m -- dev/k3d/platform/checks/keycloak-two-replicas.sh
#
# K1  two Keycloak pods ready, PodDisruptionBudget `graal-keycloak` rendered (maxUnavailable 1)
# K2  the distributed cache is FORMED: each pod has logged an Infinispan/JGroups cluster view with
#     TWO members (ISPN000094 … (2)); without it, two Keycloaks are two islands of sessions
# K3  the PDB HOLDS: the eviction of one pod is accepted (201), that of the second, while the first
#     is absent, is REFUSED (429): this is what a `kubectl drain` would meet
# K4  no outage: continuous probe THROUGH the ingress (client_credentials token of the
#     `graal-seed` client AND `platform-admin` user login, alternating) while we evict
#     ONE pod, it comes back, then we evict THE OTHER: 0 failures expected
# K5  the SESSION survives: a refresh_token obtained BEFORE the two evictions is still accepted
#     AFTER (both pods were replaced: the session could only go through the distributed cache
#     or the database: Keycloak 26 persistent sessions)
# K6  cluster view with two members on BOTH replaced pods
#
# No secret goes through the command line: the client secret and the password are read
# from the `graal-app-secrets` Secret OF THE CLUSTER (the source Keycloak imported; dev/.env may
# no longer match it) and passed to curl through stdin. Nothing is published on the host: an
# ephemeral port-forward to the ingress, closed on exit. k3d-graal context only.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
wait_for_lock stack-a
need kubectl curl jq python3

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS=graal
DOMAIN="${GRAAL_K3D_DOMAIN:-graal.localhost}"
SALT="app.kubernetes.io/name=keycloakx"
kx() { kubectl --context "$K3D_CONTEXT" "$@"; }

TMP="$(mktemp -d)"
PIDS="$TMP/pids"; : > "$PIDS"
# `|| true`: a PID already exited makes xargs return 123, and under `set -e` that code became the script's.
trap '{ [ -s "$PIDS" ] && xargs -r kill 2>/dev/null < "$PIDS"; } || true; rm -rf "$TMP"' EXIT

PASSES=0 FAILURE_COUNT=0
verdict() {
  if [ "$1" = 0 ]; then PASSES=$((PASSES + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}

ready_count() { kx -n "$NS" get pods -l "$SALT" --field-selector=status.phase=Running \
  -o jsonpath='{range .items[?(@.status.containerStatuses[0].ready==true)]}{.metadata.name}{"\n"}{end}'; }
wait_for_two() { # <timeout in s>
  local end_at=$((SECONDS + $1))
  while [ "$SECONDS" -lt "$end_at" ]; do
    [ "$(ready_count | grep -c .)" -eq 2 ] && return 0
    sleep 2
  done
  return 1
}
# Last Infinispan cluster view of a pod: "ISPN000094: Received new cluster view for channel
# ISPN: [a|3] (2) [a, b]" → the number in parentheses.
# (Member names themselves carry parentheses, "graal-keycloak-0-53360(v=16.0.14)":
# we take the number that follows the `]` of the view identifier.)
view() { kx -n "$NS" logs "$1" -c keycloak 2>/dev/null \
  | grep -oE 'ISPN000094: .*\] \([0-9]+\)' | tail -1 | sed -E 's/.*\] \(([0-9]+)\)$/\1/' || true; }
views_of_two() { # <timeout in s>: each ready pod has a view with 2 members
  local end_at=$((SECONDS + $1)) p ok
  while [ "$SECONDS" -lt "$end_at" ]; do
    ok=1
    for p in $(ready_count); do [ "$(view "$p")" = 2 ] || ok=0; done
    [ "$ok" = 1 ] && [ "$(ready_count | grep -c .)" -eq 2 ] && return 0
    sleep 3
  done
  return 1
}
evict() { # <pod> → HTTP code of the eviction (201 accepted, 429 refused by the PDB)
  kx create --raw "/api/v1/namespaces/$NS/pods/$1/eviction" -f - <<EOF >/dev/null 2>"$TMP/evict.err" && echo 201 && return
{"apiVersion":"policy/v1","kind":"Eviction","metadata":{"name":"$1","namespace":"$NS"}}
EOF
  if grep -qiE '429|disruption budget|TooManyRequests' "$TMP/evict.err"; then echo 429; else echo "error:$(head -c 200 "$TMP/evict.err")"; fi
}

# ── K1 ──────────────────────────────────────────────────────────────────────────────────────────
mapfile -t KC < <(ready_count)
verdict "$([ "${#KC[@]}" -eq 2 ] && echo 0 || echo 1)" "K1 two Keycloak pods ready: ${KC[*]:-none}"
pdb="$(kx -n "$NS" get pdb graal-keycloak -o jsonpath='{.spec.maxUnavailable}' 2>/dev/null || true)"
verdict "$([ "$pdb" = 1 ] && echo 0 || echo 1)" "K1 PodDisruptionBudget graal-keycloak rendered (maxUnavailable=${pdb:-absent})"
[ "${#KC[@]}" -eq 2 ] || die "two ready replicas are needed (keycloakx.replicas: 2, then dev/k3d/platform/up.sh)"

# ── K2 ──────────────────────────────────────────────────────────────────────────────────────────
rc=0; views_of_two 60 || rc=1
verdict "$rc" "K2 distributed cache formed: Infinispan view with 2 members on ${KC[0]} ($(view "${KC[0]}")) and ${KC[1]} ($(view "${KC[1]}"))"
for p in "${KC[@]}"; do
  kx -n "$NS" logs "$p" -c keycloak 2>/dev/null | grep -E 'ISPN000094|JGRP|jdbc-ping|cache-stack' | tail -2 | sed "s/^/    $p │ /" || true
done

# ── Secrets read in the cluster, never displayed ────────────────────────────────────────────────
sec() { kx -n "$NS" get secret graal-app-secrets -o jsonpath="{.data.$1}" | base64 -d; }
sec GRAAL_SEED_CLIENT_SECRET > "$TMP/seed"; chmod 600 "$TMP/seed"
sec PLATFORM_ADMIN_PASSWORD > "$TMP/pa"; chmod 600 "$TMP/pa"
[ -s "$TMP/seed" ] && [ -s "$TMP/pa" ] || die "Secret graal-app-secrets incomplete on k3d"

# ── The ingress, like a real client ─────────────────────────────────────────────────────────────
INGRESS_SVC="$(kx get svc -A -l app.kubernetes.io/name=nginx-ingress -o jsonpath='{.items[0].metadata.namespace}/{.items[0].metadata.name}')"
LP="$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')"
# kubectl DIRECTLY, detached, descriptor 9 closed (lock rule, dev/CLAUDE.md).
setsid kubectl --context "$K3D_CONTEXT" -n "${INGRESS_SVC%/*}" port-forward "svc/${INGRESS_SVC#*/}" "$LP:443" >/dev/null 2>&1 9>&- &
echo "$!" >> "$PIDS"
for _ in $(seq 1 50); do ( exec 3<>"/dev/tcp/127.0.0.1/$LP" ) 2>/dev/null && break; sleep 0.2; done
kx -n "$NS" get secret graal-identity-certificate-secret -o jsonpath='{.data.tls\.crt}' | base64 -d > "$TMP/ca.crt"
TOKEN_URL="https://identity.$DOMAIN:$LP/realms/admin/protocol/openid-connect/token"
kc() { curl -sS --max-time 8 --cacert "$TMP/ca.crt" --resolve "identity.$DOMAIN:$LP:127.0.0.1" "$@"; }
machine_token() { kc -o "$TMP/r.json" -w '%{http_code}' -X POST "$TOKEN_URL" \
  --data-urlencode grant_type=client_credentials --data-urlencode client_id=graal-seed \
  --data-urlencode "client_secret@$TMP/seed" 2>/dev/null || echo 000; }
connection() { kc -o "$TMP/r.json" -w '%{http_code}' -X POST "$TOKEN_URL" \
  --data-urlencode grant_type=password --data-urlencode client_id=graal-ui \
  --data-urlencode username=platform-admin --data-urlencode "password@$TMP/pa" 2>/dev/null || echo 000; }

c1="$(machine_token)"; c2="$(connection)"
verdict "$([ "$c1" = 200 ] && [ "$c2" = 200 ] && echo 0 || echo 1)" "K4 before: machine token $c1, platform-admin login $c2 (through the ingress)"
[ "$c2" = 200 ] && jq -r '.refresh_token' "$TMP/r.json" > "$TMP/refresh"

# ── K4: continuous probe ─────────────────────────────────────────────────────────────────────────
PROBE="$TMP/probe"
(
  i=0; end_at=$((SECONDS + 900))
  while [ "$SECONDS" -lt "$end_at" ] && [ ! -f "$PROBE.stop" ]; do
    if [ $((i % 2)) -eq 0 ]; then c="$(machine_token)"; t=m; else c="$(connection)"; t=u; fi
    printf '%s %s %s\n' "$(date -u +%H:%M:%S)" "$t" "$c" >> "$PROBE"
    i=$((i + 1)); sleep 0.25
  done
) &
PROBE_PID=$!
echo "$PROBE_PID" >> "$PIDS"
sleep 5

# ── K3 + K4: eviction of one, refusal of the other, return, then eviction of the other ──────────────
DEBUT="$(date -u +%H:%M:%S)"
e1="$(evict "${KC[0]}")"
sleep 1
e2="$(evict "${KC[1]}")"
verdict "$([ "$e1" = 201 ] && [ "$e2" = 429 ] && echo 0 || echo 1)" \
  "K3 PDB: eviction of ${KC[0]} → $e1 (expected 201), simultaneous eviction of ${KC[1]} → $e2 (expected 429)"
rc=0; wait_for_two 420 || rc=1
verdict "$rc" "K4 ${KC[0]} replaced and ready (StatefulSet)"
views_of_two 120 || true
e3="$(evict "${KC[1]}")"
verdict "$([ "$e3" = 201 ] && echo 0 || echo 1)" "K3 eviction of ${KC[1]} once ${KC[0]} is back → $e3 (expected 201)"
rc=0; wait_for_two 420 || rc=1
verdict "$rc" "K4 ${KC[1]} replaced and ready"
sleep 5
touch "$PROBE.stop"; wait "$PROBE_PID" 2>/dev/null || true
END_TIME="$(date -u +%H:%M:%S)"
total="$(wc -l < "$PROBE")"; ko="$(awk '$3 != 200' "$PROBE" | wc -l)"
codes="$(awk '$3 != 200 {print $2"×"$3}' "$PROBE" | sort | uniq -c | awk '{printf "%s %s ", $1, $2}')"
verdict "$([ "$total" -gt 40 ] && [ "$ko" -eq 0 ] && echo 0 || echo 1)" \
  "K4 no outage from $DEBUT to $END_TIME UTC: $ko failure(s) out of $total requests (machine tokens + logins)${codes:+ — $codes}"

# ── K5: the session from BEFORE is still valid ─────────────────────────────────────────────────
if [ -s "$TMP/refresh" ]; then
  c="$(kc -o "$TMP/r2.json" -w '%{http_code}' -X POST "$TOKEN_URL" --data-urlencode grant_type=refresh_token \
        --data-urlencode client_id=graal-ui --data-urlencode "refresh_token@$TMP/refresh" 2>/dev/null || echo 000)"
  verdict "$([ "$c" = 200 ] && echo 0 || echo 1)" "K5 refresh_token from before the two evictions accepted after: $c$( [ "$c" = 200 ] || printf ' (%s)' "$(jq -r '.error_description // .error // empty' "$TMP/r2.json" 2>/dev/null)")"
else
  verdict 1 "K5 no initial refresh_token (login before failed)"
fi

# ── K6 ──────────────────────────────────────────────────────────────────────────────────────────
rc=0; views_of_two 120 || rc=1
mapfile -t KC2 < <(ready_count)
verdict "$rc" "K6 after replacement: view with 2 members on ${KC2[0]:-?} ($(view "${KC2[0]:-x}")) and ${KC2[1]:-?} ($(view "${KC2[1]:-x}"))"

printf '\n%s green, %s red\n' "$PASSES" "$FAILURE_COUNT"
[ "$FAILURE_COUNT" -eq 0 ]
