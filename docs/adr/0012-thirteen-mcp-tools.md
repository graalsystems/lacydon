# 0012 — The MCP server exposes thirteen tools, and none deletes

- **Status**: accepted — **points 1 and 2 replaced** by [ADR 0022](0022-extended-mcp-catalog.md) (50 tools, 4 destructive ones as an option)
- **Date**: 2026-09-25
- **Scope**: `web/apps/mcp/`
- **Amended by** [0026](0026-removal-of-the-search-tool.md) (2026-09-29): **12 tools** — `search` removed, 8 read, 4 write

## Context

graal's positioning is "sovereign data & AI platform, **drivable by your AI agents**".
The relaunch plan makes it an obligation (P9: "mandatory, not optional") and act 7 of the
demo stages it: an agent creates a job, launches it, schedules it, in front of an audience.

The plan announces **"12 tools"** and then lists **13**:

- read (9): `list_projects`, `search`, `list_jobs`, `get_job`, `get_run`, `get_run_logs`,
  `list_catalog`, `list_bucket_files`, `get_costs`;
- write (4): `upload_code`, `create_job`, `run_job`, `schedule_job`.

The discrepancy blocks two workstreams: the site refuses to announce a total, and the demo scenario lists
the subject in its prerequisites ("decide before J7 and only quote the figure if it is right").
It is also decision no. 3 of the v1 scope.

Method constraint: **`graal-api` has never started** and will not start before S2/S3.
The only verifiable foundation is the contract `backend/protocol/src/main/resources/merged.yaml`
(198 paths, 342 operations).

## Decision

### 1. The figure is **13**

It is the "12" announcement that is wrong, not the list. The 13 tools are delivered, and each one rests
on a **real** operation of the contract, verified:

| # | Tool | Operation(s) | v1 scope entry |
|---|---|---|---|
| 1 | `list_projects` | `GET /projects` (`findProjects`) | Projects — keep |
| 2 | `search` | `GET /search` (`search`) | Search (moves to Postgres) |
| 3 | `list_jobs` | `GET /projects/{projectId}/jobs` (`findJobsByProjectId`) · `GET /jobs` (`findJobs`) | Jobs — keep |
| 4 | `get_job` | `GET /jobs/{jobId}` (`findJobByJobId`) | Jobs — keep |
| 5 | `get_run` | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `GET /jobs/{jobId}/runs` (`findRunsByJobId`) | Runs — keep |
| 6 | `get_run_logs` | `GET /jobs/{jobId}/runs/{runId}/logs` (`getLogs`) | Logs — keep |
| 7 | `list_catalog` | `findLayers` · `findDatabases` · `findTables1` · `findFields` | Catalog — keep |
| 8 | `list_bucket_files` | `findBuckets` · `getDataFiles` | Buckets — keep |
| 9 | `get_costs` | `GET /costs` (`getCosts`) | Usage and costs — keep |
| 10 | `upload_code` | `POST /libraries` (`uploadLibrary`) | Libraries — keep |
| 11 | `create_job` | `POST /projects/{projectId}/jobs` (`createJobForProject`) | Jobs — keep |
| 12 | `run_job` | `POST /jobs/{jobId}/runs` (`createRunForJob`) | Runs — keep |
| 13 | `schedule_job` | `GET /jobs/{jobId}` then `PATCH /jobs/{jobId}` (`updateJob`) | Workflows and cron — keep |

No tool relies on a feature hidden or removed by the v1 scope. Two points
deserved a decision:

- **`upload_code` → `POST /libraries`**, and not an upload into a bucket. That is the real path of a
  job's code: the operation returns a `BlobMetadata` whose `key` is referenced in `FileLibrary`,
  and the legacy Kubernetes scheduler runs `aws s3 cp s3://libraries/<key>` to install it in
  the pod. Uploading the file into an arbitrary bucket would have produced a key that nothing executes.
- **`schedule_job` → `PATCH /jobs/{jobId}` as RFC 6902 JSON Patch**, not a dedicated operation:
  none exists, scheduling is a field of the `Job` (`schedule`, discriminated `cron`/`once`).

**No tool was added** beyond the 13 named — not even a `whoami`, which would have been
convenient but would have reopened the question of the figure the day someone counts it aloud.

### 2. No deletion tool

Ever. It is a decision of the plan, and it is the argument that makes it acceptable to let an agent
act on a production platform: you can take its role away, and in the meantime it can
destroy nothing. The rule is **executable**, not just written: a test refuses any
`DELETE` operation and any `delete_*` tool name, and the MCP annotation `destructiveHint` is `false`
on all 13.

### 3. The tenant is never a tool argument

It comes from the session credentials, and it is pinned at opening. Two modes:

- **presented token** — the caller sends `Authorization: Bearer <agent token>` (which is what
  the console's "Connect an agent" screen already proposes); the tenant is deduced from the **realm**
  carried by the token;
- **graal Application** — the server holds the `client_credentials` of one Application per tenant
  (mode described by P9), and the tenant is chosen by the `X-Graal-Tenant` header.

The second mode gives the agent's permissions to anyone who reaches the port: it is therefore **refused outside
loopback** without `GRAAL_MCP_REQUIRE_BEARER=1`. In both cases, a token whose `iss` does not designate
the tenant's realm is rejected **before** any call to the API.

### 4. Contract errors come up as they are

A `501 feature_disabled` is a legitimate answer — a feature turned off by the v1 scope, not
a failure. The tool returns `{"kind": "feature_disabled", "status": 501, …}` with the contract's
message and the hint "do not retry". The server's default values only apply when
the contract body is silent.

### 5. Every write pushes a notification

`POST /notifications` (`sendNotification`), actor `agent-mcp`. This is what lights up the "Agent"
badge during act 7, hence what makes governance visible. A failed notification does
**not** make the action fail: the result carries `notified: false` and the reason.

*Amended on 2026-12-27.* A notification is a text in somebody's console, so `POST /notifications` asks a right of its
caller. `/tenant/admin` writes to anybody of the tenant. Whoever changes or runs something in a project (`/project/edit`,
`/job/edit`, `/workflow/edit` or `/run/create` on it) writes to the people who read that project, and to nobody else. The
server names the project in `vars.project_id`. An agent's account needs nothing more than the right it writes with; a
write that touches no project (catalog, libraries) is announced only if the account administers the tenant.

## Consequences

- The site and the sales pitch can write **13 tools**, 9 read / 4 write.
- `docs/relaunch-plan.md` §7 and P9 still say "12": to be corrected by the owner of the plan.
  Decision no. 3 of `docs/strategy/v1-scope.md` is settled by this record.
- A tool can no longer be added without a contract operation behind it: the test refuses it.
- `schedule_job` depends on a `PATCH` that the backend must implement on the `schedule` field;
  if the port chooses another way, this record changes.
- Keycloak provisioning must create an **Application client per tenant**. The realm
  contract (`dev/keycloak/README.md` §5) does not provide for it yet: it is a gap to fill before
  the demo, and it does not belong to this package.

## What would change our mind

- The real `graal-api` answers differently from the contract (page shapes, media types, codes): the
  tools change, the **count** does not.
- The backend exposes a dedicated scheduling operation: `schedule_job` uses it, the list does not
  move.
- Someone decides an agent must be able to delete: this record **and** the plan will have to be
  reopened, and the CISO pitch of act 7 redone. It is not a setting.

## See also

[`web/apps/mcp/README.md`](../../web/apps/mcp/README.md) ·
`docs/strategy/demo-scenario-v0.md` (act 7) ·
`docs/strategy/v1-scope.md` (decision no. 3) ·
[`dev/keycloak/README.md`](../../dev/keycloak/README.md)
