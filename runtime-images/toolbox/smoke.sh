#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — toolbox, sous contrainte PSA restricted simulée.
#
#   runtime-images/toolbox/smoke.sh [image]      (défaut : graal-rt-test/toolbox:3.21)
#
# Jamais de --user sur l'image testée : on prouve l'identité PAR DÉFAUT (10001).
# Toujours --cap-drop=ALL --security-opt=no-new-privileges. Les essais fonctionnels
# tournent en --read-only avec des tmpfs sur HOME, /tmp et /workspace (les emptyDir
# du pod, orchestrateur-runs.md §2.6) : readOnlyRootFilesystem est donc prouvé aussi.
#
# Ce qui est vérifié : identité, tini en PID 1, outils présents et kubectl absent,
# un calcul jq, le runtime `bash` (§3.2 : user.sh sous errexit/pipefail, code de
# sortie rendu par tini), l'init `unseal` (§6.4 : curl avec jeton de run vers un
# faux graal-api, fichier 0600, valeur avec apostrophe intacte, refus sans jeton),
# et le geste `graal-tools` (§3.5) : tini et busybox copiés depuis la toolbox
# tournent dans une image SANS musl (preuve qu'ils sont statiques), code de sortie
# et relais de SIGTERM compris.
#
# Dépendances hôte : docker. Images auxiliaires (épinglées, jamais poussées) :
# python:3.11-slim-bookworm (faux graal-api), debian:trixie-slim (image « étrangère »).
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
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

echo "== $IMAGE"

# 1. Identité par défaut et PID 1 ------------------------------------------------
expect "id -u (défaut)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (défaut)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"

# 2. Outils, kubectl absent, calcul, rootfs figé -------------------------------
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
  echo "somme=$(jq -n "[range(1;101)] | add")"
  touch "$HOME/ok" /tmp/ok /workspace/ok && echo "ecritures=ok"
  if touch /root-ecrit 2>/dev/null || touch /etc/ecrit 2>/dev/null; then echo "rootfs=ECRIT"; else echo "rootfs=fige"; fi
')"
printf '%s\n' "$out" | sed 's/^/      /'
expect "kubectl" absent "$(printf '%s\n' "$out" | sed -n 's/^kubectl=//p')"
expect "jq : somme 1..100" 5050 "$(printf '%s\n' "$out" | sed -n 's/^somme=//p')"
expect "écritures HOME,/tmp,/workspace (rootfs RO)" ok "$(printf '%s\n' "$out" | sed -n 's/^ecritures=//p')"
expect "rootfs non inscriptible" fige "$(printf '%s\n' "$out" | sed -n 's/^rootfs=//p')"
for t in bash curl jq unzip aws tini busybox kinit; do
  v="$(printf '%s\n' "$out" | sed -n "s/^$t=//p")"
  if [ -n "$v" ]; then pass "$t présent ($v)"; else ko "$t absent"; fi
done

# Sans --read-only (état du pod aujourd'hui) : / reste non inscriptible pour 10001.
expect "/ non inscriptible (rootfs RW)" refuse \
  "$(run "$IMAGE" sh -c 'touch /x 2>/dev/null && echo ecrit || echo refuse')"

# 3. Runtime `bash` (§3.2) : user.sh sous errexit/pipefail, code rendu par tini ----
mkdir -p "$WORK/run"
cat > "$WORK/run/user.sh" <<'EOF'
s=0
for n in "$@"; do s=$((s + n)); done
echo "somme=$s"
test "$s" -eq 6
EOF
chmod 0644 "$WORK/run/user.sh"
expect "bash user.sh 1 2 3" "somme=6" \
  "$(run "${RO[@]}" -v "$WORK/run:/opt/graal/run:ro" "$IMAGE" \
      bash -o errexit -o pipefail /opt/graal/run/user.sh 1 2 3)"
set +e
run "${RO[@]}" -v "$WORK/run:/opt/graal/run:ro" "$IMAGE" \
  bash -o errexit -o pipefail /opt/graal/run/user.sh 1 2 4 >/dev/null
rc=$?
set -e
expect "bash user.sh échec -> code de sortie" 1 "$rc"

# 4. Init `unseal` (§6.4) contre un faux graal-api --------------------------------
JETON="run-token-$$"
docker run -d --name "$TAG-api" "${PSA[@]}" --user 65534:65534 \
  -e JETON="$JETON" "$API_IMAGE" python3 -c '
import http.server, os, sys
JETON = os.environ["JETON"]
BODY = b"export GRAAL_SMOKE=\x27l\x27\\\x27\x27unseal marche\x27\n"
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/api/v1/runs/self/unseal":
            self.send_error(404); return
        if self.headers.get("Authorization") != "Bearer " + JETON:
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
out="$(run "${RO[@]}" "${UNSEAL[@]}" -e GRAAL_RUN_TOKEN="$JETON" "$IMAGE" sh -c '
  set -e
  umask 077
  curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/api/v1/runs/self/unseal" \
       -o /var/run/graal/unsealed/env
  echo "mode=$(stat -c %a /var/run/graal/unsealed/env)"
  . /var/run/graal/unsealed/env
  echo "valeur=$GRAAL_SMOKE"
')"
expect "unseal : mode du fichier" 600 "$(printf '%s\n' "$out" | sed -n 's/^mode=//p')"
expect "unseal : valeur intacte" "l'unseal marche" "$(printf '%s\n' "$out" | sed -n 's/^valeur=//p')"
set +e
run "${RO[@]}" "${UNSEAL[@]}" -e GRAAL_RUN_TOKEN=mauvais "$IMAGE" sh -c '
  curl -fsS -H "Authorization: Bearer $GRAAL_RUN_TOKEN" "$GRAAL_API/api/v1/runs/self/unseal" \
       -o /var/run/graal/unsealed/env' >/dev/null 2>&1
rc=$?
set -e
expect "unseal : mauvais jeton -> curl échoue (22 = HTTP >= 400)" 22 "$rc"

# 5. Geste `graal-tools` (§3.5) ----------------------------------------------------
mkdir -p "$WORK/bin"
chmod 0777 "$WORK/bin"
run "${RO[@]}" -v "$WORK/bin:/opt/graal/bin" "$IMAGE" sh -c '
  cp /sbin/tini-static /opt/graal/bin/tini &&
  cp /bin/busybox.static /opt/graal/bin/busybox &&
  chmod 0555 /opt/graal/bin/tini /opt/graal/bin/busybox'
# Image étrangère : glibc, pas de musl. Un binaire musl dynamique y échouerait.
FOREIGN=(--read-only --user 10001:10001 -v "$WORK/bin:/opt/graal/bin:ro"
         --entrypoint /opt/graal/bin/tini "$FOREIGN_IMAGE" -g -- /opt/graal/bin/busybox)
set +e
run "${FOREIGN[@]}" sh -c 'test ! -e /lib/ld-musl-x86_64.so.1 && exit 3'
rc=$?
set -e
expect "graal-tools : tini+busybox statiques hors musl, code de sortie" 3 "$rc"

docker run -d --name "$TAG-sig" "${PSA[@]}" "${FOREIGN[@]}" sh -c 'sleep 60' >/dev/null
sleep 1
t0=$(date +%s%N)
docker stop -t 10 "$TAG-sig" >/dev/null
t1=$(date +%s%N)
rc="$(docker inspect -f '{{.State.ExitCode}}' "$TAG-sig")"
ms=$(( (t1 - t0) / 1000000 ))
expect "graal-tools : SIGTERM relayé par tini -> code" 143 "$rc"
if [ "$ms" -lt 5000 ]; then pass "graal-tools : arrêt en ${ms} ms (< 5 s, pas de SIGKILL)"; else ko "arrêt en ${ms} ms"; fi

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
