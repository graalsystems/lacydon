# ADR 0123 — The catalog and glossary as MCP resources

**Date**: 2026-11-19 · **Status**: proposed · **Scope**: MCP server (`web/apps/mcp/src/resources.ts`),
read-only, no change to the REST contract · **Completes**: ADR 0081 (MCP catalog) and the catalog's
governance layer (contract 929e8437).

## Context

The MCP server exposes the catalog through **tools** (`search_catalog`, `get_table`, `list_glossary_terms`…):
an agent calls them during a conversation. A **knowledge base** does something else: it copies what
a server publishes, indexes it, refreshes it on a schedule and cites it. The MCP protocol has
**resources** for this (`resources/list`, `resources/read`), which the graal server did not expose. Tranibor, a standalone
product, now reads the resources of any MCP server declared as a connector (its ADR 0191): without
resources on the graal side, nothing from the catalog reaches its bases, and neither product must name
the other.

## Decision

1. **Each table and each glossary term is a resource.** URI `graal://catalog/<layer>/<database>/<table>`
   (the `technical_name`s, which graal-api resolves) and `graal://glossary/<id>`, type `text/markdown`. The `name` is
   `<layer>.<database>.<table>` or `glossary.<id>`, the `title` the display name.
2. **The list is complete, or it fails.** A reader removes from its base what the list no longer carries: a
   truncated list would erase documents there. A Spring page is followed up to its last page (100 at most);
   beyond 5,000 resources, `resources/list` is an error that says so.
3. **Version**: the `updated` returned by graal-api, in `annotations.lastModified`; without it, the reader rereads and
   compares the fingerprint.
4. **The document**: an Open Knowledge Format header (`type: Table` or `GlossaryTerm`, `title`, `tags`,
   `owner`, `sources`), then the description, the `qualified_name` and the sample query, the owner, the
   certification, the quality of the last run, the glossary terms and the table of columns (type, nullability,
   classification, description). A table `dropped` or certified `deprecated` is `status: deprecated` (a reader
   no longer serves it); a `certified` certification becomes `verified` (by, on).
5. **Nothing secret**: neither location (`uri`, `public_uri`) nor Iceberg property enters the document; the
   rest goes through `scrubCatalog`, as for `get_table`.
6. **Permissions**: resources are read under the session's identity, like tools; graal-api filters what
   it can read. They are served to every profile (they are reads) and only call `GET`s of the
   contract, which `test/contract.test.ts` checks (`RESOURCE_OPERATIONS`).
7. **An unknown resource** (absent table or term, key that is not a catalog name) answers the protocol's
   code `-32002`, with no call other than the one that returned 404.

## Consequences

- A knowledge base plugged into this server (Tranibor, or any reader of MCP resources) copies the
  catalog and the glossary, and follows them: an added table arrives, a removed table leaves, a deprecated
  table stops being served.
- The count of **tools** does not change (ADR 0081): resources are not tools.
- A list costs one call per layer and per database; a table read, two (the table, its columns).

## Alternatives rejected

- **An `export_catalog` tool**: a generic reader does not know it; resources are the protocol's
  mechanism.
- **Pushing to the knowledge base**: graal would have to know a third-party product and its tokens; it is up to the
  reader to pull.
