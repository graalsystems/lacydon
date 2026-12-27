#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# pulsar smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only; tmpfs on /tmp, /workspace and HOME like the
# pod’s emptyDir volumes, and on /pulsar/data in place of the StatefulSet persistent volume).
# Then:
#   1. standalone started with the default command, HTTP admin API (8080) answers;
#   2. a message sent then received (pulsar-client, 6650);
#   3. function (§3.26): `pulsar-admin functions localrun` of the ExclamationFunction
#      example shipped in the image, input -> output with "!" appended.
# Usage: runtime-images/pulsar/smoke.sh [image]   (default graal-rt-test/pulsar:4.0.14)
set -euo pipefail

IMG="${1:-graal-rt-test/pulsar:4.0.14}"
NAME="graal-rt-smoke-pulsar-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777
    --tmpfs /pulsar/data:rw,exec,mode=1777)
NS=persistent://public/default

fail() { echo "FAILED: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME-fn" "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
x() { docker exec "$NAME" "$@"; }

echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"'

echo "== standalone startup, default command (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  # ready = public/default namespace created (the API answers before it is created)
  if x curl -fsS http://127.0.0.1:8080/admin/v2/namespaces/public 2>/dev/null | grep -q 'public/default'; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "standalone not ready after 180 s"
echo "admin HTTP : $(x curl -fsS http://127.0.0.1:8080/admin/v2/clusters)"

echo "== send then receive"
MSG="graal-smoke-$(date +%s)"
x bin/pulsar-admin topics create-subscription -s smoke "$NS/smoke"
x bin/pulsar-client produce -m "$MSG" -n 1 "$NS/smoke" >/dev/null
got=$(x bin/pulsar-client consume -s smoke -n 1 "$NS/smoke" 2>/dev/null | sed -n 's/.*content:\(.*\)$/\1/p')
[ "$got" = "$MSG" ] || fail "received '$got', expected '$MSG'"
echo "received: $got"

echo "== function (§3.26): functions localrun in a 2nd container (other unit, same network)"
# Separate container, RO root, blank /tmp: this is the pod of a `pulsar` unit that reaches
# the stream on 6650. The ExclamationFunction example is shipped in the image.
x bin/pulsar-admin topics create-subscription -s smoke "$NS/fn-out"
docker run -d --name "$NAME-fn" --network "container:$NAME" "${PSA[@]}" \
  --read-only --tmpfs /tmp:rw,exec,mode=1777 --tmpfs /home/graal:rw,exec,mode=1777 \
  "$IMG" bin/pulsar-admin functions localrun \
    --broker-service-url pulsar://127.0.0.1:6650 \
    --jar /pulsar/examples/api-examples.jar \
    --classname org.apache.pulsar.functions.api.examples.ExclamationFunction \
    --inputs "$NS/fn-in" --output "$NS/fn-out" --name exclamation >/dev/null
for _ in $(seq 1 60); do
  if x curl -fsS "http://127.0.0.1:8080/admin/v2/persistent/public/default/fn-in/subscriptions" 2>/dev/null \
       | grep -q 'public/default/exclamation'; then
    fnready=1; break
  fi
  sleep 2
done
[ "${fnready:-0}" = 1 ] || { docker logs --tail 40 "$NAME-fn" >&2; fail "function not subscribed after 120 s"; }
x bin/pulsar-client produce -m "$MSG" -n 1 "$NS/fn-in" >/dev/null
fn=$(x bin/pulsar-client consume -s smoke -n 1 "$NS/fn-out" 2>/dev/null | sed -n 's/.*content:\(.*\)$/\1/p')
[ "$fn" = "$MSG!" ] || { docker logs --tail 40 "$NAME-fn" >&2; fail "function output '$fn', expected '$MSG!'"; }
echo "function: $MSG -> $fn"
if docker logs "$NAME-fn" 2>&1 | grep 'Read-only file system' >/dev/null; then
  fail "localrun tried to write outside /tmp"
fi

echo "OK pulsar: uid 10001, tini PID 1, RO root, standalone 4.0, sent then received, localrun OK"
