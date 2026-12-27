# ADR 0033 — The MCP server moves to 58 tools: low-code templates, reversible workspace stop, social panel

**Date**: 2026-10-06 · **Status**: accepted on 2026-10-27 (Vincent, on the orchestrator's recommendation; its count of 58 tools is amended by ADR 0081) · **Scope**: `web/apps/mcp/` · **Amends**: [ADR 0022](0022-extended-mcp-catalog.md)
§1 (the count) and "What would change our mind", point 2 (start/stop of a workspace) · **Amended by**: [ADR 0081](0081-mcp-catalog-113-tools.md) (2026-10-16: 113 tools, 106 by default)

## Context

Three backend features leave the 501 fallback on 2026-10-06:

1. the **low-code template gallery** and the **engine actions** (`findTemplates`,
   `findTemplateVersions`, `findTemplateMetadata`, `GenerateTemplate`, `applyTask` — #54);
2. **starting and stopping a workspace** (`startWorkspace`, `stopWorkspace` — backend debt
   58): stopping scales the workspace to zero replicas and **keeps its files**;
3. the **social panel**: timeline, comments, subscriptions (39 operations — #52).

ADR 0022 anticipated the second case: "The backend exposes a real workspace stop/start: […]
`start_workspace` / `stop_workspace`, non-destructive".

## Decision

### 1. Eight more tools: 58 (41 read, 17 write of which 4 destructive)

| Tool | Nature | Operation(s) | Permission on the graal-api side |
|---|---|---|---|
| `list_templates` | read | `GET /templates`, `/templates/{name}/versions`, `/templates/{name}/versions/{version}` | `/lowcode/read` (tenant) |
| `render_template` | read (stateless POST) | `GET /templates/{name}/versions` if the version is omitted, `POST /renders/{name}/versions/{version}` | `/lowcode/execute` |
| `verify_dag` | read (stateless POST) | `POST /tasks/actions` (`type: verify`) | `/lowcode/execute` |
| `start_workspace` | write | `GET /workspaces/{id}` (project guard), `POST /workspaces/{id}/start` | `/workspace/edit` or `/project/edit` |
| `stop_workspace` | write, **non-destructive** | `GET /workspaces/{id}`, `POST /workspaces/{id}/stop` | same |
| `comment_activity` | write | `POST /activities/{activity_id}/comments` | read on the activity's target |
| `follow_resource` | write | `POST /<type>s/{<type>_id}/followers`, 9 types | read on the resource |
| `query_sql` (added on 2026-10-06, ADR 0020 §5) | read (stateless POST) | `POST /datawarehouses/{datawarehouseId}/queries`, `GET /datawarehouses` if the warehouse is omitted (the one of type `trino`) | `/datawarehouse/read` |

`query_sql` refuses **before the network** any statement that does not start with SELECT, WITH, SHOW,
DESCRIBE or EXPLAIN (including EXPLAIN ANALYZE, which executes) and any `;` between two statements;
graal-api redoes the check (`ReadOnlySqlClassifier`) and refuses any table outside the warehouse. Its
output is sized for a model: 50 rows by default (1000 at most, server ceiling), text
cells cut at 1000 characters, column types. Refusals and failures have their own `kind`
(`query_refused`, `query_failed`).

And `list_activity` gains `kind: "project"`: a project's timeline
(`GET /activities?resource_type=project`, `X-Cursor` cursor), under the project guard. The name
`list_activity` already existed (logins, notifications): the timeline is a third feed there rather
than a homonymous tool.

Like any write, the four new ones notify (`actor_kind: agent`, `channel: mcp`) and
leave a `CLIENT` line in the action audit log (`test/audit.test.ts` covers all 17).

### 2. `stop_workspace` is not destructive

A destructive tool (ADR 0022 §2) loses something: a stopped run does not resume, a deleted file
does not come back. A stopped workspace keeps its files and `start_workspace` brings it back. It is therefore
announced `destructiveHint: false`, `idempotentHint: true`, and exposed by default. The naming
guardrail of `test/contract.test.ts` (`stop_*` ⇒ destructive) carries an EXPLICIT exception for it alone.
`delete_workspace` remains destructive and optional.

### 3. `render_template` does not create a graph

A console graph stores the editor's drawing (`metadata.flow`: nodes, positions, parameters
in the console's mini-language), not the engine's DAG. Creating a graph from a DAG would force
copying the editor's node registry into the MCP server; a graph without a drawing would open
empty. The rendered DAG is checked (`verify_dag`) then goes into a job (`create_job`, type `lowcode`).

### 4. What remains written from ADR 0012 (debts 1 and 2 of the MCP server)

The operations called in addition to the one the tool names: `GET /infrastructures` by `run_job`, `rerun_run`,
`schedule_job`, `run_workflow` and `create_workspace` when the infrastructure is not given, and
`GET /projects/{id}` before each `POST /notifications` (the recipient is the project
owner; since 2026-12-27 the project is also what gives the right to notify, ADR 0012 §5). Each tool declares them in
its `operations`, checked against the contract by
`test/contract.test.ts`. The variable `GRAAL_MCP_INFRASTRUCTURE_ID` sets the infrastructure and avoids
that call; all environment variables are in the table of the server's `README.md`.

## Consequences

- Count: **58 tools, 54 by default** (4 optional destructive ones, unchanged). The site
  (`web/apps/site`, pages `mcp`, `sovereignty`, `security`, `AgentFeed` component) still says 50 and 46:
  to be aligned at merge, along with the gap register (F8.1).
- The live suite (`test/live-tools.ts`) still only covers the 12 original ones: the eight new ones
  are only exercised against the fake.
- `comment_activity` cannot apply the client's project guard (`GRAAL_MCP_PROJECT_ID`): an
  activity does not say its project without re-reading the timeline. The boundary remains graal-api's RBAC
  (reading the activity's target).

## What would change our mind

- A console graph that stores the engine's DAG (or a shared converter): `render_template`
  could then create the graph.
- A workspace whose stop loses data (ephemeral storage): `stop_workspace` becomes destructive again.

## See also

[ADR 0022](0022-extended-mcp-catalog.md) · [ADR 0009](0009-lowcode-stateless-service.md) ·
[ADR 0028](0028-workspaces-served-by-graal-api.md) · [`web/apps/mcp/README.md`](../../web/apps/mcp/README.md)
