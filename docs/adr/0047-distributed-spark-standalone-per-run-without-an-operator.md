# ADR 0047 — Distributed Spark: a standalone master and workers per run, without an operator

**Date**: 2026-10-10 · **Status**: proposed · **Scope**: `scheduler/k8s` (`SparkDistributedMode`,
`KubernetesJobSchedulerAdapter`, `RunEventWatcher`), `spark.run.sh.ftl`, `job.yaml.ftl`,
`spark.distributed.yaml.ftl` templates; amends rule 9 of `backend/CLAUDE.md` (run Secret, ADR 0025)

## Context

Since decision D1 (2026-09-29), Spark runs in **local** mode, a single pod (`local[N]`). The distributed
mode was written in the record `docs/design/run-orchestrator.md` §3.3 (master + workers +
driver, ADR 0018: no operator, no CRD), without code (register F4.1). Two questions remained
open: how the driver reaches its executors without a pod created by a pod, and how to protect one
run's master from the other runs of the shared namespace `graal-run`, where the platform's base
policy may open intra-namespace traffic.

## Decision

1. **`numberExecutors` ≥ 2 ⇒ distributed mode** (ceiling 16). graal-api creates, AFTER the driver Job
   (that of `job.yaml.ftl`, unchanged) and **owned by it**: a Service without IP `r-<key>`
   (`publishNotReadyAddresses`) that names the master, the master Job (`hostname: master`, fixed size),
   the **indexed** workers Job (`executorInstanceType`, failing that `instanceType`; one executor per
   worker). Only objects that the `graal-scheduler` Role grants: Service, Job.
2. **The driver** stays in the pod of the run's Job, in **client mode**: it waits for the master (bounded to
   240 s), advertises itself by its pod IP, fixed ports 7078/7079. End of the run = end of the driver.
3. **Lifecycle** (`RunEventWatcher`): the end of the driver deletes master, workers and Service by name;
   the failure of a master or a worker makes the run fail and deletes the driver (its members go with
   it). Stopping a run deletes everything by labels, as before. The members carry
   `graal.systems/run-id`: the run's NetworkPolicy (ADR 0019), created before the driver, isolates them.
4. **Authentication**: `spark.authenticate` and `spark.network.crypto.enabled` on the master, the
   workers and the driver. The secret is **drawn at random for THIS run** and stored in the run Secret
   (`<key>-run-credentials`, ADR 0025) under `SPARK_AUTH_SECRET`. **Limited exception to rule 9**:
   the main containers of the driver, the master and the workers of this run read this single key
   (`secretKeyRef` → `_SPARK_AUTH_SECRET`, which the Spark daemons read; the driver copies it into a
   `0600` properties file under `/tmp`, never on the command line). This secret protects nothing
   other than this run, and the only pods that read it are those of this run.
5. **Billing**: workers are billed at the size of their instance; the master (fixed) is not.

## Consequences

- Measured in Docker on 2026-10-10 (master + 2 workers + driver, read-only rootfs): right secret →
  2 executors, correct result; wrong secret → refused. k3d proof: `dev/smoke/orchestration.sh`.
- A job created by the console (default `number_executors: 2`) goes distributed: local mode remains
  that of `numberExecutors` ≤ 1.
- The user's code, in the driver, reads the secret of its own run: without consequence (it
  already drives that run).
- **Update of 2026-11-04 (ADR 0105, lot H7b)**: `hive` and `apachesqoop` also go distributed, through an
  EXPLICIT field `number_executors` (≥ 2; absent, 0 or 1: local, backward compatible; `--num-mappers` does not change the
  mode — Vincent's decision of 2026-11-01) and `executor_instance_type` (additive contract, `NON_EMPTY`). The console gives them
  a "Spark executors" field at 0 by default: a created job stays local as long as nothing is asked (contrary
  to `spark`, above). Same run cluster (`spark.distributed.yaml.ftl`), same bootstrap
  (`prepareSparkDistributed`, shared with `preSpark`), same submission extracted into `spark.distributed.submit.ftl`
  (`spark-sql --master spark://…` for hive, `spark-submit` of the facade for sqoop); the reserved keys of the distributed
  mode are filtered out of the hive conf. `SparkClusterSpec` (spark, hive, sqoop) also serves the quota
  (`RunFootprint`, workers counted) and billing (`EventManager.getInstanceTypes`).
  **Distributed Sqoop requires `--hive-import`** (import to an Iceberg table, remote S3 signing through the run token):
  the workers have no key to the bucket, an import to `s3a://` would fail there — refusal 400 `INVALID_DEFINITION` that
  says so, as long as the keys only go to the driver. The JDBC password goes to the executors with the task, encrypted
  on the run network (`spark.network.crypto.enabled`). Proof: `SparkClusterSpecTest`,
  `DistributedHiveSqoopValidationTest`, golden files `hive-distributed` and `apachesqoop-distributed`, `TemplateComplianceTest`,
  shell injection (distributed hive). **Not verified**: a real run on k3d.
- Executor logs stay in the workers' working directory (not brought up to the run
  log): to be done if the need is confirmed.

## What would change our mind

- A Spark operator accepted by the platform (CRD, ClusterRole): `k8s://` submission would become
  possible again, with its elastic executors.
- A platform network policy that closes intra-namespace traffic of `graal-run`: authentication
  would stay, but would no longer be the only barrier.
