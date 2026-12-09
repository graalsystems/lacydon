#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image hadoop-assess, sous contrainte PSA restricted simulée (--cap-drop=ALL
# --security-opt=no-new-privileges), SANS --user (identité par défaut : 10001), racine en lecture seule.
# Usage : runtime-images/hadoop-assess/smoke.sh [image]     (défaut : graal-rt-test/hadoop-assess:0.1.0)
set -euo pipefail
IMG=${1:-graal-rt-test/hadoop-assess:0.1.0}
HERE=$(cd "$(dirname "$0")" && pwd)

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}" --read-only
     --tmpfs /tmp:rw,exec,nosuid,size=64m
     --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl avec SPNEGO"
"${RUN[@]}" "$IMG" sh -c 'set -e; [ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1; curl --version | grep -q SPNEGO' || die "tini/curl/SPNEGO"
ok "PID 1 = tini, curl SPNEGO"

step "évaluation contre un faux cluster (RM, JobHistory, Oozie, WebHDFS, Ranger) DANS le conteneur"
# Le faux cluster des tests tourne dans le même conteneur (boucle locale) : on éprouve le module installé,
# pas celui du dépôt.
out=$("${RUN[@]}" -v "$HERE/tests:/opt/tests:ro" "$IMG" python3 -c '
import json, sys
sys.path.insert(0, "/opt/tests")
from fake_cluster import FakeCluster, NOW_MS
from graal_hadoop_assess.__main__ import run
with FakeCluster() as c:
    sources = {n: {"url": c.url} for n in ("resource_manager", "job_history", "oozie", "ranger")}
    sources["webhdfs"] = {"url": c.url, "user": "hdfs"}
    lines = []
    code = run({"sources": sources, "hdfs_paths": ["/data"]}, now_ms=NOW_MS, out=lines.append)
results = json.loads(next(l for l in lines if l.startswith("GRAAL_RUN_RESULTS "))[18:])
print("code", code, results["cluster"]["distribution"], sorted(v["status"] for v in results["sources"].values()))
') || die "évaluation"
echo "   $out"
[ "$out" = "code 0 CDP 7.1.7 ['ok', 'ok', 'ok', 'ok', 'ok']" ] || die "résultat inattendu : $out"
ok "rapport complet, cinq sources lues"

step "configuration absente : code 2, sans trace Python"
rc=0; "${RUN[@]}" "$IMG" python3 -m graal_hadoop_assess /workspace/absent.json >/dev/null 2>&1 || rc=$?
[ "$rc" = 2 ] || die "code $rc, attendu 2"
ok "code 2"

printf '\nSMOKE hadoop-assess OK (%s)\n' "$IMG"
