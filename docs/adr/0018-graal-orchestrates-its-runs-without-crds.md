# ADR 0018 — graal orchestrates its runs itself, with no CRD and no operator

**Date**: 2026-09-27 · **Status**: accepted (Vincent's decision) · **Scope**: `backend/system/extensions/kubernetes-scheduler`,
the `templates/*.ftl` templates, `JobManager`, cron and workflows, `runtime-images/`, the `graal-scheduler` Role
(infra `platform/graal-runtime` and `dev/k3d/manifests/20-role-graal-scheduler.yaml`)

## Context

On 27/09, Vincent declared the v1 scope obsolete: **everything visible must work**
(review of 27/09, decision 1). This includes the 25 job types, the
workspaces, serving, streams, the Hadoop bridge and SAS.

Yet the inherited code delegates distributed computing to operators. The review counted its
creations, excluding comments, in the scheduler's Java:

| Path | What it creates | Why it is impossible here |
|---|---|---|
| Workflows | Argo `Workflow` CR and a ClusterRoleBinding to `edit` | cluster-scoped CRD, and a ClusterRoleBinding |
| Cron | `batch/v1beta1` CronJob and one SA per job | API removed since k8s 1.25; the Role does not grant SAs |
| TensorFlow, PyTorch, XGBoost, MXNet | `TFJob`, `PyTorchJob`, `XGBoostJob`, `MXJob` (Kubeflow v1) | CRDs, and Kubeflow Training v1 is replaced by Trainer v2 |
| Serving | KServe `InferenceService` | CRD; 1,258 generated classes embedded in the jar |
| Spark | `spark-submit --master k8s:// --deploy-mode cluster` with an SA `${job.id}-sa` | The driver must create its executors: it needs a token and a `pods create` permission |
| Dask, Ray, Flink | `KubeCluster`, hard-coded cluster, SA | Same reason |

In all, **17 Secrets, 8 ServiceAccounts, 2 RoleBindings/ClusterRoleBindings, 6 Ingresses and 9 CRDs**, while
the Role set up by the platform only grants `jobs`, `deployments`, `pods` (read),
`pods/log`, `services`, `configmaps` and `secrets` (infra `104f817`).

Rules 8 and 9 of `backend/CLAUDE.md` remain untouchable:
- the installation is namespaced;
- no cluster-scoped object;
- no SA or RoleBinding created by graal;
- no Secret in `graal-run`.

## Decision

1. **graal-api is its own orchestrator.** A multi-pod run is a set of *standard namespaced*
   objects, which graal-api creates, tracks and destroys:
   - an **indexed Job**: workers with stable names;
   - a **headless Service**: discovery between run members;
   - a **Job** for the driver or head;
   - a **NetworkPolicy** specific to the run ([ADR 0019](0019-one-networkpolicy-per-run.md));
   - **ConfigMaps**.

   All carry `ownerReferences` to the run's root object, so that a single `delete` cleans up everything.
2. **No workload pod talks to the Kubernetes API.** `automountServiceAccountToken: false` and SA
   `graal-runner`, as today. A distributed framework therefore starts in **standalone mode**,
   its members being provided by graal:

   | Family | Model |
   |---|---|
   | Spark | `local[*]` in a single pod; distributed, a standalone master and workers, with a driver in client mode |
   | Flink | standalone application cluster: one JobManager, TaskManagers |
   | Dask | `dask-scheduler`, then `dask-worker`s |
   | Ray | `ray start --head`, then `ray start --address`es |
   | TensorFlow, PyTorch, XGBoost, MXNet | N indexed pods: `TF_CONFIG`, `torchrun` with `MASTER_ADDR`, rabit tracker, kvstore. Optional GPU through `nvidia.com/gpu` |
   | Beam, SAS (transpiled to Beam) | single-JVM DirectRunner, or FlinkRunner / SparkRunner on a cluster of the run |
   | Hive, Sqoop, MapReduce, Hadoop | single-pod client in `local`; distributed through the YARN emulator (Hadoop bridge), which translates a YARN container into a pod |
   | Serving | Deployment and Service (`mlflow models serve` or MLServer) behind the application gateway |
   | Streams (Kafka, Pulsar) | one broker in KRaft or standalone mode, with a persistent volume, managed like a workspace |

3. **Cron and workflows run in-process.**
   - A scheduler in graal-api replaces the CronJobs: it is persisted in the database and protected by a lock.
   - A DAG runner replaces Argo: each step is an ordinary run.
4. **A single door for images**: `RuntimeImageResolver` ([ADR 0016](0016-runtime-image-resolution.md)).
   Each type gets a non-root image in `runtime-images/`.
5. **The `graal-scheduler` Role becomes unique and tested.** A single rules file is authoritative, shipped by the
   platform, with an identical k3d copy and a Java ↔ Role test.
   - Additions: `events` (watch), `networkpolicies`, `persistentvolumeclaims`.
   - Still forbidden: `serviceaccounts`, `roles`, `rolebindings`, `pods/exec`, any CRD.
   - `secrets` disappears once unsealing by run token replaces the run Secrets.

## Consequences

- We remove `ArgoWorkflowSchedulerAdapter`, the `*.tfjob`, `*.pytorchjob`, `*.xgboostjob`,
  `*.mxjob` and `endpoint.inferenceservice` templates, the KServe CRD's `java-generator-maven-plugin` and the
  `v1beta1` CronJobs. The jar loses about 42% of its classes.
- The scheduler gains a `RunOrchestrator` component: a run's object graph, waiting for readiness,
  collecting the logs of all members, clean shutdown.
- graal takes over what operators do, for all its frameworks: restart,
  tolerance of a worker failure, scaling.
  - In v1, **a run fails if one member fails**, and it can be rerun.
  - Elasticity is not a goal.
- `TemplateComplianceTest` covers **all** templates (2 out of 112 today). Each type requires a
  `complete` run on k3d under PSA restricted, with `kubectl get sa,rolebinding,clusterrolebinding`
  identical before and after.
- The platform's `LimitRange` (2 CPU and 4 Gi per container) bounds each member. Distributed
  computing *is* the way to exceed this ceiling, but the namespace's `ResourceQuota` bounds the total.

## What would change our mind

- A customer who imposes an operator they already run (KubeRay, Flink Operator): graal could
  then delegate, but only behind a flag and **in addition to** the standalone path, never in its place.
- A need for elasticity or failure recovery that a home-grown orchestrator could not meet at reasonable cost.

## Clarification of 2026-11-26 — a continuous job has no Ingress (Vincent's decision B)

**Context.** A CONTINUOUS docker job (`continuous: true`) is a Deployment and a ClusterIP Service
`continuous-job-<job id>`; the legacy code added an Ingress (`continuous.job.ingress.yaml.ftl`:
class `nginx`, host `<key>.<infrastructure>…` from `SharedPublicUrlsUtils`, TLS set up by cert-manager under
`selfsigned-certificate-cluster-issuer`). The `graal-scheduler` Role grants **no** verb on
Ingresses — neither `deploy/install/graal-run-rbac.yaml`, nor the k3d copy (`dev/k3d/manifests/20-role-graal-scheduler.yaml`),
nor the operator's chart (only `networkpolicies` of the `networking.k8s.io` group, re-read on
2026-11-26). Since #934 (2026-11-25) the creation returned 403, logged, and the run carried on, reachable
inside the cluster only. Two options: (A) grant Ingresses to the Role; (B) remove the Ingress from the product.
**Vincent chose B on 2026-11-26.** A would have had cert-manager create a TLS Secret
`<key>-continuous-job` in `graal-run`, which rule 9 of `backend/CLAUDE.md` forbids (a Secret
materialized there is readable by tenants' code), and would have opened user code to the Internet without
authentication or any graal firewall rule.

**Decision.**

1. graal creates, looks up and deletes **no Ingress** for a continuous job: the template
   `continuous.job.ingress.yaml.ftl` and its golden file are removed, `KubernetesJobSchedulerAdapter#deployContinuousCompanions`
   creates only the Service (owned by the Deployment; a refused Service removes the Deployment), `run()` no
   longer puts `publicHost` or `ingressNamespace` in the model. Cleanup (`KubernetesUtils#deleteResourcesWithLabels`)
   already no longer targeted Ingresses (the Role refuses them): nothing to remove on that side.
2. **The continuous run's NetworkPolicy no longer opens the ingress namespace** ([ADR 0019](0019-one-networkpolicy-per-run.md)):
   inbound, only the pods of the SAME run, like any job run. The ingress namespace remains excluded from the
   egress opened by connections (`RunConnections.namespaceRules`).
3. **How to reach the service**: `continuous-job-<job id>.<execution namespace>.svc.cluster.local:8080`
   (ClusterIP, port 8080 → the container's `options.port`). Only the pods of the same run are admitted by the
   NetworkPolicy; a cluster operator can go through
   `kubectl -n <namespace> port-forward svc/continuous-job-<job id> 8080:8080` (not replayed in this lot).
   graal gives a continuous job **no public URL**: a need for exposure goes through a serving
   endpoint ([ADR 0063](0063-serving-by-deployment-and-graal-api-relay.md)) or a workspace
   ([ADR 0028](0028-workspaces-served-by-graal-api.md)), relayed and authenticated by graal-api.
4. Contract: no field announced a public URL or host for a continuous job (re-read in `merged.yaml` on
   2026-11-26); nothing is deprecated. Descriptions added, accurate: `Job.continuous` and `DockerOptions.port`.
   The console renames "Port exposé" to "Container port", with the help text "served INSIDE the cluster by the
   Service continuous-job-<job id>, port 8080; no public URL". The MCP server said nothing about it.

**Consequences.**

- No more 403 in the log of a continuous launch; no more "Ingress refused" warning.
- A cluster whose administrator widened the Role to Ingresses may keep an Ingress
  `<key>-continuous-job` created before this lot (without an owner before #934): graal does not delete it.
  The administrator removes it by label: `kubectl -n <namespace> delete ingress -l type=continuous-job`.
  On `deploy/install`, k3d and the paved road, none could be created (the Role never allowed it).
- Proof: `ContinuousJobDeploymentTest` (the Service alone, no call to Ingresses),
  `TemplateComplianceTest#aContinuousJobHasNoIngress` (template absent, scheduler and cleanup sources
  without calls to Ingresses, NetworkPolicy of the continuous run without a namespace peer), golden file
  `network-policies-run.yaml/docker-continu` regenerated. **Not replayed**: a real continuous run on k3d or dev
  with this code (`dev/smoke/docker-continu-dev.sh` covers it at the next dev deployment).

**What would change our mind**: a need to expose a continuous service outside the cluster. It would go through
the graal-api relay (authentication, firewall, audit log), never through an Ingress created in
`graal-run` or a TLS Secret in that namespace.
