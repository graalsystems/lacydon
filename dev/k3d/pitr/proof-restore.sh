#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# REPLAYABLE proof of the backup and point-in-time restore
# of deploy/postgres, on a k3d cluster that is DISPOSABLE and DISTINCT from `k3d-graal`.
#
#   dev/k3d/pitr/proof-restore.sh            # everything, then destroys the cluster
#   KEEP=1 dev/k3d/pitr/proof-restore.sh     # keeps the cluster (debugging)
#
# What the script reproduces of the platform, and what it replaces:
# | Platform (dev)                                     | Here                                  |
# |----------------------------------------------------|---------------------------------------|
# | Zalando operator v1.14.0, spilo-17:4.0-p3          | the same images (ghcr.io)             |
# | `postgres-operator/pod-config` (SHARED bucket)     | its 14 keys, identical, endpoint      |
# |                                                    | and credentials → MinIO               |
# | Ceph RGW, one bucket + one user per cluster        | MinIO, one bucket + one user          |
# | Secret `graal-postgres-cluster-walg-dev`, created  | Secret set by this script (same name, |
# | outside git by the Ansible `postgres-walg-bucket`  | same three keys)                      |
# | namespace PSA restricted + Kyverno spilo-restricted| namespace without PSA (off topic here)|
#
# The `postgresql` CR is the RENDER of the chart with values-dev.yaml (hence the
# `walgSecretName` of graal#22), not a manifest written for the test.
#
# Scenario, and what each step proves:
#   1. row A written, then a forced base backup         → A is in the base backup;
#   2. row B written AFTER the base backup              → B exists ONLY in the WALs;
#   3. T = target instant; row C written after T        → C must NOT come back;
#   4. we wait for the NATURAL archiving of C's WAL     → that is the RPO, measured;
#   5. clone at T (release `graal-postgres-restore`)    → timed: that is the RTO;
#   6. in the clone: A and B present, C absent;
#   7. row D right after a segment change → the RPO in the worst case.
# The credentials are generated at each run and do not leave the disposable cluster.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../../.." && pwd)"
# values-dev.yaml of postgres: in the operator's deployment repository (GRAAL_OPERATOR_DIR).
PG_VALUES_DEV="$(. "$REPO_ROOT/dev/lib/common.sh" && operator_values postgres values-dev.yaml)" || exit 1
CLUSTER="${PITR_CLUSTER:-graal-pitr}"
[ "$CLUSTER" = "graal" ] && { echo "refused: k3d-graal serves the other sessions" >&2; exit 2; }
WORK="${PITR_WORK:-$(mktemp -d)}"
export KUBECONFIG="$WORK/kubeconfig"
NS=graal
SRC=graal-postgres-cluster
DST=graal-postgres-restore
BUCKET="$SRC-walg-dev"
SHARED_BUCKET=postgresql-staging
S3_ENDPOINT="http://minio.s3.svc.cluster.local:9000"

K3S_IMAGE="rancher/k3s:v1.31.14-k3s1"
SPILO_IMAGE="ghcr.io/zalando/spilo-17:4.0-p3"
OPERATOR_IMAGE_TAG="v1.14.0"          # = live image on dev, read on 2026-10-02
OPERATOR_CHART_VERSION="1.15.1"       # = the platform's chart (CRD)
# minio/minio and minio/mc have left Docker Hub (401, read on 2026-11-04): Chainguard images, pinned.
MINIO_IMAGE="cgr.dev/chainguard/minio@sha256:3c60a2a8c4d33409a9bc7a623a7fcbfb4605adc3d89422d2f53b3f673a6e5597"
# The -dev variant: the mc pod runs `sleep infinity` and `sh -c` commands (the base image has no shell).
MC_IMAGE="cgr.dev/chainguard/minio-client@sha256:39768db4c3fa811bc8f2e2a3e0add8ea391648b1c980de179985e1c353dc1805"

t() { date -u +%H:%M:%S; }
say() { printf '[%s] %s\n' "$(t)" "$*"; }
die() { printf '[%s] FAILED: %s\n' "$(t)" "$*" >&2; exit 1; }
k() { kubectl "$@"; }
psql_on() { # <pod> <sql>
  k -n "$NS" exec "$1" -c postgres -- psql -U postgres -d graal -tAXc "$2"
}
wait_for() { # <seconds> <description> <command…>
  local max="$1" what="$2"; shift 2
  local i=0
  until "$@" >/dev/null 2>&1; do
    i=$((i + 5)); [ "$i" -ge "$max" ] && die "timeout exceeded ($max s): $what"
    sleep 5
  done
}

# The Zalando operator chart: the GRAAL_PG_OPERATOR_CHART archive if given (the copy
# vendored by a platform), otherwise the UPSTREAM Zalando repository, at the same pinned version.
pg_operator_chart() { # <version>
  if [ -n "${GRAAL_PG_OPERATOR_CHART:-}" ]; then
    [ -f "$GRAAL_PG_OPERATOR_CHART" ] || die "GRAAL_PG_OPERATOR_CHART : archive not found ($GRAAL_PG_OPERATOR_CHART)"
    printf '%s\n' "$GRAAL_PG_OPERATOR_CHART"
  else
    printf '%s\n' postgres-operator --repo https://opensource.zalando.com/postgres-operator/charts/postgres-operator --version "$1"
  fi
}

cleanup() {
  if [ "${KEEP:-0}" = "1" ]; then
    say "KEEP=1: cluster k3d-$CLUSTER kept (KUBECONFIG=$KUBECONFIG)"
  else
    say "deleting cluster k3d-$CLUSTER"
    k3d cluster delete "$CLUSTER" >/dev/null 2>&1 || true
  fi
}

# ── 0. cluster disposable ──────────────────────────────────────────────────────────
say "cluster k3d-$CLUSTER (isolated kubeconfig: $KUBECONFIG)"
k3d cluster get "$CLUSTER" >/dev/null 2>&1 && die "k3d-$CLUSTER already exists: destroy it first"
trap cleanup EXIT
k3d cluster create "$CLUSTER" --image "$K3S_IMAGE" --no-lb \
  --k3s-arg "--disable=traefik@server:0" --kubeconfig-update-default=false --wait >/dev/null
k3d kubeconfig get "$CLUSTER" > "$KUBECONFIG"
chmod 600 "$KUBECONFIG"
for img in "$SPILO_IMAGE" "ghcr.io/zalando/postgres-operator:$OPERATOR_IMAGE_TAG" "$MINIO_IMAGE" "$MC_IMAGE"; do
  docker image inspect "$img" >/dev/null 2>&1 || docker pull -q "$img" >/dev/null
done
k3d image import -c "$CLUSTER" "$SPILO_IMAGE" "ghcr.io/zalando/postgres-operator:$OPERATOR_IMAGE_TAG" \
  "$MINIO_IMAGE" "$MC_IMAGE" >/dev/null
say "images imported"

# ── 1. Local S3: a SHARED bucket (the pod-config) and a bucket DEDICATED to graal ──
gen() { openssl rand -hex 20; }
ROOT_USER="root$(openssl rand -hex 4)"; ROOT_PASS="$(gen)"
SHARED_AK="shared$(openssl rand -hex 6)"; SHARED_SK="$(gen)"
GRAAL_AK="graalwalg$(openssl rand -hex 6)"; GRAAL_SK="$(gen)"
k create ns s3 >/dev/null
k -n s3 create secret generic minio-root --from-literal=user="${ROOT_USER}" --from-literal=pass="${ROOT_PASS}" >/dev/null
k apply -f - >/dev/null <<EOF
apiVersion: apps/v1
kind: Deployment
metadata: {name: minio, namespace: s3}
spec:
  selector: {matchLabels: {app: minio}}
  template:
    metadata: {labels: {app: minio}}
    spec:
      containers:
        - name: minio
          image: $MINIO_IMAGE
          imagePullPolicy: IfNotPresent
          args: [server, /data]
          env:
            - {name: MINIO_ROOT_USER, valueFrom: {secretKeyRef: {name: minio-root, key: user}}}
            - {name: MINIO_ROOT_PASSWORD, valueFrom: {secretKeyRef: {name: minio-root, key: pass}}}
          ports: [{containerPort: 9000}]
          readinessProbe: {httpGet: {path: /minio/health/ready, port: 9000}}
          volumeMounts: [{name: data, mountPath: /data}]
      volumes: [{name: data, emptyDir: {}}]
---
apiVersion: v1
kind: Service
metadata: {name: minio, namespace: s3}
spec:
  selector: {app: minio}
  ports: [{port: 9000, targetPort: 9000}]
EOF
k -n s3 rollout status deploy/minio --timeout=180s >/dev/null

# mc runs in a pod that stays there: it is the one used for the final checks.
k -n s3 run mc --image="$MC_IMAGE" --image-pull-policy=IfNotPresent --restart=Never \
  --env="MC_HOST_root=http://${ROOT_USER}:${ROOT_PASS}@minio.s3.svc.cluster.local:9000" \
  --env="MC_HOST_shared=http://${SHARED_AK}:${SHARED_SK}@minio.s3.svc.cluster.local:9000" \
  --env="MC_HOST_graal=http://${GRAAL_AK}:${GRAAL_SK}@minio.s3.svc.cluster.local:9000" \
  --command -- sleep infinity >/dev/null
k -n s3 wait --for=condition=Ready pod/mc --timeout=120s >/dev/null
mc() { k -n s3 exec mc -- mc "$@"; }
policy() { # <bucket>
  printf '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:*"],"Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}]}' "$1" "$1"
}
mc mb -q "root/$SHARED_BUCKET" >/dev/null
mc mb -q "root/$BUCKET" >/dev/null
k -n s3 exec mc -- sh -c "printf '%s' '$(policy "$SHARED_BUCKET")' > /tmp/p-shared.json; printf '%s' '$(policy "$BUCKET")' > /tmp/p-graal.json"
mc admin policy create root p-shared /tmp/p-shared.json >/dev/null
mc admin policy create root p-graal /tmp/p-graal.json >/dev/null
mc admin user add root "${SHARED_AK}" "${SHARED_SK}" >/dev/null
mc admin user add root "${GRAAL_AK}" "${GRAAL_SK}" >/dev/null
mc admin policy attach root p-shared --user "${SHARED_AK}" >/dev/null
mc admin policy attach root p-graal --user "${GRAAL_AK}" >/dev/null
say "MinIO: buckets $SHARED_BUCKET (shared) and $BUCKET (graal), one user each"

# ── 2. Zalando operator + pod-config like dev's ──────────────────────────
mapfile -t pg_chart < <(pg_operator_chart "$OPERATOR_CHART_VERSION")
k create ns postgres-operator >/dev/null
# The 14 keys of dev's pod-config (read on 2026-10-02), endpoint and keys
# replaced: it is the SHARED source that `spec.env` must override.
k -n postgres-operator create configmap pod-config \
  --from-literal=AWS_ACCESS_KEY_ID="${SHARED_AK}" \
  --from-literal=AWS_SECRET_ACCESS_KEY="${SHARED_SK}" \
  --from-literal=AWS_ENDPOINT="$S3_ENDPOINT" \
  --from-literal=AWS_REGION=fr-par \
  --from-literal=AWS_S3_FORCE_PATH_STYLE=true \
  --from-literal=BACKUP_NUM_TO_RETAIN=5 \
  --from-literal=BACKUP_SCHEDULE="00 10 * * *" \
  --from-literal=CLONE_USE_WALG_RESTORE=true \
  --from-literal=USE_WALG_BACKUP=true \
  --from-literal=USE_WALG_RESTORE=true \
  --from-literal=WALG_DISABLE_S3_SSE=true \
  --from-literal=WAL_BUCKET_SCOPE_PREFIX= \
  --from-literal=WAL_BUCKET_SCOPE_SUFFIX= \
  --from-literal=WAL_S3_BUCKET="$SHARED_BUCKET" >/dev/null
helm upgrade --install postgres-operator "${pg_chart[@]}" \
  -n postgres-operator \
  --set image.tag="$OPERATOR_IMAGE_TAG" \
  --set configGeneral.docker_image="$SPILO_IMAGE" \
  --set configKubernetes.pod_environment_configmap=postgres-operator/pod-config \
  --wait --timeout 5m >/dev/null
say "Zalando operator $OPERATOR_IMAGE_TAG (chart $OPERATOR_CHART_VERSION)"

# ── 3. the Secret set by the Ansible role, then the CR RENDERED by the chart ────────
k create ns "$NS" >/dev/null
walg_secret() { # <name>
  k -n "$NS" create secret generic "$1" \
    --from-literal=WAL_S3_BUCKET="$BUCKET" \
    --from-literal=AWS_ACCESS_KEY_ID="${GRAAL_AK}" \
    --from-literal=AWS_SECRET_ACCESS_KEY="${GRAAL_SK}" >/dev/null
}
walg_secret "$SRC-walg-dev"
render() { # <additional helm args…>
  helm template graal-postgres "$REPO_ROOT/deploy/postgres" --namespace "$NS" \
    -f "$PG_VALUES_DEV" \
    -f "$REPO_ROOT/dev/k3d/platform/values/postgres-local.yaml" \
    --show-only templates/postgres.yaml "$@"
}
render > "$WORK/source.yaml"
k apply -f "$WORK/source.yaml" >/dev/null
say "CR $SRC applied (chart render, values-dev.yaml)"
running() { [ "$(k -n "$NS" get postgresql "$1" -o jsonpath='{.status.PostgresClusterStatus}')" = "Running" ]; }
master_ready() {
  [ "$(k -n "$NS" get pod "$1-0" -o jsonpath='{.metadata.labels.spilo-role}')" = "master" ] &&
  [ "$(psql_on "$1-0" 'select pg_is_in_recovery()')" = "f" ]
}
wait_for 600 "cluster $SRC Running" running "$SRC"
wait_for 600 "primary $SRC ready" master_ready "$SRC"
say "cluster $SRC: Running, primary ready"

# ── 4. the pod has NO S3 key in clear text, and WAL-G targets graal's bucket ────────
k -n "$NS" get pod "$SRC-0" -o json | python3 -c '
import json, sys
pod = json.load(sys.stdin)
env = [e for c in pod["spec"]["containers"] if c["name"] == "postgres" for e in c.get("env", [])]
bad = 0
for name in ("WAL_S3_BUCKET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"):
    hits = [e for e in env if e["name"] == name]
    kinds = ["secretKeyRef:" + e["valueFrom"]["secretKeyRef"]["name"] if "valueFrom" in e else "PLAINTEXT VALUE" for e in hits]
    print(f"  pod spec: {name} x{len(hits)} -> {kinds}")
    bad += sum(1 for e in hits if "valueFrom" not in e) + (len(hits) != 1)
sys.exit(1 if bad else 0)
' || die "the pod spec carries an S3 key in clear text or duplicated"
prefix="$(k -n "$NS" exec "$SRC-0" -c postgres -- cat /run/etc/wal-e.d/env/WALG_S3_PREFIX)"
retain="$(k -n "$NS" exec "$SRC-0" -c postgres -- cat /run/etc/wal-e.d/env/BACKUP_NUM_TO_RETAIN)"
sched="$(k -n "$NS" exec "$SRC-0" -c postgres -- printenv BACKUP_SCHEDULE)"
atimeout="$(psql_on "$SRC-0" 'show archive_timeout')"
say "WALG_S3_PREFIX=$prefix  BACKUP_NUM_TO_RETAIN=$retain  BACKUP_SCHEDULE='$sched'  archive_timeout=$atimeout"
[ "$prefix" = "s3://$BUCKET/spilo/$SRC/wal/17" ] || die "WAL-G does not target the dedicated bucket"

# ── 5. A, base backup, B, T, C ───────────────────────────────────────────────────
psql_on "$SRC-0" "create table proof(id serial primary key, label text not null, at timestamptz not null default clock_timestamp())" >/dev/null
psql_on "$SRC-0" "insert into proof(label) values ('A-before-basebackup')" >/dev/null
# Without PGHOST, wal-g and psql target the pooler; without PGUSER, a nonexistent `root` role
# (measured). Spilo's cron has them; a `kubectl exec` does not.
say "row A written; base backup forced (Spilo's cron script, retention included)"
k -n "$NS" exec "$SRC-0" -c postgres -- bash -c \
  'PGHOST=/var/run/postgresql PGUSER=postgres envdir /run/etc/wal-e.d/env /scripts/postgres_backup.sh /home/postgres/pgdata/pgroot/data' 2>&1 \
  | grep -E 'producing|Wrote backup|not deleting|deleting|ERROR' | sed 's/^/    /' || true
nb_backups="$(k -n "$NS" exec "$SRC-0" -c postgres -- bash -c \
  "envdir /run/etc/wal-e.d/env wal-g backup-list 2>/dev/null | sed '0,/^\(backup_\)\?name\s*\(last_\)\?modified\s*/d' | wc -l")"
say "base backups seen by Spilo's retention loop: $nb_backups (0 = the spilo-16 parsing bug)"
[ "$nb_backups" -ge 1 ] || die "Spilo's retention sees no base backup"
psql_on "$SRC-0" "insert into proof(label) values ('B-after-basebackup-before-T')" >/dev/null
sleep 2
T="$(psql_on "$SRC-0" "select to_char(date_trunc('second', now()) at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"+00:00\"')")"
sleep 2
psql_on "$SRC-0" "insert into proof(label) values ('C-after-T')" >/dev/null
c_at_epoch="$(psql_on "$SRC-0" "select extract(epoch from at)::numeric(20,3) from proof where label='C-after-T'")"
c_wal="$(psql_on "$SRC-0" "select pg_walfile_name(pg_current_wal_lsn())")"
say "row B written; T=$T; row C written after T (WAL $c_wal)"
psql_on "$SRC-0" "select id, label, at from proof order by id" | sed 's/^/    source : /'

# ── 6. RPO: how long does row C stay OUTSIDE the bucket? ────────────
# No pg_switch_wal(): we measure what the database would do left to itself.
say "waiting for the NATURAL archiving of C's WAL (bounded by archive_timeout=$atimeout)…"
archived() {
  local last; last="$(psql_on "$SRC-0" "select coalesce(last_archived_wal,'') from pg_stat_archiver")"
  [ -n "$last" ] && [[ "$last" > "$c_wal" || "$last" == "$c_wal" ]]
}
wait_for 900 "archiving of WAL $c_wal" archived
arch="$(psql_on "$SRC-0" "select archived_count, failed_count, last_archived_wal, extract(epoch from last_archived_time)::numeric(20,3) from pg_stat_archiver")"
IFS='|' read -r arch_count arch_failed arch_wal arch_epoch <<< "$arch"
rpo="$(python3 -c "print(round($arch_epoch - $c_at_epoch, 1))")"
say "pg_stat_archiver: archived=$arch_count failed=$arch_failed last=$arch_wal — MEASURED RPO (idle database): ${rpo} s"
[ "$arch_failed" = "0" ] || die "WAL-G failed to archive ($arch_failed)"

# ── 7. isolation: nothing in the shared bucket, and each identity is confined ─
n_shared="$(mc ls -r "root/$SHARED_BUCKET" | wc -l)"
n_bb="$(mc ls -r "root/$BUCKET/spilo/$SRC/wal/17/basebackups_005/" | wc -l)"
n_wal="$(mc ls -r "root/$BUCKET/spilo/$SRC/wal/17/wal_005/" | wc -l)"
say "shared bucket: $n_shared object(s); graal bucket: $n_bb base backup object(s), $n_wal WAL"
[ "$n_shared" = "0" ] || die "objects landed in the SHARED bucket"
if mc ls "shared/$BUCKET" >/dev/null 2>&1; then die "the shared identity reads graal's bucket"; fi
if mc ls "graal/$SHARED_BUCKET" >/dev/null 2>&1; then die "graal's identity reads the shared bucket"; fi
say "shared identity → graal bucket: REFUSED; graal identity → shared bucket: REFUSED"

# ── 8. RESTORE at T in a clone, timed ─────────────────────────────
# The restore release, as the runbook describes it: values-dev.yaml THEN
# values-restore.yaml, T set in place of the empty timestamp. The clone reads the
# source's bucket with the SAME Secret (`walgSecretName`), and archives its own
# WALs in this bucket, under `spilo/$DST/`.
render -f "$REPO_ROOT/deploy/postgres/values-restore.yaml" \
  -f "$REPO_ROOT/dev/k3d/platform/values/postgres-local.yaml" \
  --set-string clone.timestamp="$T" --set clone.endpoint="$S3_ENDPOINT" > "$WORK/clone.yaml"
grep -A3 '^  clone:' "$WORK/clone.yaml" | sed 's/^/    /'
t0="$(date +%s.%N)"
k apply -f "$WORK/clone.yaml" >/dev/null
say "CR $DST applied (clone of $SRC at $T) — timer started"
wait_for 900 "cluster $DST Running" running "$DST"
wait_for 900 "primary $DST ready (recovery finished)" master_ready "$DST"
t1="$(date +%s.%N)"
rto="$(python3 -c "print(round($t1 - $t0, 1))")"
say "clone $DST ready — MEASURED RTO (apply → primary accepts writes): ${rto} s"

# ── 9. verification ─────────────────────────────────────────────────────────────
psql_on "$DST-0" "select id, label, at from proof order by id" | sed 's/^/    clone  : /'
got="$(psql_on "$DST-0" "select string_agg(label, ',' order by id) from proof")"
[ "$got" = "A-before-basebackup,B-after-basebackup-before-T" ] \
  || die "unexpected clone content: '$got' (expected A and B, without C)"
# PostgreSQL's log (not Patroni's) says WHERE the recovery stopped:
# "recovery stopping before commit of transaction …, time <commit of C>".
k -n "$NS" exec "$DST-0" -c postgres -- bash -c \
  'grep -hE "starting point-in-time|recovery stopping|selected new timeline|archive recovery complete" /home/postgres/pgdata/pgroot/pg_log/*.csv' \
  | cut -d, -f1,14 | sed 's/^/    log clone : /' || true
say "PROOF: A (base backup) present, B (WAL only) present, C (after T) ABSENT"

# ── 10. RPO, WORST CASE: a write right AFTER a segment change ─────────
# The §6 measurement depends on the instant where C falls within the archive_timeout window.
# Here we write D right after the previous archiving: it is the most unfavorable case,
# the one to write down as the RPO.
read -r d_at d_wal <<< "$(psql_on "$SRC-0" "insert into proof(label) values ('D-rpo-pire-cas') returning extract(epoch from at)::numeric(20,3), pg_walfile_name(pg_current_wal_lsn())" | head -1 | tr '|' ' ')"
say "row D written (WAL $d_wal), right after the archiving of $arch_wal — waiting…"
c_wal="$d_wal"
wait_for 900 "archiving of WAL $d_wal" archived
d_arch="$(psql_on "$SRC-0" "select extract(epoch from last_archived_time)::numeric(20,3) from pg_stat_archiver")"
rpo_max="$(python3 -c "print(round($d_arch - $d_at, 1))")"
say "MEASURED RPO, worst case: ${rpo_max} s (bound: archive_timeout=$atimeout since the previous segment change)"
printf 'RESULTAT rpo_s=%s rpo_worst_s=%s rto_s=%s T=%s backups=%s wal=%s\n' "$rpo" "$rpo_max" "$rto" "$T" "$n_bb" "$n_wal"
