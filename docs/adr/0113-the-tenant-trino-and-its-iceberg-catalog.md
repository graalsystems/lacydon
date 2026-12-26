# ADR 0113: The tenant's Trino: the oldest running dedicated Trino, connected to Polaris under its own principal

**Date**: 2026-11-07 · **Status**: proposed · **Scope**: backend (lot 2 of [ADR 0104](0104-no-more-platform-trino.md)) ·
**Completes**: [ADR 0087](0087-iceberg-catalog-polaris-rather-than-lakekeeper.md) (Polaris as catalog master), [ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) (dedicated engines).

## Context

Lot 1 of ADR 0104 removed the creation of the platform Trino. An engine is needed that serves the tenant's lake
(SQL editor, `table` output of SQL jobs, catalog preview, AI assistant) and that engine must only be able to read and write
within the namespace `t_<tenant>`.

## Decision

1. **"The tenant's Trino"** is the tenant's oldest DEDICATED Trino (not a Starburst) in state `running`
   (`DataWarehouseManager#findTenantTrino`). Without it: 501 `catalog.preview` (preview, bounds), explicit 400 for `output=table`,
   explicit error for the assistant; the SQL editor keeps the existing platform schemas until lot 3.
2. **One Polaris principal per warehouse** (`<tenant>~engine-<id>`), created at creation and at startup, deleted with
   the warehouse, holding only the permissions `/catalog/read` and `/catalog/edit` on `t_<tenant>` (never CATALOG_MANAGE_CONTENT).
   S3 credentials are vended per table by Polaris (STS).
3. **Engine authentication**: `client_credentials` with graal-api's OIDC issuer. The secret is no longer a deterministic,
   never-rotated HMAC (review of 2026-11-07, point 4): it is derived by **HKDF-SHA256** (label `engine-secret`,
   never the raw private key) from the (tenant, warehouse) pair AND a **generation** stored on the warehouse row
   (`s_system.datawarehouse.engine_secret_generation`, additive changelog). At the `start` of a STOPPED engine, the generation goes up,
   the engine Secret is rewritten (patch): the old secret is refused from the response on (401). Never in a manifest
   (Secret read by `secretKeyRef`). Warehouse deleted: 403 at issuance, already issued token refused by the relay, roles of the
   orphan principal removed by reconciliation. The relay only accepts the engine token for ITS tenant.
4. **Writing** (`CREATE TABLE AS` of a SQL job): the engine's `graal_writer` account, whose file-based rules bound
   writing to the schema `t_<tenant>`.
5. **Network**: engine egress = graal-api relay + RGW as `/32`, plus the existing DNS and intra-engine, nothing else.
   Since 2026-12-25 the addresses of the storage follow its name (follow-up 4).

## Consequences

- Rotating the signing key invalidates the engines' secrets: stop then restart the engines (startup rewrites the Secret).
- Accepted limits (as of 2026-11-07; the first two lifted on 2026-11-10, see "Follow-ups done"): a RUNNING engine
  is not rotated (only a stopped engine is); the password of the `graal_writer` account (derived without generation) and
  `password.db` are not rewritten; the launcher's permission on the lake is checked at `checkDefinition` and `prepare`, not at
  `start` (which runs as `runAsSystem`).
- Permissions: `queryDataWarehouse` on an engine connected to the lake requires `/catalog/read` of the caller; `output=table` requires
  `/catalog/edit` and `/catalog/read`, `mode=replace` in addition `/catalog/delete`. The `${username}` account does not have `iceberg`;
  on the Trino side the write account only has SELECT, INSERT, OWNERSHIP. On the Polaris side, the engine kept `read` and `edit`
  (roles `t_<tenant>__read|edit`, shared with graal tokens); since 2026-11-10 it has its own role (follow-up 1).
- the operator's infrastructure: the engine Role must also grant `patch` on Secrets (rewriting the secret at startup).
- The engine must exist for its token to be issued (`EngineDirectory`).
- Review of 2026-11-07: `graal-api` reads the lake of a dedicated engine under an INTERNAL account `graal_reader` (password derived like
  `graal_writer`, never returned, SELECT only on `iceberg` / `t_<tenant>`), only AFTER the check of the caller's `/catalog/read`;
  the preview of a lake table (`allowsPreview`) follows the same rule. The engine token carries the `graal_gen` claim (secret
  generation): the relay refuses a token of a stale generation. The token endpoint answers a uniform 401 (tenant or warehouse absent,
  wrong secret): no enumeration oracle. A SQL run freezes the warehouse validated by `prepare` and `start` re-reads it by id.
- ALREADY deployed engines must be RECREATED: their `password.db` and their rules do not have the `graal_reader` account, reading the lake
  would fail there until then (since 2026-12-25 a restart is enough, follow-up 5).
- the operator's infrastructure: the engine Role grants `patch` on Secrets (rewriting the secret at startup and at rotation); to be carried in the infra PR.
- On the operator's infrastructure side: engine Role, quota and egress (relay + RGW) to be described in a separate PR.

### Follow-ups done on 2026-11-10 (code and tests; nothing proven for real)

1. **The engine's own Polaris role** (done). The principal `<tenant>~engine-<id>` holds its ONLY role
   `t_<tenant>__engine-<id>` (principal role and catalog role of the same name): `NAMESPACE_LIST`,
   `NAMESPACE_READ_PROPERTIES`, `TABLE_READ_DATA`, `TABLE_CREATE`, `TABLE_WRITE_DATA` (the CTAS of `output=table`) and
   `TABLE_DROP` (`mode=replace`), all on `t_<tenant>`, none on the catalog, neither `NAMESPACE_CREATE` nor
   `CATALOG_MANAGE_CONTENT`. Created (or repaired, exact permissions) at creation, at startup and at token issuance;
   deleted with the warehouse; reconciliation repairs it for an existing warehouse, deletes it for a vanished warehouse
   (orphans) or a vanished tenant, and removes any holder set outside graal. The roles `t_<tenant>__read|edit`
   remain for graal tokens: an engine from before loses them at reconciliation (after receiving its own) or at its
   next token. The check of the LAUNCHER's `/catalog/edit` and `/catalog/delete` is still done by graal-api.
2. **Rotation of `graal_writer`, `graal_reader` and `password.db`** (done). Both passwords are derived from
   `engine_secret_generation` (HKDF, like the engine secret; generation 0 keeps the previous derivation, an engine
   never rotated remains valid). The `start` of a stopped engine rewrites the whole Secret: `iceberg-credential` and
   `password.db` rebuilt (`graal_ro` from the sealed password, opened BEFORE raising the generation: a silent vault
   raises nothing). Order on the graal-api side: the generation is re-read from the database at each connection; on an
   authentication refusal ONLY, graal-api tries the previous generation then 0 (engine being restarted, or
   deployed before this follow-up and rotated since without rewriting `password.db`).
3. **Rotation of a RUNNING engine** (done): `POST /datawarehouses/{id}/rotate`, additive operation, 202,
   `/datawarehouse/edit`, 400 `DATAWAREHOUSE_INVALID` if the warehouse is not a dedicated Trino or not `running`, 501
   `datawarehouse.engine-rotation` if disabled (`GRAAL_DATAWAREHOUSE_MANAGED_ENGINE_ROTATION_ENABLED=false`), 501
   `datawarehouse.trino-iceberg` without a served lake. Generation raised, Secret rewritten, coordinator (Recreate) and workers
   (RollingUpdate) restarted by the `kubectl.kubernetes.io/restartedAt` annotation of their template: `patch` on
   Deployments, which the Role already grants (scaling). The console client is not regenerated in this lot.

### Follow-up done on 2026-12-25

4. **The addresses of the storage follow its name.** The policy of an engine named the addresses the storage had on the day
   the engine was created, and nothing ever wrote it again: once the storage answered elsewhere (its pod created again,
   another machine, a failover), every read of the lake ended in `DATAWAREHOUSE_QUERY_TIMEOUT` until the engine was
   recreated, and nothing said why.
   - The policy that ISOLATES the engine names no address of the storage any more and never changes. The addresses are in
     policies of their own, `<engine>-storage-<suffix given by the cluster>`: egress only, for the pods of this engine only.
   - Every minute (`GRAAL_DATAWAREHOUSE_MANAGED_STORAGE_RECONCILIATION_INTERVAL`), the leader resolves the name again for each
     running engine and opens what it gives now by one more policy; a policy is deleted one hour after the next one was
     created, so that a name that gives its addresses in turn keeps them open. `start` does it too, before the pods exist.
   - No new right: the Role creates and deletes NetworkPolicies, it modifies none ([ADR 0019](0019-one-networkpolicy-per-run.md)).
     Policies add up, so there is no instant without isolation, whatever two replicas do at the same moment.
   - The name comes from the settings of the platform, never from the objects of the engine: whoever can write its ConfigMap
     opens nothing. An engine set up for another storage than today's keeps the rules it has, until it is restarted
     (follow-up 5).
   - Limits. An engine created before keeps, in the policy that isolates it, the addresses of its creation, until it is
     recreated. The addresses of a `hive` catalog
     ([ADR 0106](0106-the-hive-metastore-is-read-by-a-minimal-thrift-client.md)) stay those of the creation, like the rest of its
     configuration. A storage whose name gives other addresses at every answer (the public endpoint of a large cloud) is not
     followed fast enough: open its ranges with a NetworkPolicy of yours, they add up.
5. **A restart gives an engine today's access rules and addresses.** A restart (`start` of a stopped engine, or
   `POST /datawarehouses/{id}/rotate`) renewed the secrets of an engine and left it the configuration of its creation: a rule
   corrected by a release, graal-api or the storage under another name never reached the engines that existed.
   - Its ConfigMap is written again when something of it changed: `rules.json` and the access-control files whole; in
     `iceberg.properties`, today's value of each setting the file has. Nothing else: the pods keep the image they were created
     with, and a setting that image does not know would keep them from starting.
   - What cannot be written (an instance type no longer offered, a `hive` connection that is gone) does not keep the engine
     from restarting: it keeps the configuration it has, and the log says so. An engine that has to start asking graal-api
     ([ADR 0133](0133-the-engine-asks-before-each-read.md)) does fail: every read would be refused.
   - Limits. The policy that isolates the engine is never written again: a graal-api moved to another namespace or another
     port means creating the engines again. An engine created before the platform served the lake stays without it. A platform
     that does not serve the lake leaves its engines the configuration of their creation.

### Follow-up done on 2026-12-26

6. **The relay names the schema of the tenant.** `SHOW SCHEMAS`, `information_schema.schemata`, `information_schema.tables`
   without a schema and `system.jdbc.schemas`, what a BI tool asks first, failed with `ICEBERG_CATALOG_ERROR`: Trino lists the
   root namespaces (`GET v1/<catalog>/namespaces`, no parent) and Polaris answers 403, the role of the engine holding
   `NAMESPACE_LIST` on the namespace of its tenant only (follow-up 1). The same for the token of a run (PyIceberg
   `list_namespaces`, Spark `SHOW NAMESPACES`).
   - That right stays where it is: on the catalog, it would show the names of every tenant.
   - Once the token is verified, the relay answers this one request itself, without asking Polaris: the namespace of the tenant
     of the token and nothing else, in one page, `Cache-Control: no-store`. Every other request is relayed as before,
     `?parent=t_x` included, and Polaris judges it.
   - The `jdbc` facade lists a namespace only once it exists. The relay does not ask: a token of a run or of an engine is issued
     only after the namespace was created, so the holder of one never stands before that.
   - Proven on Polaris 1.8.0 and Trino 483 (`IcebergSchemaListingLiveTest`, `GRAAL_TEST_POLARIS=1`).

### What remains

- **Not verified for real**: CTAS under the own role (without `NAMESPACE_CREATE`; Polaris 1.8.0 must accept the commit
  of a table created with `TABLE_CREATE` + `TABLE_WRITE_DATA`), `mode=replace` through `TABLE_DROP`, migration of a
  dev/prod engine that held the shared roles, rotation of a running engine (unavailability window: coordinator
  Recreate, and between the generation raise and the new pods the old token is refused), refusal of an old
  password by a real Trino. The authentication refusal message of the Trino JDBC client ("Authentication
  failed", "Unauthorized") is not re-measured.
- A rotation whose Secret patch fails puts the generation back to the previous one (2026-11-11); a failure of the patch of the
  Deployments AFTER rewriting the Secret leaves the engine on its old pods: it must be replayed.
- The launcher's permission on the lake remains checked at `checkDefinition` and `prepare`, not at `start`.
- Security review of 2026-11-11 (no blocker):
  - two simultaneous `/rotate` calls were not serialized and nothing bounded their frequency: **done on 2026-11-11**: 409
    `DATAWAREHOUSE_ROTATION_IN_PROGRESS` as long as the coordinator or the workers are not rolled out (rule of
    `kubectl rollout status`, which also bounds the frequency), CONDITIONAL generation raise (`… where
    engine_secret_generation = :expected`: of two simultaneous calls, the second receives 409), and generation put back to
    the previous one if the Secret cannot be rewritten; the fallback to an old generation is logged at `warn`;
  - `/rotate` does not rotate `graal_ro` (the account handed to the user) nor `shared-secret` / `keystore.pem`: after
    a leak of `graal_ro`, stop and recreate the engine;
  - the fallback to generation 0 is only visible in the log (`info`): an engine from before follow-up 2 that is never stopped keeps
    its generation 0 passwords;
  - `TenantSchemas.of` collision between two tenants (deletion of the other's engine role): ruled out, a
    tenant id is `^[a-z0-9][a-z0-9-]{1,49}$` (`TenantManager.TENANT_ID`), without `_`, under 63 characters.
- Front copy of the contract (`web/packages/api/contract/merged.yaml`) aligned; no screen calls `rotateDataWarehouse` yet.

## What would change our mind

Polaris vending itself credentials per native service principal; or a need for several Trinos per tenant
with distinct catalogs (the "oldest" would no longer be enough).
