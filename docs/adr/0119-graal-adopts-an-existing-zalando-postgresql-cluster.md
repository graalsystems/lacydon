# ADR 0119 — graal adopts an existing Zalando PostgreSQL cluster as a managed warehouse

**Date**: 2026-11-14 · **Status**: accepted (2026-11-15, real replay on dev and prod; promotion not run) · **Scope**: backend (managed warehouses), infra (`graal-client360`) ·
**Completes**: [ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) (managed warehouses),
ADR 0108 (project connection),
[ADR 0113](0113-the-tenant-trino-and-its-iceberg-catalog.md) (rotation, actions on a managed warehouse).

## Context

Vincent's decision of 2026-11-14: **full adoption as managed** of `client360-pg` (Zalando operator, namespace
`client360`, tenant `example`, project `client360`, dev and prod). Measured the same day: PostgreSQL 17, 2 instances,
`local-path` (dev 10 Gi, prod 40 Gi), database `analytics` owned by `migrator`, roles from the CR `dbt`, `dlt`,
`migrator`, plus `iris_loader`, `catalog_reader`, `ml_runner`, `mcp_audit_writer`, `feedback_writer`, `bi_*`; WAL-G
archiving to S3 (Secret `client360-pg-walg-<env>`); self-signed Spilo TLS; services `-pg`, `-pg-repl` (LoadBalancer in
prod, read by the external BI) and six pgbouncers.

Constraints: the **double run** is in progress, so NOTHING changes in the `client360` namespace (CR, CronJobs, database);
the cluster must **appear in graal BEFORE the switchover**; managed storage is on Ceph (`csi-rbd-sc`), never `local-path`.

## Decision

1. **A managed warehouse of variant `zalando`**, created by `POST /datawarehouses` (`type: postgresql`, `options.engine: zalando`,
   `options.adopt: {...}`), behind the flag `graal.datawarehouse.managed.adopted-cluster.enabled` (false by default, true in
   dev and prod once proven; off: 501 `feature_disabled` `datawarehouse.adopted-cluster`).
   graal-api creates in the namespace of the trusted infrastructure (`graal-client360`) a **new**
   `postgresql.acid.zalan.do` CR, `dw-<sig40>`, on `csi-rbd-sc`, as a **standby** of the source. The source is never read
   or written by graal-api.
2. **Standby mode: `s3_wal_path`, not `standby_host`.**

   | Criterion | `s3_wal_path` (chosen) | `standby_host` |
   |---|---|---|
   | Credentials | S3 keys of the WAL-G archive (read) + passwords of the source's `postgres` and `standby` roles | same for the roles, plus the replication role, without S3 keys |
   | Network | egress from the namespace to RGW (already open for backups); NO path to the source's pods, the `client360` NetworkPolicy does not move | requires TCP 5432 access from the `graal-client360` namespace to the source's pods (or LB): `client360` namespace NetworkPolicy to be modified, forbidden during the double run |
   | Load on the source | none (the source already archives) | one more walsender, and a replication slot that retains WAL on the source if the standby is stopped: a risk for a 10 Gi `local-path` disk |
   | Lag | bounded by `archive_timeout` + replay time (on the order of a minute) | nearly zero |
   | Ceph/RGW load | reading of WAL segments, bounded by the replay pace, no storm of temporary keys (a single fixed pair) | none |
   | Switchover | promotion = removal of `spec.standby`; the source is not touched | same |

   **Correction (2026-11-14, infra fork)**: `archive_timeout` is 1800 s on the source; the real lag therefore goes up to
   **30 minutes**, not "a minute". It is accepted: the switchover is planned and happens after writes stop, by forcing a
   `pg_switch_wal()` on the source (Vincent's action, read-only excluded) then waiting for the catch-up.
   The absence of any change to the `client360` namespace and of any slot on the source settles it.
   Known parameters of the source (infra): S3 endpoint `http://<rgw>:7480` (plain http, path style), region
   `fr-par`, WAL path `s3://<bucket>/spilo/client360-pg/wal/17` (**inferred, not verified**). The new cluster's name
   differs from `client360-pg` (prefix `dw-`). The http endpoint is accepted by validation (`http` or `https`, without
   credentials in the URL).
3. **Passwords: taken over, not regenerated.** As a standby, the operator does not synchronize roles: the WAL replay brings
   the source's `pg_authid`. The Secrets `<role>.<cluster>.credentials.postgresql.acid.zalan.do` of `postgres` and `standby`
   must therefore carry the SOURCE's passwords. The tenant provides them ONCE in a secret of its vault
   (`adopt.credentials_secret_id`, JSON: `s3_access_key`, `s3_secret_key`, `postgres_password`, `standby_password`,
   `read_only_user`, `read_only_password`); graal-api writes them into the Kubernetes Secrets of the adopted cluster and
   never logs them. Rotation: `rotate` (ADR 0113) does NOT cover an adopted cluster: the `postgres` password remains the one known to the tenant until the switchover changes it (runbook action, noted risk: the tenant's runs reach 5432); the
   passwords of the application roles (`dbt`, `dlt`, `migrator`, `bi_*`) remain those of the source until the tenant
   changes them: they are part of the switchover, not of the adoption. The old cluster keeps its passwords: that is what
   allows a rollback.
4. **Switchover consumers, outside the scope of the adoption**: the six pgbouncers (6432) and the LoadBalancers `172.16.1.20`
   and `.21` used by the external BI point to `client360`. They are neither duplicated nor moved by this decision;
   redirecting them (or recreating them in front of the adopted cluster) is a switchover action, along with handing the
   connection strings to the jobs and the BI.
5. **The adopted cluster's own backups: deferred.** As long as it is a standby, it has nothing to back up that the source
   does not already archive (same WAL-G archive); a standby archiving to the SAME S3 prefix would be dangerous (two WAL
   writers for one timeline). After promotion, its own archive (new prefix, new timeline) is a switchover action, tracked
   in the runbook `docs/runbooks/postgres-restore.md`. Until that archive exists, data protection remains that of the
   source.
6. **Actions on the warehouse.** `stop` sets `numberOfInstances` to 0 on OUR CR, `start` to 1 (or 2 after promotion); the
   source is never touched. `DELETE` removes our CR and its volumes (explicit purge semantics of managed warehouses,
   ADR 0100); the source is out of graal-api's reach (no permission on `client360`, its secrets are never read).
7. **Promotion**: `POST /datawarehouses/{id}/promote` (202; 409 `DATAWAREHOUSE_NOT_STANDBY` if the cluster is not a standby;
   501 if the flag is off; permission `/datawarehouse/edit`). graal-api removes `spec.standby` from the CR; Patroni
   promotes the leader. **Irreversible** (the timeline diverges from the source) and **to be done once, at switchover**,
   after writes on the source have stopped. The step is asynchronous: the state is read with `GET`.
8. **States.** `findStatus`: `starting` as long as the CR is not `Running`; `running` as a standby (read-only) as well as
   as a primary; the row keeps `options.standby` true until promotion. Explorable read-only during standby through the
   existing read-only path (the source's `read_only_user` account, which the replay brings over).
9. **Project connection** (ADR 0108): the same as that of a managed warehouse, host of the CR's Service, `sslmode=require`
   (the Spilo certificate is self-signed: encryption is checked, the server's identity is not).

10. **Settings and immutability.** Flag `graal.datawarehouse.managed.adopted-cluster.enabled` (env
    `GRAAL_DATAWAREHOUSE_MANAGED_ADOPTED_CLUSTER_ENABLED`, chart key `api.adoptedCluster.enabled`); operator namespace for
    the ingress NetworkPolicy: `graal.datawarehouse.managed.zalando.operator-namespace` (env
    `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_OPERATOR_NAMESPACE`, key `api.adoptedCluster.operatorNamespace`, default
    `postgres-operator`, **not confirmed** on the cluster). On `PATCH`, `options.engine` and `options.adopt` are immutable
    (400 `DATAWAREHOUSE_INVALID`) and `options.standby` belongs to the server (it only turns false through `promote`).

## Accepted exceptions and guardrails (security review of 2026-11-14)

- `read_only_user` can be neither `postgres` nor `standby` (400 refusal): graal never opens the warehouse as superuser.
- The Spilo pod is not a PSA restricted workload: service account token for Patroni, Kyverno exemption (infra PR), image
  chosen by the operator (Harbor provenance to be confirmed on the infra side). Accepted deviation, bounded to the
  `graal-client360` namespace.
- `s3_endpoint`: any `http`/`https` host is accepted (SSRF risk bounded by the namespace's NetworkPolicy); a host
  allowlist is to be added if adoption opens up to other tenants. The S3 keys in the vault must be read-only.
- Flag off in prod until the proof is done; when off, only creation and `promote` answer 501.
- The NetworkPolicy is created before the CR.

## Consequences

- Operator's infrastructure: verbs of the `graal-scheduler` Role on
  `postgresqls.acid.zalan.do` in `graal-client360`, egress to RGW (<gateway-rgw> on 80/443, <rgw> on 7480) and to the
  Kubernetes API for Patroni, ingress from the operator, Kyverno exemption, quotas; the read S3 keys are copied
  into a Secret of `graal-client360`.
- Not proven at the date of the ADR: the complete replay of a real `client360` archive (k3d proof on a throwaway cluster
  only), the catch-up time for a 40 Gi archive, the promotion on dev and prod.
- The switchover remains to be done: stop writes on the source, wait for the catch-up, `promote`, redirect the pgbouncers
  and LoadBalancers, passwords, own archive.

## What would change our mind

- A real archive replay that fails or exceeds the switchover window (lag of more than 30 min after `pg_switch_wal()`): go back to `standby_host`, which requires reopening the `client360` NetworkPolicy after the double run.
- A Zalando operator that does not replay an archive over plain http (RGW endpoint): require an https endpoint.
- The end of the double run: in-place adoption (existing CR taken over by graal-api) becomes conceivable again and avoids the copy.

## Evidence (2026-11-14)

- Unit tests: `ZalandoAdoptedClusterTest` (standby CR on `csi-rbd-sc`, no secret value in the CR, Secrets named for the operator, phase mapping), `ManagedDatabaseManagerTest` (promote: 202 with the cluster before the row, 409, 400, 501 flag off, refusal without permission), `ContractStabilityTest` and `OpenApiContractCoverageTest` (0 operations in 404/405).
- Charts: `./deploy/check-charts.sh graal` green (strict kubeconform, dev, prod).

## Evidence on the real clusters (2026-11-15)

| Env | Adopted warehouse | CR / PVC | Measured state |
|---|---|---|---|
| dev | `client360-pg` (ebfa0d6a…) | `graal-client360/dw-6bd5e5eb…`, `csi-rbd-sc` | Patroni "Standby Leader, in archive recovery"; 414 tables, 12 schemas; last replayed transaction 2026-11-14 18:20 UTC |
| prod | `client360-pg` (5e3f8d59…) | `graal-client360/dw-074a8ab1…`, PVC 40 Gi `csi-rbd-sc` | "standby leader with the lock"; 422 tables; replay at 00:57 UTC measured at 01:32 UTC (≈ 35 min, `archive_timeout` 1800 s) |

Command: `dev/smoke/client360/dev.py --env <env> --state <state> --adopter` (prod: `graal-seed` client switched on then
off in the same command). Source `client360/client360-pg` never written: its Secrets are only READ.
WAL path read back on the source's pods (`WAL_BUCKET_SCOPE_PREFIX/SUFFIX` empty): `s3://<bucket>/spilo/client360-pg/wal/17`.
Operator: `postgres-operator` (dev and prod).

Three defects found by this replay, fixed before the proof:
- #874: `options.adopt` without a snake_case mixin, `credentials_secret_id` ignored (400);
- #877: CR without `dockerImage`, the operator's `ghcr.io` image refused by `tenant-guardrails` (CreateFailed);
  now `api.adoptedCluster.spiloImage` = the source's image through the Harbor proxy, same digest;
- #878: `dev.py` read `state` instead of `status`.

## Clarification of 2026-12-04: the settings a standby must match

Observed on 2026-11-29 on dev and prod: the adopted copy restarted PostgreSQL every 30 min. The CR only carried the
version; the copy therefore started with the operator's defaults (`max_connections` = 100), while the source has 300 and
the `pg_controldata` of a hot standby requires at least the primary's value. Patroni set "pending restart" and
the operator, at each sync, called `/restart` (`Postgres server successfuly restarted`, operator log). Replication was
progressing (24 s lag in prod), but exploration was cut off for a few seconds at each restart.

Fix: `options.adopt.parameters` (contract addition), closed list `max_connections`, `max_worker_processes`,
`max_wal_senders`, `max_prepared_transactions`, `max_locks_per_transaction`, integers only, copied into
`spec.postgresql.parameters`. `dev.py --adopter` reads them on the source CR (read-only). No other setting goes from
the request to the CR.

Verified on 2026-12-08 (api 3f3eb33a): both copies were recreated with `spec.postgresql.parameters.max_connections: "300"`.
In dev (4efe3b68), no restart in 31 min; in prod (f62e1ab2), none in 30 min (a single `postmaster pid=`, no
"Pending restart", no `/restart` from the operator). Both are standby leaders and see the mart tables (135 in dev,
134 in prod). The replay lag follows the source's archiving pace: 18 min in dev and 42 min in prod at 21:40 UTC, an
off-peak hour. The resumption went through a script that only reads client360's Kubernetes Secrets (Infisical session
expired); `dev.py --adopter` remains the normal way.

## Clarification of 2026-12-10: named client namespaces

At switchover, the source's consumers (pgbouncer, cube, MCP, web application) live in another namespace of the SAME Kubernetes cluster: the adopted cluster's NetworkPolicy did not admit them. Vincent's decision: graal opens the adopted copy to **named** namespaces. `options.adopt.client_namespaces` (at most 5 DNS-1123 names) adds, for each, a `namespaceSelector kubernetes.io/metadata.name` peer (all its pods) on port 5432 only, never 8008. Refused: `kube-*`, `default`, the platform namespace and the runs namespace, duplicates. Modifiable after adoption by JSON PATCH of `/options/adopt/client_namespaces` (permission `/datawarehouse/edit`): the NetworkPolicy is rewritten before the row, the cluster is not recreated; nothing else in `options.adopt` can be patched. The trust guardrail already exists: adoption requires a `trusted`, `private` infrastructure with its own namespace (`RelayedWorkloads.managedDatabaseRefusal`). Not verified: the effect on a real CNI (k3d/prod).

## Replayed on 2026-12-10, rolled back on 2026-12-11

The switchover was replayed in dev then in prod on 2026-12-10, then rolled back on 2026-12-11 on Vincent's decision
(graal double run launched manually only). Measurements and deviations: `DiametralGroup/lacydon-deploy`,
`docs/handoff/bascule-insights360.md`. What concerns this decision:

- **Promotion verified**: catch-up in less than 20 s after `pg_switch_wal()`, `POST /promote` in 202, `standby: false`.
  In dev, transient `UpdateFailed` (~18 min): the operator attempts `ALTER ROLE` during the second when the database is
  still read-only; it goes back to `Running` on its own.
- **Backups**: a promoted cluster archives nothing without its own S3 identity (the operator provides a bucket without
  keys; 0 WAL archived, ~2,000 failures in one night). `options.adopt.backup_secret` (2026-12-11) plugs in the Secret
  `<cluster>-walg-<env>` of the platform's `postgres-walg-bucket` role, after checking that it exists. It must be
  set **before** the `promote`.
- **Irreversible, confirmed**: a promoted copy does not become a standby again. The copies of the rolled-back switchover
  are stopped, volumes kept (`insights360-pg-switchover-2026-12-10`); the next switchover starts again from a new adoption.

## Not verified

- ~~Promotion and catch-up after `pg_switch_wal()`~~: verified on 2026-12-10 (dev and prod).
- ~~Read-only exploration during standby~~: proven on 2026-11-16 (dev and prod, `/tables` and `/queries` in 200, `pg_is_in_recovery() = true`); `bi_group` account, `catalog_reader` reading no rows.
- The catch-up time after a long interruption of the replay.

## What remains for the switchover

Stop writes on the source, `pg_switch_wal()`, wait for the catch-up, `promote`; redirect the pgbouncers and LoadBalancers; application passwords; the adopted cluster's own archive.

## Addendum of 2026-12-16 — default major version and upgrade

- **The major version of an adopted cluster follows that of its source**: `adopt.source_version` if given, otherwise the
  one carried by `adopt.s3_wal_path` (`…/wal/17`, Spilo's path), otherwise `graal.datawarehouse.managed.zalando.default-version`
  (18). Two contradicting majors are refused with 400: an 18 standby on a 17 archive would never start. The default
  therefore only applies to an archive with no readable major.
- **Upgrading a promoted cluster**: `POST /datawarehouses/{id}/upgrade` patches `spec.postgresql.version` and `spec.dockerImage`;
  the operator runs the `pg_upgrade`. See the addendum of [ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) and the runbook
  [`postgresql-major-upgrade.md`](../runbooks/postgresql-major-upgrade.md).
