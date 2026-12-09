#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — lowcode, sous contrainte PSA restricted simulée.
#
#   runtime-images/lowcode/smoke.sh [image]      (défaut : graal-rt-test/lowcode:3.21)
#
# Jamais de --user : on prouve l'identité PAR DÉFAUT (10001). Toujours
# --cap-drop=ALL --security-opt=no-new-privileges, et --read-only avec des tmpfs
# sur HOME, /tmp et /workspace (emptyDir du pod, §2.6).
#
# Ce qui est vérifié : identité, tini en PID 1, outils ; puis l'init `lowcode` du
# §3.4 joué contre un faux graal-api (même espace réseau, comme dans un pod) :
# `GET /api/v1/runs/self/code` avec le jeton de run, archive décompressée dans
# /workspace, contenu comparé octet par octet ; refus (et échec de l'init) avec un
# mauvais jeton ; et une archive piégée (`../tmp/…`) qui ne sort pas de /workspace.
#
# Dépendances hôte : docker. Image auxiliaire (épinglée) : python:3.11-slim-bookworm
# (faux graal-api, qui fabrique les archives en mémoire).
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
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

echo "== $IMAGE"

# 1. Identité, PID 1, outils ------------------------------------------------------
expect "id -u (défaut)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (défaut)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
out="$(run "${RO[@]}" "$IMAGE" sh -c '
  echo "curl=$(curl --version | head -1 | cut -d" " -f2)"
  echo "unzip=$(unzip -v | head -1 | cut -d" " -f2)"
  echo "jq=$(jq --version)"
  echo "bash=$(bash -c "echo \$BASH_VERSION")"
  command -v aws >/dev/null && echo "aws=PRESENT" || echo "aws=absent"
  command -v kubectl >/dev/null && echo "kubectl=PRESENT" || echo "kubectl=absent"
  if touch /x 2>/dev/null; then echo "rootfs=ECRIT"; else echo "rootfs=fige"; fi
')"
for t in curl unzip jq bash; do
  v="$(printf '%s\n' "$out" | sed -n "s/^$t=//p")"
  if [ -n "$v" ]; then pass "$t présent ($v)"; else ko "$t absent"; fi
done
expect "aws-cli" absent "$(printf '%s\n' "$out" | sed -n 's/^aws=//p')"
expect "kubectl" absent "$(printf '%s\n' "$out" | sed -n 's/^kubectl=//p')"
expect "rootfs non inscriptible" fige "$(printf '%s\n' "$out" | sed -n 's/^rootfs=//p')"

# 2. Faux graal-api : /api/v1/runs/self/code (jeton exigé) et /piege --------------
JETON="run-token-$$"
docker run -d --name "$TAG-api" "${PSA[@]}" --user 65534:65534 \
  -e JETON="$JETON" "$API_IMAGE" python3 -c '
import hashlib, http.server, io, os, zipfile
JETON = os.environ["JETON"]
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
    "/piege": archive([("../tmp/evasion.txt", b"hors de /workspace\n")]),
}
print("sha256=" + hashlib.sha256(CODE).hexdigest(), flush=True)
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = ROUTES.get(self.path)
        if body is None:
            self.send_error(404); return
        if self.headers.get("Authorization") != "Bearer " + JETON:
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
# La commande de l'init, telle que le §3.4 la décrit (sans set -x, sans -k).
INIT='set -eu
curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/api/v1/runs/self/code" -o /tmp/code.zip
unzip -q -o /tmp/code.zip -d /workspace'

# 3. Init réussie : archive décompressée, contenu intact ---------------------------
out="$(run "${RO[@]}" "${NET[@]}" -e GRAAL_RUN_TOKEN="$JETON" "$IMAGE" sh -c "$INIT
  echo \"fichiers=\$(find /workspace -type f | wc -l)\"
  echo \"sha256=\$(sha256sum /workspace/src/code.py | cut -d' ' -f1)\"
  echo \"proprio=\$(stat -c %u /workspace/src/code.py)\"")"
expect "init : fichiers décompressés" 3 "$(printf '%s\n' "$out" | sed -n 's/^fichiers=//p')"
expect "init : src/code.py intact (sha256)" "$WANT" "$(printf '%s\n' "$out" | sed -n 's/^sha256=//p')"
expect "init : fichiers à 10001" 10001 "$(printf '%s\n' "$out" | sed -n 's/^proprio=//p')"

# 4. Mauvais jeton : curl refuse, l'init échoue (et fait échouer le run) ----------
set +e
run "${RO[@]}" "${NET[@]}" -e GRAAL_RUN_TOKEN=mauvais "$IMAGE" sh -c "$INIT" >/dev/null 2>&1
rc=$?
set -e
expect "init avec mauvais jeton -> code (curl 22)" 22 "$rc"

# 5. Archive piégée : rien n'est écrit hors de /workspace -------------------------
out="$(run "${RO[@]}" "${NET[@]}" -e GRAAL_RUN_TOKEN="$JETON" "$IMAGE" sh -c '
  curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/piege" -o /tmp/piege.zip
  unzip -q -o /tmp/piege.zip -d /workspace 2>/dev/null
  echo "unzip_rc=$?"
  test -e /tmp/evasion.txt && echo "evasion=OUI" || echo "evasion=non"
  test -e /workspace/tmp/evasion.txt && echo "confine=oui" || echo "confine=non"')"
expect "archive piégée : /tmp/evasion.txt absent" non "$(printf '%s\n' "$out" | sed -n 's/^evasion=//p')"
expect "archive piégée : ramenée sous /workspace" oui "$(printf '%s\n' "$out" | sed -n 's/^confine=//p')"
printf '      unzip sur archive piégée : code %s (« ../ » retiré, avertissement sur stderr)\n' \
  "$(printf '%s\n' "$out" | sed -n 's/^unzip_rc=//p')"

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
