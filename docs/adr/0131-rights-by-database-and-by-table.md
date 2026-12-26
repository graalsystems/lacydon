# ADR 0131 — Rights by database and by table

**Date**: 2026-12-24 · **Status**: proposed · **Scope**: backend (data catalog, IAM, search, SQL on the dedicated
Trino) · **Completes**: ADR 0043 (search), ADR 0096 (rights on data resources)

## Context

Catalog rights were checked on the layer or on the whole organization. An organization that wanted one team to
read one table had to open the whole layer, and in SQL the dedicated engine asked for the right on the
organization. The documentation said rights went down to the table.

## Decision

1. **One resource type, `catalog`.** Its identifier is a layer, a database or a table. The right on a table is
   the union of the assignments on the organization, the layer, the database and the table. There is no deny.
2. **One question to the rights service**: `grantedResources(tenant, resource type, permission)` answers "all"
   or a set of identifiers, with one query per principal (user and groups, or machine client). Lists and
   searches filter with it in SQL, before their limit.
3. **Visibility goes up, rights go down.** A layer or a database is listed when the caller reads it or
   something inside it; a table only when it is readable. Reading what is not readable answers as an
   unreadable layer does. Editing or deleting a table takes the edit right on the table or above; creating a
   table, on its database or above; creating a database or editing a layer, on the layer.
4. **Sharing**: an assignment may name a database or a table. Whoever may share a layer may share what it
   contains. Deleting a database or a table forgets the assignments on it; a table that the engine dropped keeps
   them and grants nothing in SQL.
5. **SQL on the dedicated Trino.** With the right on the organization nothing changes, not even one query to the
   database. Without it, a statement runs when **every table it names** is readable:
   - the names are read from the statement with the engine's grammar (`io.trino:trino-grammar`, the version of
     the engine image), before any connection. The IO plan alone is not enough: the planner removes a table that
     cannot contribute (`WHERE false`, `LIMIT 0`), and the engine's answer would then tell whether it exists;
   - the IO plan and the output origins are then checked as well, which is what unfolds a view;
   - tables are written `catalog.schema.table` in the lake catalog. Table functions, inline functions, session
     properties and anything the parser cannot read are refused;
   - an unreadable table, an unknown one, another catalog, `information_schema`, `system` and the metadata table
     of an unreadable table get **one refusal**: one code (`DATAWAREHOUSE_TABLE_FORBIDDEN`, 403) and the same words
     whether the table exists or not. It names the first such table of the text, as the caller wrote it; a table the
     text does not name (behind a view) is never named;
   - `SHOW TABLES`, `SHOW COLUMNS` and `GET /datawarehouses/{id}/tables` answer with the readable tables only.
6. **Listing the lake works for whoever reads the whole of it.** It failed on a dedicated engine: the account that
   reads the lake has no right on the `system` catalog, where the driver's metadata calls look. Tables and columns
   are listed by statements instead, and `GET /datawarehouses/{id}/tables` gives everybody the name a query writes,
   `catalog.schema.table`. Such a reader's session starts in the tenant's schema, so `SELECT * FROM sales` works as
   it does in a `CREATE TABLE AS`. A restricted session keeps no default: a name the check misread would reach
   nothing.
7. Previews, snapshots and statistics of a table follow the right on the table.
8. **The engine asks the catalog** through an input port of the catalog context (`TableAccessInputPort`): may
   this principal read this engine table, and which engine tables may it read. Other contexts reach it through a
   bridge.

## What does not change

SQL jobs, `CREATE TABLE AS`, Spark, Python, notebooks and low-code pipelines run with storage access that is not
divided by table: they read the whole lake or nothing, with the right on the organization. The REST catalog is
not told about database and table rights. Lineage stays visible by layer. The schemas that remain on the former
shared Trino keep their rule, the right on the data warehouse.

## Consequences

- A principal limited to tables writes three-part names in SQL; the refusal says which name of theirs stopped the
  statement.
- The trino-grammar version must follow the engine image.
- Views of the REST catalog are disabled on the dedicated engine
  (`iceberg.rest-catalog.view-endpoints-enabled=false`), and a view is not a catalog table: a restricted
  principal is refused it by name.

## Follow-up of 2026-12-26: what a project grants is told on what it contains

`GET /permissions` asked about oneself answered what is held on a job and on the organization, while its checks
also accept what is held on the project of the job. A member whose rights come from the project was told less
than the API let them do, and a console that draws its buttons from this route refused them.

For a job, a workflow, an experiment, an endpoint and a workspace, the answer now adds the permissions on the
resource that its checks accept from the project, and only those (`ProjectHeldPermissions`). The patterns held
on the project are not passed on: `/*` or `/job/*` would promise the sharing of a job, which looks at the job
alone. `/run/cancel` is no check of its own: it is told when the right that cancelling takes is held, the edit
right on the job or the workflow, or the delete right on the project. Each entry is asked of the enforcement
itself, so groups and organization roles count as they do there. The checks did not change, nor did the answer
about another principal.

A check that starts or stops accepting the project changes its line in `ProjectHeldPermissions`.
