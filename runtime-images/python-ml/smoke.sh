#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — python-ml image (and, with ML_FLAVOR=gpu, python-ml-gpu without a GPU), under
# a simulated PSA restricted constraint (--cap-drop=ALL --security-opt=no-new-privileges) and
# WITHOUT --user: it is the image’s default identity that is verified (uid/gid 10001).
# Usage: runtime-images/python-ml/smoke.sh [image]   (default: graal-rt-test/python-ml:2026-09-28)
#         ML_FLAVOR=gpu ML_FRAMEWORKS=torch|tensorflow runtime-images/python-ml/smoke.sh <image>
#           (called by pytorch-gpu/smoke.sh and tensorflow-gpu/smoke.sh)
# ML_FRAMEWORKS: the deep frameworks the image MUST carry (default: both, python-ml).
#   A framework absent from the list must be ABSENT from the image (the -gpu variants separate them:
#   TensorFlow then triton in the same process = segmentation fault, measured on 2026-09-28).
set -euo pipefail
IMG=${1:-graal-rt-test/python-ml:2026-09-28}
ML_FLAVOR=${ML_FLAVOR:-cpu}
ML_FRAMEWORKS=${ML_FRAMEWORKS:-tensorflow torch}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
# /dev/shm in memory, like the `shm` volume of §2.6 (PyTorch).
RUN=(docker run --rm -i "${PSA[@]}" --shm-size=512m -e ML_FLAVOR="$ML_FLAVOR" -e ML_FRAMEWORKS="$ML_FRAMEWORKS")
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=2g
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

# A tiny training per framework, then MLflow (local SQLite tracking, model
# logged and reloaded). Written to a file: the xgboost workers (multiprocessing
# "spawn") reimport __main__.
TRAIN_PY=$(cat <<'EOF'
import importlib.util, os, platform
import numpy as np

def main():
    flavor = os.environ.get("ML_FLAVOR", "cpu")
    fws = os.environ.get("ML_FRAMEWORKS", "tensorflow torch").split()
    has_tf, has_torch = "tensorflow" in fws, "torch" in fws
    for name, want in (("tensorflow", has_tf), ("torch", has_torch), ("triton", has_torch and flavor == "gpu")):
        present = importlib.util.find_spec(name) is not None
        assert present == want, f"{name}: present={present}, expected={want}"
    rng = np.random.default_rng(0)
    X = rng.random((512, 4), dtype=np.float32)
    y = X @ np.array([1.0, 2.0, 3.0, 4.0], dtype=np.float32)
    out = {}

    if has_tf:
      import tensorflow as tf
      m = tf.keras.Sequential([tf.keras.Input((4,)), tf.keras.layers.Dense(1)])
      m.compile(optimizer=tf.keras.optimizers.SGD(0.1), loss="mse")
      h = m.fit(X, y, epochs=30, batch_size=64, verbose=0).history["loss"]
      assert h[-1] < h[0] / 20, h
      out["tensorflow"] = f"{tf.__version__} (keras {tf.keras.__version__ if hasattr(tf.keras, '__version__') else '?'}) mse {h[0]:.3f} -> {h[-1]:.4f}"

    if has_torch:
      import torch
      torch.manual_seed(0)
      lin = torch.nn.Linear(4, 1); opt = torch.optim.SGD(lin.parameters(), lr=0.1)
      Xt, yt = torch.from_numpy(X), torch.from_numpy(y).unsqueeze(1)
      first = None
      for _ in range(200):
          opt.zero_grad(); loss = torch.nn.functional.mse_loss(lin(Xt), yt); loss.backward(); opt.step()
          first = loss.item() if first is None else first
      assert loss.item() < first / 20
      out["torch"] = f"{torch.__version__} mse {first:.3f} -> {loss.item():.4f}"

    import xgboost as xgb
    ev = {}
    d = xgb.DMatrix(X, y)
    xgb.train({"objective": "reg:squarederror", "max_depth": 3, "eta": 0.3, "nthread": 2}, d, 30,
              evals=[(d, "train")], evals_result=ev, verbose_eval=False)
    r = ev["train"]["rmse"]; assert r[-1] < r[0] / 5, r
    out["xgboost"] = f"{xgb.__version__} rmse {r[0]:.3f} -> {r[-1]:.4f}"

    import lightgbm as lgb
    ev2 = {}
    ds = lgb.Dataset(X, y)
    lgb.train({"objective": "regression", "verbose": -1, "num_threads": 2}, ds, 30,
              valid_sets=[ds], valid_names=["train"], callbacks=[lgb.record_evaluation(ev2)])
    r2 = ev2["train"]["l2"]; assert r2[-1] < r2[0] / 5, r2
    out["lightgbm"] = f"{lgb.__version__} l2 {r2[0]:.3f} -> {r2[-1]:.4f}"

    import sklearn
    from sklearn.datasets import make_classification
    from sklearn.linear_model import LogisticRegression
    Xc, yc = make_classification(n_samples=500, n_features=8, random_state=0)
    clf = LogisticRegression(max_iter=500).fit(Xc, yc); acc = clf.score(Xc, yc)
    assert acc > 0.8, acc
    out["scikit-learn"] = f"{sklearn.__version__} exactitude {acc:.3f}"

    import mlflow, mlflow.sklearn
    mlflow.set_tracking_uri("sqlite:////tmp/mlflow.db")
    with mlflow.start_run():
        mlflow.log_param("C", 1.0); mlflow.log_metric("acc", acc)
        info = mlflow.sklearn.log_model(clf, name="model")
    loaded = mlflow.sklearn.load_model(info.model_uri)
    assert (loaded.predict(Xc) == clf.predict(Xc)).all()
    out["mlflow"] = f"{mlflow.__version__} SQLite run, model logged then reloaded ({info.model_uri})"

    # What the variant bundles on the GPU side (without a GPU: only the build).
    bi = tf.sysconfig.get_build_info() if has_tf else {}
    if flavor == "gpu":
        assert xgb.build_info().get("USE_CUDA"), xgb.build_info()
        parts = []
        if has_torch:
            assert torch.version.cuda and torch.version.cuda.startswith("12."), torch.version.cuda
            import triton  # loaded by torch._dynamo as of torch.optim: it already is here
            parts.append(f"torch CUDA {torch.version.cuda}, cuda available={torch.cuda.is_available()}, "
                         f"arch torch [{torch._C._cuda_getArchFlags()}], triton {triton.__version__}")
        if has_tf:
            assert bi.get("is_cuda_build"), bi
            parts.append(f"TF CUDA {bi.get('cuda_version')} cuDNN {bi.get('cudnn_version')} "
                         f"capabilities [{bi.get('cuda_compute_capabilities')}], "
                         f"GPU TF visibles {len(tf.config.list_physical_devices('GPU'))}")
        out["gpu (construction)"] = " ; ".join(parts + ["xgboost USE_CUDA"])
    else:
        assert torch.version.cuda is None, torch.version.cuda
        assert not bi.get("is_cuda_build"), bi
        assert not xgb.build_info().get("USE_CUDA"), xgb.build_info()
        out["cpu"] = "torch without CUDA, TensorFlow without CUDA, xgboost without CUDA"
    out["frameworks"] = f"{' + '.join(fws)} (the others absent, verified)"

    print(f"python {platform.python_version()}")
    for k, v in out.items():
        print(f"  {k:<19} {v}")

if __name__ == "__main__":
    main()
EOF
)

# Rendezvous of the records, locally: torchrun with 2 "nodes" (shape of record §3.11:
# --nnodes, --node-rank, --master-addr, --master-port 29500, -m module, gloo backend)
# and xgboost Rabit tracker with 2 workers (record §3.13: API names to be checked on the
# pinned version).
DIST_SH=$(cat <<'EOF'
set -eu
mkdir -p /tmp/mods
cat > /tmp/mods/graal_ddp_smoke.py <<'PY'
import torch, torch.distributed as dist
dist.init_process_group("gloo")
t = torch.tensor([float(dist.get_rank() + 1)]); dist.all_reduce(t)
assert t.item() == 3.0, t
print(f"torchrun : rank {dist.get_rank()}/{dist.get_world_size()}, all_reduce gloo = {t.item()}")
dist.destroy_process_group()
PY
cd /tmp/mods
case " $ML_FRAMEWORKS " in *" torch "*)
for rank in 0 1; do
  timeout 120 torchrun --nnodes=2 --nproc-per-node=1 --node-rank=$rank --master-addr=127.0.0.1 \
    --master-port=29500 -m graal_ddp_smoke >/tmp/torchrun-$rank.log 2>&1 &
done
rc=0; wait || rc=$?
cat /tmp/torchrun-0.log /tmp/torchrun-1.log | grep -E 'torchrun :|Error' || true
[ "$rc" = 0 ] && grep -q "all_reduce gloo = 3.0" /tmp/torchrun-0.log || { tail -20 /tmp/torchrun-*.log; exit 1; }
;;
*) echo "torchrun: not applicable (no torch in this image)" ;;
esac

cat > /tmp/mods/xgb_tracker_smoke.py <<'PY'
import inspect, multiprocessing as mp
import numpy as np, xgboost as xgb
from xgboost import collective
from xgboost.tracker import RabitTracker

def worker(args, rank, q):
    with collective.CommunicatorContext(**args):
        r, n = collective.get_rank(), collective.get_world_size()
        rng = np.random.default_rng(r)
        X = rng.random((200, 4)); y = X @ np.array([1.0, 2.0, 3.0, 4.0])
        ev = {}
        d = xgb.DMatrix(X, y)
        xgb.train({"objective": "reg:squarederror", "tree_method": "hist", "nthread": 1}, d, 10,
                  evals=[(d, "train")], evals_result=ev, verbose_eval=False)
        q.put((r, n, ev["train"]["rmse"][-1]))

if __name__ == "__main__":
    print("RabitTracker", inspect.signature(RabitTracker.__init__))
    tracker = RabitTracker(n_workers=2, host_ip="127.0.0.1", port=9091)
    tracker.start()
    args = tracker.worker_args()
    print("worker_args()", args)
    ctx = mp.get_context("spawn"); q = ctx.Queue()
    ps = [ctx.Process(target=worker, args=(args, i, q)) for i in range(2)]
    [p.start() for p in ps]; [p.join(120) for p in ps]
    tracker.wait_for(60)
    res = sorted(q.get(timeout=5) for _ in ps)
    assert [r for r, _, _ in res] == [0, 1] and all(n == 2 for _, n, _ in res), res
    assert all(p.exitcode == 0 for p in ps), [p.exitcode for p in ps]
    print("tracker xgboost : 2 workers, rangs", [r for r, _, _ in res], "rmse", [round(e, 4) for _, _, e in res])
PY
timeout 180 python3 /tmp/mods/xgb_tracker_smoke.py
EOF
)

NOISE='^WARNING: All log messages before absl|oneDNN custom operations|cpu_feature_guard|To enable the following instructions|rebuild TensorFlow with the appropriate'
log=$(mktemp); trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1; rm -f "$log"' EXIT

step "tiny training per framework ($ML_FRAMEWORKS, xgboost, LightGBM, scikit-learn) + MLflow"
"${RUN[@]}" "$IMG" sh -c 'cat > /tmp/train.py && exec python3 /tmp/train.py' <<<"$TRAIN_PY" >"$log" 2>&1 \
  || { cat "$log"; die "trainings"; }
grep -vE "$NOISE" "$log"
ok "frameworks : $ML_FRAMEWORKS + xgboost, LightGBM, scikit-learn, MLflow"

step "local distributed rendezvous: torchrun 2 nodes (gloo, if torch), xgboost Rabit tracker 2 workers"
"${RUN[@]}" "$IMG" sh -s <<<"$DIST_SH" || die "distributed rendezvous"
ok "distributed rendezvous ($ML_FRAMEWORKS)"

step "read-only root (only /tmp and /workspace writable)"
"${RO[@]}" "$IMG" sh -c 'cat > /tmp/train.py && exec python3 /tmp/train.py' <<<"$TRAIN_PY" >"$log" 2>&1 \
  || { cat "$log"; die "read-only trainings"; }
grep -vE "$NOISE" "$log" | grep -iE 'warn|error|read-only|permission' || true
ok "read-only trainings"

printf '\nSMOKE python-ml (%s) OK (%s)\n' "$ML_FLAVOR" "$IMG"
