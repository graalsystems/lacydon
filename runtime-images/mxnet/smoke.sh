#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image mxnet (FIGÉE, projet retiré : voir Dockerfile), sous contrainte PSA
# restricted simulée (--cap-drop=ALL --security-opt=no-new-privileges) et SANS --user :
# c'est l'identité par défaut de l'image qui est vérifiée (uid/gid 10001).
# Usage : runtime-images/mxnet/smoke.sh [image]     (défaut : graal-rt-test/mxnet:1.9.1)
set -euo pipefail
IMG=${1:-graal-rt-test/mxnet:1.9.1}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}")
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }
cid=""; trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl présent"
"${RUN[@]}" "$IMG" sh -c '[ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1' || die "tini/curl"
ok "PID 1 = tini"

step "commande du gabarit (§6.4) : tini -g -- /bin/sh …, code de sortie relayé"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, attendu 3"
ok "code 3 relayé"

step "SIGTERM relayé par tini (python sans gestionnaire)"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; t0=$(date +%s%N); docker stop -t 10 "$cid" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
ms=$(( (t1 - t0) / 1000000 ))
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || die "code $rc en ${ms} ms (attendu 143, < 5 s)"
ok "arrêt en ${ms} ms, code 143"

# Entraînement minuscule (gluon) : régression linéaire y = x·[1,2,3,4], 50 pas de SGD.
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

step "entraînement minuscule (gluon, CPU)"
"${RUN[@]}" "$IMG" python3 - <<<"$TRAIN_PY" || die "entraînement mxnet"
ok "perte divisée par > 20"

# Rendez-vous ps-lite de la fiche §3.12 dans un conteneur : scheduler (`import mxnet`),
# server (`import mxnet`), worker (kvstore dist_sync). Question ouverte du §3.12 :
# « ps-lite accepte-t-il un nom d'hôte ? ». Réponse mesurée : le SCHEDULER fait un bind
# ZMQ sur DMLC_PS_ROOT_URI, qui doit donc être une IP (avec un nom : « bind failed ») ;
# server et worker, eux, joignent le scheduler par son nom sans difficulté. Forme à
# retenir en Kubernetes : scheduler DMLC_PS_ROOT_URI=$POD_IP, les autres
# DMLC_PS_ROOT_URI=scheduler.r-<clé>… Le nom du conteneur (résolu par /etc/hosts) joue
# ici le rôle du nom DNS du cluster.
PSLITE_SH=$(cat <<'EOF'
set -eu
export DMLC_PS_ROOT_PORT=9092 DMLC_NUM_SERVER=1 DMLC_NUM_WORKER=1
rendezvous() {   # $1 = DMLC_PS_ROOT_URI du scheduler, $2 = celui du server et du worker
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
print("  worker rang", kv.rank, "/", kv.num_workers, ": push 8 -> pull", out.asnumpy()[0].tolist())
' || { echo "worker en échec"; tail -3 /tmp/sched.log /tmp/server.log; return 1; }
  rs=0; wait $s || rs=$?; rv=0; wait $v || rv=$?
  echo "  scheduler sur $1, server/worker vers $2 : scheduler sorti en $rs, server sorti en $rv"
  [ "$rs" = 0 ] && [ "$rv" = 0 ]
}
rendezvous 127.0.0.1 127.0.0.1
rendezvous "$(hostname -i)" "$(hostname)"
# Le scheduler lancé avec un NOM échoue tout de suite (bind ZMQ) : on le constate.
rc=0; DMLC_PS_ROOT_URI="$(hostname)" DMLC_ROLE=scheduler timeout 20 python3 -c 'import mxnet' >/tmp/sched-nom.log 2>&1 || rc=$?
grep -q "bind failed" /tmp/sched-nom.log && [ "$rc" != 0 ] \
  || { echo "attendu : scheduler en échec « bind failed » avec un nom (code $rc)"; tail -3 /tmp/sched-nom.log; exit 1; }
echo "  scheduler avec DMLC_PS_ROOT_URI=<nom> : code $rc, « bind failed » (constat, attendu)"
EOF
)

step "ps-lite : scheduler + server + worker (dist_sync), par IP, puis clients par nom d'hôte"
"${RUN[@]}" "$IMG" sh -s <<<"$PSLITE_SH" || die "rendez-vous ps-lite"
ok "ps-lite IP/IP et IP/nom ; scheduler et server sortent seuls en 0 ; scheduler par nom = bind failed"

step "racine en lecture seule (/tmp et /workspace seuls inscriptibles)"
"${RO[@]}" "$IMG" python3 - <<<"$TRAIN_PY" || die "entraînement en lecture seule"
ok "entraînement en lecture seule"

printf '\nSMOKE mxnet OK (%s)\n' "$IMG"
