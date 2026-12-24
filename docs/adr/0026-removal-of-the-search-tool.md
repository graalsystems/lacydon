# ADR 0026 — The MCP tool `search` is removed: twelve tools, as long as search does not filter by permission

**Date**: 2026-09-29 · **Status**: accepted (recommendation approved by Vincent, "durable and
reliable" rule) · **Scope**: `web/apps/mcp/` · amends [ADR 0012](0012-thirteen-mcp-tools.md) · the count is now carried by [ADR 0022](0022-extended-mcp-catalog.md) (50 tools, `search` still excluded; §5 of the conditions for return: the return record adjusts that count)

## Context

ADR 0012 set the MCP server to **thirteen** tools, including `search` → `GET /search` (`search`). Since
the first connection to the real `graal-api`, this tool has never returned a result: the operation
answers **501 `feature_disabled`** ("The feature 'search' is not enabled on this installation",
measured again on 2026-09-29 with the permissions of `agent-mcp` alone). The strict live suite therefore counts it
red on every pass (workstream R2.5b).

The question was not "how to switch it back on" but "can it be switched back on". Reading the code
answers no, as things stand:

1. **`ResultManager.enrich(tenant, id, type)`** (`backend/app/…/system/domain/ResultManager.java`)
   re-reads each result **directly through the repositories** (`*RepositoryAdapter.find*ById`), without going
   through the managers that carry RBAC, and **without any call to `rbacService.hasPermission`**.
2. The enriched types include **`secret`**, **`identity`** and **`user`**, alongside `project`,
   `job`, `bucket`, etc.

Re-enabling `/search` as is would therefore give any holder of a tenant token — an agent
included — the names and metadata of objects they have no right to read, secrets and identities
included: an **intra-tenant leak**. And the discovery that `search` was meant to serve is already covered,
under RBAC, by `list_projects`, `list_jobs` and `list_catalog`.

## Decision

1. **The `search` tool is removed from the MCP server.** The server exposes **12 tools: 8 read,
   4 write**, still none that deletes (ADR 0012 §2, unchanged). The count is executable:
   `READ_TOOL_COUNT` = 8, `TOOL_COUNT` = 12, checked by `test/contract.test.ts`.
2. **The API does not move.** `GET /search` stays in the contract (`merged.yaml`) and keeps answering
   **501 `feature_disabled`** — rule 2 of the repository: a switched-off feature answers 501, never 404. Not one
   line of the search backend is changed by this record.
3. **We remove rather than hide.** A tool that always answers 501 costs a round trip to every
   agent that tries it, and a permanent red in the live suite: it teaches readers to ignore
   red. The advertised figure (site, messaging, runbook) follows: **12**.

## Consequences

- `web/apps/mcp`: tool, tests (contract, discovery, live, live-strict), `scripts/exercise.ts`,
  `README.md`, `CLAUDE.md`, `package.json` move to 12. The tests' fake `graal-api` answers 501 on
  `/search`, like the real one. The proof "a 501 is never a green" of `live-strict.test.ts` now
  bears on `list_jobs`.
- The public site (`/ai-agents`, `/docs/mcp`, FR and EN) says **twelve tools, eight of them read**, with no
  other change to the messaging.
- `dev/seed/preflight.sh` and `docs/handoff/lundi-runbook.md` say 12 (the figure to say out loud).
- An agent searching "by name" goes through `list_projects` then `list_jobs` / `list_catalog`:
  more calls, all filtered by `graal-api`'s RBAC.

## Conditions for return

`search` only comes back to the MCP server — and `GET /search` only leaves 501 — with **all** of the
following conditions, verified by a test:

1. **Per-result RBAC filtering**: each result is re-read under the read permission of its type
   (`rbacService.hasPermission(tenant, object, <TYPE>_READ)`), and a refused result is **removed**,
   not masked or returned with an empty field. Never enrichment through a bare repository.
2. **Allowed types limited** to `project`, `job`, `workflow`, `infrastructure` and `catalogue`
   (layers, databases, tables). **Never** `secret`, `identity` or `user` — neither in the index, nor in
   enrichment, nor as an option.
3. **Postgres search on the source tables**, with no separate index to maintain (no external engine,
   no denormalized results table): what no longer exists cannot be found.
4. **An isolation test**: two users (or a user and an Application) of the same
   tenant, objects visible to only one; the other's search does not return them, and
   a `secret`, an `identity` or a `user` never appears, whatever the search term.
5. The return is made through **a new record** that amends this one and sets the count back to 13 — the
   count remains executable (`test/contract.test.ts`).

## What would change our mind

- A search that meets the five conditions above: the tool comes back, that is the expected case.
- An agent need that `list_projects` / `list_jobs` / `list_catalog` do not cover, measured on
  a real scenario: it is first handled with a filtered list tool, not with a cross-cutting
  search.

## See also

[ADR 0012](0012-thirteen-mcp-tools.md) · `web/apps/mcp/CLAUDE.md` ·
[`web/apps/mcp/README.md`](../../web/apps/mcp/README.md)
