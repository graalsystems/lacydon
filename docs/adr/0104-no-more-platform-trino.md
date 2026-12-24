# ADR 0104: No more platform Trino: a Trino is dedicated, instantiated by the customer

**Date**: 2026-11-04 · **Status**: accepted in principle (Vincent, 2026-11-04: "We had said that Trino
was no longer shared by the whole platform, but instantiated by the customer if they choose."); lots 1 to 4 to do ·
**Amends**: D-O12 ([ADR 0021](0021-design-decisions-of-09-27.md)), [ADR 0020](0020-iceberg-jdbc-catalog.md) §3,
[ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) lot 2 ("without `infrastructure_id`, schema of the
platform Trino"), D1 of `docs/review/2026-09-28.md` ("Iceberg + Trino SQL": SQL remains in v1, through a customer
Trino), `docs/strategy/v1-scope.md` (line "Trino warehouse: chart component") · **Does not touch**:
ADR 0087 (Polaris as master), the lake's RGW accounts.

## Context

A `trino` warehouse without infrastructure is today an `iceberg.t_<tenant>` schema of the Trino deployed by the
chart (`graal-trino-coordinator`, dev and prod), shared by all tenants. Isolation between tenants there relies on
a graal-api check (IO-type EXPLAIN), Trino reading Polaris under a platform principal
(`trino-catalog`, `CATALOG_MANAGE_CONTENT`). Since ADR 0100 (lot 2), a `trino` WITH infrastructure is a
DEDICATED Trino in the namespace of a trusted infrastructure of the customer, but it only serves `tpch`: the customer's lake is not
open to it. Recorded on 2026-11-04: two platform schemas exist (dev `warehouse-dev`, tenant Énergie
demo; prod `dwh-prod`, tenant Admin tenant, one SQL job).

## Decision

1. **There is no more platform Trino.** A managed `trino` warehouse requires `infrastructure_id`: it is a dedicated
   Trino (ADR 0100, lot 2), instantiated by the customer on their trusted and private infrastructure, at their own cost in
   resources. Without `infrastructure_id`: **501 `feature_disabled`** (`datawarehouse.trino-platform`), never a 404,
   never a schema. Contract unchanged (the 501 of `createDataWarehouse` is already declared).
2. **The dedicated Trino reads ITS tenant's lake**: `iceberg` catalog through graal-api's Polaris relay, under a
   principal specific to the warehouse that only receives the graal permissions (`/catalog/read`, `/edit`) on `t_<tenant>`,
   and STS credentials vended per table, bounded to the namespace prefix. Isolation relies on Polaris and STS;
   graal-api's EXPLAIN check remains as defense in depth. No access to `CATALOG_MANAGE_CONTENT`, no
   REST view. Engine network egress: graal-api (relay) and the RGW as a /32 `ipBlock`, nothing else.
3. **"The tenant's Trino"** replaces "the platform Trino warehouse" everywhere: SQL editor, `table` output
   of SQL jobs (second write account, limited to `t_<tenant>`), catalog preview, AI assistant, MCP
   `query_sql`. If there are several, the oldest running one; if there is none:
   - SQL editor: the tenant's JDBC warehouses remain queryable; the lake shows "no SQL engine on the
     lake: instantiate a Trino" (501 `datawarehouse.trino-platform`, without red);
   - catalog: list, schemas, snapshots and statistics unchanged (Polaris); preview and min/max bounds in 501
     `catalog.preview` (existing behavior);
   - SQL job `output=table`: explicit 400; `output=file` on a JDBC warehouse unchanged;
   - MCP and assistant: explicit error inviting to create a Trino.
4. **Cost for the customer**: at minimum a coordinator alone (`number_workers: 0`) of a type with at least 1 vCPU /
   2 GiB, guaranteed (requests equal to limits), without volume; with one worker, 2 vCPU / 4 GiB (measured from the
   sizing of `graal-client360`). Counted in `runs.cpu.max` / `runs.memory.max` while running, released by
   `stop`; billed like a dedicated engine (`UsagePeriods`). The platform frees 250m / 1 Gi of requests and 1 CPU /
   2 Gi of limits per environment.
5. **Out of scope**: the RGW users `graal-trino-dev` / `graal-trino-prod` are the LAKE account (AssumeRole
   of Polaris, Iceberg facade, trust of the `graal-iceberg-tenant*` roles) and the RGW Lua exception serves the
   facade's policy: neither is removed. Their renaming to `graal-iceberg-*` goes to the v1.1
   backlog.

## Migration in lots

| Lot | Content | Exit condition |
|---|---|---|
| 1 | Creating a `trino` without infrastructure answers 501; console without "Trino (platform)"; existing schemas readable | `mvnw verify`, `OpenApiContractCoverageTest`, test of the 501 |
| 2 | Dedicated Trino connected to Polaris (decision 2) and "the tenant's Trino" (decision 3); dedicated Trino form in the console; operator's infrastructure PR: engine Role, quota and egress for `graal-demo` (dev) and a prod namespace | on **dev**: reading a table of the tenant OK, of another namespace refused, preview, `query_sql`, CREATE TABLE AS |
| 3 | Per schema: dedicated Trino created, jobs repointed, old row deleted (no DROP: data stays in Polaris) | sas-energy demo replayed on dev; `dwh-prod` migrated or deleted (Vincent) |
| 4 | Removal: `deploy/graal/templates/trino.yaml`, `trino:` block of the values, `graal.datawarehouse.trino.*`, `TrinoTokens`, platform branch of `JdbcDataWarehouseSqlAdapter`, Polaris client `trino-catalog`, layer 11 of `check-charts.sh`, Trino of `dev/k3d`; JDBC catalog init moved out of Trino's init container; Infisical keys `TRINO_JWT_KEY`, `TRINO_SHARED_SECRET`, `POLARIS_TRINO_CLIENT_SECRET` removed, `TRINO_S3_*` kept | `check-charts.sh` green; no more `graal-trino-*` pod on dev then prod (sync by Vincent) |

## Consequences

- A tenant without a Trino no longer has SQL on its lake: it is a customer choice, not an outage.
- The website and the gap register: F5.2 "Trino federated SQL" becomes "proven on the platform Trino
  (dev, prod); dedicated Trino proven on k3d" until the proof of lot 2 on dev.
- Lot 4 only starts after the sales demo has been replayed on dev: a proof on k3d is not enough.
