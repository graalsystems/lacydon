# ADR 0020 — Tables are Iceberg, with a JDBC catalog in graal's PostgreSQL

**Date**: 2026-09-27 · **Status**: accepted (Vincent's decision) · **Scope**: warehouse (Trino, `dwh.*` templates),
catalog (`meta`), `spark-py`, `python` and `jupyter` images, `deploy/graal` chart

## Context

The warehouse is broken in two ways (review of 27/09, §1 "Warehouse / catalog"):
- its code expects a **Thrift** Hive metastore that does not exist (`dwh.*`, `metastore.proxy.*` templates);
- the site promises a **"file"** metastore, a mode that Trino 483 does not document.

graal's catalog (layers, databases, tables, fields), for its part, is a manual CRUD with no link to
the data. There is **no** SQL query operation in the contract.

Yet the 2026 market has aligned on an open table format:
- OVHcloud Data Platform, IOMETE and Cloudera are on Iceberg;
- it is also the reversibility argument of the Data Act.

## Decision

1. **Tables are in Apache Iceberg**, on the tenant's object storage.
2. **The Iceberg catalog is a JDBC catalog** living in graal's PostgreSQL: a dedicated
   schema, per tenant. It adds no service to host. Trino (`iceberg` connector,
   `iceberg.catalog.type=jdbc`), Spark (`iceberg-spark-runtime`) and PyIceberg all read it.
3. **Trino is a component of the `graal` chart**, in the `graal` namespace, not a `graal-run` workload:
   - Harbor image;
   - PSA restricted;
   - no Ingress;
   - reached by graal-api and by runs, through the run NetworkPolicy ([ADR 0019](0019-one-networkpolicy-per-run.md)).
4. **graal's catalog synchronizes with the Iceberg catalog** at the end of a run. The fields of a
   table written by a job appear without manual entry. Per-resource RBAC applies, with the
   `Catalog *` roles already seeded.
5. **Contract addition**: `POST /datawarehouses/{id}/queries`, read-only, with enforced `LIMIT` and
   timeout. It comes with an MCP tool `query_sql`. This change is additive (rule 2
   of `CLAUDE.md`).
6. The existing Hive formats (external Parquet or ORC tables) are read by Trino's `hive`
   connector, on the same catalog, **read-only**. Hive → Iceberg migration is a documented
   procedure, not a v1 feature. The Hadoop bridge reuses it.

## Consequences

- We remove the `metastore.proxy.*` templates, the Thrift paths of `dwh.*` and the dependency on
  `metastore-endpoint`. The anti-NPE guard of `HiveMetastoreKubernetesJobEnricher` must come
  **before** the first Spark run.
- The `spark-py`, `python` and `jupyter` images embed the Iceberg runtime and PyIceberg, with
  pinned versions, compatible with each other and with Trino.
- Acceptance test:
  - a Spark job writes an Iceberg table;
  - Trino reads it;
  - the graal catalog shows its fields without a manual call;
  - the query of act 5 of the demo answers in under 5 s on the seeded stack.
- Trino notes that the JDBC catalog is less battle-tested than REST under concurrent writes: write
  concurrency on a same table is covered by a test.

## What would change our mind

- Intensive concurrent writes, or fine-grained governance at the catalog level (credential
  vending). We would then move to a **REST** catalog (Lakekeeper, Polaris) behind the same API;
  the switchover is an engine configuration change, not a data change.
- A customer whose existing estate is a Hive metastore they cannot leave: we would read it through
  federation, never by rehosting it.
