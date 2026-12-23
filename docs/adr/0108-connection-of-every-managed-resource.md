# ADR 0108: Every managed data resource has its connection, and a connection designates the managed resource it reaches

**Date**: 2026-11-04 · **Status**: proposed (Vincent's feedback of 2026-11-04 on prod, tenant `example`,
project client360) · **Completes**: [ADR 0071](0071-data-connections-of-a-project.md) (data connections of a project),
[ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) (managed warehouses, pinned TLS),
[ADR 0096](0096-permissions-on-data-resources.md) (permissions of data resources) · **Does not touch**: graal-api's
anti-SSRF guard (`DestinationPolicy`, `graal.connections.allowed-cidrs`), the egress NetworkPolicy.

## Context

Two findings of 2026-11-04 on `app.graal.systems`:

1. **(bug)** The `client360-base` connection (postgresql, host `dw-4c69…adb.graal-client360.svc:5432`, database `analytics`,
   user `dbt`) targets the MANAGED warehouse `client360-analytics-graal` of the same tenant. Its Explore tab answers
   "host is not allowed (graal-api refuses private, loopback and cluster addresses unless the operator opens them:
   graal.connections.allowed-cidrs)", and its summary says "No encryption" although the warehouse serves pinned TLS.
   A connection only knew its host: `*.svc` is refused by the user destination rule, and
   opening it with `allowed-cidrs` would open the whole cluster.
2. **(feature)** "Any creation of bucket, stream, warehouse… must create a connection and be linked to it."

## Decision

1. **A connection DESIGNATES the managed resource it reaches, by its id**: never by its host name, never
   by a `*.svc` allow list. Additive fields (`NON_EMPTY`) of `DataConnection`: `data_warehouse_id`
   (postgresql, mysql, mariadb, trino), `stream_id` (kafka, pulsar); `bucket_id` (s3) existed. The warehouse is read
   within the tenant of the CALL and under the caller's permission to read it (`/datawarehouse/read`), at creation and at
   EVERY test or inspection. Host and port are those of the warehouse (set by the server, those of the body are
   replaced); graal-api reaches it through the managed warehouse policy (`DestinationPolicy.managed`: exactly
   `dw-<sig40 of THIS id>.<namespace>.svc`, namespace neither of the platform, nor of runs, nor `kube-*`) and in
   **verify-full pinned on the warehouse certificate** (`ExternalJdbc.pinned`), whatever `ssl_mode`. A managed
   database predating TLS (without a certificate) keeps the connection's `ssl_mode` until its next `start`.
   - Refused, guard intact: the SAME host without `data_warehouse_id` ("host is not allowed"); the id of a
     warehouse of ANOTHER tenant (400 `DATAWAREHOUSE_NOT_FOUND`, like an unknown `bucket_id`); an external warehouse
     or a schema of the platform Trino (400: it is not a managed resource); another engine; a stored warehouse
     host that would target another service or a forbidden namespace.
   - `client360-base` is repaired by a PATCH (`add /data_warehouse_id`); it keeps its user `dbt` and its secret.
2. **Every MANAGED data resource attached to a project has ONE platform connection** (`managed: true`) in
   that project, linked both ways: the connection carries the resource id, the resource returns
   `connection_id` (detail, creation, modification; not the list, so as not to add one query per row).

   | Resource                                | Connection                                                         | Credentials                                  |
   | --------------------------------------- | ------------------------------------------------------------------ | -------------------------------------------- |
   | Managed PostgreSQL / MySQL / MariaDB database | same type, Service host, warehouse database, `ssl_mode=require` | READ-ONLY account `graal_ro`              |
   | Dedicated Trino, Starburst              | `trino`, coordinator host and port                                 | read-only account `graal_ro`                 |
   | Managed Kafka / Pulsar stream           | `kafka` / `pulsar`, bootstrap address of the Service               | none (the engine has no authentication)      |
   | Managed bucket (`ManagedS3Uri`)         | `s3` + `bucket_id`                                                 | none (the bucket carries its keys)           |

   The read-only password is **copied** into a secret of the connection, created as system, sealed by the
   vault ([ADR 0015](0015-tenant-secrets-are-encrypted-in-the-database.md)) and bound to the project and the destination
   (`graal.systems/project`, `lowcode-host`, `graal.systems/connection`) like any connection secret. No response
   carries a value (not even at creation: `secret_id` only), no log either (error classes and
   counts). The superuser never leaves the customer's namespace. The secret of the platform connection
   is opened as system (like a warehouse password): the permission that counts is the one on the resource.
   The types `trino`, `kafka`, `pulsar` are not declared by hand (400): graal creates them. Test and inspection
   of a `trino` connection go through the warehouse's SQL path (`queryDataWarehouse`, warehouse policy and
   certificate, permission to read it); of a stream, the test reads the engine state and inspection answers **501**
   `connection.kafka.inspect` / `connection.pulsar.inspect` (listing topics is not served).

3. **Life cycle.** Creating the resource: the connection is created AFTER the resource commit (outside its
   transaction); a failure does not undo an already deployed resource, it is logged and caught up (point 4).
   Modification: attached, the connection appears; detached, it goes; moved to another project, it follows. **Resource
   without a project: no connection**: a connection is an object of a project, there is no project to file it in.
   **Deletion: the connection and its secret go with the resource** (chosen over the "named orphan": a
   platform connection without a resource reaches nothing, and keeping it would keep a copied secret alive with no
   purpose). A USER connection that designates the resource remains, and its test then answers 400
   `DATAWAREHOUSE_NOT_FOUND`, never a fallback to the ordinary rule. Only the name,
   description, schema and path of the platform connection change (otherwise explicit 400) and it cannot be deleted by hand while its
   resource exists (400); a row left orphaned can. Uniqueness by the database: partial unique indexes
   `(tenant_id, data_warehouse_id|stream_id|bucket_id) where managed`.
4. **Catch-up of existing resources** (including `client360-analytics-graal` in dev and prod): at startup, on the
   LEADER replica, once per process (`ManagedConnectionsReconciliation`, `graal.connections.managed.reconcile-on-startup`,
   true by default, bounded by `…reconcile-timeout`, PT10M). Idempotent; count log. No administration
   route (it would have added an operation to the contract); no hand-written SQL.

## Consequences

- Additive contract: `DataConnection.{data_warehouse_id, stream_id, managed}`, `type` +`trino`/`kafka`/`pulsar`,
  read-only `connection_id` on `DataWarehouse`, `Stream`, `Bucket`. No operation added.
- Changelog `db.changelog-job-updates-2026-11-04-connection-resource.xml` (additive columns, unique indexes).
- Each managed database connection consumes one secret of the tenant's `secrets.max` quota.
- **Not covered**: a RUN that uses the connection of a managed database encrypts (`ssl_mode=require`) without pinning the
  certificate (Sqoop and low-code would verify against the public store, which the self-signed certificate does not
  pass); pinning in runs is a follow-up. The platform connection of a stream is not used by any
  run type today.
- Tests: `JdbcConnectionProbeManagedTest` (policy, pin, refusals), `ManagedConnectionsTest` (creation, uniqueness,
  project, deletion, catch-up), `ManagedConnectionContextTest` (real context: linking both ways,
  same host without reference refused, other tenant refused).

## What would change our mind

- A need for a connection to a managed warehouse of ANOTHER tenant (sharing between tenants): it would go through an
  explicit delegation, never through the host.
- Runs that pin the warehouse certificate: the `ssl_mode` of the platform connection would move to `verify`.
- A secrets quota cost judged troublesome: the connection could designate the warehouse's own secret instead
  of a copy, at the price of a special binding rule on the runs side.
