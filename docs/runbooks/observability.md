# Runbook — graal alerts

**Date**: 2026-10-19 · **Status**: diagnostic records, **not replayed on a real incident** ·
**Source of the rules**: [`deploy/graal/observability/rules.yaml`](../../deploy/graal/observability/rules.yaml)

One section per alert: what it means, what to look at, what to do. The `runbook_url` of
each rule points to the anchor of its section; `deploy/check-rules.py` refuses a rule whose anchor
does not exist here. **Adding an alert = adding its section**, under the same heading as its name.

| Alert | Severity | Group | Series |
|---|---|---|---|
| [GraalApiHighErrorRate](#graalapihigherrorrate) | warning | `graal-api` | `http_server_requests_seconds_count` |
| [GraalApiSlowP95](#graalapislowp95) | warning | `graal-api` | `http_server_requests_seconds_bucket` (*) |
| [GraalR2dbcPoolPending](#graalr2dbcpoolpending) | warning | `graal-api` | `r2dbc_pool_pending_connections` |
| [GraalAuditActionsLost](#graalauditactionslost) | **critical** | `graal-api` | `graal_audit_actions_total` |
| [GraalNoLeader](#graalnoleader) | **critical** | `graal-runs` | `graal_cluster_leader` (*) |
| [GraalRunWatcherNoWatch](#graalrunwatchernowatch) | warning | `graal-runs` | `graal_run_watcher_watches` (*) |
| [GraalRunsFailureRateHigh](#graalrunsfailureratehigh) | warning | `graal-runs` | `graal_runs_finished_total` (*) |
| [GraalKubernetesApi5xx](#graalkubernetesapi5xx) | warning | `graal-runs` | `graal_k8s_api_requests_total` (*) |
| [GraalUsageSamplingFailing](#graalusagesamplingfailing) | warning | `graal-runs` | `graal_metrics_sampl*` |
| [GraalNotificationDeliveryFailing](#graalnotificationdeliveryfailing) | warning | `graal-runs` | `graal_notifications_deliveries_total` (*) |

(*) Series **announced**, not yet emitted as of 2026-10-19 (metrics catalog in progress). As long as
it does not exist, the expression is empty and the alert is **silent**: no false alert, but
no protection either. `deploy/check-rules.py` keeps the list (existing / announced).

`critical` = someone acts **now**, outside working hours included; `warning` = **this week**
(the operator's alert quality rule). An alert that rings permanently is a
defect: fix the cause, or set a **silence with expiry** that cites the ticket.

## Where the signals are

| Signal | Reference installation | Local |
|---|---|---|
| Metrics, dashboards | Platform Grafana, folder **graal**: "graal — platform", "graal — runs" | `docker compose -f dev/compose.yaml --profile observability up -d lgtm` (INSTALL.md "Observability") |
| Logs | Loki: `{namespace="graal", container="api"}` (stdout, collected by Alloy) | `docker logs` / the process console |
| Pod state | `kubectl --context <dev\|prod> -n graal get pods -o wide` | — |
| Events | `kubectl --context <ctx> -n graal get events --sort-by=.lastTimestamp \| tail -30` | — |

graal's alerts are only **evaluated at the operator's once their groups are copied**
into the operator's configuration (a single VMRule per vmalert scope). The chart renders them
itself only outside the operator's platform (`monitoring.rules.enabled: true`).

## GraalApiHighErrorRate

**What it means.** More than 5% of graal-api's responses are 5xx for 10 min, with
at least 3 requests/min. **501s** are excluded: `feature_disabled` is the intended response of a
function that is switched off (REST contract), not an outage.

**What to look at.**
1. "graal — platform" dashboard, panel **5xx errors by route**: one route or all of them?
   A single route = an application defect; all = a dependency (database, Keycloak, S3).
2. Status: `500` = unhandled exception; `503` = `DATABASE_BUSY` (lock or pool, see
   [GraalR2dbcPoolPending](#graalr2dbcpoolpending)); `504` = `DATABASE_TIMEOUT`.
3. Loki: `{namespace="graal", container="api"} |= "ERROR"` over the alert window — the
   line's `traceId` links the error to the request.
4. A recent deployment? `kubectl --context <ctx> -n graal rollout history deploy/graal-api`.

**What to do.** A faulty deployment: go back to the previous image **through git** (digest
values) then ArgoCD sync — in prod, Vincent does the sync. A dependency: deal with the
dependency (PostgreSQL, Keycloak, RGW), the alert clears on its own.

## GraalApiSlowP95

**What it means.** graal-api's p95 exceeds 2 s for 15 min, **excluding** routes that are long
by construction: `…/logs` (`X-Cursor` long polling), `/push` (WebSocket), `/agent-activity/stream`
(SSE). Requires the `http_server_requests_seconds_bucket` histogram (Boot percentiles-histogram):
without it, the alert is silent.

**What to look at.**
1. "graal — platform", **p95 by route (top 10)**: one slow route or a general
   slowdown? Without a histogram, the **Mean latency by route** panel remains available.
2. General slowness: **R2DBC pool** (connection wait), **Process CPU**, **GC pauses**,
   and the pod's CPU throttling in the platform's Kubernetes dashboard.
3. One route: the SQL query or external call it makes (Keycloak, Kubernetes API, S3) —
   OpenTelemetry traces if a collector is configured (`api.otel.endpoint`).

**What to do.** A new route that is long by nature (stream, long polling): add it to
the exclusion of the rule **and** of the panels, in the same PR. Otherwise, deal with the cause found;
the container's CPU limit (`api.resources`) is raised within the namespace quota
(`deploy/check-quota.py`).

## GraalR2dbcPoolPending

**What it means.** On a replica, requests have been **waiting** for a PostgreSQL connection
for 5 min. Beyond `spring.r2dbc.pool.max-acquire-time`, they return 503
`DATABASE_BUSY`.

**What to look at.**
1. "graal — platform", **R2DBC pool**: acquired = ceiling? The connections are held by
   slow queries, or by a lock.
2. Database side (pod `graal-postgres-cluster-0`): `select pid, state, wait_event_type, now()-query_start, left(query,80) from pg_stat_activity where datname='graal' order by 4 desc;`
   — a migration, a `VACUUM FULL`, a transaction left open?
3. `statement_timeout` (30 s) and `lock_timeout` (5 s) bound a query: a lasting wait
   means **many** queries, not a single one.

**What to do.** Terminate the blocking session if it is identified (`pg_terminate_backend`)
after noting down its query; otherwise increase the pool (`spring.r2dbc.pool.max-size`) only if
PostgreSQL has headroom (`max_connections`, all replicas included).

## GraalAuditActionsLost

**What it means.** At least one action was **not** written to the audit log within 15 min
(`graal_audit_actions_total{outcome="lost"}`). The action took place; its trace is missing. This is a
traceability requirement, hence `critical`.

**What to look at.**
1. Loki: `{namespace="graal", container="api"} |~ "(?i)audit"` around the time — the write
   exception says why (database unavailable, constraint, queue full).
2. "graal — platform", **Audit log**: isolated or continuous losses? Correlated with a
   database unavailability (**R2DBC pool**)?

**What to do.** Fix the cause (most often the database). Then **record the loss
window** (start, end, number of lines lost read from the counter) in the incident ticket: the
audit log cannot reconstruct it.

## GraalNoLeader

**What it means.** For a coordination lock (`graal_cluster_leader{name}`), **no**
graal-api replica has been leader for 5 min. The election relies on a PostgreSQL session advisory
lock (`PostgresLeaderElection`): without a leader, nothing follows runs, triggers
scheduled workflows or samples usage any more.

**What to look at.**
1. Are the replicas running? `kubectl --context <ctx> -n graal get pods -l app=graal-api`.
2. Loki: `{namespace="graal", container="api"} |~ "(?i)leader"` — loss of the dedicated JDBC
   connection, `pg_try_advisory_lock` failing.
3. Does the database answer? (pod `graal-postgres-cluster-0`, `patronictl list`).

**What to do.** Database unavailable: restore it, the election resumes on its own at the next round (5 s).
Database healthy but no leader: restart **one** replica (`kubectl rollout restart` in dev;
in prod, by Vincent) and capture the error from the logs first.

## GraalRunWatcherNoWatch

**What it means.** A leader is elected, but it has had **no** watch open on the
Kubernetes infrastructures for 10 min: launched runs no longer change state (they stay
"running"), with no visible error.

**What to look at.**
1. Is a Kubernetes infrastructure declared? On a fresh installation without
   infrastructure, 0 watches is **normal**: set a silence with expiry.
2. "graal — platform", **Calls to the Kubernetes API**: 401/403 (`graal-api` permission on
   `graal-run`, `deploy/install/graal-run-rbac.yaml`) or 5xx ([GraalKubernetesApi5xx](#graalkubernetesapi5xx)).
3. Loki: `{namespace="graal", container="api"} |~ "(?i)watch"` on the leader pod.

**What to do.** Missing permissions: reapply the `graal-run` RBAC (an administrator action,
INSTALL.md §3). Otherwise, restart the leader replica: the next one re-reads the infrastructures at
handover.

## GraalRunsFailureRateHigh

**What it means.** More than 50% of the runs finished over the last hour failed, over
more than 10 runs/h. An isolated failure is the user's business; a **massive** failure is
almost always the platform (image, quota, storage, permissions).

**What to look at.**
1. "graal — runs", **Failures by type**: one type (spark, python…) or all?
2. One type: has its runtime image (`api.runtimeImages`) just changed? The pods of
   `graal-run`: `kubectl --context <ctx> -n graal-run get pods --field-selector=status.phase=Failed`.
3. All: `graal-run` quota (`kubectl -n graal-run describe resourcequota`), S3 storage,
   `FailedCreate` / `ImagePullBackOff` events.

**What to do.** Revert the faulty runtime image (through git); raise a quota through the PR
in the host platform; warn the affected users if their runs must be rerun.

## GraalKubernetesApi5xx

**What it means.** More than 5% of graal-api's calls to the Kubernetes API return 5xx
for 10 min. Run launch, watches and usage sampling depend on it.

**What to look at.**
1. "graal — platform", **Calls to the Kubernetes API**: which verb?
2. The Kubernetes API itself (platform dashboards, Platform folder): a control plane
   incident affects all tenants — then it is not for graal to act.
3. `metrics.k8s.io` (`get` verb on pod metrics): an absent metrics-server returns 503.

**What to do.** Platform incident: follow the platform incident, nothing to do on the graal side.
metrics-server alone: see [GraalUsageSamplingFailing](#graalusagesamplingfailing).

## GraalUsageSamplingFailing

**What it means.** The CPU/memory usage sampling of the `graal-run` pods
(`metrics.k8s.io`, every 30 s by default) has been failing **without a single success** for 15 min.
The Usage tab and usage-based billing no longer have data for this period.

**What to look at.**
1. `kubectl --context <ctx> top pods -n graal-run`: does metrics-server answer?
2. Loki: `{namespace="graal", container="api"} |~ "(?i)sampl"` — 403 (`get` permission on
   `pods.metrics.k8s.io` in `graal-run`) or 503 (metrics-server).

**What to do.** Restore metrics-server (platform) or the missing permission (`graal-run` RBAC).
The period without sampling cannot be recovered: record it if it affects a billing.
To deliberately switch off sampling: `api.metrics.sampling.enabled: "false"`.

## GraalNotificationDeliveryFailing

**What it means.** Notifications of a channel (`channel`: email, webhook…) have been failing
continuously for 15 min. Users are no longer told that their runs have finished.

**What to look at.**
1. "graal — runs", **Sends by channel and outcome**: one channel or all?
2. Email: the SMTP relay (SendGrid at the operator's) — Loki
   `{namespace="graal", container="api"} |~ "(?i)mail|smtp"`; egress to the relay is an
   `fqdnEgress` rule of the host platform.
3. Webhook: does the recipient's URL answer? A single tenant's dead webhook is not
   a platform outage.

**What to do.** SMTP relay: check the key (Infisical) and the egress. A tenant's webhook:
warn the tenant, and set a silence with expiry on this channel if the failure is theirs.
