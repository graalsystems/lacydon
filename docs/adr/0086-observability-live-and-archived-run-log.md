# ADR 0086 — Observability: live run log through server-side polling, archive in the tenant's S3, actuator on a management port, ECS logs whose reference is the traceId, and no imposed monitoring component

**Date**: 2026-10-19 · **Status**: proposed ("observability" workstream; **none of the PRs that
implement it is merged** at this date) · **Scope**: `backend/app` (`RunLogReader`,
`RunLogStream`, `RunLogArchiver`, `RunEventWatcher`, `JobManager`, `app/telemetry`, actuator),
`backend/protocol` (three additive operations or optional fields), `deploy/graal` (management port,
scrapes, optional rules and dashboards, log format), `dev/` (compose profile
`observability`), `web/apps/console` (live log, error reference), `web/apps/mcp`
(`get_run_logs`, tool call telemetry), `lowcode/` (JSON logs) · **Amends**:
[ADR 0053](0053-usage-metrics-and-opentelemetry-traces.md) §2 (`/actuator/prometheus` is no longer
served on the API port) and §3 (effective W3C propagation without a collector, limited to internal
calls) · **Leaves intact**: [ADR 0081](0081-mcp-catalog-113-tools.md) (no MCP tool
added) · **Functions**: F9.7, F9.8, F9.13, F3.10, F3.13, F4.1 of the
gap register

## Context

Measured on 2026-10-19 on `main` @ `14165b9d`, and in the bodies of the workstream's PRs:

- **A run's log**: the console re-read the **entire** log every 5 s, and endlessly for a
  successful run (`isTerminal` compared `complete` to the mocks' `succeeded`). On a pod labeled
  `pod_type`, only `<key>-driver` was read: distributed Spark, Flink and YARN containers returned an
  **empty** log **without saying so**; init containers were never read; `tailingLines(10000)`
  lost the middle; the cursor, a common timestamp compared with strict `isAfter`, lost lines
  with the same timestamp. Python buffered stdout on a pipe: the log arrived in bursts.
- **The log disappeared with the pods**: `ttlSecondsAfterFinished: 3600` (`job.yaml.ftl`),
  immediate deletion on cancellation (`cleanForRun`) and of Spark/Flink members at the end.
- **Metrics**: `/actuator/prometheus` was `permitAll` **on the API port**; with
  `console.enabled: false`, `/` is routed to graal-api, so the metrics were public. Only two
  business counters (`graal_audit_actions_total`, `graal_metrics_samples_*`), a single scrape
  (the API), no alert rule, no dashboard.
- **graal-api logs**: plain text without context (neither tenant nor route); a 500 returned a generic
  body without a reference; the **caller's** `X-Request-ID` header was taken as is by the
  audit. The MCP server returned `String(error)` to the client on a 500 and logged no tool
  call.
- **Traces**: without a configured collector, Boot 4.1 sets a neutral `TextMapPropagator`: **no
  `traceparent` left graal-api**, contrary to what ADR 0053 §3 stated (measured on
  the real context, branch `obs/traces`).
- **Installation constraint**: graal installs without cluster-admin, on k3d, kind, k3s, OpenShift or
  air-gapped (F9.2, F9.4, F9.5). No monitoring component (Loki, Prometheus, Grafana, collector)
  can therefore become a dependency.

## Decision

### 1. Live run log: SSE, server-side polling (PR #151, #152)

- **Reading** (`RunLogReader`, #151): **all** the run's pods, **all** containers, init included;
  source `<pod>` for the main container, `<pod>/<container>` otherwise. A stuck container
  (`ImagePullBackOff`…), an unscheduled pod or an unreadable log say so with a `[graal]` line
  (warn), only once. Read bounded to 4 MiB per container **since** the cursor; a source already
  read is re-read from its end (`tailLines(2000)` + `sinceTime`). Level guessed (error / warn / info).
- **Cursor v2**: opaque, **per source** (timestamp + rank). The old cursor is still read; an unreadable
  cursor returns **400 `INVALID_LOG_CURSOR`** instead of a 500.
- **Stream** (`streamLogs`, `GET /jobs/{jobId}/runs/{runId}/logs/stream`, additive, #152): events
  `log` (a batch, `id` = cursor), `status`, `end` (run finished and log read to the end);
  `keep-alive` comments every 20 s; `X-Accel-Buffering: no`.
- **Server-side polling** (`RunLogStream`): the server re-reads **with the cursor** and only pushes what
  is new — every **1 s** when the log is moving, **3 s** when quiet. A read error keeps the
  cursor and retries; a deleted run returns `end`.
- **Why not Kubernetes' `follow=true`**: the fabric8 client is **shared** and capped at
  **32 in-flight requests** per apiserver; one long connection per followed container would block the
  launch of runs. Polling opens no long connection, has nothing to manage when pods
  appear or restart, and keeps **no server-side state**: the client resumes exactly
  where it was through **`Last-Event-ID`**, on any replica.
- **Caps**, checked **before the first byte**, per replica: **5** streams per user, **50**
  per tenant, **200** in total → **429 `LOG_STREAM_LIMIT`** + `Retry-After`. Lifetime
  **30 min**, then closed without `end`: the client reconnects.
- **Console** (#153): appended lines only, resumed through `Last-Event-ID`; stream refused
  (400/403/404/501), saturated (429) or unstable (3 failures) → re-read by cursor every 5 s, then
  one last time on reaching a terminal state; 100,000 lines at most on screen, and the screen says so; filter by
  source. Immediate fixes (#146): `isTerminal` through `asRunStatus`; `PYTHONUNBUFFERED=1` in the
  main container (a value set by the user wins).

### 2. Log archive in the tenant's S3 (branch `obs/logs-archive`, PR to come)

- `RunLogArchiver` reads the log to the end (500,000 lines at most) and writes it as **NDJSON gzip**
  (`at`, `source`, `level`, `message`) into the tenant's **`projects`** bucket, key
  **`<projectId>/runs/<runId>/logs.ndjson.gz`**, with the S3 credentials graal-api already holds.
- **When**: by `RunEventWatcher` at the end of the Job, **after** the terminal event and **before**
  deleting the Flink companions and Spark members (90 s at most); by `JobManager` on
  **cancellation**, before `cleanForRun` (**10 s** at most, then the cleanup proceeds). **Best effort**:
  storage absent or unreachable, unreadable log → logged, never propagated; the cleanup proceeds whatever
  happens. The archive is **erased with the run**.
- **Reading**: `GET …/logs` of a finished run reads **the archive first** (same cursor rules,
  10,000 lines per page), otherwise Kubernetes.
- **Download**: `downloadLogs`, `GET …/logs/download` (additive), `text/plain` as an attachment —
  the **whole** log, built by the server.
- **No new dependency**: neither Loki nor a collector. A Loki adapter remains possible later
  behind the existing port `RemoteLoggingManagerAdapter` (today `LocalRemoteLoggingManagerAdapter`),
  chosen by configuration, without changing the contract.

### 3. MCP: `get_run_logs` follows a run, without a new tool (PR #154, #138, #141)

- `get_run_logs` gets **`wait_seconds`** (0–50): the tool reads the SSE stream (`Last-Event-ID` =
  `cursor`) until `end`, the deadline, or 2 s of quiet after the first lines; it returns `ended`,
  the final `status` and `waited_ms`. Stream unavailable (429, 501, old server) → a simple read
  (`streamed: false`). `cursor` bounded to 4096 characters (cursor v2 exceeds 64). **Number of tools
  unchanged: ADR 0081 remains accurate.**
- A 500 of the HTTP transport returns a fixed body with an 8-hex `ref`; the detail only goes to
  stderr (#138).
- One JSON line per tool call on stderr (`tool`, `readOnly`, `durationMs`, `outcome`, `tenant`,
  `traceId` — **never** the arguments or the result), `graal_mcp_tool_calls_total` and
  `graal_mcp_tool_duration_seconds` on a separate listener (`GRAAL_MCP_METRICS_PORT`, 9464 in the
  chart, absent from the Service), W3C `traceparent` per tool call, sampled at 10% by default (#141).

### 4. The actuator on a management port (PR #158)

`management.server.port` ← `GRAAL_MANAGEMENT_PORT`: **8081** in the image and the chart, empty (same port
as the API) in the local loop. Probes and VMPodScrape target the `management` port; VirtualServer and
Ingress stay on `http`: **nothing from management is routed outside**. On the API port,
`/actuator/{prometheus,health,info}` returns 401. Readiness = `readinessState` + `r2dbc`; liveness looks
at no dependency. `/actuator/info` carries the version and the abbreviated commit (never the message).
This **amends ADR 0053 §2**, which served `/actuator/prometheus`, "already public", on the API port.

### 5. Structured logs; a single reference per request, the traceId (PR #155, #142)

- `GRAAL_LOG_FORMAT` = `plain` (application default) | `ecs` | `logstash` | `gelf`; **`ecs` by
  default in the chart**. MDC `tenant_id`, `principal_type`, `principal_id` (identifier, **never** name or
  email), `project_id`, `route` (contract template).
- Response header **`X-Request-Id` = traceId**, also set on 401/403; same value in the
  Netty access log, in the audit's `request_id`, and in the optional additive field
  `Error.traceId` (500, 503, 504). A caller's `X-Request-ID` header **is no longer taken over**.
- The low-code engine writes JSON (`LOG_FORMAT=json` in the chart) with the `trace_id` read from
  `traceparent`.
- The console displays "Reference: xxxxxxxx" on a 5xx (except 501) and an error boundary at the
  root; **no external telemetry** (no Sentry).

### 6. Low-cardinality metrics catalog (branch `obs/metriques`, without a PR at this date)

A single catalog (`GraalMeter`) fixes name, type and tag **keys**; a caller cannot add any.
**No key names a tenant, a project, a job, a run or a user.** Series:
`graal.runs.launched|finished|duration|queue`, `graal.k8s.api.requests{verb,code_class}`,
`graal.cluster.leader`, `graal.run.watcher.*`, `graal.workflow.*`, `graal.notifications.deliveries`,
`graal.llm.requests|tokens`, `graal.agent.decisions`. The expected rendering lives in
`deploy/graal/observability/metrics.txt`, compared by a test with `/actuator/prometheus`. HTTP latency through
**8 fixed SLO thresholds**, no percentile histogram.

### 7. Alert rules and dashboards: optional, in the chart (PR #143)

- Low-code and MCP scrapes (`VMPodScrape`, true by default like the API, false in portable mode and on k3d).
- 10 rules (groups `graal-api`, `graal-runs`) in `deploy/graal/observability/rules.yaml`, each
  with its `runbook_url` (`docs/runbooks/observability.md`); rendered as `VMRule` or `PrometheusRule`
  **only** if `monitoring.rules.enabled` (false by default, **and verified false** in dev and prod, where
  the groups are copied into the operator's infrastructure). `PodMonitor` behind `monitoring.podMonitor.enabled`.
- Two dashboards ("graal — platform", "graal — runs") as `grafana_dashboard` ConfigMaps,
  behind `dashboards.enabled` (true in dev and prod only).

### 8. `observability` compose profile: a dev tool, never shipped (PR #145)

Service `lgtm` (`grafana/otel-lgtm:0.35.0`, pinned by digest) under `profiles: [observability]`:
absent from an ordinary `docker compose up`; it mounts **the same** dashboards as the chart;
k3d equivalent (`dev/k3d/observability/up.sh`). The image is under Apache-2.0 but **embeds Grafana,
Loki and Tempo under AGPL-3.0**: it is an **optional workstation tool**, accepted in `dev/` only,
**never shipped** (neither in `deploy/`, nor in a graal image, nor in the offline package).

### 9. Trace propagation limited to internal calls (branch `obs/traces`, without a PR at this date)

W3C set explicitly when export is off (fix of §3 of ADR 0053). `traceparent` is
propagated **only** to internal services: low-code engine, MLflow, workspace kernels, endpoint
servers — **never** to Stripe, Teams, an LLM provider, an image registry, Keycloak or a
public address. Business spans (`graal.trace.run.launch`, `…run.event`, `…k8s.run.submit`,
`…workflow.tick`, `…notification.send`, `…llm.request`): high-cardinality identifiers on the span
only. `OTEL_*` in **all** run pod templates (and no longer only `job.yaml.ftl`).
Default sampling **10%**, parent-based.

## Alternatives rejected

| Option | Why not |
|---|---|
| **Mandatory Loki** (run logs read from Loki, archive included) | One more dependency for a portable, air-gapped or OpenShift installation, which does not necessarily have it; the tenant's object storage already exists for every tenant. Loki remains possible behind `RemoteLoggingManagerAdapter` |
| **Kubernetes `follow=true`, one connection per container** | Cap of 32 in-flight requests of the shared fabric8 client: a few followed streams block the launch of runs. Pods appearing or restarting to manage; server-side state, hence no exact resume on another replica |
| **Full polling** (status quo: each browser re-reads the whole log every 5 s) | Cost proportional to the log size and the number of tabs; it is what kept re-reading successful runs endlessly |

## Consequences

- **Three additive changes to the contract**: `streamLogs`, `downloadLogs`, `Error.traceId`; a new error
  code (`INVALID_LOG_CURSOR`, 400) where an unreadable cursor returned 500, and `LOG_STREAM_LIMIT`
  (429).
- **`kubectl logs` of graal-api and of the low-code engine becomes JSON** as soon as the chart is synced
  (`api.logging.format: plain` to go back to text).
- **Infra actions** (in the operator's infrastructure, separate PRs, **Vincent's action**): open the `victoriametrics`
  `extraIngress` of `graal` to **8081**, **8000** and **9464** (dev and prod), adding 8081 before
  the sync then removing 8080; copy the `graal-api` and `graal-runs` groups into the single VMRule of
  `platform/monitoring` (two VMRules in the same scope make the operator loop).
- A run of a tenant **without project S3 storage** has no archive: its log disappears with
  its pods, as before.
- `RunEventWatcher` blocks up to 90 s on the archive of a finishing run, before the cleanup.

## What is NOT verified (2026-10-19)

- **No real run on k3d or on dev** for any of these PRs: latency of one line per second, the
  SSE stream holding up through dev's ingress, distributed Spark / Flink / nonexistent image, archive written
  then read back, absence of the egress ERROR line, ECS logs in dev's Loki.
- The scrape of ports 8081, 8000 and 9464 under the tenant's NetworkPolicy.
- The series announced by the rules and dashboards (`graal_runs_*`, `graal_k8s_*`…) as long as
  `obs/metriques` is not merged: these alerts stay **silent** (no `absent()`).
- graal-api's real traces in a collector; the trace of a run continued by the
  user's code.
- `obs/metriques`, `obs/traces` and `obs/logs-archive` have no open PR at this date.

## What would change our mind

- A customer who already runs Loki and wants to read run logs there: a Loki adapter of the
  `RemoteLoggingManagerAdapter` port, chosen by configuration.
- A log throughput such that the 1 s polling costs the apiserver more than a followed connection: a
  `follow=true` follow on a **dedicated client** (outside the shared client), capped.
- A volume that makes a single NDJSON gzip file per run costly to re-read page by page: a
  split by source or by slice.
