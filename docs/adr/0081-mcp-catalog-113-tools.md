# ADR 0081 — The MCP server counts 123 tools, 116 of them registered by default (113 and 106 until 2026-10-19)

**Date**: 2026-10-16, amended on 2026-10-19 (governance catalog, §4) · **Status**: accepted on 2026-10-27 (Vincent, on the orchestrator's recommendation; count checked in the code that day: `TOOL_COUNT` 127, 90 read, 37 write of which 7 destructive, 120 by default) · **Scope**: `web/apps/mcp/` · **Amends**:
[ADR 0033](0033-mcp-catalog-templates-workspaces-social.md) §1 (the count: 58) and, through it, [ADR 0022](0022-extended-mcp-catalog.md) §1

## Context

ADR 0033 sets the catalog at 58 tools (2026-10-06). The lots of the "complete graal" program,
merged together on 2026-10-14 (`integ/complete`, then #106 on `main`), added 55. Each
lot has its decision (ADR 0043, 0049, 0053, 0063, 0042 §6, 0036, 0080 §7, gap register F8.8,
F8.10, F8.12), except **lot L07** (connectors and data), whose eleven tools had no
ADR: `docs/adr/` was outside its scope. The code says 113, `test/contract.test.ts` checks it;
the ADRs still said 58.

## Decision

### 1. The count

| | Read | Write | of which destructive | Total | By default |
| ------------------------------------- | ------- | -------- | ---------------- | ------- | ---------- |
| ADR 0033 (2026-10-06) | 41 | 17 | 4 | 58 | 54 |
| `main` as of 2026-10-16 | 82 | 31 | 7 | **113** | **106** |
| `feat/catalogue-mcp` (2026-10-19, §4) | 87 | 36 | 7 | 123 | 116 |
| with `main` (2026-10-22) | 90 | 37 | 7 | **127** | **120** |

The authoritative values are in `web/apps/mcp/src/tools/index.ts` (`READ_TOOL_COUNT`, `WRITE_TOOL_COUNT`,
`DESTRUCTIVE_TOOL_COUNT`, `TOOL_COUNT`, `DEFAULT_TOOL_COUNT`); the operation-by-operation list comes
from `pnpm -C web/apps/mcp tools`. The 7 destructive ones (`cancel_run`, `cancel_workflow_run`,
`delete_bucket_file`, `delete_workspace`, `delete_session`, `cancel_backfill`, `delete_trigger`) are
only registered with `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`, as ADR 0022 requires.

### 2. Lot L07 (connectors and data): eleven tools

- **Reads (9)**: `list_connections`, `test_connection`, `inspect_connection` (their `POST`s
  write nothing — **`test_connection` is a write since 2026-11-26**, see the history), `search_catalog`, `list_lineage_datasets`, `get_lineage`, `get_run_lineage`
  (masked URIs), `get_run_quality`, `get_preview`.
- **Writes (2)**: `create_connection` — only accepts a `secret_id`, **never the value of a
  secret** (rule 11 of the server README); `preview_lowcode_step` — launches an ephemeral run, hence
  counted as a write.
- **No destructive tool**: deleting a connection remains a console action.

### 2 bis. Update of 2026-10-21: `get_run_report` (114 tools)

One more read, `get_run_report` (`GET /jobs/{jobId}/runs/{runId}/report`, `getRunReport`): the
execution report that a run DECLARES, whatever its tool ([ADR 0083](0083-operating-a-customer-pipeline-in-graal-run.md)
§4, lot L4). **114 tools, 83 read, 31 write, 7 destructive, 107 by default.** No
dbt-specific tool: the format is the platform's.

### 3. What does not change

Points 3 to 5 of ADR 0012 (tenant kept out of the arguments, contract errors as they are,
notification of each write), the "no secret value goes out" rule of ADR 0022, and the
boundary of ADR 0080: deciding on a validation, administering a policy, revoking, creating a
key or a budget, and paying remain human actions, with no tool.

### 4. Amendment of 2026-10-19: the governance catalog, ten tools

The catalog governance layer (contract `929e8437`, branch `feat/catalogue-backend`) is
exposed to agents by `web/apps/mcp/src/tools/catalog.ts` (branch `feat/catalogue-mcp`, commits
`216a4f89` and `3f4097e9`). The count goes from 113 to **123**, from 106 to **116** by default; no
additional destructive tool (7).

- **Reads (+5)**: `preview_table` (row preview, with the caller's permissions),
  `get_table_statistics`, `get_table_history` (Iceberg snapshots), `list_glossary_terms`,
  `get_glossary_term`.
- **Writes (+5)**: `set_table_owner`, `set_table_tags`, `set_column_classification`,
  `certify_table`, `synchronize_catalog`. They follow `set_table_description`: read before
  patch, JSON Patch (RFC 6902), "nothing to change" refusal without a write, "Agent" notification, and the
  agent's policy (ADR 0080 §6) applies as to any write.
- **Enriched, without renaming**: `search_catalog` (faceted search: layer, format, tag,
  owner, certification, quality, classification, column) and `get_table` (`qualified_name`
  ready for `query_sql`, owner, tags, certification, glossary terms, state).
- **Masking**: URIs with credentials and table properties carrying a secret (keys,
  tokens, signatures) are masked before going out (security review, `3f4097e9`).
- **An agent's path**: `search_catalog` → `get_table` → `preview_table` → `query_sql` with the
  `qualified_name`.

Measured on 2026-10-19: `pnpm -C web/apps/mcp tools` on `feat/catalogue-mcp` returns 123 tools (87
read, 29 write, 7 destructive); on `origin/main` (`5384c8e4`), 113 names (82 read, 24
write, 7 destructive). The ten added names are exactly those above (comparison of the name lists of
the two trees). The authoritative values are in `READ_TOOL_COUNT` (87), `WRITE_TOOL_COUNT` (36,
destructive included) and `DEFAULT_TOOL_COUNT` (116) of the branch; `contract.test.ts` checks them. This
paragraph holds once `feat/catalogue-mcp` is merged. The file name of this ADR keeps "113" so as
not to break existing links.

## Consequences

- The website and the demo cite **116 default tools** (123 with the destructive ones) once
  `feat/catalogue-mcp` is merged. Before: 106 by default (checked on dev on 2026-10-16: `tools/list`
  returns 106); 113 with the destructive ones.
- Changing the number of tools without amending this count makes `contract.test.ts` fail: the next
  change to the catalog writes an ADR that amends this one.

## What would change our mind

A customer who asks for a reduced catalog ("read-only" profile, or by domain): that would be a
registration option, like `GRAAL_MCP_ALLOW_DESTRUCTIVE`, not a lower count.

## Amendments

### 2026-10-19 — `set_job_notifications`: 114 tools, 107 by default

**Context.** The P2 "product alerts" workstream makes a job's alerts usable: signed
webhooks (`X-Graal-Signature: t=<epoch>,v1=<hex HMAC-SHA256(secret, t.body)>`), retried on 5xx and
timeout, send history, editor in the console. Without a tool, an agent that creates a job (`create_job`)
and schedules it (`schedule_job`) cannot say whom to warn when it fails — the
"build, schedule, monitor" loop stops at the console.

**Decision.** One **write** tool, non-destructive: `set_job_notifications` replaces a job's
alerts (`GET /jobs/{jobId}` then `PATCH /jobs/{jobId}` with `add /notifications`, the `updateJob` operation of the
existing contract; no new operation is called).

| | Read | Write | of which destructive | Total | By default |
| ------------------------ | ------- | -------- | ---------------- | ------- | ---------- |
| ADR 0081 (2026-10-16) | 82 | 31 | 7 | 113 | 106 |
| Amendment of 2026-10-19 | 82 | **32** | 7 | **114** | **107** |

**Justification, point by point.**

- _Why a tool and not an option of `create_job`_: alerts change after creation (a
  recipient leaves, a channel changes); a tool that replaces the whole list is idempotent in its
  intent and is read back through `get_job`.
- _Why it pierces the anti-secret net_: a new webhook receives a signing secret that
  the API returns **only once**, in the response to the write. Masking it would lose it, and the alert
  would be signed with a secret nobody has. It therefore becomes the **second** `revealsSecret` tool,
  after `create_trigger`, for the same reason and under the same rules: wrapped value
  (`RevealedSecret`), a single occurrence in the output, never in the "Agent" notification, never
  for a webhook kept by its `id`. `test/contract.test.ts` freezes the list to these two tools.
- _What it does not do_: it neither reads nor writes an Event Hub connection string (key) — existing
  Event Hub alerts are kept as they are; it does not offer the `ai` type (the API answers 501
  `feature_disabled`); it never shows a webhook's headers (often a token of the
  recipient), which it preserves for a webhook designated by its `id`.
- _Why not a new ADR_: the count is that of this ADR, and the change adds no
  design rule; the exception to the net follows the precedent of `create_trigger` (ADR 0049).

**Consequences.** `READ_TOOL_COUNT` 82, `WRITE_TOOL_COUNT` 32, `DESTRUCTIVE_TOOL_COUNT` 7,
`TOOL_COUNT` 114, `DEFAULT_TOOL_COUNT` 107 (`test/contract.test.ts`, `test/tools.test.ts`,
`test/audit.test.ts`). The website (`/ai-agents`, `docs/mcp`) cites 114 tools, 107 by default. The title and
file name of this ADR keep "113": incoming links do not break.

## History

| Date | Change |
| ---------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 2026-10-19 | **+2 reads (combined with the amendment above and `get_run_report`: 117 tools, 85 read, 32 write of which 7 destructive, 110 by default)**: `list_devices` and `get_device`, two reads of edge devices (lot E5 of [ADR 0085](0085-event-driven-edge-mqtt.md)), without key, certificate, kubeconfig or enrollment code; `run_job` accepts `device_id`. Enrollment remains human (ADR 0027 M12): no tool exposes it (`contract.test.ts`) |
| 2026-10-22 | **Combined at integration (`integ/2026-10-22`): 127 tools, 90 read, 37 write of which 7 destructive, 120 by default**: the +10 of the governance catalog (§4, 123 / 116 on the base of 113) add to the +4 already noted (`set_job_notifications`, `get_run_report`, `list_devices`, `get_device`). `test/contract.test.ts` carries these values. |
| 2026-10-27 | **+2 reads: 129 tools, 92 read, 37 write of which 7 destructive, 122 by default**: `get_secret_store` and `check_secret_store`, the tenant's secret vault ([ADR 0095](0095-pluggable-tenant-secret-vault.md)) — state and verification, never a credential; no tool configures the vault (credentials never go through an agent). Branch `feat/coffre-externe-locataire` |
| 2026-11-03 | **+1 read, +3 writes: 133 tools, 93 read, 40 write of which 7 destructive, 126 by default**: `validate_workflow` (read, no write), `create_workflow`, `update_workflow` (apply by name, `PUT …/apply/workflows/{name}` — the server's only `PUT`, guarded by `contract.test.ts`), `decide_workflow_step` (approval or rejection, non-destructive, notified); `get_workflow_run_steps` returns `outputs` and `progress`, `run_workflow` accepts `parameters` ([ADR 0102](0102-complete-workflows-external-steps-outputs-fan-out.md)). |
| 2026-11-04 | **+1 read: 134 tools, 94 read, 40 write of which 7 destructive, 127 by default**: `get_workflow_revisions` (the list of a workflow's revisions, or one revision and its bounded definition); the `approval` step accepts `forbid_self_approval` ([ADR 0102](0102-complete-workflows-external-steps-outputs-fan-out.md) §6). |
| 2026-11-25 | **+2 reads: 146 tools, 101 read, 45 write of which 7 destructive, 139 by default** (up from 144 / 137: `import_oozie`, ADR 0105 H5; `kerberos_kdc_status`, `kerberos_client_config`, ADR 0114 KG2e; the seven managed data store tools, ADR 0120 lot 5 — counts not noted here until then): `list_kerberos_realms` and `list_kerberos_identities` ([ADR 0114](0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md), lot K2); `create_connection` accepts `kerberos_identity_id`. Declaring, modifying or deleting a realm or an identity remain human (`contract.test.ts`); an identity never returns where its key lives. |
| 2026-11-26 | **Reclassification: 146 tools, 100 read, 46 write of which 7 destructive, 139 by default** (total and default unchanged): `test_connection` moves from read to write. Testing a kerberized connection ([ADR 0114](0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md) K4, identity K2) or an `http` connection that the operator sends as a run ([ADR 0071](0071-data-connections-of-a-project.md)) **launches a test run** of the project: quota consumed, pod on an infrastructure, 10 to 60 s. The tool declares itself `readOnlyHint: false` with a description that says so, notifies, accepts `approval_id` (ADR 0080 §6), passes `infrastructure_id`, and leaves the `read` profile; it is not destructive (the test run stops once the result is read). `contract.test.ts`, `tools.test.ts`, `audit.test.ts`, `profile-read.test.ts` |
