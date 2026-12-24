# ADR 0044 — Flink runs in local mode, a single pod; the standalone cluster will come later

**Date**: 2026-10-06 · **Status**: proposed · **Scope**: `KubernetesJobSchedulerAdapter` (`preFlink`),
`LocalRuntimeMode`, the `flink.run.sh.ftl` and `job.yaml.ftl` templates, `JobManager` and `EventManager`
(counted instances), `runtime-images/flink`, the key `graal.runtime.images.flink`

## Context

A Flink run has never run in graal. The inherited code launched
`flink run-application --target kubernetes-application` from the run pod. That is Flink's
"native Kubernetes" mode, where the client creates its own JobManager and TaskManagers by
calling the apiserver. For that it needs a ServiceAccount per job (`${job.id}-sa`), a token,
a kubeconfig and a pull secret (`${job.id}-s`).

The platform constraints forbid this mode:

- **rule 8**: graal creates neither SA nor RoleBinding;
- **ADR 0018**: no workload pod talks to the apiserver; `graal-runner` has no permission and
  its token is not mounted.

Since #65, the Flink pod templates rendered fine. But the launcher pod remained unable to
create anything, and no Flink image was wired (`graal.runtime.images.flink` absent,
hence 501).

The `graal-scheduler` Role actually granted to graal-api is read in the operator's chart
(mirror `dev/k3d/manifests/20-role-graal-scheduler.yaml`). It gives:

| Resource | Verbs |
|---|---|
| `jobs` | get, list, watch, create, delete |
| `deployments` | get, list, watch, create, patch, delete |
| `services`, `configmaps` | get, list, watch, create, delete |
| `secrets` | get, create, delete |
| `networkpolicies` | get, list, watch, create, delete |
| `pods` | get, list, watch, delete — **not create** |
| `pods/log`, `events` | read |

## Options

**(a) Standalone application cluster created by graal-api.** That is what ADR 0018 and the
`run-orchestrator.md` §3.9 record provide. The run consists of:

- a `jobmanager` Job (`standalone-job.sh start-foreground --job-classname …`), which decides the end;
- TaskManagers (`taskmanager.sh start-foreground`), as an indexed Job or a Deployment;
- a headless Service;
- a `config.yaml` ConfigMap;
- the run's NetworkPolicy.

These objects only use verbs already granted (`jobs`, `deployments`, `services`,
`configmaps`, `networkpolicies`). **No infra change is needed.**

What remains to be written, however:

- the lifecycle of a multi-object run: `ownerReferences` to the JobManager Job,
  and stopping the TaskManagers when it finishes;
- discovery through the Service;
- billing of N pods;
- the intra-run NetworkPolicy on several ports (6121–6124, 8081);
- state tracking that only looks at the JobManager.

That is the run orchestrator workstream (§3.9, distributed), just like distributed Spark, Dask and
Ray.

**(b) Local mode: a Flink mini-cluster in the run pod.** The command is
`flink run -t local -c <class> <jar>` (record §3.9, "Local"). The JobManager and one TaskManager
live in the client's JVM, with as many slots as the instance has cores. The run objects are
**exactly those of a local-mode Spark, dbt, Dask or Ray run**: a Job, the `run.sh` ConfigMap,
the run NetworkPolicy and the run Secret.

- No new verb, no Service, no object to order.
- The run state is that of the Job: an attached `flink run` returns a non-zero code when the application fails.
- `runtime-images/flink` is already built and proven for this mode (`smoke.sh`, step 2:
  WordCount in `--read-only`, without capabilities).

**(c) Keeping native Kubernetes mode**, with a per-job SA or a delegated token. Set aside: it is
exactly what rule 8 and ADR 0018 forbid. It would need a `create pods` and a per-job
SA, hence an infra change contrary to the platform decision.

## Decision

**(b) now, (a) later.** It is the same trajectory as Spark (D1, 2026-09-29), then dbt,
Dask and Ray (D1, v1.1, 2026-10-02): a local mode first, proven on k3d, then a
distributed mode once the run orchestrator knows how to set up and track a multi-member run.

In local mode:

- **Sizing**: the pod is sized by `instanceType` (failing that,
  `jobManagerInstanceType`). Slots, parallelism and `-Xmx` are computed from the instance
  (`LocalRuntimeMode`), never from the node's cores.
- **Options accepted and ignored**: `jobManagerInstanceType` (except as a fallback), `taskManagerInstanceType`
  and `numberTaskManagers` are no longer required, billed, or counted toward the run quota
  (`RunFootprint`). The contract does not change.
- **Filtered `conf`**: the `conf` keys that drive the deployment (`execution.target`,
  `kubernetes.*`, `jobmanager.rpc.*`, `high-availability*`, `taskmanager.numberOfTaskSlots`,
  `parallelism.default`) are dropped and named in the run log. The others are passed with
  `-D`, each as a single inert word (`shq`, SEC-5).
- **What disappears**: `run-application`, the SA, the kubeconfig, the pull secret and the pod templates
  ConfigMap. `getFlinkPodTemplates` and `FlinkPodTemplatesTest` (#65) are removed.
  `metrics.yaml.ftl` is still served by `pod.yaml.ftl`.
- **Main container**: `readOnlyRootFilesystem: true`. The client writes under `/tmp`:
  copied configuration, logs, `io.tmp.dirs`.
- **Logs**: `log4j-console.properties` replaces `log4j-cli.properties`, so that
  execution is readable through `kubectl logs` and run tracking.
- **Image**: `graal.runtime.images.flink` (`GRAAL_RUNTIME_IMAGE_FLINK`). Default (update of
  2026-10-10): the image published by CI at SHA 9ff29ca0, `runtime-images/flink` not having changed
  since — in `application.yml` and `deploy/graal/values.yaml`. Published before signing became
  mandatory (ADR 0030): unsigned; the next change to the folder republishes it signed.

## Consequences

- A Flink run is bounded to **one pod**: its parallelism is the number of cores of the instance.
  A continuous stream (never-ending streaming) holds the pod as long as it runs, like a bash job that does
  not terminate.
- Moving to mode (a) touches neither the contract nor the Role. It adds objects that graal-api
  already knows how to create, and it will reactivate `jobManagerInstanceType`, `taskManagerInstanceType` and
  `numberTaskManagers`.
- **Image**: the image published at SHA 9ff29ca0 is the default (see above). Its signed
  republication (supply-chain, ADR 0030) will follow the next change to `runtime-images/flink`.
- **Contract gap closed on 2026-10-10**: `FlinkOptions.conf`, already read by the domain, enters the
  `FlinkOptions` schema of `merged.yaml` (addition).

## Proof (2026-10-06)

Real run `complete` in 35 s on `k3d-graal-rt`, on stack A (database, Keycloak and S3 of the compose),
by a graal-api built from this branch (`dev/smoke/runtimes-v1-1.sh`, type `flink`):
run `6484c710`, image `runtime-images/flink` built locally, namespace `graal-run` under PSA
`restricted` (enforce), SA `graal-runner` without a mounted token, main container with
`readOnlyRootFilesystem`. The probe (`dev/smoke/runtimes-v1-1/flink/GraalSonde.java`) received
literally `$(touch /tmp/graal-pwned)`, `; touch /tmp/graal-pwned #` and a hostile conf
value; the sentinel file is absent before and after. `execution.target` and `kubernetes.namespace`
are dropped and named in the log. SA, RoleBinding and ClusterRoleBinding identical before and
after. The first attempt revealed a flaw fixed here: `RunFootprint` still counted JobManager and
TaskManagers toward the quota (400 `QUOTA_EXCEEDED`).

## What would change our mind

- A customer need for Flink parallelism beyond one node, before the run orchestrator
  knows how to set up a multi-member run: mode (a) would then move ahead, without changing the Role.
- A platform that would grant `create pods` and per-job SAs: no, rule 8 holds, even in
  that case.

## Update of 2026-10-10 — option (a) is done: the run's standalone cluster

Lot L04 of the "graal complete" program. Local mode remains the default; the standalone cluster is
added to it, without any infra, Role or contract change (other than additive).

- **When** (`FlinkClusterSpec`): a `flink` job with `number_task_managers` ≥ 1 (absent or 0: local),
  and a `beam` job with `runner = flink`. At most 16 TaskManagers; JobManager and TaskManager of at least
  1 GiB (400 otherwise). Instance types: `job_manager_instance_type` and `task_manager_instance_type`, failing
  that `instance_type`. The same computation serves the scheduler, the quotas (`RunFootprint`) and
  billing (`EventManager.getInstanceTypes`): client + JobManager + TaskManagers.
- **Objects** (`RunFlinkCluster`): before the Job, the ConfigMap `<key>-flink-configmap` (scripts of the
  JobManager and TaskManagers); after it, the Service `fjm-<key>` (rpc 6123, blob 6124, REST 8081;
  a letter first, DNS-1035) and the Deployments `fjm-<key>` (JobManager) and `ftm-<key>`
  (TaskManagers), **owned by the Job** (`ownerReference`): the garbage collector deletes them with it.
  An apiserver refusal deletes the Job and surfaces the error. Difference from the original option (a):
  the JobManager is a Deployment in SESSION mode and the run pod (the Job) is the **client**
  (`flink run -m fjm-<key>:8081`, attached) — it decides the end and the exit code, and the
  Beam driver (`--runner=FlinkRunner --flinkMaster=…`) plugs into the same cluster with nothing else.
- **End of the run**: `RunEventWatcher`, at the Job's `Completed`/`Failed`, deletes by name the Deployments and
  Services carrying `job_id` and `run_id` (without waiting for the Job's one-hour TTL). A killed run goes through
  `cleanForRun`, which already swept them.
- **Isolation**: the cluster pods carry `graal.systems/run-id`: the run's NetworkPolicy (ADR 0019)
  encompasses them; nothing else reaches them. PSA restricted, SA `graal-runner` without token, read-only
  rootfs; no user labels, environment or affinity.
- **Size**: `*.memory.process.size` = 90% of the instance memory; slots of a TaskManager = its
  cores; parallelism = slots × TaskManagers. The user's `conf` goes to both, minus the keys that
  the cluster fixes (ports, addresses, memory, `io.tmp.dirs`) and the deployment ones (above).
- **Limit**: in standalone, a single jar (the main one, sent to the JobManager by the client); an
  extra `.jar` library is refused (400), it would not be on the TaskManagers.
- **Proof**: `dev/smoke/types-jvm-flux.sh`, types `flink-standalone` and `beam-flink` (see the gap
  register, F3.6, and the report of lot L04).
