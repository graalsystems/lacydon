# ADR 0053 — CPU and memory usage sampled by graal-api from `metrics.k8s.io`; Prometheus metrics scraped by the platform; OpenTelemetry traces exported only to a configured collector

**Date**: 2026-10-10 · **Status**: accepted (lot L03 of the "graal complete" program) · **Scope**:
`backend/app` (`ResourceUsageSampler`, `R2dbcMetricRepositoryAdapterImpl`, `MetricManager`,
`UsageMetricsHandler`, `TelemetryEnvironmentPostProcessor`, `RunTelemetry`), `backend/protocol`
(two operations), `deploy/graal` (VMPodScrape, variables), `dev/k3d` and `deploy/install` (Role),
`web/apps/console` (Usage tab, run metrics), `web/apps/mcp` (`get_usage_metrics`) · **Features**:
F9.7, F9.8, usage metrics of runs and workspaces · **Amended by**: [ADR 0086](0086-observability-live-and-archived-run-log.md)
(2026-10-19, proposed) — §2: `/actuator/prometheus` leaves the API port for the management port 8081;
§3: W3C propagation without a collector was not effective (Boot's neutral propagator), it is
set explicitly and limited to internal services.

> Number: 0053, so as not to collide with the records of the parallel lots (0044 is taken by lot L04);
> the sequence is compacted again if needed at merge (`docs/check-adr.sh`).

## Context

The six `metrics` operations of the contract (run, job, project, tenant) answered 501: their only
adapter read VictoriaMetrics, removed in S0. The console drew six series (CPU, memory, disk,
network) and displayed "feature unavailable". `/actuator/prometheus` was served but nothing
scraped it (0 ServiceMonitor/VMPodScrape). No trace was produced.

## Decision

### 1. CPU and memory usage: sampled by graal-api, kept in the database

- **Source**: the `metrics.k8s.io/v1beta1` API (`PodMetrics`) of the execution cluster — metrics-server,
  embedded by k3s and standard on the platform's clusters. Prometheus is NOT a dependency:
  a portable installation does not necessarily have one, and the cAdvisor series would require joining the
  pod labels in PromQL.
- **Sampling**: `ResourceUsageSampler`, every 30 s, on the **leader replica** of run tracking
  (same PostgreSQL lock as `RunEventWatcher`), for the Kubernetes infrastructures of the platform
  tenant. A pod is attached through the labels graal-api already sets (`tenant_id`, `run_id`,
  `job_id`, `project_id`, `workspace_id`, `endpoint_id`); the pods of an attached workspace now
  carry `project_id`. One row per pod and per step in `s_system.resource_usage` (primary key
  on the rounded instant: replaying a step writes nothing), purged after 7 days.
- **Reading**: sum of pods at each sample, then average per step (`date_bin`), at most 500 points;
  `cpu` in cores, `memory` in MiB. The legacy disk and network series are no longer served: **400**
  that says so, never an empty curve. Window ≤ 31 days.
- **Permissions**: those of the object's route — run and job read by `JobManager`, project `/project/read`,
  workspace `/workspace/read` (or the project), endpoint `/endpoint/read` (or the project), tenant
  `/tenant/admin` (like the billing usages). Along the way, `GET /jobs/{id}/runs/{run}/metrics`
  on an absent job returned 200 without a body: now 404.
- **Contract (additive)**: `getMetricsForWorkspace` (`GET /workspaces/{workspaceId}/metrics`) and
  `getMetricsForEndpoint` (`GET /projects/{projectId}/endpoints/{endpointId}/metrics`), same shape as
  the others (`metric`, `from`, `to`, `Metric[]`).
- **Role**: `get, list` on `pods` of the `metrics.k8s.io` group, added to the k3d mirror and to the portable
  installation manifest. **Without it** (dev and prod as long as the infra Role lacks the rule), the
  sampling gets 403, says so once per infrastructure at WARN level, and the series stay empty.

### 2. graal-api Prometheus metrics (F9.7)

`/actuator/prometheus` (already public, without tenant data) is declared to the platform by a
**VMPodScrape** of the chart (`api.metrics.podScrape.enabled`, default `true`: the paved road carries
the VictoriaMetrics operator; `false` in `values-vanilla.example.yaml` and on k3d). Business
counters added: `graal_metrics_samples_total`, `graal_metrics_sampling_failures_total` (in addition to
`graal_audit_actions_total` and Micrometer's HTTP, JVM and R2DBC metrics). Prerequisite outside the chart:
the NetworkPolicy of the `graal` namespace must admit `victoriametrics` (extraIngress of the host platform).

### 3. OpenTelemetry traces (F9.8)

- `spring-boot-starter-opentelemetry` (Micrometer Tracing, OTel bridge, OTLP/HTTP; Apache-2.0).
  `spring.reactor.context-propagation: auto` so that the span follows the Reactor operators.
- **Export is only armed if a collector is configured** (`graal.otel.exporter.endpoint` ←
  `GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT`): `TelemetryEnvironmentPostProcessor` then sets the address
  (`/v1/traces` appended), otherwise `management.tracing.export.enabled=false`. Reason: Boot creates
  the exporter as soon as the address property EXISTS, an empty value included. Traces still
  exist (identifiers, W3C propagation); logs never leave over OTLP (standard output).
- **To the runs**: the main container of a run receives `OTEL_SERVICE_NAME=graal-run-<type>`,
  `OTEL_RESOURCE_ATTRIBUTES` (tenant, project, job, run — identifiers), `TRACEPARENT` of the span that
  launched the run, and either `OTEL_EXPORTER_OTLP_ENDPOINT` (`graal.otel.runs.endpoint`, the collector as
  a `graal-run` pod reaches it), or `OTEL_{TRACES,METRICS,LOGS}_EXPORTER=none`. A variable
  set by the user in `options.env` wins.

## Consequences

- The series are accurate to the step (30 s) but do not go back before deployment: no
  earlier history.
- One row per pod and per step: 1,000 active pods ≈ 2.9 M rows per day, purged at 7 days. Beyond that,
  a per-minute aggregate can be computed without changing the contract.
- **Infra actions** (not done here): the `metrics.k8s.io` rule in
  `platform/graal-runtime/templates/runtime-rbac.yaml`; the `victoriametrics` extraIngress for `graal`;
  an OTLP collector and the egress of `graal-run` to it if run traces are wanted.

## What would change our mind

- A customer who already has Prometheus and wants the disk/network series: a second PromQL adapter of the
  same port, chosen by configuration.
- A pod volume that makes the table costly: per-minute aggregate, or storage in the platform's
  TSDB.

## Update of 2026-10-19 — hourly rollup, 90 days (workstream P2, `obs/retention-usage`)

Finding: the 7-day purge of `s_system.resource_usage` lost all history (the metrics tab
of a run older than 7 days was empty) and the table, at the grain of pod and step, does not hold at scale
for a longer duration.

- **Rollup**: `s_system.resource_usage_hourly` (changelog `job-updates-1.20-resource-usage-hourly`), one
  row per (tenant, scope, hour), the scope being each of those the contract reads — run,
  workspace, endpoint, job, project, tenant. Rolling up the aggregates too is what keeps reading
  exact: a project's value is the average, over ITS samples, of the sum of its pods, which a count
  of samples per run does not allow recovering.
- **Quantities**: `samples` (samples where the scope has a pod); `*_sum` and `*_max` for CPU and
  memory. CPU: the sum is the additive quantity (millicores × step = core-seconds consumed) and
  gives the average (`sum / samples`) that reading already served; the peak tells of throttling. Memory:
  a level, not a flow — its sum over time only makes sense divided (average); the peak is what
  triggers an OOM. Reading serves the average, as before; the peaks are kept for future use.
- **Task**: `ResourceUsageRetention`, leader replica only, every 10 min: rolls up each closed
  hour (upsert, replayable without double counting, at most 24 per pass), purges the fine samples before
  `min(hour(now - 7 d), end of rollup)` then the rollup beyond 90 days, in batches of 10,000
  rows (20 at most per table and per pass). Replaces the sampler's purge. Settings:
  `graal.usage.retention.{fine,hourly,interval,batch-size}` (`fine` takes over `GRAAL_METRICS_RETENTION`).
- **Reading**: cut-off `least(hour(now - 7 d), end of rollup)`; before it, the rollup, after it, the
  fine samples, merged per step as a `samples`-weighted average. Additive contract: `Metric.resolution`
  = `hour` on a rollup point, absent otherwise (an all-fine series is written byte for byte).
- **Out of scope**: `s_billing.usage` (the billable usage of `EventManager`, one row per run and instance
  type) was never purged at 7 days and is not touched; nor is invoice computation.
