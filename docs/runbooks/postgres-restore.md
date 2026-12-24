# Runbook — PostgreSQL backup and restore (graal)

**Scope**: the Zalando cluster `graal-postgres-cluster` (databases `graal`, `keycloak`, `mlflow`),
chart `deploy/postgres`. **Written on 2026-10-02**, proof replayed the same day
(`dev/k3d/pitr/proof-restore.sh`, §5). Original review: `docs/review/2026-09-28.md`
§2.4.5 and R3.4.

## 0. The numbers, and what they are worth

| Measure | Value | Where it comes from | What it does not say |
|---|---|---|---|
| **RPO** (committed data lost if the volume disappears) | **≤ 5 min** (300 s); measured **36.2 s** and **261.5 s** (worst case: write just after a segment change) | `archive_timeout: 300s` (`deploy/postgres/values.yaml`) — PostgreSQL forces the segment change 300 s after the **previous** one, not after the write. Measurement: commit of a row → its WAL in the bucket, without `pg_switch_wal()`. Previous run: 38.7 s and 242.7 s | Under load, a 16 MiB segment fills up before 5 min: the RPO drops. It does NOT cover a loss of the RGW itself (single-node Ceph, co-located backups: the operator's configuration §5) |
| **RTO** (from "we restore" to "the clone accepts writes") | **32.0 s** measured on k3d (previous run: 37.3 s) | stopwatch: `kubectl apply` of the clone → clone master out of recovery, content verified | Database of a few MB. The RTO grows with the size of the base backup **and** the volume of WAL to replay from it (up to 24 h of WAL with a daily base backup). Includes neither the PR, nor the review, nor the manual prod sync, nor the switchover of the applications (§4) |
| **Recovery window** (how far back one can go) | prod **7 days**, dev **3 days** | `backup.retain` × daily `backup.schedule` (02:00 UTC) | Spilo keeps at least `retain` base backups **and** everything less than `retain` days old (`/scripts/postgres_backup.sh`): the real window is ≥ the announced one, never less |

⚠️ **These numbers assume graal's OWN WAL-G identity** (`walgSecretName`, set by
graal#22 on 2026-10-02: bucket and Secret `graal-postgres-cluster-walg-{dev,prod}`). Without it, the
database archives into the SHARED bucket with a key visible in clear text in the pod spec,
and **the restore described here is impossible**: the shared `pod-config` provides no
`CLONE_AWS_*` variable, and the chart refuses to render a clone without credentials (explicit message).

## 1. graal's own WAL-G identity — and checking it after every sync

Since graal#22 (2026-10-02), `values-{dev,prod}.yaml` set `walgSecretName:
graal-postgres-cluster-walg-<env>`. Bucket, RGW user (100G quota) and Secret were created
**outside git** by the Ansible role of the operator's configuration; the chart
consumes them in `spec.env` / `secretKeyRef` and does not own them. The environment is in the name
because the cluster has the same name on both sides and Spilo writes to the same path
`spilo/graal-postgres-cluster/wal/17`: a common bucket would be overwritten, not shared.

This same Secret serves the clone (§3): it opens graal's bucket, and only that one.

### 1.a Check — after the dev sync (auto) and after EVERY prod sync (Vincent)

In this order, `<env>` = `dev` then `prod`:

```bash
# 1. the pod reads the Secret, and NO S3 key is in clear text in its spec any more
kubectl --context <env> -n graal get pod graal-postgres-cluster-0 -o json | python3 -c '
import json,sys; p=json.load(sys.stdin)
for e in p["spec"]["containers"][0]["env"]:
    if e["name"] in ("WAL_S3_BUCKET","AWS_ACCESS_KEY_ID","AWS_SECRET_ACCESS_KEY","BACKUP_SCHEDULE","BACKUP_NUM_TO_RETAIN"):
        print(e["name"], "secretKeyRef" if "valueFrom" in e else ("IN CLEAR TEXT !!" if "KEY" in e["name"] else e["value"]))'
#    expected: three secretKeyRef, BACKUP_SCHEDULE 00 02 * * *, BACKUP_NUM_TO_RETAIN 3 (dev) / 7 (prod)
# 2. WAL-G targets graal's bucket
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- \
  cat /run/etc/wal-e.d/env/WALG_S3_PREFIX
#    → s3://graal-postgres-cluster-walg-<env>/spilo/graal-postgres-cluster/wal/17
# 3. FORCE a base backup just after the first switchover: the new bucket is empty,
#    so NO restore is possible before this action
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- bash -c \
  'PGHOST=/var/run/postgresql PGUSER=postgres envdir /run/etc/wal-e.d/env \
   /scripts/postgres_backup.sh /home/postgres/pgdata/pgroot/data'
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- bash -c \
  'envdir /run/etc/wal-e.d/env wal-g backup-list'
# 4. archiving holds: failed_count stays at 0, archived_count goes up
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- \
  psql -U postgres -tAc "select archived_count, failed_count, last_archived_wal, last_archived_time from pg_stat_archiver"
```

Without `PGHOST`, wal-g targets the pooler; without `PGUSER`, a `root` role that does not exist
(the operator's configuration) — that is also what made the first run of the
proof fail (`Recovery state unknown`).

If `failed_count` goes up: the Secret is wrong or the bucket unreachable. **Go back to
`walgSecretName: ""`** (the pod goes back to the shared `pod-config` and archives again) while
you investigate — stopped archiving fills `pg_wal`, then the PVC, then stops PostgreSQL.

An `UpdateFailed … cannot execute ALTER ROLE in a read-only transaction` just after the
restart is **transient**:
`kubectl --context <env> -n graal annotate postgresql graal-postgres-cluster resync="$(date +%s)" --overwrite`.

### 1.b Outside this repository

- **The shared key has been exposed**: rotate it on the platform side once
  **all** clusters have switched — removing graal from it does not make it secret.
- Add graal to the operator's configuration (daily restore of the last base
  backup + heartbeat): without it, a backup that stops is only noticed on the day of the restore.
- The WAL-G Secret is **not** in Infisical: it lives only in the namespace, created by
  hand from the output of the Ansible role. Rotating it is a new run of the role then a
  `kubectl apply` of the produced manifest — not a vault change.

## 2. Choosing the restore instant T

T is in **UTC, RFC 3339 with offset**: `2026-10-02T09:41:00+00:00`. Without an offset,
the operator refuses the CR.

Bounds — T must be **after the end of the oldest base backup** and **before the last archived
WAL**:

```bash
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- bash -c \
  'envdir /run/etc/wal-e.d/env wal-g backup-list --detail'          # finish_time column
kubectl --context <env> -n graal exec graal-postgres-cluster-0 -c postgres -- \
  psql -U postgres -tAc "select last_archived_time from pg_stat_archiver"
```

A T later than the last archived WAL makes the restore **fail**
(`recovery ended before configured recovery target was reached`) — this is intended by PostgreSQL
17, not a defect. If the source is still alive, force archiving before choosing T:
`psql -U postgres -c "select pg_switch_wal()"`.

For a logical error (failed migration, one `DELETE` too many), T = a few seconds **before**
the error: find it in the graal-api or PostgreSQL logs
(`log_min_duration_statement`, the pod's Loki logs).

## 3. Restoring into a CLONE (git + ArgoCD — never `kubectl apply` in prod)

The clone is **another** cluster (`graal-postgres-restore`) rendered by **another** release of the
same chart. The operator only applies `clone:` at creation: rewriting the live CR
restores nothing. The source is **not touched**.

### 3.a The PR

1. `deploy/postgres/values-restore.yaml`: fill in `clone.timestamp: "<T>"`.
2. Create the `postgres-restore` Application in the operator's deployment repository (dev or prod):

   ```yaml
   app:
     name: postgres-restore
     repoURL: "https://github.com/graalsystems/lacydon.git"
     path: "deploy/postgres"
     targetRevision: main
     helm:
       valueFiles:
         - values-<env>.yaml
         - values-restore.yaml
       releaseName: graal-postgres-restore
   ```
3. `deploy/check-charts.sh` green (it already renders `values-restore.yaml`).
4. **Prod only — the quota.** The prod namespace is at **8.00 CPU of limits out of 8**
   (`deploy/check-quota.py`, 2026-10-02): the clone (500m) would be refused at admission,
   Application `Synced`, pod absent. In the same PR, set `instances: 1` in
   `deploy/postgres/values-prod.yaml` (frees 1.5 CPU) — the replica on `local-path` isolates the
   load, it does not bring high availability (the operator's configuration §7). Put it back
   to 2 in the removal PR (3.d). Measured on 2026-10-02 with `deploy/check-quota.py` on the rendering
   of the three prod charts + the restore release: **8.50 / 8 CPU and 16.09 / 16 Gi** without this
   action (refused), **7.00 / 8 CPU and 13.1 / 16 Gi** with it.

### 3.b The sync, and the stopwatch

Dev: automatic (≤ 3 min for the ApplicationSet to see the file). Prod: **Vincent** syncs
`graal-postgres-restore-prod` in ArgoCD, after `graal-postgres-prod` if the quota was touched.
The clone requires **no** new Secret: it reads the source's bucket with `walgSecretName`
(`CLONE_*` variables set by the chart) and archives its own WAL in the same bucket, under
`spilo/graal-postgres-restore/`.

```bash
kubectl --context <env> -n graal get postgresql graal-postgres-restore -w     # → Running
kubectl --context <env> -n graal logs graal-postgres-restore-0 -c postgres -f \
  | grep -E 'clone_with_wale|recovery stopping|selected new timeline|ERROR'
```

### 3.c Check BEFORE using it

```bash
P="kubectl --context <env> -n graal exec graal-postgres-restore-0 -c postgres -- psql -U postgres"
$P -tAc "select pg_is_in_recovery()"                      # f: recovery finished, master
$P -d graal -tAc "select count(*) from s_system.databasechangelog"   # Liquibase has rows
$P -d keycloak -tAc "select count(*) from realm"          # the realms are there
# and THE data that motivates the restore: present if it predates T, absent otherwise
```

The log must carry `recovery stopping before commit of transaction …, time <just after T>`.

### 3.d Then — two outcomes

- **Extract** (logical error, the source is healthy): `pg_dump` of the affected tables from the
  clone, reimport into the source, then removal of the clone.
- **Promote** (the source is lost): point the applications at the clone —
  `wiring.postgresCluster: graal-postgres-restore` in `deploy/graal/values-<env>.yaml` **and**
  `keycloak.postgresCluster` in `deploy/keycloak/values-<env>.yaml` (the credential Secrets
  are those the operator generated for the clone: `<user>.graal-postgres-restore.credentials…`).
  The clone already archives into the same bucket, under `spilo/graal-postgres-restore/`: its
  backups resume on their own (force a base backup, §1.a item 3).

**Removal**: removing the file from the operator's deployment repository does **not** remove the Application
(`applicationsSync: create-update`), and the CR carries `Prune=false`. Delete the
`graal-postgres-restore` CR from the ArgoCD interface (prod: **Vincent**), then the PVC
`pgdata-graal-postgres-restore-0`.

## 4. What is NOT covered

| # | Gap | Consequence |
|---|---|---|
| 1 | **Single-node Ceph**: the backups live on the same chassis as the RGW | a loss of the storage node takes away the database AND the backups. Only a `pg_dump -Fc` outside the cluster survives (the operator's configuration §5) |
| 2 | **graal is not in `pg-backup-sentinel`** | no alert if archiving stops; to be added after §1 (an infra action) |
| 3 | The Ceph RGW is not exercised by the k3d proof (MinIO instead), nor is the real Secret | same name, same three keys as the Secret of the Ansible role; §1.a is the check that covers this link for real |
| 4 | The proof runs without PSA restricted or Kyverno `spilo-restricted` | unrelated to backup; the mutation is proven elsewhere (`dev/k3d/platform/up.sh`) |
| 5 | The clone's `http://<rgw>:7480` endpoint is that of the **dev** `pod-config` (and of the operator's configuration) | the **prod** one has not been re-read (prod operator outside GitOps); to be checked on the first pass in prod: `kubectl --context prod -n postgres-operator get cm pod-config -o jsonpath='{.data.AWS_ENDPOINT}'` |

## 5. The proof, and how to replay it

```bash
dev/k3d/pitr/proof-restore.sh          # ~8 min 30 s (505 s measured), destroys its cluster at the end
KEEP=1 dev/k3d/pitr/proof-restore.sh   # keeps it for investigation
```

k3d cluster **`graal-pitr`**, separate from `k3d-graal` (which other sessions use),
isolated kubeconfig, nothing written to `~/.kube/config`. Same images as dev (Zalando operator
**v1.14.0**, `spilo-17:4.0-p3`), `pod-config` with the **14 dev keys** (read on 2026-10-02,
endpoint and credentials replaced with a local MinIO), `postgresql` CR = **rendering of the chart**.

Run of 2026-10-02:

```
[09:21:27] cluster k3d-graal-pitr (isolated kubeconfig: <PITR_WORK>/kubeconfig)
[09:23:07] images imported
[09:23:14] MinIO: buckets postgresql-staging (shared) and graal-postgres-cluster-walg-dev (graal), one user each
[09:23:30] Zalando operator v1.14.0 (chart 1.15.1)
[09:23:30] CR graal-postgres-cluster applied (chart render, values-dev.yaml)
[09:23:57] cluster graal-postgres-cluster: Running, primary ready
  spec du pod : WAL_S3_BUCKET x1 -> ['secretKeyRef:graal-postgres-cluster-walg-dev']
  spec du pod : AWS_ACCESS_KEY_ID x1 -> ['secretKeyRef:graal-postgres-cluster-walg-dev']
  spec du pod : AWS_SECRET_ACCESS_KEY x1 -> ['secretKeyRef:graal-postgres-cluster-walg-dev']
[09:23:58] WALG_S3_PREFIX=s3://graal-postgres-cluster-walg-dev/spilo/graal-postgres-cluster/wal/17  BACKUP_NUM_TO_RETAIN=3  BACKUP_SCHEDULE='00 02 * * *'  archive_timeout=5min
[09:23:59] row A written; base backup forced (Spilo's cron script, retention included)
    2026-10-02 09:23:59.746 - /scripts/postgres_backup.sh - producing a new backup
    INFO: 2026/10/02 09:24:03.270006 Wrote backup with name base_000000010000000000000002 to storage default
    2026-10-02 09:24:03.461 - /scripts/postgres_backup.sh - No backups older than 3 days found, not deleting any
[09:24:03] base backups seen by Spilo's retention loop: 1 (0 = the spilo-16 parsing bug)
[09:24:09] row B written; T=2026-10-02T09:24:06+00:00; row C written after T (WAL 000000010000000000000003)
    source : 1|A-before-basebackup|2026-10-02 09:23:59.410717+00
    source: 2|B-after-basebackup-before-T|2026-10-02 09:24:04.209222+00
    source : 3|C-after-T|2026-10-02 09:24:08.842535+00
[09:24:09] waiting for the NATURAL archiving of C's WAL (bounded by archive_timeout=5min)…
[09:24:47] pg_stat_archiver: archived=6 failed=0 last=000000010000000000000004.00000028.backup — MEASURED RPO (idle database): 36.2 s
[09:24:48] shared bucket: 0 object(s); graal bucket: 12 base backup object(s), 6 WAL
[09:24:49] shared identity → graal bucket: REFUSED; graal identity → shared bucket: REFUSED
      clone:
        cluster: "graal-postgres-cluster"
        timestamp: "2026-10-02T09:24:06+00:00"
      # `spec.env` OVERRIDES the operator's global `pod-config`, and it is the only
[09:24:49] CR graal-postgres-restore applied (clone of graal-postgres-cluster at 2026-10-02T09:24:06+00:00) — timer started
[09:25:21] clone graal-postgres-restore ready — MEASURED RTO (apply → primary accepts writes): 32.0 s
    clone  : 1|A-before-basebackup|2026-10-02 09:23:59.410717+00
    clone  : 2|B-after-basebackup-before-T|2026-10-02 09:24:04.209222+00
    log clone : 2026-10-02 09:25:11.536 UTC,"starting point-in-time recovery to 2026-10-02 09:24:06+00"
    log clone : 2026-10-02 09:25:13.051 UTC,"recovery stopping before commit of transaction 947
    log clone : 2026-10-02 09:25:14.322 UTC,"selected new timeline ID: 2"
    log clone : 2026-10-02 09:25:14.564 UTC,"archive recovery complete"
[09:25:22] PROOF: A (base backup) present, B (WAL only) present, C (after T) ABSENT
[09:25:22] row D written (WAL 000000010000000000000005), right after the archiving of 000000010000000000000004.00000028.backup — waiting…
[09:29:48] MEASURED RPO, worst case: 261.5 s (bound: archive_timeout=5min since the previous segment change)
RESULTAT rpo_s=36.2 rpo_worst_s=261.5 rto_s=32.0 T=2026-10-02T09:24:06+00:00 backups=12 wal=6
[09:29:48] deleting cluster k3d-graal-pitr
DUREE_TOTALE_S=505 rc=0
```
