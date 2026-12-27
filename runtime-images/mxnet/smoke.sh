#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — mxnet image (FROZEN, retired project: see Dockerfile), under a simulated PSA
# restricted constraint (--cap-drop=ALL --security-opt=no-new-privileges) and WITHOUT --user:
# it is the image’s default identity that is verified (uid/gid 10001).
# Usage: runtime-images/mxnet/smoke.sh [image]     (default: graal-rt-test/mxnet:1.9.1)
set -euo pipefail
IMG=${1:-graal-rt-test/mxnet:1.9.1}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}")
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   FAILED  %s\n' "$*" >&2; exit 1; }
cid=""; trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT

step "default identity (without --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, expected 10001:10001"
ok "uid:gid = $ids"

step "tini as PID 1, curl present"
"${RUN[@]}" "$IMG" sh -c '[ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1' || die "tini/curl"
ok "PID 1 = tini"

step "template command (§6.4): tini -g -- /bin/sh …, exit code relayed"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, expected 3"
ok "code 3 relayed"

step "SIGTERM relayed by tini (python without a handler)"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; t0=$(date +%s%N); docker stop -t 10 "$cid" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
ms=$(( (t1 - t0) / 1000000 ))
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || die "code $rc en ${ms} ms (expected 143, < 5 s)"
ok "stopped in ${ms} ms, code 143"

# Tiny training (gluon): linear regression y = x·[1,2,3,4], 50 SGD steps.
TRAIN_PY=$(cat <<'EOF'
import platform, numpy as np, mxnet as mx
from mxnet import autograd, gluon, nd
mx.random.seed(0)
X = nd.random.uniform(shape=(256, 4)); Y = nd.dot(X, nd.array([[1], [2], [3], [4]]))
net = gluon.nn.Dense(1); net.initialize(mx.init.Zero())
loss_fn = gluon.loss.L2Loss()
tr = gluon.Trainer(net.collect_params(), "sgd", {"learning_rate": 0.5})
losses = []
for _ in range(50):
    with autograd.record():
        l = loss_fn(net(X), Y)
    l.backward(); tr.step(256); losses.append(float(l.mean().asscalar()))
assert losses[-1] < losses[0] / 20, losses
print(f"python {platform.python_version()} mxnet {mx.__version__} numpy {np.__version__} : "
      f"perte {losses[0]:.4f} -> {losses[-1]:.4f}")
EOF
)

step "tiny training (gluon, CPU)"
"${RUN[@]}" "$IMG" python3 - <<<"$TRAIN_PY" || die "mxnet training"
ok "loss divided by > 20"

# ps-lite rendezvous of record §3.12 in one container: scheduler (`import mxnet`),
# server (`import mxnet`), worker (kvstore dist_sync). Open question of §3.12:
# "does ps-lite accept a host name?". Measured answer: the SCHEDULER does a ZMQ bind
# on DMLC_PS_ROOT_URI, which must therefore be an IP (with a name: "bind failed");
# server and worker, on the other hand, reach the scheduler by name without trouble. Shape to
# use in Kubernetes: scheduler DMLC_PS_ROOT_URI=$POD_IP, the others
# DMLC_PS_ROOT_URI=scheduler.r-<key>… The container name (resolved through /etc/hosts) plays
# the role of the cluster DNS name here.
PSLITE_SH=$(cat <<'EOF'
set -eu
export DMLC_PS_ROOT_PORT=9092 DMLC_NUM_SERVER=1 DMLC_NUM_WORKER=1
rendezvous() {   # $1 = DMLC_PS_ROOT_URI of the scheduler, $2 = that of the server and worker
  DMLC_PS_ROOT_URI="$1" DMLC_ROLE=scheduler timeout 60 python3 -c 'import mxnet' >/tmp/sched.log 2>&1 &
  s=$!
  DMLC_PS_ROOT_URI="$2" DMLC_ROLE=server timeout 60 python3 -c 'import mxnet' >/tmp/server.log 2>&1 &
  v=$!
  DMLC_PS_ROOT_URI="$2" DMLC_ROLE=worker timeout 60 python3 -c '
import mxnet as mx
kv = mx.kv.create("dist_sync")
kv.init(3, mx.nd.ones((2, 3)))
kv.push(3, mx.nd.ones((2, 3)) * 8)
out = mx.nd.zeros((2, 3)); kv.pull(3, out=out)
assert (out.asnumpy() == 8).all(), out
print("  worker rank", kv.rank, "/", kv.num_workers, ": push 8 -> pull", out.asnumpy()[0].tolist())
' || { echo "worker failed"; tail -n 3 /tmp/sched.log /tmp/server.log; return 1; }
  rs=0; wait $s || rs=$?; rv=0; wait $v || rv=$?
  echo "  scheduler on $1, server/worker to $2: scheduler exited with $rs, server exited with $rv"
  [ "$rs" = 0 ] && [ "$rv" = 0 ]
}
rendezvous 127.0.0.1 127.0.0.1
rendezvous "$(hostname -i)" "$(hostname)"
# The scheduler started with a NAME fails immediately (ZMQ bind): we observe it.
rc=0; DMLC_PS_ROOT_URI="$(hostname)" DMLC_ROLE=scheduler timeout 20 python3 -c 'import mxnet' >/tmp/sched-nom.log 2>&1 || rc=$?
grep -q "bind failed" /tmp/sched-nom.log && [ "$rc" != 0 ] \
  || { echo "expected: scheduler fails with 'bind failed' with a name (code $rc)"; tail -3 /tmp/sched-nom.log; exit 1; }
echo "  scheduler with DMLC_PS_ROOT_URI=<name>: code $rc, 'bind failed' (observation, expected)"
EOF
)

step "ps-lite: scheduler + server + worker (dist_sync), by IP, then clients by host name"
"${RUN[@]}" "$IMG" sh -s <<<"$PSLITE_SH" || die "ps-lite rendezvous"
ok "ps-lite IP/IP and IP/name; scheduler and server exit on their own with 0; scheduler by name = bind failed"

step "read-only root (only /tmp and /workspace writable)"
"${RO[@]}" "$IMG" python3 - <<<"$TRAIN_PY" || die "read-only training"
ok "read-only training"

printf '\nSMOKE mxnet OK (%s)\n' "$IMG"
