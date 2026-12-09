#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Preuve REJOUABLE de la sauvegarde et de la restauration à un point dans le temps
# de deploy/postgres — sur un cluster k3d JETABLE et DISTINCT de `k3d-graal`.
#
#   dev/k3d/pitr/preuve-restauration.sh            # tout, puis détruit le cluster
#   KEEP=1 dev/k3d/pitr/preuve-restauration.sh     # garde le cluster (débogage)
#
# Ce que le script reproduit de la plateforme, et ce qu'il remplace :
# | Plateforme (dev)                                   | Ici                                   |
# |----------------------------------------------------|---------------------------------------|
# | opérateur Zalando v1.14.0, spilo-17:4.0-p3         | les mêmes images (ghcr.io)            |
# | `postgres-operator/pod-config` (bucket PARTAGÉ)    | ses 14 clés, à l'identique, endpoint  |
# |                                                    | et identifiants → MinIO               |
# | RGW Ceph, un bucket + un utilisateur par cluster   | MinIO, un bucket + un utilisateur     |
# | Secret `graal-postgres-cluster-walg-dev`, créé hors| Secret posé par ce script (même nom,  |
# | git par le rôle Ansible `postgres-walg-bucket`     | mêmes trois clés)                     |
# | namespace PSA restricted + Kyverno spilo-restricted| namespace sans PSA (hors sujet ici)   |
#
# Le CR `postgresql` est le RENDU du chart avec values-dev.yaml (donc le
# `walgSecretName` de graal#22), pas un manifeste écrit pour le test.
#
# Scénario, et ce que chaque étape prouve :
#   1. ligne A écrite, puis base backup forcé          → A est dans le base backup ;
#   2. ligne B écrite APRÈS le base backup              → B n'existe QUE dans les WAL ;
#   3. T = instant cible ; ligne C écrite après T       → C ne doit PAS revenir ;
#   4. on attend l'archivage NATUREL du WAL de C        → c'est le RPO, mesuré ;
#   5. clone à T (release `graal-postgres-restore`)     → chronométré : c'est le RTO ;
#   6. dans le clone : A et B présentes, C absente ;
#   7. ligne D juste après un changement de segment → le RPO dans le pire cas.
# Les identifiants sont générés à chaque run et ne sortent pas du cluster jetable.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../../.." && pwd)"
# values-dev.yaml de postgres : dans le dépôt de déploiement de l'exploitant (GRAAL_EXPLOITANT_DIR).
PG_VALUES_DEV="$(. "$REPO_ROOT/dev/lib/common.sh" && exploitant_values postgres values-dev.yaml)" || exit 1
CLUSTER="${PITR_CLUSTER:-graal-pitr}"
[ "$CLUSTER" = "graal" ] && { echo "refus : k3d-graal sert aux autres sessions" >&2; exit 2; }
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
OPERATOR_IMAGE_TAG="v1.14.0"          # = image vivante sur dev, relevée le 2026-10-02
OPERATOR_CHART_VERSION="1.15.1"       # = chart de la plateforme (CRD)
# minio/minio et minio/mc ont quitté Docker Hub (401, relevé le 2026-11-04) : images Chainguard, épinglées.
MINIO_IMAGE="cgr.dev/chainguard/minio@sha256:3c60a2a8c4d33409a9bc7a623a7fcbfb4605adc3d89422d2f53b3f673a6e5597"
# La variante -dev : le pod mc lance `sleep infinity` et des `sh -c` (l'image de base n'a pas de shell).
MC_IMAGE="cgr.dev/chainguard/minio-client@sha256:39768db4c3fa811bc8f2e2a3e0add8ea391648b1c980de179985e1c353dc1805"

t() { date -u +%H:%M:%S; }
say() { printf '[%s] %s\n' "$(t)" "$*"; }
die() { printf '[%s] ÉCHEC : %s\n' "$(t)" "$*" >&2; exit 1; }
k() { kubectl "$@"; }
psql_on() { # <pod> <sql>
  k -n "$NS" exec "$1" -c postgres -- psql -U postgres -d graal -tAXc "$2"
}
wait_for() { # <secondes> <description> <commande…>
  local max="$1" what="$2"; shift 2
  local i=0
  until "$@" >/dev/null 2>&1; do
    i=$((i + 5)); [ "$i" -ge "$max" ] && die "délai dépassé ($max s) : $what"
    sleep 5
  done
}

# Le chart de l'opérateur Zalando : l'archive GRAAL_PG_OPERATOR_CHART si elle est donnée (la copie
# vendorée par une plateforme), sinon le dépôt AMONT de Zalando, à la même version épinglée.
pg_operator_chart() { # <version>
  if [ -n "${GRAAL_PG_OPERATOR_CHART:-}" ]; then
    [ -f "$GRAAL_PG_OPERATOR_CHART" ] || die "GRAAL_PG_OPERATOR_CHART : archive introuvable ($GRAAL_PG_OPERATOR_CHART)"
    printf '%s\n' "$GRAAL_PG_OPERATOR_CHART"
  else
    printf '%s\n' postgres-operator --repo https://opensource.zalando.com/postgres-operator/charts/postgres-operator --version "$1"
  fi
}

cleanup() {
  if [ "${KEEP:-0}" = "1" ]; then
    say "KEEP=1 : cluster k3d-$CLUSTER conservé (KUBECONFIG=$KUBECONFIG)"
  else
    say "destruction du cluster k3d-$CLUSTER"
    k3d cluster delete "$CLUSTER" >/dev/null 2>&1 || true
  fi
}

# ── 0. cluster jetable ──────────────────────────────────────────────────────────
say "cluster k3d-$CLUSTER (kubeconfig isolé : $KUBECONFIG)"
k3d cluster get "$CLUSTER" >/dev/null 2>&1 && die "k3d-$CLUSTER existe déjà : le détruire d'abord"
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
say "images importées"

# ── 1. S3 local : un bucket PARTAGÉ (le pod-config) et un bucket DÉDIÉ à graal ──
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

# mc tourne dans un pod qui reste là : c'est lui qui sert aux vérifications finales.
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
say "MinIO : buckets $SHARED_BUCKET (partagé) et $BUCKET (graal), un utilisateur chacun"

# ── 2. opérateur Zalando + pod-config à l'image de dev ──────────────────────────
mapfile -t pg_chart < <(pg_operator_chart "$OPERATOR_CHART_VERSION")
k create ns postgres-operator >/dev/null
# Les 14 clés du pod-config de dev (relevées le 2026-10-02), endpoint et clés
# remplacés : c'est la source PARTAGÉE que `spec.env` doit surcharger.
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
say "opérateur Zalando $OPERATOR_IMAGE_TAG (chart $OPERATOR_CHART_VERSION)"

# ── 3. le Secret que pose le rôle Ansible, puis le CR RENDU par le chart ────────
k create ns "$NS" >/dev/null
walg_secret() { # <nom>
  k -n "$NS" create secret generic "$1" \
    --from-literal=WAL_S3_BUCKET="$BUCKET" \
    --from-literal=AWS_ACCESS_KEY_ID="${GRAAL_AK}" \
    --from-literal=AWS_SECRET_ACCESS_KEY="${GRAAL_SK}" >/dev/null
}
walg_secret "$SRC-walg-dev"
render() { # <args helm supplémentaires…>
  helm template graal-postgres "$REPO_ROOT/deploy/postgres" --namespace "$NS" \
    -f "$PG_VALUES_DEV" \
    -f "$REPO_ROOT/dev/k3d/platform/values/postgres-local.yaml" \
    --show-only templates/postgres.yaml "$@"
}
render > "$WORK/source.yaml"
k apply -f "$WORK/source.yaml" >/dev/null
say "CR $SRC appliqué (rendu du chart, values-dev.yaml)"
running() { [ "$(k -n "$NS" get postgresql "$1" -o jsonpath='{.status.PostgresClusterStatus}')" = "Running" ]; }
master_ready() {
  [ "$(k -n "$NS" get pod "$1-0" -o jsonpath='{.metadata.labels.spilo-role}')" = "master" ] &&
  [ "$(psql_on "$1-0" 'select pg_is_in_recovery()')" = "f" ]
}
wait_for 600 "cluster $SRC Running" running "$SRC"
wait_for 600 "maître $SRC prêt" master_ready "$SRC"
say "cluster $SRC : Running, maître prêt"

# ── 4. le pod n'a AUCUNE clé S3 en clair, et WAL-G vise le bucket de graal ────────
k -n "$NS" get pod "$SRC-0" -o json | python3 -c '
import json, sys
pod = json.load(sys.stdin)
env = [e for c in pod["spec"]["containers"] if c["name"] == "postgres" for e in c.get("env", [])]
bad = 0
for name in ("WAL_S3_BUCKET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"):
    hits = [e for e in env if e["name"] == name]
    kinds = ["secretKeyRef:" + e["valueFrom"]["secretKeyRef"]["name"] if "valueFrom" in e else "VALEUR EN CLAIR" for e in hits]
    print(f"  spec du pod : {name} x{len(hits)} -> {kinds}")
    bad += sum(1 for e in hits if "valueFrom" not in e) + (len(hits) != 1)
sys.exit(1 if bad else 0)
' || die "le spec du pod porte une clé S3 en clair ou en double"
prefix="$(k -n "$NS" exec "$SRC-0" -c postgres -- cat /run/etc/wal-e.d/env/WALG_S3_PREFIX)"
retain="$(k -n "$NS" exec "$SRC-0" -c postgres -- cat /run/etc/wal-e.d/env/BACKUP_NUM_TO_RETAIN)"
sched="$(k -n "$NS" exec "$SRC-0" -c postgres -- printenv BACKUP_SCHEDULE)"
atimeout="$(psql_on "$SRC-0" 'show archive_timeout')"
say "WALG_S3_PREFIX=$prefix  BACKUP_NUM_TO_RETAIN=$retain  BACKUP_SCHEDULE='$sched'  archive_timeout=$atimeout"
[ "$prefix" = "s3://$BUCKET/spilo/$SRC/wal/17" ] || die "WAL-G ne vise pas le bucket dédié"

# ── 5. A, base backup, B, T, C ───────────────────────────────────────────────────
psql_on "$SRC-0" "create table preuve(id serial primary key, label text not null, at timestamptz not null default clock_timestamp())" >/dev/null
psql_on "$SRC-0" "insert into preuve(label) values ('A-avant-basebackup')" >/dev/null
# Sans PGHOST, wal-g et psql visent le pooler ; sans PGUSER, un rôle `root` inexistant
# (mesuré). Le cron de Spilo les a ; un `kubectl exec`, non.
say "ligne A écrite ; base backup forcé (le script du cron de Spilo, rétention comprise)"
k -n "$NS" exec "$SRC-0" -c postgres -- bash -c \
  'PGHOST=/var/run/postgresql PGUSER=postgres envdir /run/etc/wal-e.d/env /scripts/postgres_backup.sh /home/postgres/pgdata/pgroot/data' 2>&1 \
  | grep -E 'producing|Wrote backup|not deleting|deleting|ERROR' | sed 's/^/    /' || true
nb_backups="$(k -n "$NS" exec "$SRC-0" -c postgres -- bash -c \
  "envdir /run/etc/wal-e.d/env wal-g backup-list 2>/dev/null | sed '0,/^\(backup_\)\?name\s*\(last_\)\?modified\s*/d' | wc -l")"
say "base backups vus par la boucle de rétention de Spilo : $nb_backups (0 = le bug de parsing de spilo-16)"
[ "$nb_backups" -ge 1 ] || die "la rétention de Spilo ne voit aucun base backup"
psql_on "$SRC-0" "insert into preuve(label) values ('B-apres-basebackup-avant-T')" >/dev/null
sleep 2
T="$(psql_on "$SRC-0" "select to_char(date_trunc('second', now()) at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"+00:00\"')")"
sleep 2
psql_on "$SRC-0" "insert into preuve(label) values ('C-apres-T')" >/dev/null
c_at_epoch="$(psql_on "$SRC-0" "select extract(epoch from at)::numeric(20,3) from preuve where label='C-apres-T'")"
c_wal="$(psql_on "$SRC-0" "select pg_walfile_name(pg_current_wal_lsn())")"
say "ligne B écrite ; T=$T ; ligne C écrite après T (WAL $c_wal)"
psql_on "$SRC-0" "select id, label, at from preuve order by id" | sed 's/^/    source : /'

# ── 6. RPO : combien de temps la ligne C reste-t-elle HORS du bucket ? ────────────
# Aucun pg_switch_wal() : on mesure ce que ferait la base livrée à elle-même.
say "attente de l'archivage NATUREL du WAL de C (borné par archive_timeout=$atimeout)…"
archived() {
  local last; last="$(psql_on "$SRC-0" "select coalesce(last_archived_wal,'') from pg_stat_archiver")"
  [ -n "$last" ] && [[ "$last" > "$c_wal" || "$last" == "$c_wal" ]]
}
wait_for 900 "archivage du WAL $c_wal" archived
arch="$(psql_on "$SRC-0" "select archived_count, failed_count, last_archived_wal, extract(epoch from last_archived_time)::numeric(20,3) from pg_stat_archiver")"
IFS='|' read -r arch_count arch_failed arch_wal arch_epoch <<< "$arch"
rpo="$(python3 -c "print(round($arch_epoch - $c_at_epoch, 1))")"
say "pg_stat_archiver : archived=$arch_count failed=$arch_failed last=$arch_wal — RPO MESURÉ (base calme) : ${rpo} s"
[ "$arch_failed" = "0" ] || die "WAL-G a échoué à archiver ($arch_failed)"

# ── 7. isolation : rien dans le bucket partagé, et chaque identité est cantonnée ─
n_shared="$(mc ls -r "root/$SHARED_BUCKET" | wc -l)"
n_bb="$(mc ls -r "root/$BUCKET/spilo/$SRC/wal/17/basebackups_005/" | wc -l)"
n_wal="$(mc ls -r "root/$BUCKET/spilo/$SRC/wal/17/wal_005/" | wc -l)"
say "bucket partagé : $n_shared objet(s) ; bucket graal : $n_bb objet(s) de base backup, $n_wal WAL"
[ "$n_shared" = "0" ] || die "des objets ont atterri dans le bucket PARTAGÉ"
if mc ls "shared/$BUCKET" >/dev/null 2>&1; then die "l'identité partagée lit le bucket de graal"; fi
if mc ls "graal/$SHARED_BUCKET" >/dev/null 2>&1; then die "l'identité de graal lit le bucket partagé"; fi
say "identité partagée → bucket graal : REFUSÉ ; identité graal → bucket partagé : REFUSÉ"

# ── 8. RESTAURATION à T dans un clone — chronométrée ─────────────────────────────
# La release de restauration, telle que le runbook la décrit : values-dev.yaml PUIS
# values-restauration.yaml, T posé à la place du timestamp vide. Le clone lit le
# bucket de la source avec le MÊME Secret (`walgSecretName`), et archive ses propres
# WAL dans ce bucket, sous `spilo/$DST/`.
render -f "$REPO_ROOT/deploy/postgres/values-restauration.yaml" \
  -f "$REPO_ROOT/dev/k3d/platform/values/postgres-local.yaml" \
  --set-string clone.timestamp="$T" --set clone.endpoint="$S3_ENDPOINT" > "$WORK/clone.yaml"
grep -A3 '^  clone:' "$WORK/clone.yaml" | sed 's/^/    /'
t0="$(date +%s.%N)"
k apply -f "$WORK/clone.yaml" >/dev/null
say "CR $DST appliqué (clone de $SRC à $T) — chrono lancé"
wait_for 900 "cluster $DST Running" running "$DST"
wait_for 900 "maître $DST prêt (recovery terminée)" master_ready "$DST"
t1="$(date +%s.%N)"
rto="$(python3 -c "print(round($t1 - $t0, 1))")"
say "clone $DST prêt — RTO MESURÉ (apply → maître accepte les écritures) : ${rto} s"

# ── 9. vérification ─────────────────────────────────────────────────────────────
psql_on "$DST-0" "select id, label, at from preuve order by id" | sed 's/^/    clone  : /'
got="$(psql_on "$DST-0" "select string_agg(label, ',' order by id) from preuve")"
[ "$got" = "A-avant-basebackup,B-apres-basebackup-avant-T" ] \
  || die "contenu du clone inattendu : '$got' (attendu A et B, sans C)"
# Le journal de PostgreSQL (pas celui de Patroni) dit OÙ la recovery s'est arrêtée :
# « recovery stopping before commit of transaction …, time <commit de C> ».
k -n "$NS" exec "$DST-0" -c postgres -- bash -c \
  'grep -hE "starting point-in-time|recovery stopping|selected new timeline|archive recovery complete" /home/postgres/pgdata/pgroot/pg_log/*.csv' \
  | cut -d, -f1,14 | sed 's/^/    log clone : /' || true
say "PREUVE : A (base backup) présente, B (WAL seuls) présente, C (après T) ABSENTE"

# ── 10. RPO, PIRE CAS : une écriture juste APRÈS un changement de segment ─────────
# La mesure du §6 dépend de l'instant où C tombe dans la fenêtre d'archive_timeout.
# Ici on écrit D juste après l'archivage précédent : c'est le cas le plus défavorable,
# celui qu'il faut écrire comme RPO.
read -r d_at d_wal <<< "$(psql_on "$SRC-0" "insert into preuve(label) values ('D-rpo-pire-cas') returning extract(epoch from at)::numeric(20,3), pg_walfile_name(pg_current_wal_lsn())" | head -1 | tr '|' ' ')"
say "ligne D écrite (WAL $d_wal), juste après l'archivage de $arch_wal — attente…"
c_wal="$d_wal"
wait_for 900 "archivage du WAL $d_wal" archived
d_arch="$(psql_on "$SRC-0" "select extract(epoch from last_archived_time)::numeric(20,3) from pg_stat_archiver")"
rpo_max="$(python3 -c "print(round($d_arch - $d_at, 1))")"
say "RPO MESURÉ, pire cas : ${rpo_max} s (borne : archive_timeout=$atimeout depuis le changement de segment précédent)"
printf 'RESULTAT rpo_s=%s rpo_pire_s=%s rto_s=%s T=%s backups=%s wal=%s\n' "$rpo" "$rpo_max" "$rto" "$T" "$n_bb" "$n_wal"
