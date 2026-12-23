# ADR 0032 — One Iceberg schema per project: options to move off "one warehouse = the whole tenant"

**Date**: 2026-10-03 · **Status**: **replaced by [0084](0084-iceberg-rest-catalog-lakekeeper.md) §4.6 (option B′)** on 2026-10-19 (Vincent's decision); the recommendation "A until then" remains true **up to step 5 of §5 of 0084**; option B becomes "B′ on Lakekeeper" (one sub-namespace `t_<tenant>.p_<short id>` per project) · **Scope**: `backend/app`
(`system.sql`, `system.iceberg`, catalog RBAC), `pull-secrets-and-files` template, `deploy/graal`
(Trino rules), console (SQL screen) · **Amends, if adopted**: [ADR 0029](0029-iceberg-rest-facade-in-graal-api.md) §4 and §7 ·
**Closes, if adopted**: debt 42 of `backend/CLAUDE.md`

## Context

ADR 0029 §7 records for v1 that **one `trino` warehouse covers the whole tenant**: a single Iceberg
schema `t_<tenant>` holds all the tables, whichever project writes them. Consequences
measured as of 2026-10-03:

- **SQL**: whoever can query the warehouse (`/datawarehouse/read`) reads all the tenant's tables;
  the SQL screen says so (`data.sql.scopeTenant`).
- **Iceberg facade**: a run reads and writes all of `t_<tenant>` with its job's identity; the permission
  is `/catalog/read|edit` **on the tenant** (explicit Catalog Reader/Contributor role since the
  review of 2026-10-02: the Tenant Member no longer has it).
- **Storage**: the STS session policy (ADR 0029 §5) bounds a run to `t_<tenant>/`, not to
  a project.

For a mid-sized company or a local authority, two projects of the same tenant (HR and finance, for example) must
not read each other. That is debt 42. This record sets out the options. Vincent decides.

What is fixed and respected by the options: a tenant never reads another tenant
(plan check, uniform refusal, ADR 0029); no S3 key goes to a run (STS + bucket
policy); the REST contract only evolves additively; Trino has only one schema level.

## Options

### A — Status quo: one schema per tenant (current v1)

Nothing changes; isolation between projects goes through distinct tenants.

- **Cost**: none.
- **Migration**: none.
- **Iceberg facade**: unchanged.
- **Limit**: a customer who wants to isolate two teams must create two tenants (two realms,
  two billings, two catalogs). Acceptable for a pilot, not for a multi-department mid-sized company.

### B — One schema per project, plus one shared schema per tenant

Each project gets its schema `t_<tenant>__<project>`; `t_<tenant>` remains the tenant's **shared**
schema (reference data, demo data).

- **Name**: `t_` + tenant identifier + `__` + short project identifier, reduced to
  `[a-z0-9_]`, 63 characters at most. Project identifiers are UUIDs: a short, stable
  identifier is needed (first 8 characters of the UUID + collision check at
  creation), otherwise the name overflows. `TenantSchemas` becomes `Schemas.of(tenant, project)`.
- **`trino` warehouse**: it carries a **scope** (`tenant` or `project:<id>`). The plan check and
  the column origin check admit the set {project schema, shared schema read-only}.
  Writing remains forbidden by SQL (read-only).
- **RBAC**: `/catalog/read|edit` on the **project** (Catalog Reader/Contributor set on the project);
  on the tenant, it only gives the shared schema.
- **Iceberg facade**: the admitted namespace depends on the **run**: the run token already carries the job,
  hence the project; the run writes `t_<tenant>__<project>` and reads `t_<tenant>`. `config` returns both
  namespaces; `guardNamespace` admits those two only.
- **Storage**: prefix `t_<tenant>__<project>/`; the STS session policy lists the project's
  prefix (read and write) and the shared one (read-only: `s3:GetObject` and `ListBucket`).
  Location guards on commit follow the project prefix.
- **Cost**: M to L, on the order of 4 to 6 days:
  - SQL and plan check: 1 d;
  - facade, STS, guards: 1.5 d;
  - RBAC and seed: 1 d;
  - console (choice of warehouse scope, label): 0.5 d;
  - k3d proofs (two projects, cross refusal SQL and run) and RGW: 1 d.
- **Migration**: existing tables stay in `t_<tenant>`, which becomes the shared one.
  Moving a table to a project is a `renameTable` of the JDBC catalog (metadata only),
  but its files stay under `t_<tenant>/`. So they must either be copied (CTAS under the
  new schema, then deletion), or the old prefix admitted for reading for that table: we
  prefer the copy, explicit and dated, by an administration tool and not on the fly. No
  automatic migration.
- **Contract**: additive. A `scope` option on the warehouse is needed, and `project_id` in the read
  response.

### C — One schema per tenant, per-table ACL

A single schema; each table carries its owning project (graal metadata), and a per-table
permission is checked by the plan check, the facade and Trino rules.

- **Cost**: L, on the order of 6 to 8 days.
  - A table → project registry must be kept, synchronized with the Iceberg catalog: a table
    created by Trino or by the facade must enter it at creation, hence hooks in both
    places.
  - Trino rules (`rules.json`) must be generated per table, reloaded at each creation.
- **Migration**: attach each existing table to a project (manual).
- **Iceberg facade**: each `loadTable`/`commit` consults the registry; the table list is
  filtered.
- **Storage**: the STS session policy cannot follow a per-table ACL without listing each
  table prefix; it gets long and changes at each creation. That is fragile.
- **Limit**: the boundary is not an object of the engine, and a missed synchronization lets
  a table leak. That is the opposite of the "durable and reliable decision" rule.

### D — One Trino catalog per tenant, schemas per project

Trino dynamic catalogs (one `iceberg_<tenant>` catalog per tenant), with per-project
schemas inside.

- **Cost**: L to XL. It requires dynamic catalogs (experimental in Trino 483), one
  configuration per tenant, and restarts or a reload at each tenant creation.
- **Benefit**: it would also open up "the tenant's object storage" of ADR 0020 §1 (one S3 account
  per tenant), currently set aside.
- **Limit**: it depends on an experimental Trino feature. Not to be adopted before it is
  stable.

## Recommendation (for Vincent's decision)

> **Settled on 2026-10-19 by [ADR 0084](0084-iceberg-rest-catalog-lakekeeper.md) §4.6**: B becomes
> **B′ on Lakekeeper** (sub-namespace per project, OpenFGA grant, no file copy). A remains the
> rule until step 5 of the switchover plan of 0084. The text below is that of 2026-10-03.

**B**, when a customer asks for isolation between projects of the same tenant, and not before.
Until then, **A** remains the rule, displayed in the SQL screen.

B relies on boundaries that the engine and the storage can enforce on their own: Trino schema,
Iceberg namespace, S3 prefix under an STS session policy. It reuses everything that was proven
on 2026-10-02 (plan check over a set of schemas, uniform refusal, STS on a real RGW). C
rests the isolation on an application registry to be kept synchronized; D on an experimental
feature.

## What would change our mind

- A customer who requires **per-table** isolation within a same project: C, or better, secured
  views per project on top of B.
- Stable dynamic catalogs in Trino, plus a need for per-tenant S3 accounts: D.
- A schema name length limit that would break B's convention for real
  identifiers: move to a project → schema mapping table, held by graal.
