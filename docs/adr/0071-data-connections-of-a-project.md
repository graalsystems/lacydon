# ADR 0071 — Data connections belong to a project; graal-api tests and inspects them, runs open only what they declare

**Date**: 2026-10-10 · **Status**: proposed (lot L07) · **Scope**: `backend/app`
(`/projects/{projectId}/connections`, `DataConnectionManager`, `system.sql` and
`system.connection` probes, `LowCodeSecrets`), console, MCP

## Context

The website advertises connectors (databases, files and S3, SFTP, REST API, HDFS) and schema
detection with a preview "when a connection is created" (F1.8). graal had no "connection" object:
a low-code DAG copied host, database and `${secret:<id>}` by hand, and nothing made it possible to check
a source before writing a pipeline.

## Decision

1. **One `DataConnection` resource per project** (`s_system.data_connection`), types `postgresql`,
   `mysql`, `mariadb`, `sqlserver`, `oracle`, `s3` (a graal bucket), `sftp`, `http`, `hdfs`. Permissions:
   read = `/project/read`; write, **test and inspect** = `/project/edit` (testing opens the secret and
   reads data). No new role.
2. **No secret value in a connection**: `secret_id` refers to a platform secret that must be
   readable by the caller (`/secret/read`) and carry `graal.systems/project` = the project and
   `lowcode-host` = the connection's `host:port` — the same binding as low-code secrets (57b6b1a7):
   the password never goes to any destination other than its author's.
3. **Test and inspection from graal-api**, read-only, bounded (timeouts, 100 rows, 32 MiB per
   file, 64 KiB per cell), through the destination policy (ADR 0070). SFTP: the host key is
   **pinned before any authentication**; without a fingerprint, the test returns the observed one without
   sending the secret. REST API: no redirect followed. WebHDFS: the redirect to the datanode is followed
   by hand, its host checked. File preview: csv, tsv, json, jsonl, parquet (without a Hadoop file
   system), sas7bdat (parso).
4. **Runs open only what the project declares**: destinations with a secret are opened by the
   secret (existing); a DAG's destinations **without a secret** (HDFS namenode over WebHDFS and RPC, public
   API) are only opened in the run's NetworkPolicy if a connection of the project declares them —
   otherwise 400 `LOWCODE_SECRET`, which names the destination.
5. The DAG **does not reference** the connection: the console copies its fields (the engine stays
   stateless, ADR 0009, and a definition frozen at launch does not depend on a modifiable object).

## Consequences

- Contract: 4 paths, 7 operations, 4 schemas (additive). "Connections" screen, MCP tools.
- Testing from graal-api requires egress from graal-api to the source: on dev and prod, egress of the
  `graal` namespace is a platform decision (debt 47) — to be opened case by case through an infra PR.

## What would change our mind

A source reachable from `graal-run` and not from `graal`: inspection would go through an ephemeral run
(like the per-step preview, ADR 0072), at the cost of a pod's latency.

## Addendum 2026-11-04: testing an `http` connection goes through an ephemeral run

**Finding** (measured on 2026-11-04 on dev and prod): the "Test" button of an `http` connection returns "API
unreachable" for any public destination. The tenant baseline opens only a fixed FQDN list to the `graal-api`
pod (Microsoft Entra, Stripe, Azure, SendGrid, RGW) and there is no outbound proxy; runs, on the other hand,
go out through a per-run FQDN CiliumNetworkPolicy (Kyverno policy `graal-run-cilium-egress` in Enforce). This
is the case foreseen by "What would change our mind".

**Decision** (validated): with `graal.connections.test-in-run.enabled` (`GRAAL_CONNECTIONS_TEST_IN_RUN_ENABLED`, chart
`api.connectionTestInRun.enabled`, true on dev and prod, false by default), `POST
/projects/{projectId}/connections/{connectionId}/test` of an `http` connection:

1. first runs, in graal-api, the same destination guard as the direct probe (`ConnectionProbeAdapter#checkDestination`,
   `graal.connections.allowed-cidrs`), then opens the secret under the same rules (§2);
2. launches a run through the ordinary path (`ConnectionTestRunManager` → `JobManager.createRunForJob`: `/infrastructure/read`,
   `/run/create`, run quotas) of a `system` job per project (`graal-connection-test`, hidden from lists, created once
   through `createJob`), on the model of the preview run (ADR 0072). At launch, the job is REPLACED in memory by its
   canonical form (`ConnectionTestRuns.canonicalJob`): nothing from the stored job enters the run (no image, code, variable,
   secret, identity or notification); the only connection cited (`options.connections`) is the connection under test.
   The marker of this launch travels through the Reactor context: a `POST /jobs/{id}/runs` on this job returns 400 `JOB_INVALID`;
3. the run opens the connection's sole destination (exact FQDN CNP + DNS, or namespace rule, or pinned address,
   `RunConnections`); the secret goes into the run's Secret (`GRAAL_PROBE_SECRET`, `secretKeyRef`, `ownerReference` to
   the Job, rule 9 of `backend/CLAUDE.md`), never to an untrusted infrastructure;
4. the `run.sh` is the platform's (`connection-probe.run.sh.ftl`): it writes `graal_probe_http.py` (standard
   library of the python runtime image, NO new image) which does ONE `GET` without redirect (10 s to
   connect, 30 s in total), without reading the body, and prints one line `GRAAL_PROBE {ok,status,server,latency_ms,error}`;
5. `RunArtifacts` reads the line back, `EventManager` stores it CLEANED (`ConnectionTestRuns.sanitize`) in the run's
   metadata, when writing the terminal status (keys frozen against the run's `PATCH`); graal-api re-reads the run from
   the database (every second) for at most `graal.connections.test-in-run.timeout` (PT45S), then returns the contract's
   synchronous `ConnectionTestResult` (unchanged) with a FIXED message recomputed from the status (`HTTP 200`,
   `HTTP 401: authentication refused`…). Timeout exceeded: `ok=false`, fixed message; the run ends on its own
   (120 s deadline).

Run infrastructure: `graal.connections.test-in-run.infrastructure-id`, otherwise the tenant's first trusted
Kubernetes infrastructure (global ones first) that accepts the instance type (`…instance-type`, `Standard_General_G0_v1`: 1 vCPU);
none: 501 `feature_disabled` `connection-test/infrastructure`.

**Consequences**: graal-api keeps zero generic Internet egress; a test costs one pod (startup included in the
45 s) and shows up in the project's consumption; inspection (`…/inspect`) of an `http` connection remains a call
from graal-api (outside this lot); an `http` connection that `RunConnections` does not open (other than `https` on 443,
IP literal, wildcard) is refused with 400 `RUN_CONNECTION_INVALID` instead of being tested; without Cilium, 501
`run-egress/fqdn`. A project's first test creates the test's `system` job: it counts against the job quota, is
recorded in the activity feed and the search index (like a runtime's build job, ADR 0097). Test runs stay
attached to this job (no purge of their own). The supported authentication types are those of the contract: `none`,
`bearer`, `basic`, `header`.

## Addendum 2026-12-27: a wide exception does not open the cluster

**Finding**: `graal.connections.allowed-cidrs` is often a whole private network (`10.0.0.0/8`), and the pods and services of
the cluster are inside it: opening the databases of the company opened them too. Only the KDC of a declared realm was
refused there (ADR 0114). The IPv6 ranges of k3s look public, so nothing refused them.

**Decision**: graal-api refuses the pod and service ranges of the cluster (`graal.kerberos.cluster-cidrs`, by default those
of k3s and RKE2) to every connection it opens itself. An exception opens them only when it is written inside them: it is then
a choice. `none` removes the rule (test bench).

**Consequences**: an installation that reached a database of its own cluster through a wider range adds that range, or the
address, to `allowed-cidrs`; graal-api names at startup the exceptions wider than the cluster. A cluster with other ranges
says which they are (chart `api.kerberos.clusterCidrs`): graal-api cannot read them. The KDC of a declared realm stays
refused there whatever the exceptions.
