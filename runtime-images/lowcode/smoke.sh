#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — lowcode, under a simulated PSA restricted constraint.
#
#   runtime-images/lowcode/smoke.sh [image]      (default: graal-rt-test/lowcode:3.21)
#
# Never --user: we prove the DEFAULT identity (10001). Always
# --cap-drop=ALL --security-opt=no-new-privileges, and --read-only with tmpfs mounts
# on HOME, /tmp and /workspace (the pod’s emptyDir volumes, §2.6).
#
# What is verified: identity, tini as PID 1, tools; then the `lowcode` init of
# §3.4 played against a fake graal-api (same network namespace, as in a pod):
# `GET /api/v1/runs/self/code` with the run token, archive unpacked into
# /workspace, contents compared byte for byte; refusal (and init failure) with a
# bad token; and a booby-trapped archive (`../tmp/…`) that does not escape /workspace.
#
# Host dependencies: docker. Helper image (pinned): python:3.11-slim-bookworm
# (fake graal-api, which builds the archives in memory).
set -euo pipefail

IMAGE="${1:-graal-rt-test/lowcode:3.21}"
API_IMAGE="${API_IMAGE:-python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,nosuid,mode=1777
    --tmpfs /home/graal:rw,exec,nosuid,mode=1777
    --tmpfs /workspace:rw,exec,nosuid,mode=1777)

TAG="graal-rt-test-lowcode-$$"
trap 'docker rm -f "$TAG-api" >/dev/null 2>&1 || true' EXIT

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

echo "== $IMAGE"

# 1. Identity, PID 1, tools -------------------------------------------------------
expect "id -u (default)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (default)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
out="$(run "${RO[@]}" "$IMAGE" sh -c '
  echo "curl=$(curl --version | head -1 | cut -d" " -f2)"
  echo "unzip=$(unzip -v | head -1 | cut -d" " -f2)"
  echo "jq=$(jq --version)"
  echo "bash=$(bash -c "echo \$BASH_VERSION")"
  command -v aws >/dev/null && echo "aws=PRESENT" || echo "aws=absent"
  command -v kubectl >/dev/null && echo "kubectl=PRESENT" || echo "kubectl=absent"
  if touch /x 2>/dev/null; then echo "rootfs=WRITTEN"; else echo "rootfs=frozen"; fi
')"
for t in curl unzip jq bash; do
  v="$(printf '%s\n' "$out" | sed -n "s/^$t=//p")"
  if [ -n "$v" ]; then pass "$t present ($v)"; else ko "$t missing"; fi
done
expect "aws-cli" absent "$(printf '%s\n' "$out" | sed -n 's/^aws=//p')"
expect "kubectl" absent "$(printf '%s\n' "$out" | sed -n 's/^kubectl=//p')"
expect "rootfs not writable" frozen "$(printf '%s\n' "$out" | sed -n 's/^rootfs=//p')"

# 2. Fake graal-api: /api/v1/runs/self/code (token required) and /piege ------------
TOKEN_VALUE="run-token-$$"
docker run -d --name "$TAG-api" "${PSA[@]}" --user 65534:65534 \
  -e TOKEN_VALUE="$TOKEN_VALUE" "$API_IMAGE" python3 -c '
import hashlib, http.server, io, os, zipfile
TOKEN_VALUE = os.environ["TOKEN_VALUE"]
CODE = b"import sys\nprint(\"graal lowcode : C\\u00f4te d\x27Azur\")\n"
def archive(entries):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for name, data in entries:
            z.writestr(name, data)
    return buf.getvalue()
ROUTES = {
    "/api/v1/runs/self/code": archive([("src/code.py", CODE),
                                       ("src/__init__.py", b""),
                                       ("definition.json", b"{\"nodes\": []}\n")]),
    "/piege": archive([("../tmp/evasion.txt", b"outside /workspace\n")]),
}
print("sha256=" + hashlib.sha256(CODE).hexdigest(), flush=True)
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = ROUTES.get(self.path)
        if body is None:
            self.send_error(404); return
        if self.headers.get("Authorization") != "Bearer " + TOKEN_VALUE:
            self.send_error(401); return
        self.send_response(200)
        self.send_header("Content-Type", "application/zip")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *a):
        pass
srv = http.server.HTTPServer(("127.0.0.1", 8080), H)
print("ready", flush=True)
srv.serve_forever()
' >/dev/null
for _ in $(seq 1 50); do docker logs "$TAG-api" 2>/dev/null | grep -q ready && break; sleep 0.2; done
WANT="$(docker logs "$TAG-api" 2>/dev/null | sed -n 's/^sha256=//p')"

NET=(--network "container:$TAG-api" -e GRAAL_API=http://127.0.0.1:8080)
# The init command, as §3.4 describes it (without set -x, without -k).
INIT='set -eu
curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/api/v1/runs/self/code" -o /tmp/code.zip
unzip -q -o /tmp/code.zip -d /workspace'

# 3. Successful init: archive unpacked, contents intact ---------------------------
out="$(run "${RO[@]}" "${NET[@]}" -e GRAAL_RUN_TOKEN="$TOKEN_VALUE" "$IMAGE" sh -c "$INIT
  echo \"file_list=\$(find /workspace -type f | wc -l)\"
  echo \"sha256=\$(sha256sum /workspace/src/code.py | cut -d' ' -f1)\"
  echo \"owner=\$(stat -c %u /workspace/src/code.py)\"")"
expect "init: files unpacked" 3 "$(printf '%s\n' "$out" | sed -n 's/^file_list=//p')"
expect "init: src/code.py intact (sha256)" "$WANT" "$(printf '%s\n' "$out" | sed -n 's/^sha256=//p')"
expect "init: files owned by 10001" 10001 "$(printf '%s\n' "$out" | sed -n 's/^owner=//p')"

# 4. Bad token: curl refuses, the init fails (and makes the run fail) -------------
set +e
run "${RO[@]}" "${NET[@]}" -e GRAAL_RUN_TOKEN=wrong "$IMAGE" sh -c "$INIT" >/dev/null 2>&1
rc=$?
set -e
expect "init with bad token -> code (curl 22)" 22 "$rc"

# 5. Booby-trapped archive: nothing is written outside /workspace -----------------
out="$(run "${RO[@]}" "${NET[@]}" -e GRAAL_RUN_TOKEN="$TOKEN_VALUE" "$IMAGE" sh -c '
  curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/piege" -o /tmp/piege.zip
  unzip -q -o /tmp/piege.zip -d /workspace 2>/dev/null
  echo "unzip_rc=$?"
  test -e /tmp/evasion.txt && echo "evasion=OUI" || echo "evasion=non"
  test -e /workspace/tmp/evasion.txt && echo "confine=oui" || echo "confine=non"')"
expect "booby-trapped archive: /tmp/evasion.txt absent" non "$(printf '%s\n' "$out" | sed -n 's/^evasion=//p')"
expect "booby-trapped archive: brought back under /workspace" oui "$(printf '%s\n' "$out" | sed -n 's/^confine=//p')"
printf '      unzip on booby-trapped archive: code %s ("../" stripped, warning on stderr)\n' \
  "$(printf '%s\n' "$out" | sed -n 's/^unzip_rc=//p')"

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
