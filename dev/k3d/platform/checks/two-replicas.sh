#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal-api with TWO replicas on k3d: the run that `deploy/graal/values.yaml` requires before moving to
# `replicaCount: 2` on a real cluster (debt 23 of backend/CLAUDE.md).
#
#   dev/k3d/platform/up.sh                              # with api.replicaCount: 2 (values-dev.yaml)
#   dev/k3d/platform/checks/two-replicas.sh [--without-demo] [--without-workspace]
#
# D1  two graal-api pods ready, PodDisruptionBudget rendered
# D2  a single leader of the run watcher (election by PostgreSQL advisory lock)
# D3  no outage during a `rollout restart`: continuous probe THROUGH the ingress (the Service
#     spreads over both pods; a port-forward sticks to a single pod and would die with it)
# D4  demo in trial mode (graal-admin tenant, platform-admin plays claire: the tools read
#     dev/.env themselves, no password goes through the command line): seed applied then
#     `--check`, act 4 (a real run), MCP smoke
# D5  workspace: ticket EXCHANGED on one replica, REPLAYED on the other → 401 expected (shared
#     single use). Before the database nonces fix, this check is RED: that is the defect.
# D6  no 503 DATABASE_BUSY or 504 DATABASE_TIMEOUT (R2DBC pool, 2eb44025) in the graal-api
#     logs since the start of D3; D7 causes one DELIBERATELY: D6 is therefore counted BEFORE
# D8  platform tenant storage idempotent: second POST /tenants/graal-admin/storage, same
#     sealed secret (digest), same bucket, act 4 still green
# D7  database locked 15 s (ACCESS EXCLUSIVE on s_system.project): GET /projects → 503
#     DATABASE_BUSY with Retry-After, and neither a 500 nor an endless wait
#
# Nothing is published on the host: ephemeral port-forwards, closed on exit. k3d-graal context only.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
wait_for_lock stack-a
need kubectl
need curl
need uv

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS=graal
DOMAIN="${GRAAL_K3D_DOMAIN:-graal.localhost}"
DEMO=1
WORKSPACE=1
for arg in "$@"; do
  case "$arg" in
    --without-demo) DEMO=0 ;;
    --without-workspace) WORKSPACE=0 ;;
    *) die "unknown option: $arg" ;;
  esac
done

kx() { kubectl --context "$K3D_CONTEXT" "$@"; }

PIDS="$(mktemp)"
trap '[ -s "$PIDS" ] && xargs -r kill 2>/dev/null < "$PIDS"; rm -f "$PIDS" "${CA_K3D:-}" "${CA_MCP:-}"' EXIT
# Ephemeral port-forward (same contract as `kpf` of dev/smoke/smoke.sh): returns the local port.
kpf() {
  local target=$1 port=$2 ns=${3:-$NS} lp i
  lp="$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')"
  # kubectl DIRECTLY (not the `kx` function): `$!` is then kubectl itself, and the trap kills it.
  # Launching a function in the background creates a subshell: `$!` designates it, the kill spares kubectl,
  # which survived holding the descriptor inherited from the lock (8 h deadlock, 2026-10-04).
  # `setsid` detaches it from the group; `9>&-` closes the descriptor of a possible lock held by fd 9.
  setsid kubectl --context "$K3D_CONTEXT" -n "$ns" port-forward "$target" "$lp:$port" >/dev/null 2>&1 9>&- &
  printf '%s\n' "$!" >> "$PIDS"
  for i in $(seq 1 50); do
    if ( exec 3<>"/dev/tcp/127.0.0.1/$lp" ) 2>/dev/null; then printf '%s' "$lp"; return 0; fi
    sleep 0.2
  done
  return 1
}

PASSES=0
FAILURE_COUNT=0
EXPECTED_SET=0
verdict() {
  if [ "$1" = 0 ]; then PASSES=$((PASSES + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}
# A KNOWN and NAMED failure (its cause, its debt): shown, counted apart, it does not fail the run.
expected_value() { EXPECTED_SET=$((EXPECTED_SET + 1)); printf '%s\n' "◌ $1 — EXPECTED failure: $2"; }

# ── D1 ──────────────────────────────────────────────────────────────────────────────────────────
pods() { kx -n "$NS" get pods -l app=graal-api --field-selector=status.phase=Running \
  -o jsonpath='{range .items[?(@.status.containerStatuses[0].ready==true)]}{.metadata.name}{"\n"}{end}'; }
mapfile -t API_PODS < <(pods)
verdict "$([ "${#API_PODS[@]}" -eq 2 ] && echo 0 || echo 1)" "D1 two graal-api pods ready: ${API_PODS[*]:-none}"
kx -n "$NS" get pdb graal-api >/dev/null 2>&1
verdict $? "D1 PodDisruptionBudget graal-api rendered"
[ "${#API_PODS[@]}" -eq 2 ] || die "two ready replicas are needed (api.replicaCount: 2, then dev/k3d/platform/up.sh)"

# ── D2 ──────────────────────────────────────────────────────────────────────────────────────────
# Last state logged by each pod for the run watcher election.
leaders=0
for pod in "${API_PODS[@]}"; do
  last="$(kx -n "$NS" logs "$pod" 2>/dev/null | grep -E 'Election .*this replica (BECOMES|IS NO LONGER) leader' | tail -1 || true)"
  case "$last" in *BECOMES*) leaders=$((leaders + 1)) ;; esac
done
verdict "$([ "$leaders" -eq 1 ] && echo 0 || echo 1)" "D2 a single leader among the two replicas (found: $leaders)"

# Start of the window in which the database's 503/504 are collected in the logs (D6).
LOGS_START="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# ── D3 ──────────────────────────────────────────────────────────────────────────────────────────
INGRESS_SVC="$(kx get svc -A -l app.kubernetes.io/name=nginx-ingress -o jsonpath='{.items[0].metadata.namespace}/{.items[0].metadata.name}')"
lp_ing="$(kpf "svc/${INGRESS_SVC#*/}" 443 "${INGRESS_SVC%/*}")" || die "port-forward to the ingress impossible"
probe="$(mktemp)"
(
  end=$((SECONDS + 600))
  while [ "$SECONDS" -lt "$end" ] && [ ! -f "$probe.stop" ]; do
    curl -sk -o /dev/null -w '%{http_code}\n' --max-time 5 --resolve "app.$DOMAIN:$lp_ing:127.0.0.1" \
      "https://app.$DOMAIN:$lp_ing/api/v1/tenants/graal-admin?attribute=realm" >> "$probe" || echo 000 >> "$probe"
    sleep 0.25
  done
) &
PROBE_PID=$!
kx -n "$NS" rollout restart deploy/graal-api >/dev/null
kx -n "$NS" rollout status deploy/graal-api --timeout=10m >/dev/null
sleep 5
touch "$probe.stop"; wait "$PROBE_PID" 2>/dev/null || true
total="$(wc -l < "$probe")"; ko="$(grep -vc '^200$' "$probe" || true)"
# `|| true`: with no non-200 response, grep -v exits with 1; under pipefail + set -e, the assignment
# stopped the script SILENTLY precisely when D3 was perfect (measured on 2026-10-03).
codes="$( { grep -v '^200$' "$probe" || true; } | sort | uniq -c | awk '{printf "%s×%s ", $1, $2}')"
verdict "$([ "$total" -gt 20 ] && [ "$ko" -eq 0 ] && echo 0 || echo 1)" \
  "D3 rollout restart without outage: $ko non-200 response(s) out of $total probes through the ingress${codes:+ ($codes)}"
rm -f "$probe" "$probe.stop"
mapfile -t API_PODS < <(pods)

# ── k3d tokens for D4 and D5 ─────────────────────────────────────────────────────────────────
# The seed takes its tokens from the Keycloak of STACK A (localhost:8089) by default: the k3d API
# refuses them (401, expected issuer https://identity.graal.localhost). We point it at the k3d
# Keycloak THROUGH the ingress (same port-forward as D3): `KC_HOSTNAME` fixes the issuer without a port, and
# *.localhost resolves locally. Self-signed TLS: we trust the host's PUBLIC certificate
# (tls.crt of its Secret; the key is never read). No password goes through here: the seed
# reads dev/.env itself.
CA_K3D="$(mktemp)"
kx -n "$NS" get secret graal-identity-certificate-secret -o jsonpath='{.data.tls\.crt}' | base64 -d > "$CA_K3D"
export KEYCLOAK_URL="https://identity.$DOMAIN:$lp_ing" SSL_CERT_FILE="$CA_K3D"

# ── D4 ──────────────────────────────────────────────────────────────────────────────────────────
if [ "$DEMO" = 1 ]; then
  lp_api="$(kpf svc/graal-api-svc 80)" || die "port-forward to graal-api-svc impossible"
  API="http://127.0.0.1:$lp_api"
  # --without-env: NEVER in stack A's dev/.env (the k3d MCP agent replaced its own there).
  # --in-cluster: graal-api runs IN k3d, the `ce-cluster` infrastructure is in in-cluster mode.
  # --open-grant: on this DISPOSABLE Keycloak only, the password grant of graal-ui, which the seed
  # uses to act as a user (like `dev/keycloak/bootstrap.sh --direct-grants` on stack A).
  # Under `set -e`, a failing subshell STOPPED the script before its verdict (D4 red → neither MCP
  # nor D5 played): each check collects its code in `rc`.
  ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python seed.py --api "$API" --tenant graal-admin --without-data \
      --open-grant --without-env --in-cluster >/dev/null 2>&1 ) || true
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python seed.py --api "$API" --tenant graal-admin --without-data --without-env --in-cluster --check ) || rc=$?
  verdict "$rc" "D4 seed --check (trial mode, graal-admin)"
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python act4.py --api "$API" --tenant graal-admin ) || rc=$?
  storage=""
  [ "$rc" = 0 ] || storage="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python \
      "$REPO_ROOT/dev/k3d/platform/checks/storage_libraries.py" --api "$API" 2>/dev/null | tail -1)" || true
  if [ "$rc" != 0 ] && [ "$storage" = "no-storage" ]; then
    expected_value "D4 act 4: a real run launched and finished" \
      "graal-admin has no library storage on k3d (GET /libraries → 400 TENANT_CONFIGURATION_ERROR), the job code is not attached; backend debt: reprovision the storage of an existing tenant"
  else
    verdict "$rc" "D4 act 4: a real run launched and finished${storage:+ (storage: $storage)}"
  fi
  # MCP only accepts the declared names (GRAAL_MCP_ALLOWED_HOSTS, anti DNS rebinding): we go through
  # the ingress with its host, like a real client, and Node trusts the host's public tls.crt.
  CA_MCP="$(mktemp)"
  kx -n "$NS" get secret graal-mcp-certificate-secret -o jsonpath='{.data.tls\.crt}' | base64 -d > "$CA_MCP"
  # The chart's MCP requires a bearer token (GRAAL_MCP_REQUIRE_BEARER=1); for graal-admin, it is
  # the machine token of the graal-seed client, obtained by the seed (never displayed, never written).
  mcp_token="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python -c '
from graal_seed import config
from graal_seed.steps import Options, build
ctx = build(config.load(__import__("sys").argv[1], "graal-admin", None), Options(), lambda _m: None)
print(ctx.api_seed._token())' "$API")" || mcp_token=""   # without a token, the smoke fails: its verdict will say so
  rc=0; ( cd "$REPO_ROOT/web/apps/mcp" && GRAAL_MCP_URL="https://mcp.$DOMAIN:$lp_ing/mcp" GRAAL_MCP_TENANT=graal-admin \
      NODE_EXTRA_CA_CERTS="$CA_MCP" GRAAL_MCP_BEARER="$mcp_token" node scripts/smoke.ts ) || rc=$?
  verdict "$rc" "D4 MCP: list_projects answers with the agent's account"
fi

# ── D8 ──────────────────────────────────────────────────────────────────────────────────────────
# The platform tenant's storage (POST /tenants/<id>/storage, 9e27385b; set by the seed in
# trial mode) can be called again without breaking: second call accepted, SAME bucket, act 4 still green.
# The digest of the SEALED secret (SHA-256 of the value in the k3d database, never the clear text) is given for
# information: sealing draws a nonce each time, so a different ciphertext does NOT say that the
# secret changed. On k3d (SeaweedFS), the Minio adapter falls back to the administration credentials:
# the clear text is the same. On a real MinIO, each call regenerates the secret (randomSecret + addUser).
if [ "$DEMO" = 1 ]; then
  digest() { kx -n "$NS" exec graal-postgres-cluster-0 -c postgres -- psql -U postgres -d graal -At -c \
    "select encode(sha256(convert_to(coalesce(metadata::json->>'libraries-blob-storage-access-id','')||'|'||coalesce(metadata::json->>'libraries-blob-storage-access-secret',''),'UTF8')),'hex') from s_tenant.tenant where id='graal-admin'" 2>/dev/null; }
  before="$(digest)"
  rc=0; bucket="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python "$REPO_ROOT/dev/k3d/platform/checks/storage_reminder.py" \
      --api "$API" 2>/dev/null | tail -1)" || rc=$?
  after="$(digest)"
  [ "$rc" = 0 ] && [ "$bucket" = "graal-admin-libraries" ] || rc=1
  verdict "$rc" "D8 second POST /tenants/graal-admin/storage accepted, same bucket ($bucket) — ciphertext ${before:0:8}… → ${after:0:8}… (resealed)"
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python act4.py --api "$API" --tenant graal-admin ) || rc=$?
  verdict "$rc" "D8 act 4 after the second call: real run still green"
fi

# ── D5 ──────────────────────────────────────────────────────────────────────────────────────────
if [ "$WORKSPACE" = 1 ]; then
  lp_a="$(kpf "pod/${API_PODS[0]}" 8080)" || die "port-forward to ${API_PODS[0]} impossible"
  lp_b="$(kpf "pod/${API_PODS[1]}" 8080)" || die "port-forward to ${API_PODS[1]} impossible"
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python "$REPO_ROOT/dev/k3d/platform/checks/workspace_two_replicas.py" \
      --replica-a "http://127.0.0.1:$lp_a" --replica-b "http://127.0.0.1:$lp_b" --domain "$DOMAIN" ) || rc=$?
  verdict "$rc" "D5 workspace: single-use ticket on BOTH replicas"
fi

# ── D6 ──────────────────────────────────────────────────────────────────────────────────────────
# Database saturated or slow during D3–D5: the R2DBC pool (2eb44025) returns 503 DATABASE_BUSY (wait
# for a connection > 5 s, lock_timeout) or 504 DATABASE_TIMEOUT (statement_timeout). Logs of the
# CURRENT pods since the start of D3 (those replaced by the D3 rollout are lost; their possible
# 503s show in the codes of the D3 probe).
busy=0
for pod in $(pods); do
  n="$(kx -n "$NS" logs "$pod" --since-time="$LOGS_START" 2>/dev/null \
       | grep -c -E 'DATABASE_BUSY|DATABASE_TIMEOUT|Connection acquisition timed out' || true)"
  busy=$((busy + n))
done
verdict "$([ "$busy" -eq 0 ] && echo 0 || echo 1)" "D6 no saturated or slow database in the logs since D3 ($busy DATABASE_BUSY/DATABASE_TIMEOUT line(s))"

# ── D7 ──────────────────────────────────────────────────────────────────────────────────────────
# A BUSY database is reported as an explicit 503, not as a 500 nor an endless wait (2eb44025): a psql
# session holds `s_system.project` in ACCESS EXCLUSIVE for 15 s; meanwhile GET /projects must
# return 503 DATABASE_BUSY with Retry-After (lock_timeout 5 s). Outside D3: the lock does not cut
# the rest of the API, but we do not mix the measurements.
if [ "$DEMO" = 1 ]; then
  kx -n "$NS" exec graal-postgres-cluster-0 -c postgres -- psql -U postgres -d graal -qAt \
    -c "begin; lock table s_system.project in access exclusive mode; select pg_sleep(15); commit;" >/dev/null 2>&1 &
  LOCK_PID=$!
  sleep 2
  rc=0; d7="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python "$REPO_ROOT/dev/k3d/platform/checks/busy_database.py" \
      --api "$API" 2>&1 | tail -1)" || rc=$?
  wait "$LOCK_PID" 2>/dev/null || true
  verdict "$rc" "D7 database locked: GET /projects → 503 DATABASE_BUSY with Retry-After ($d7)"
fi

printf '\n%s green, %s red, %s expected\n' "$PASSES" "$FAILURE_COUNT" "$EXPECTED_SET"
[ "$FAILURE_COUNT" -eq 0 ]
