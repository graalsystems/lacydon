#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — toolbox, under a simulated PSA restricted constraint.
#
#   runtime-images/toolbox/smoke.sh [image]      (default: graal-rt-test/toolbox:3.21)
#
# Never --user on the image under test: we prove the DEFAULT identity (10001).
# Always --cap-drop=ALL --security-opt=no-new-privileges. The functional tests
# run with --read-only and tmpfs on HOME, /tmp and /workspace (the pod’s emptyDir
# volumes, run-orchestrator.md §2.6): readOnlyRootFilesystem is therefore proven too.
#
# What is verified: identity, tini as PID 1, tools present and kubectl absent,
# a jq computation, the `bash` runtime (§3.2: user.sh under errexit/pipefail, exit
# code passed through by tini), the `unseal` init (§6.4: curl with the run token against a
# fake graal-api, file 0600, value with an apostrophe intact, refusal without a token),
# and the `graal-tools` step (§3.5): tini and busybox copied from the toolbox
# run in an image WITHOUT musl (proof that they are static), exit code
# and SIGTERM forwarding included.
#
# Host dependencies: docker. Helper images (pinned, never pushed):
# python:3.11-slim-bookworm (fake graal-api), debian:trixie-slim ("foreign" image).
set -euo pipefail

IMAGE="${1:-graal-rt-test/toolbox:3.21}"
API_IMAGE="${API_IMAGE:-python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b}"
FOREIGN_IMAGE="${FOREIGN_IMAGE:-debian:trixie-slim@sha256:a99cfc517144bc59b1978475ec53b46ecabec7e43635402ee5b77cc54cd1b20a}"

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,nosuid,mode=1777
    --tmpfs /home/graal:rw,exec,nosuid,mode=1777
    --tmpfs /workspace:rw,exec,nosuid,mode=1777)

WORK="$(mktemp -d)"
TAG="graal-rt-test-toolbox-$$"
cleanup() {
  docker rm -f "$TAG-api" "$TAG-sig" >/dev/null 2>&1 || true
  chmod -R u+w "$WORK" 2>/dev/null || true
  rm -rf "$WORK" 2>/dev/null || true
}
trap cleanup EXIT

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

echo "== $IMAGE"

# 1. Default identity and PID 1 --------------------------------------------------
expect "id -u (default)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (default)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"

# 2. Tools, kubectl absent, computation, frozen rootfs -------------------------
out="$(run "${RO[@]}" "$IMAGE" bash -c '
  set -e
  echo "bash=${BASH_VERSION}"
  echo "curl=$(curl --version | head -1 | cut -d" " -f2)"
  echo "jq=$(jq --version)"
  echo "unzip=$(unzip -v | head -1 | cut -d" " -f2)"
  echo "aws=$(aws --version 2>&1 | cut -d" " -f1)"
  echo "tini=$(/usr/bin/tini --version | cut -d" " -f3)"
  echo "busybox=$(/bin/busybox.static | head -1 | cut -d" " -f2)"
  command -v kinit >/dev/null && echo "kinit=$(command -v kinit)"
  command -v kubectl >/dev/null && echo "kubectl=PRESENT" || echo "kubectl=absent"
  echo "amount_sum=$(jq -n "[range(1;101)] | add")"
  touch "$HOME/ok" /tmp/ok /workspace/ok && echo "writes=ok"
  if touch /root-written 2>/dev/null || touch /etc/written 2>/dev/null; then echo "rootfs=WRITTEN"; else echo "rootfs=frozen"; fi
')"
printf '%s\n' "$out" | sed 's/^/      /'
expect "kubectl" absent "$(printf '%s\n' "$out" | sed -n 's/^kubectl=//p')"
expect "jq: sum 1..100" 5050 "$(printf '%s\n' "$out" | sed -n 's/^amount_sum=//p')"
expect "writes to HOME,/tmp,/workspace (RO rootfs)" ok "$(printf '%s\n' "$out" | sed -n 's/^writes=//p')"
expect "rootfs not writable" frozen "$(printf '%s\n' "$out" | sed -n 's/^rootfs=//p')"
for t in bash curl jq unzip aws tini busybox kinit; do
  v="$(printf '%s\n' "$out" | sed -n "s/^$t=//p")"
  if [ -n "$v" ]; then pass "$t present ($v)"; else ko "$t missing"; fi
done

# Without --read-only (state of the pod today): / stays non-writable for 10001.
expect "/ not writable (rootfs RW)" refuse \
  "$(run "$IMAGE" sh -c 'touch /x 2>/dev/null && echo written || echo refuse')"

# 3. `bash` runtime (§3.2): user.sh under errexit/pipefail, exit code returned by tini ----
mkdir -p "$WORK/run"
cat > "$WORK/run/user.sh" <<'EOF'
s=0
for n in "$@"; do s=$((s + n)); done
echo "amount_sum=$s"
test "$s" -eq 6
EOF
chmod 0644 "$WORK/run/user.sh"
expect "bash user.sh 1 2 3" "amount_sum=6" \
  "$(run "${RO[@]}" -v "$WORK/run:/opt/graal/run:ro" "$IMAGE" \
      bash -o errexit -o pipefail /opt/graal/run/user.sh 1 2 3)"
set +e
run "${RO[@]}" -v "$WORK/run:/opt/graal/run:ro" "$IMAGE" \
  bash -o errexit -o pipefail /opt/graal/run/user.sh 1 2 4 >/dev/null
rc=$?
set -e
expect "bash user.sh failure -> exit code" 1 "$rc"

# 4. `unseal` init (§6.4) against a fake graal-api --------------------------------
TOKEN_VALUE="run-token-$$"
docker run -d --name "$TAG-api" "${PSA[@]}" --user 65534:65534 \
  -e TOKEN_VALUE="$TOKEN_VALUE" "$API_IMAGE" python3 -c '
import http.server, os, sys
TOKEN_VALUE = os.environ["TOKEN_VALUE"]
BODY = b"export GRAAL_SMOKE=\x27l\x27\\\x27\x27unseal works\x27\n"
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/api/v1/runs/self/unseal":
            self.send_error(404); return
        if self.headers.get("Authorization") != "Bearer " + TOKEN_VALUE:
            self.send_error(401); return
        self.send_response(200)
        self.send_header("Content-Length", str(len(BODY)))
        self.end_headers()
        self.wfile.write(BODY)
    def log_message(self, *a):
        pass
srv = http.server.HTTPServer(("127.0.0.1", 8080), H)
print("ready", flush=True)
srv.serve_forever()
' >/dev/null
for _ in $(seq 1 50); do docker logs "$TAG-api" 2>/dev/null | grep -q ready && break; sleep 0.2; done

UNSEAL=(--network "container:$TAG-api"
        --tmpfs /var/run/graal/unsealed:rw,noexec,nosuid,mode=1777
        -e GRAAL_API=http://127.0.0.1:8080)
out="$(run "${RO[@]}" "${UNSEAL[@]}" -e GRAAL_RUN_TOKEN="$TOKEN_VALUE" "$IMAGE" sh -c '
  set -e
  umask 077
  curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/api/v1/runs/self/unseal" \
       -o /var/run/graal/unsealed/env
  echo "mode=$(stat -c %a /var/run/graal/unsealed/env)"
  . /var/run/graal/unsealed/env
  echo "value=$GRAAL_SMOKE"
')"
expect "unseal: file mode" 600 "$(printf '%s\n' "$out" | sed -n 's/^mode=//p')"
expect "unseal: value intact" "l'unseal works" "$(printf '%s\n' "$out" | sed -n 's/^value=//p')"
set +e
run "${RO[@]}" "${UNSEAL[@]}" -e GRAAL_RUN_TOKEN=wrong "$IMAGE" sh -c '
  curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/api/v1/runs/self/unseal" \
       -o /var/run/graal/unsealed/env' >/dev/null 2>&1
rc=$?
set -e
expect "unseal: bad token -> curl fails (22 = HTTP >= 400)" 22 "$rc"

# 5. The `graal-tools` operation (§3.5) ----------------------------------------------------
mkdir -p "$WORK/bin"
chmod 0777 "$WORK/bin"
run "${RO[@]}" -v "$WORK/bin:/opt/graal/bin" "$IMAGE" sh -c '
  cp /sbin/tini-static /opt/graal/bin/tini &&
  cp /bin/busybox.static /opt/graal/bin/busybox &&
  chmod 0555 /opt/graal/bin/tini /opt/graal/bin/busybox'
# Foreign image: glibc, no musl. A dynamic musl binary would fail there.
FOREIGN=(--read-only --user 10001:10001 -v "$WORK/bin:/opt/graal/bin:ro"
         --entrypoint /opt/graal/bin/tini "$FOREIGN_IMAGE" -g -- /opt/graal/bin/busybox)
set +e
run "${FOREIGN[@]}" sh -c 'test ! -e /lib/ld-musl-x86_64.so.1 && exit 3'
rc=$?
set -e
expect "graal-tools: static tini+busybox outside musl, exit code" 3 "$rc"

docker run -d --name "$TAG-sig" "${PSA[@]}" "${FOREIGN[@]}" sh -c 'sleep 60' >/dev/null
sleep 1
t0=$(date +%s%N)
docker stop -t 10 "$TAG-sig" >/dev/null
t1=$(date +%s%N)
rc="$(docker inspect -f '{{.State.ExitCode}}' "$TAG-sig")"
ms=$(( (t1 - t0) / 1000000 ))
expect "graal-tools: SIGTERM forwarded by tini -> code" 143 "$rc"
if [ "$ms" -lt 5000 ]; then pass "graal-tools: stopped in ${ms} ms (< 5 s, no SIGKILL)"; else ko "stopped in ${ms} ms"; fi

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
