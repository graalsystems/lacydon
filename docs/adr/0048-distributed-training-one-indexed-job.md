# ADR 0048 — Distributed training is ONE indexed Job and a headless Service

**Date**: 2026-10-10 · **Status**: proposed (lot L05 of the "graal complete" program, decided by the agent
under delegation of the 10/10 brief) · **Scope**: `backend/app/…/system/DistributedTraining.java`,
`scheduler/k8s/{DistributedTrainingMode,KubernetesJobSchedulerAdapter,RunEventWatcher}.java`, templates
`job.yaml.ftl`, `distributed.{prelude.sh,service.yaml}.ftl`, `{tensorflow,pytorch,xgboost,mxnet}.run.sh.ftl`;
amends the record §3.10 to §3.13 of `docs/design/run-orchestrator.md`

## Context

[ADR 0018](0018-graal-orchestrates-its-runs-without-crds.md) removes the Kubeflow operators: TensorFlow,
PyTorch, XGBoost and MXNet must run as "N indexed pods with rendezvous", without CRD, without SA or
RoleBinding, under PSA restricted. Until 10/10, the code still created `TFJob`, `PyTorchJob`,
`XGBoostJob` and `MXJob` (classes `graal.systems.k8s.crd`, templates `*.tfjob`, `*.pytorchjob`,
`*.xgjob`): refused by any cluster without these CRDs, and MXNet rendered a template that did not exist.

The design record proposed, for PyTorch and XGBoost, a separate `master` Job plus an indexed Job of
workers. But `RunEventWatcher` finishes a run on the `Completed` of **any** Job carrying its
labels: with the master finished, the run would go `complete` while workers are still running, or
failing.

## Decision

1. **A single Job, `completionMode: Indexed`**, of `pods` pods, and a **headless Service** `r-<key>`
   (`clusterIP: None`, `publishNotReadyAddresses: true`, selector `graal.systems/run-id`). Each pod has
   the DNS name `<key>-job-<index>.r-<key>.<ns>.svc` (`subdomain` of the template). Index 0 coordinates.
2. **Topology per framework** (N = `number_replicas`, contract default 2, bounded to [min, 32]):

   | Framework | Pods | Index 0 | Rendezvous |
   |---|---|---|---|
   | `tensorflow` | N (N ≥ 1) | worker 0, chief | `TF_CONFIG` built in the pod from the run names, port 2222 |
   | `pytorch` | N + 1 (N ≥ 0) | master, rank 0 | static `torchrun`, `--master-addr` = name of index 0, port 29500, `gloo` on CPU |
   | `xgboost` | N + 1 (N ≥ 0) | Rabit tracker (`sortby="task"`) + rank 0 | `DMLC_TRACKER_URI/_PORT`, `DMLC_TASK_ID` = index, port 9091 |
   | `mxnet` | N + 2 (N ≥ 1) | ps-lite scheduler (bound to the pod IP); index 1 = server | `DMLC_PS_ROOT_URI` = resolved IP of index 0, port 9092 |

3. **End and failure**: the Job is `Complete` when ALL indexes are, `Failed` at the first failed
   pod (`backoffLimit: 0`). `max_retries` does not recreate a member (the rendezvous would be broken): the run
   can be rerun, as ADR 0018 says. The results (`GRAAL_RUN_RESULTS`) are read from the pods by
   increasing index, the first one that publishes any wins (MXNet: worker 0 is index 2).
4. **A single pod size.** A Job has only one pod template: all members have the
   instance type of the **workers** (`replica_instance_type`, `worker_instance_type`), failing that that of the master,
   the server or the scheduler, failing that `instance_type`. The role instance types become
   **optional** (a named type must exist). Billing (`EventManager`) and quotas (`RunFootprint`)
   count `pods` pods of that type — what actually runs, no more master counted twice.
5. **Creation order**: ConfigMap `run.sh`, run NetworkPolicy (ADR 0019, unchanged: it already
   opens intra-run on all ports), Job, then Service with an `ownerReference` to the Job (the
   garbage collector destroys it with it; `services create` is already in the Role). Service refused: the Job is
   deleted by name and the launch fails. The pods wait for their names (`graal_wait_dns`, 600 s) and
   the coordinator port (`graal_wait_tcp`): no call to the apiserver.
6. Read-only rootfs, in-memory `/dev/shm` bounded to a quarter of the memory, `OMP_NUM_THREADS` = cores
   of the instance. Images: `python-ml` (tensorflow, pytorch, xgboost), `mxnet` (frozen, D-O5).

## Consequences

- The classes `graal.systems.k8s.crd.*` (15), the templates `tensorflow.tfjob`, `pytorch.pytorchjob`,
  `xgboost.xgjob` and `registerCrds` are deleted; `findServicesByInfrastructure` no longer probes the
  `kubeflow-operator` namespace.
- Difference from the record: no distinct size for the PyTorch/XGBoost master or for the MXNet scheduler
  and server. The day it matters, a second Job (not labeled `run_id`, owned by the indexed
  Job) will carry the master, without changing the end rule.
- GPU: handled separately (next ADR of the lot, scheduling F4.3).

## What would change our mind

- A need for elasticity or resumption of a member (elastic torchrun, `backoffLimitPerIndex`): a
  dynamic rendezvous (`c10d`) and a per-index end criterion would then be needed.
- A customer who already runs Kubeflow Trainer: delegation behind a flag, in addition to this path.
