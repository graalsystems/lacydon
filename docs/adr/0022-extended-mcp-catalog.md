# 0022 — The MCP server exposes fifty tools, four of them destructive on option

- **Status**: accepted (Vincent's decision of 2026-09-30: "50 tools")
- **Date**: 2026-09-28 (written, branch `feat/mcp-outils`) · 2026-10-02 (carried over to `main`)
- **Scope**: `web/apps/mcp/`
- **Replaces**: points 1 ("the number is 13") and 2 ("no deletion tool") of
  [ADR 0012](0012-thirteen-mcp-tools.md). Its points 3 to 5 (tenant outside the arguments, contract
  errors passed as is, notification of every write) remain in force.
- **Amended by** [ADR 0033](0033-mcp-catalog-templates-workspaces-social.md) (proposed, 2026-10-06):
  58 tools (low-code templates, `query_sql`, non-destructive `start_workspace` / `stop_workspace`, social panel),
  then by [ADR 0081](0081-mcp-catalog-113-tools.md) (proposed, 2026-10-16): 113 tools, 106 by default.
- **Takes into account** [ADR 0026](0026-removal-of-the-search-tool.md): `search` remains removed, and
  its conditions for return are unchanged.

## Context

The tools of ADR 0012 (12 since ADR 0026) cover act 7 of the demo (create, launch,
schedule a job) and nothing else. An agent driving the platform can neither rerun a failed
run, nor read a file, nor see a workflow, a workspace, an ML experiment, a quota or
a data warehouse. On 2026-09-28 Vincent asked for a "much broader" catalog, with
destructive tools (stop, delete) annotated as such, and set the number to **50** on
2026-09-30.

The branch `feat/mcp-outils` (2026-09-28) carried 50 tools, including `search` and `get_metrics`. When
carried over to `main` (2026-10-02), two no longer held up:

1. **`search`**: removed by ADR 0026 (`GET /search` answers 501, and its backend enriches the
   results without per-object RBAC).
2. **`get_metrics`**: its three operations (`getMetricsForRun`, `getMetricsForJob`,
   `getMetricsForProject`) have a router, so they do not appear in
   `backend/app/src/test/resources/contract/operations-without-router.txt`, but they
   **always answer 501 `feature_disabled: metrics`**: the port `MetricRepositoryAdapter` has no
   adapter (VictoriaMetrics removed in S0), only the stub in
   `backend/app/…/app/disabled/DisabledAdapters.java` exists. A tool that always answers 501 is
   removed, not hidden (same reasoning as ADR 0026 §3).

## Decision

### 1. Fifty tools: 37 read, 13 write of which 4 destructive

By domain: projects, jobs and runs (list, rerun, stop, logs, events, produced
files), workflows, buckets and files (read and upload), catalog (metadata, description
of a table), data warehouses, low-code (code check and generation, proxied to
the engine), workspaces (list, start, stop), ML experiments and models, libraries,
secrets (**names only**), infrastructures, runtimes and instance types, quotas, usage and costs,
activity (logins, notifications, action log). The list is authoritative in
`web/apps/mcp/src/tools/`; the README repeats it operation by operation, with the operations
left out and the reason.

The two freed slots are taken by tools backed by **served** operations:

| Removed       | Replaced by          | Operation(s)                                                                                                         | Why this one                                                                                                                            |
| ------------- | -------------------- | -------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `search`      | `list_audit_actions` | `GET /audit/actions` (`findAuditActions`, R2.4)                                                                      | The log of actions, human or agent, under RBAC (`/audit/read`): what a supervisor asks an agent for. No IP address in the output |
| `get_metrics` | `get_experiment`     | `GET /projects/{projectId}/experiments/{experimentId}` (`findExperimentById`) · `…/metrics` (`getExperimentById`)   | The metrics that **exist**: those of an ML experiment's runs, in the database (R2DBC)                                                   |

The 12 original tools keep their name, order and behavior. `test/contract.test.ts` freezes the
counts (`READ_TOOL_COUNT` 37, `WRITE_TOOL_COUNT` 13, `DESTRUCTIVE_TOOL_COUNT` 4, `TOOL_COUNT` 50,
`DEFAULT_TOOL_COUNT` 46).

### 2. Nothing destructive by default

The four tools that stop or delete — `cancel_run`, `cancel_workflow_run`,
`delete_workspace`, `delete_bucket_file` — are marked `destructive`, announced
`destructiveHint: true` / `idempotentHint: true`, and **registered only if the operator sets
`GRAAL_MCP_ALLOW_DESTRUCTIVE=1`**. A default server therefore exposes 46 tools, and the CISO argument
of ADR 0012 still holds in that configuration: an agent's role can be taken away, and
in the meantime it destroys nothing.

When the option is set, these tools go through the same chain as any write: project guard
before the network, `owner` of a machine token, "Agent" notification, `CLIENT` line in the action
audit log (`test/audit.test.ts` covers the 13 writes). `DELETE` is only called by
a destructive tool (test). No tool deletes a project, a job, a workflow, a secret, a
table or a library: those operations remain human.

Stopping a workspace means deleting it: the backend has no pause
(`WorkspaceManager.updateWorkspace` only writes the row). The tool says so in its description.
`create_workspace` only accepts `jupyter` and `vscode`, the only types whose image is pinned
by the platform (`RuntimeImageResolver.MANAGED_WORKSPACES`); the others pull a
`docker.io` image (backend debt C13).

### 3. No secret value leaves

`list_secrets` returns names; the operation that returns a value (`findSecretById`,
`findSecretDataById`) backs no tool (test). All output, success as well as error, goes
through `src/api/redact.ts`, which replaces with `[redacted]` the values stored under a secret name from the
contract (`password`, `secret_key`, `access_key`, `kubeconfig`, `token`…).

### 4. Served operations only

No tool is backed by an operation from the list without a router (test, against
`backend/app/src/test/resources/contract/operations-without-router.txt`, copied in
`test/fixtures/` for sparse clones) **nor by an operation whose port has no adapter**
(`DisabledAdapters`: metrics, search — checked by hand as of 2026-10-02, not yet by a
test). A 501 remains a legitimate response, rendered `feature_disabled`, when it depends on
configuration (runtime image not set, low-code engine absent).

## Consequences

- The site and the messaging say **50 tools, 46 by default**, and "no destructive tool without
  the operator's decision" — no longer "no deletion tool, by construction".
- The live suite only covers the 12 original ones (`test/live-tools.ts`): the other 38 are only
  exercised against the fake. This is written in the README, § "What is not verified", and in the
  gap register (F8.1).
- The pitch of act 7 ("it cannot destroy anything") holds for the default configuration;
  a demo that sets `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` must say so.
- `list_audit_actions` requires `/audit/read` (or `/tenant/admin`): an agent without that role gets the
  contract's refusal, passed as is. That is RBAC, not an outage.

## What would change our mind

- An agent that wrongly deletes on an installation where the option is set: we remove the option, not
  the annotation.
- The backend exposes a real workspace stop/start: `create_workspace` /
  `delete_workspace` give way to `start_workspace` / `stop_workspace`, non-destructive.
- A metrics adapter comes back (a real `MetricRepositoryAdapter`): `get_metrics` can come back,
  through a record that amends this one and adjusts the count.
- `search` meets the conditions of ADR 0026: same.

## See also

[ADR 0012](0012-thirteen-mcp-tools.md) · [ADR 0026](0026-removal-of-the-search-tool.md) ·
[`web/apps/mcp/README.md`](../../web/apps/mcp/README.md) ·
[ADR 0009](0009-lowcode-stateless-service.md) (the stateless low-code engine)
