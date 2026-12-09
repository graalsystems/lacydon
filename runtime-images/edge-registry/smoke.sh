#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — edge-registry, comme le chart le lance (deploy/graal/templates/edge-registry.yaml) :
# uid par défaut (101), --read-only, /tmp en tmpfs, --cap-drop=ALL, no-new-privileges, nginx lancé avec une
# configuration montée (la forme de edge-registry-configmap.yaml, sans l'amont). Vérifié : identité, brotli-libs
# >= 1.2.1-r0, nginx -t, /healthz → 200 depuis un second conteneur.
#
#   runtime-images/edge-registry/smoke.sh [image]      (défaut : graal-rt-test/edge-registry:local)
set -euo pipefail
IMAGE="${1:-graal-rt-test/edge-registry:local}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges --read-only --tmpfs /tmp:rw,nosuid,mode=1777)
WORK="$(mktemp -d)"; TAG="graal-rt-test-edge-registry-$$"
cleanup() { docker rm -f "$TAG" >/dev/null 2>&1 || true; rm -rf "$WORK"; }
trap cleanup EXIT
ok() { printf '✔ %s\n' "$*"; }
die() { printf '✘ %s\n' "$*" >&2; exit 1; }

cat > "$WORK/nginx.conf" <<'CONF'
worker_processes 1;
pid /tmp/nginx.pid;
error_log /dev/stderr notice;
events { worker_connections 1024; }
http {
  client_body_temp_path /tmp/client_temp;
  proxy_temp_path /tmp/proxy_temp;
  fastcgi_temp_path /tmp/fastcgi_temp;
  uwsgi_temp_path /tmp/uwsgi_temp;
  scgi_temp_path /tmp/scgi_temp;
  server_tokens off;
  access_log /dev/stdout;
  server {
    listen 8080;
    location = /healthz { return 200 "ok\n"; }
    location / { return 404; }
  }
}
CONF
chmod 0444 "$WORK/nginx.conf"; chmod 0755 "$WORK"

[ "$(docker run --rm "${PSA[@]}" --entrypoint id "$IMAGE" -u)" = 101 ] || die "uid par défaut ≠ 101"
ok "uid par défaut 101"
v="$(docker run --rm "${PSA[@]}" --entrypoint sh "$IMAGE" -c 'apk info -e -v brotli-libs')"
docker run --rm "${PSA[@]}" --entrypoint sh "$IMAGE" -c \
  '[ "$(apk version -t "$(apk info -e -v brotli-libs | sed "s/^brotli-libs-//")" 1.2.1-r0)" != "<" ]' \
  || die "brotli-libs trop ancien : $v"
ok "$v (>= 1.2.1-r0)"
docker run --rm "${PSA[@]}" -v "$WORK:/etc/graal-registry:ro" --entrypoint nginx "$IMAGE" \
  -t -c /etc/graal-registry/nginx.conf >/dev/null 2>&1 || die "nginx -t refuse la configuration"
ok "nginx -t"
docker run -d --name "$TAG" "${PSA[@]}" -v "$WORK:/etc/graal-registry:ro" --entrypoint nginx "$IMAGE" \
  -c /etc/graal-registry/nginx.conf -g 'daemon off;' >/dev/null
for _ in $(seq 1 20); do
  code="$(docker run --rm --network "container:$TAG" --entrypoint curl "$IMAGE" -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/healthz || true)"
  [ "$code" = 200 ] && break; sleep 0.5
done
[ "$code" = 200 ] || { docker logs "$TAG" >&2; die "/healthz → $code"; }
ok "/healthz → 200 (rootfs en lecture seule, uid 101, capacités retirées)"
