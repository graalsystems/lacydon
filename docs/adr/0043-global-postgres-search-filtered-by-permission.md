# ADR 0043 — Global search returns: PostgreSQL full text on the source tables, each result filtered by its read permission

**Date**: 2026-10-10 · **Status**: accepted (lot L03 of the "graal complete" program, Vincent's request of
2026-10-10: "no more functional gaps or 501s") · **Scope**: `backend/app` (`SearchManager`,
`R2dbcSearchOperationAdapterImpl`, `DisabledAdapters`), `web/apps/mcp` (`search` tool), `web/apps/console`
(global search) · **Amends** [ADR 0026](0026-removal-of-the-search-tool.md), whose conditions for return it
meets.

## Context

`GET /search` had answered 501 `feature_disabled` since the S0 import: its only engine was Elasticsearch,
out of scope. ADR 0026 removed the MCP tool `search` and set five conditions for return, because
the old `ResultManager.enrich` re-read each result through a bare repository, without permission, and also returned
secrets, identities and users.

## Decision

1. **Engine**: PostgreSQL, on the **source tables**, without a separate index. A `union all` query reads,
   within the tenant, `s_system.project`, `job`, `workflow`, `infrastructure`, `endpoint` and
   `s_meta.layer` (catalog), `database`, `table`. Relevance:
   `to_tsvector('simple', name || ' ' || description) @@ to_tsquery('simple', 'word1:* & word2:*')`, ranked by
   `ts_rank`, plus an `ILIKE` on the name for a substring in the middle of a word. `simple` dictionary:
   no stemming, technical names and both console languages are treated alike.
   What is deleted is no longer found; there is nothing to reindex (`indexAll`, `save`, `update`,
   `delete` of the port no longer do anything).
2. **Permission, per result** (condition 1): the repository returns at most 200 candidates; the domain re-reads each one
   under the scopes of the `GET` route of its type — project `/project/read`; job `/project/read` of the
   project or `/job/read`; workflow `/workflow/read`; infrastructure `/infrastructure/read`; endpoint
   `/endpoint/read` of the project or of the endpoint; catalog, database, table `/catalog/read` of the catalog. A
   refused result is **removed**. At most 50 results, in relevance order.
3. **Types** (condition 2): the eight above, and them only (`SearchHit.TYPES`). No branch reads
   `secret`, `identity` or `user`; one test checks it on the SQL text, another in the database.
4. **Result**: the contract's `Result{type, result}`, unchanged; `result` is a **summary** (`id`, `name`,
   `description`, and `project_id` / `layer_id` / `database_id` to build the link), not the full
   object. The contract does not change (`Result.result` is a free object).
5. **Hostile input**: the term never enters the SQL text. Words are reduced to
   `[\p{L}\p{N}_]+` (8 at most) before forming the `tsquery`, bound as a parameter; the `ILIKE` pattern escapes
   `%`, `_` and `\`. Empty term: 400 `MISSING_PARAMETER`; more than 200 characters: 400.
6. **MCP tool**: `search` returns (condition 5); the count of ADR 0022 and its successors gains one
   read tool.

## Consequences

- Proof (condition 4): `SearchContextTest`, in the real context: the administrator finds the eight
  types and never a secret or an identity carrying the term; a reader of one project only sees that
  project and its jobs, not the neighboring project, even when the term is only in the description; a
  user without assignment sees nothing; a tenant sees nothing of another; metacharacters
  taken literally.
- Cost: a sequential scan of the tenant's eight tables per query, without index. Sufficient at
  the scale of a tenant (a few thousand objects). Beyond that, expression GIN indexes on the
  same `to_tsvector`s are added by a changelog, without changing the code.
- An object whose permission is carried by a group assignment is seen by the group members:
  that is `hasAnyPermissions`, the same path as the routes.

## What would change our mind

- A need to search in the CONTENT (files, notebook cells, table columns): that is a
  different index, to be decided with the RAG of ADR 0035, not an extension of this one.
- A volume where the scan exceeds 200 ms: GIN indexes first, an external engine never without rewriting
  the conditions of ADR 0026.
