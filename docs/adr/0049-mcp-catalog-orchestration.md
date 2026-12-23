# ADR 0049 — The MCP catalog moves to 67 tools: workflow scheduling, backfills, triggers

**Date**: 2026-10-11 · **Status**: proposed (the count awaits Vincent's validation, like that of
ADR 0033) · **Scope**: `web/apps/mcp/` · **Amends**: [ADR 0033](0033-mcp-catalog-templates-workspaces-social.md)
(the count) and the anti-secret net of `src/api/redact.ts`

## Context

Orchestration ([ADR 0046](0046-orchestration-lives-in-the-database-workflows-retries-backfill-triggers.md))
adds to the contract the cron scheduling of workflows (with catch-up), backfills, the step
attempts of a workflow run and event triggers. The review of 28/09 also noted that
`schedule_job` "answered 200 without doing anything": checked on 2026-10-10, it does PATCH
`/jobs/{id}/schedule`, but replacing an existing cron lost the time zone, the `catch_up`, the
`device_id`, and changed the infrastructure.

## Decision

1. **The MCP catalog goes from 58 to 67 tools — 45 read, 22 write of which 6 destructive, 61 by
   default.** Additions: `schedule_workflow`, `create_backfill`, `get_backfill`, `get_workflow_run_steps`,
   `list_triggers`, `create_trigger`, `list_trigger_events`; destructive, registered only with
   `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`: `cancel_backfill`, `delete_trigger`. `schedule_job` takes `catch_up`
   (none, last, all) and keeps what the existing cron carried.
2. **`create_trigger` is the only exception to the anti-secret net** (`RevealedSecret`, tool marked
   `revealsSecret`): a webhook's HMAC secret exists in clear text only once, in the creation
   response; the tool returns it to the agent with the public URL (the API's `hook_url`) and the signature rule.
   No other tool can return a secret; a `RevealedSecret` produced elsewhere stays redacted.

## Consequences

- Measurement: `pnpm -C web/apps/mcp tools` (67, 61 by default); `pnpm -C web/apps/mcp test`: 806 tests green
  against the fake server (2026-10-10); the site and the documents that quote the count are aligned.
- An agent can create a trigger that launches runs: the permission remains that of the API (launch the target,
  read the source), and each write leaves its line in the audit log.

## What would change our mind

- An agent that should not have to handle secrets: `create_trigger` could create only
  `run_completed` and `object_created` triggers, the webhook remaining a console operation.
