# ADR 0084 — graal's Iceberg catalog becomes a standard REST catalog, Lakekeeper: Trino and runs go through it, with S3 credentials vended per table

**Date**: 2026-10-19 · **Status**: **accepted** on 2026-10-19 (Vincent's decision: "launch Lakekeeper lot 1"); the switchover follows §5, k3d POC first (criteria §5); **step 4 blocked** by a red criterion (security review of lot 1, locations not bounded to the namespace); **product choice replaced** by [ADR 0087](0087-iceberg-catalog-polaris-rather-than-lakekeeper.md) (accepted on 2026-10-23: Polaris 1.8.0, which closes the red criterion, measured) ·
**Scope**: `deploy/graal` (new components `lakekeeper`, `openfga`, `opa`; `trino` block), `deploy/postgres`
(two databases), `backend/app` (`system.iceberg`, `system.sql`, catalog RBAC), scheduler templates
(`pull-secrets-and-files`, `iceberg.catalog.sh.ftl`), runtime images, the operator's infrastructure (quota, NetworkPolicy) ·
**Replaces, at step 4 of its switchover (§5)**: [ADR 0020](0020-iceberg-jdbc-catalog.md) §2, [ADR 0021](0021-design-decisions-of-09-27.md)
D-O1, [ADR 0029](0029-iceberg-rest-facade-in-graal-api.md) §4 to §7 · **Decides**: [ADR 0032](0032-one-iceberg-schema-per-project.md) (§4.6, option B′)

## Context

The architecture in place as of 2026-10-19 (`origin/main` 17f174bf):

- **A JDBC Iceberg catalog** in the `iceberg` database of graal's PostgreSQL (ADR 0020 §2).
- **A home-grown REST facade** in graal-api, `/iceberg/<tenant>/v1/**` (ADR 0029). It serves a
  subset of the protocol to runs, with a run token and remote S3 signing bounded by
  STS to the `t_<tenant>/` prefix.
- **Trino 483 directly on the JDBC catalog** (`deploy/graal/templates/trino.yaml`):
  - `iceberg.catalog.type=jdbc`;
  - **a static S3 key for the whole bucket**, all tenants together (`s3.aws-access-key=${ENV:ICEBERG_S3_ACCESS_KEY}`);
  - `file` rules that give `graal-query` read access to the whole catalog.
- **Isolation between tenants in Trino** is not done by the engine. graal-api holds it: it has
  each query analyzed by `EXPLAIN (TYPE IO, FORMAT JSON)` and refuses any table outside the schema
  (`JdbcDataWarehouseSqlAdapter#checkPlan`). This check depends on the JSON format of Trino 483's plan.

The catalog analysis of 2026-10-19 (22 defects, code reading only) draws four structural
defects from it. None can be fixed without changing the architecture:

1. **The catalog permission does not apply to the engine.** Whoever queries a warehouse reads all of
   `t_<tenant>`, regardless of their catalog permissions (debt 42, ADR 0032 undecided).
2. **Two components hold the key to the whole bucket**: Trino and graal-api. A leak from either gives
   the tables of all tenants.
3. **The facade is partial and internal.** It lacks:
   - `rename`, `register`, views, multi-table transactions, the OAuth2 token endpoint and `loadCredentials`;
   - external access: no BI tool or workstation Spark can plug into it.

   All S3 I/O of runs goes through graal-api's signature. Remote signing has already cost
   a PyIceberg fix (signer race, `bdb8b934`, python image `1d2ceb07`).
4. **Native Spark, Dask, Flink, notebooks and RStudio receive no catalog configuration.**

ADR 0020 ("What would change our mind") and ADR 0029 already name this trigger: fine-grained
governance at the catalog level, or a third-party REST catalog that can delegate
authentication to Keycloak per tenant. This record chooses that catalog.

What is fixed and that the decision respects:
- a tenant never reads another tenant;
- no long-lived S3 key goes to a run (ADR 0025, rule 9 of `backend/CLAUDE.md`);
- the REST contract `/api/v1` only evolves additively (the `/iceberg` facade is **off-contract**);
- no cluster-scoped object, Secret, Role or NetworkPolicy in `deploy/` (rule 4);
- signed `registry.example.com/*` images (ADR 0030);
- PSA restricted pods;
- one Keycloak realm per tenant, created on the fly by `POST /tenants`.

## Options studied

Research of 2026-10-19; dated sources at the end of the record.

| Criterion | **Lakekeeper** (recommended) | Apache Polaris | Extended home-grown facade |
|---|---|---|---|
| Stable version | **v0.14.1**, 2026-10-16 (v0.14.0 on 2026-10-07). **Pre-1.0**: 0.14.0 lists 5 breaking changes | **1.8.0**, 2026-09-28; top-level ASF project (announced 2026-03-05) | — (graal code: 10 classes, 2,603 lines under `system/iceberg`) |
| License, language | Apache-2.0, Rust. Maintainer: Vakamo, which sells a "Plus" edition (Cedar, tag-based access control) | Apache-2.0, Java (Quarkus) | — |
| OIDC Keycloak | Yes. Main provider plus named providers `LAKEKEEPER__OPENID_PROVIDERS__<IDP_ID>__URI`: **static** list (environment variables), tried in order. `REQUIRE_CONNECTED_ON_STARTUP` is `true` by default | Yes. Static Quarkus OIDC tenants `quarkus.oidc.<tenant>.*`. One Polaris realm = one OIDC tenant | Already done: per-tenant realm resolution in `GraalSecurityConfig` |
| One realm per tenant, created on the fly | **Not native**: each realm = one more variable and a restart. Workaround retained in §2: graal-api as single issuer | **Not native**, same limit | Yes |
| Authorization | OpenFGA (≥ 1.11, tested on 1.14), hierarchical, top-down inheritance; "managed access" per namespace. Neither rows nor masks | Internal RBAC; OPA in **preview** ("may see breaking changes"); Ranger in beta | graal's RBAC, per tenant only |
| Vended credentials on S3-compatible | Yes, `flavor: s3-compat`, `sts-enabled`. **Session policy bounded to the TABLE location** (code `get_sts_policy_string`, read on 2026-10-19). Tested upstream on AWS, Silo and SeaweedFS, **not on Ceph** | Yes (STS `AssumeRole`), "without STS" mode for S3-compatible | Yes, per tenant (prefix `t_<tenant>/`), proven on RGW |
| Remote signing | Yes. **Upstream declares it unsafe on Ceph RGW before 19.2.6 / 20.2.4**. The RGW of `data` has been on **20.2.4 Tentacle** since 2026-10-02 | **Not implemented** ("Polaris does not implement remote signing", `main` documentation) | Yes, this is the current mode |
| Change events | CloudEvents to **NATS or Kafka** only (or log, `LAKEKEEPER__LOG_CLOUDEVENTS`) | Event listeners, including OpenTelemetry (1.7.0) | End of run only |
| Trino through OPA | **OPA bridge provided** (upstream Rego policies): catalog, schema, table, columns (`FilterColumns`, `SelectFromColumns`). No row filter or mask | No bridge for Trino: Rego to be written | Home-grown `EXPLAIN` |
| Registering existing tables | Yes (protocol `register` endpoint; cited by upstream's S3 page) | Yes (protocol) | Not served |
| Footprint | **Not published**: the upstream chart leaves `catalog.resources: {}`. Plus OpenFGA (Go) and OPA (Go) | Quarkus JVM, not measured | None (in graal-api) |
| HA, backup | Stateless; several replicas; PostgreSQL ≥ 15 (graal: 17). Back up the catalog database and OpenFGA **together**; `lakekeeper openfga reconcile` after a restore | Stateless, relational database | graal-api's |

**Why not Polaris**:
- no remote signing;
- OPA in preview, without a Trino bridge: graal would write all the policies;
- the same lock of static realms.

Polaris remains the alternative if Lakekeeper fails the POC on a blocking point. The ASF gives it a
sturdier governance than a single vendor.

**Why not the extended facade**: graal-api would have to write and maintain:
- a complete Iceberg REST server (views, `register`, transactions, OAuth2, `loadCredentials`);
- Trino authorization through OPA, whose Rego would have to be entirely written;
- compatibility with each new client version.

The maintenance cost shows upstream: 0.14.1 still fixes the write signatures
of Iceberg 1.12+. graal would become a catalog vendor, which is not its business.

## Decision

### 1. Components

Lakekeeper becomes graal's **only Iceberg catalog**. It is a component of the `graal` chart
(namespace `graal`), disarmed by default (`lakekeeper.enabled: false`), and it is rendered by templates
of `deploy/graal`, **not** by the upstream chart. The upstream chart, read on 2026-10-19:
- creates a ServiceAccount and an encryption key Secret;
- embeds a PostgreSQL with password `password`;
- leaves the `securityContext` empty.

| Component | Image (Harbor mirror, ADR 0030) | Replicas | State |
|---|---|---|---|
| `lakekeeper` (server + migration Job) | `quay.io/lakekeeper/catalog` v0.14.1 (to be confirmed at the mirror) | 1 for the POC and first prod, 2 afterwards | `lakekeeper` database of the `graal` cluster, role generated by the Zalando operator (ADR 0003) |
| `openfga` | `openfga/openfga` ≥ 1.11 | same | `openfga` database, same cluster |
| `opa` + Lakekeeper bridge | `openpolicyagent/opa`; `authz/opa-bridge` policies **of the same version as the server** (upstream requirement) | 1 | stateless |

Configuration and secrets:
- server secrets: `LAKEKEEPER__SECRET_BACKEND=postgres`, `LAKEKEEPER__PG_ENCRYPTION_KEY` read from Infisical (`/app`);
- no Kubernetes authentication: it requires a ClusterRoleBinding `system:auth-delegator`, refused by rule 4;
- Lakekeeper web interface not exposed, no VirtualServer: Lakekeeper is reached through its Service
  from `graal` (graal-api, Trino, OPA) and from `graal-run` (runs);
- TLS: Lakekeeper does not terminate it itself ("production checklist"); same pattern as Trino if
  the security review requires it (namespaced Issuer + sidecar), otherwise internal HTTP under NetworkPolicy, to be decided at the POC.

### 2. Identity: graal-api is Lakekeeper's OIDC issuer

Lakekeeper trusts only **two static issuers**:

- **graal-api, internal issuer** (main provider):
  - it publishes `/.well-known/openid-configuration` and a JWKS under `/iceberg/oidc` (internal, same "no ingress" guard as ADR 0029 §8);
  - it signs in ES256 with a **dedicated** key `ICEBERG_CATALOG_SIGNING_KEY` (Infisical `/app`, graal-api only);
  - it only issues after verifying **the Keycloak token of the tenant's realm** (user, job identity) or **a run token** (ADR 0029 §3);
  - JWT `aud=lakekeeper`, lifetime 10 min, `sub=<tenant>~<Keycloak identifier>`, plus the run identifier when there is one;
  - `LAKEKEEPER__OPENID_PROVIDERS__…__REQUIRE_CONNECTED_ON_STARTUP=false`: Lakekeeper does not depend
    on graal-api's startup.
- **Keycloak's `admin` realm**, for three technical clients with a secret in Infisical:
  `trino-catalog` (Trino's catalog), `opa-bridge` (the permissions API) and
  `graal-catalog-admin` (graal-api, which creates namespaces and writes grants).

Why: one provider per realm would require a restart at each `POST /tenants`. A single
realm that is down would also block startup. And a realm's Keycloak token expires in 5 min, the
limit that ADR 0029 §3 already had to work around.

**Runs** proceed as follows:
- the run token `grt1…` becomes the Iceberg client's **OAuth2 `credential`**;
- `oauth2-server-uri` points to graal-api's `POST /iceberg/<tenant>/v1/oauth/tokens` (`client_credentials`);
- this endpoint returns a 10 min Lakekeeper JWT **as long as the run is active**, with the same acceptance
  list and the same cap as ADR 0029;
- PyIceberg and Spark renew it on their own.

The token therefore still dies with the run, and `/workspace/secrets/iceberg.json` keeps its shape
(`uri` = Lakekeeper, `credential`, `oauth2-server-uri`, `warehouse`).

### 3. Authorization: OpenFGA is a projection of graal's RBAC

- **graal's RBAC remains the source.** It sets the Catalog Reader / Contributor / Owner assignments
  and the job identity.
- **graal-api is the only one to write grants** in Lakekeeper, as `graal-catalog-admin`:
  - `select` for Reader;
  - `modify` and `create` for Contributor;
  - `ownership` for Owner;
  - set on the tenant's namespace, or on the project's (§4).
- It writes them on each assignment change, with periodic reconciliation. An orphaned
  grant is removed.
- **"Managed access" is enabled on each tenant namespace**: no table owner can
  grant beyond what graal has set.
- Since Lakekeeper's interface is not exposed, nobody else writes grants.

### 4. Warehouse / namespace model

| Lakekeeper level | graal | Why |
|---|---|---|
| Project | **one per installation** (`LAKEKEEPER__DEFAULT_PROJECT_ID`) | a Trino catalog designates ONE warehouse (`iceberg.rest-catalog.warehouse`); one project per tenant would require one Trino catalog per tenant |
| Warehouse | **one per environment**, `graal`. Bucket `graal-iceberg` (dev) or `graal-iceberg-prod`. Profile `s3-compat`, `sts-enabled: true`, `sts-role-arn` = platform RGW role, `path-style-access: true`, `remote-signing-enabled: false` at first (§4.5), `delete-profile` **soft** | Trino 483's dynamic catalogs are "experimental only" (483 documentation): no Trino catalog per tenant (ADR 0032 option D) |
| Top-level namespace | **one per tenant**, `t_<tenant>`, property `location=s3://<bucket>/t_<tenant>/` | same name and same prefix as today (`TenantSchemas`): migration without copy, S3 policies unchanged |
| Sub-namespace | **one per project**, `t_<tenant>.p_<short id>` (§4.6) | top-down OpenFGA inheritance; Trino `nested-namespace-enabled=true` |
| Table | unchanged | identifiers are case-insensitive in Lakekeeper: a case duplicate is refused at registration |

#### 4.5 Data: credentials vended per table, signing second

- **Default mode: vended STS credentials.**
  - Lakekeeper does `AssumeRole` on the RGW with a **session policy limited to the table's location** (`bucket/<table key>/*`, `ListBucket` conditioned on the prefix);
  - the actions are `GetObject` and `GetObjectVersion` for reads, plus `PutObject`, `AbortMultipartUpload` and `ListMultipartUploadParts` for writes, plus `DeleteObject` if deletion is allowed;
  - this is the mechanism graal proved on RGW (ADR 0029 §5), **tightened from tenant to table**.
- **The bucket policy remains required** (Deny `x-amz-copy-source`, non-private ACLs, `x-amz-grant-*`,
  `PutObjectAcl`). Under STS alone, a public ACL on one's own prefix still got through (measured on
  2026-10-02). graal-api keeps setting it as long as it holds the warehouse key. When the
  facade is removed (step 6 of §5), it becomes a platform action (§6).
- **Remote signing disabled** until the POC re-measures, on RGW 20.2.4, the seven attacks of
  `TenantS3IsolationRgwTest`. That test was written against 19.2.0, which did not verify unsigned
  `x-amz-*`. No retained client needs it:
  - Trino 483 only documents vended credentials;
  - DuckDB does not do remote signing (Lakekeeper documentation);
  - Spark and PyIceberg do both.
- **The whole-bucket key now lives only in Lakekeeper**: it leaves Trino at step 4 and
  graal-api at step 6. It is a dedicated RGW account (§6).

#### 4.6 Proposal to decide ADR 0032

**Option B′: a project = a sub-namespace `t_<tenant>.p_<short id>`**. The parent namespace
`t_<tenant>` is the tenant's **shared** area.

| Item | Option B of 0032 (JDBC catalog) | B′ on Lakekeeper |
|---|---|---|
| Trino name | `t_<tenant>__<project>` | `"t_<tenant>.p_<short>"` (nested namespace) |
| Permissions | `/catalog/*` on the project, plan check on a set of schemas | OpenFGA grant on the sub-namespace; `select` on the parent for the shared area |
| Storage | STS session policy listing two prefixes | **nothing to do**: credentials are already vended per table |
| Moving a table to a project | rename plus **re-copy** of the files (CTAS), because the STS policy follows the prefix | rename or namespace move through the 0.14.0 API (metadata only). The files stay where they are: the vended credential follows the table location, **no re-copy** |
| Cost | 4 to 6 d | estimated at 2 to 3 d **after** the switchover: per-project grant projection, warehouse scope in the console, proof of cross refusal |

**Change to 0032, applied on 2026-10-19 on acceptance of this record**:
- status "replaced by 0084 §4.6 (option B′)";
- the recommendation "A until then" remains true **up to step 5 of §5**;
- option B becomes "B′ on Lakekeeper".

0032 now carries this status; the text of its options is kept as is.

### 5. Switchover plan: reversible steps behind a flag

graal-api flag: `graal.iceberg.catalog = jdbc | rest` (default `jdbc`). Chart:
`lakekeeper.enabled` and `trino.catalog.type: jdbc | rest`.

| # | Step | Rollback |
|---|---|---|
| 0 | **POC on k3d** (stack A, RGW **20.2.4** in a container), criteria below. No change on dev | not applicable |
| 1 | `lakekeeper.enabled: true` on dev; namespaces created by graal-api; grants projected. Trino and runs stay on JDBC | `enabled: false`, databases kept |
| 2 | **Shadow registration**: for each row of `iceberg_tables`, `register` in Lakekeeper with the current `metadata_location`. **No data copied**: number of objects in the bucket unchanged, same snapshots. JDBC remains master | delete the registrations **without purge** (`purgeRequested=false`, `delete-profile` soft) |
| 3 | **Second Trino catalog `iceberg_rest`**, read-only, on Lakekeeper: OAuth2, vended credentials, OPA. Results are compared with queries on `iceberg` (JDBC) | remove the catalog |
| 4 | **Switchover**:<br>1. write freeze of a few minutes (facade read-only, Iceberg runs refused with an explicit 503);<br>2. re-registration of the tables whose `metadata_location` changed since step 2;<br>3. flag to `rest`: runs receive Lakekeeper, `iceberg` moves to `type=rest` and `TRINO_S3_*` leave Trino.<br>The `iceberg` database is **frozen**, not deleted | flag back to `jdbc`, then **reverse reconciliation**: write into `iceberg_tables` Lakekeeper's latest `metadata_location` for each table modified or created after the switchover. This script is written and replayed at the POC **before** step 4 |
| 5 | OPA proven on dev: removal of the `EXPLAIN (TYPE IO)` check, which has become a duplicate defense; then B′ (§4.6) | put the check back (code kept until this step) |
| 6 | Two weeks without rollback: removal of the REST facade (routes `/iceberg/<tenant>/v1/**` except `oauth/tokens` and OIDC), of graal-api's `GRAAL_ICEBERG_S3_*` and `GRAAL_ICEBERG_JDBC_*` keys, of the `iceberg-catalog` init container; the `iceberg` database is archived | from here on, going back requires a new record |

Prod: same steps, **after** the quota exemption (§6.1), synced by Vincent (rule 5).

**POC criteria (step 0), all measured, with the command that replays them**:

1. The three images are mirrored in Harbor, Trivy CRITICAL 0, signed. The pods pass PSA
   restricted, read-only rootfs, without SA token. `deploy/check-charts.sh` green, no Secret rendered.
2. Lakekeeper accepts graal-api's JWT for **two tenants of two realms**.
   - It refuses a tenant realm's Keycloak token presented directly (401).
   - It refuses tenant A's token on B's namespace (403).
   - A new tenant created by `POST /tenants` works **without restarting** Lakekeeper.
3. Vended credentials on RGW 20.2.4:
   - `AssumeRole` succeeds;
   - with table X's credentials, reading another table, copying from another tenant and setting a public ACL are refused (403);
   - **a 100 MB multipart upload succeeds**. RGW evaluates `CreateMultipartUpload` on the bucket ARN
     (graal measurement, ADR 0029 §5), whereas Lakekeeper's session policy only targets
     `bucket/key*`: this is the POC's **risk no. 1**.
4. Trino 483 in `type=rest`, OAuth2 and vended credentials reads a registered table. With the
   `EXPLAIN` check **disabled**:
   - a user of A does not read a table of B;
   - `SHOW SCHEMAS` is filtered.

   The OPA bridge decides on the session user that graal-api impersonates: the real user, and
   no longer `graal-query`.
5. `register` of the stack A tables (`temperature_quotidienne`, `proof_facade`, `proof_sts`):
   same row count and same current snapshot; number of objects in the bucket unchanged.
6. Clients:
   - a `graal-run` PyIceberg run, with the run token as `credential`, creates, appends and reads back, **including after 15 min** (token renewal);
   - local Spark `spark.table("graal.t_x.t")`;
   - Flink and DuckDB for reads, optionally.
7. Footprint measured (`kubectl top`), at rest and under 10 parallel PyIceberg appends. The chart
   limits follow from it.
8. Rollback rehearsed: one write after the switchover, return to JDBC, the data is readable.
9. Restore: PITR of the PostgreSQL cluster (WAL-G, `docs/runbooks/postgres-restore.md`), then
   `lakekeeper openfga reconcile`. Same grants, same tables.

A red criterion (2, 3 or 4) stops the switchover. Depending on the case, the answer is an upstream fix (a
Lakekeeper PR on the session policy), Polaris, or the status quo.

### 6. Actions outside this repository (list; none is done here)

| # | Action | Where | Who |
|---|---|---|---|
| 6.1 | **Quota exemption** for the `graal` namespace in prod (11.2 / 12 CPU of limits and ~21.6 / 24 Gi as of 2026-10-17). Projected limits budget, **to be replaced by the measurement of criterion 7**: Lakekeeper 0.5 CPU / 512 Mi, OpenFGA 0.5 / 512 Mi, OPA 0.25 / 256 Mi, plus the migration Job (one-off). That is **+1.25 CPU / +1.25 Gi** with one replica, **+2.25 / +2.25 Gi** with two. Proposed request: **14 CPU / 27 Gi**. Dev: same calculation against its quota | the operator's configuration (and dev) | infra PR, Vincent's action |
| 6.2 | NetworkPolicy: ingress `graal-run → graal` on Lakekeeper's port, symmetric egress from `graal-run`. If Lakekeeper listens on **8080** (port already open for graal-api), there is no action, but the opening remains as wide as today. Dedicated port 8181 recommended | `values-graal-{dev,prod}.yaml` (`extraIngress`), `values-graal-run-{dev,prod}.yaml` | infra PR |
| 6.3 | RGW: a **dedicated account** `graal-lakekeeper-{dev,prod}`, owner of the access to the bucket. The role `graal-iceberg-tenant[-prod]` must trust it (`radosgw-admin role update`). At step 6, the bucket policy is set by this action, and `graal-trino-*` is revoked | Ceph of `data` | Vincent's action |
| 6.4 | Infisical (`/app`, dev then prod): `LAKEKEEPER_PG_ENCRYPTION_KEY`, `LAKEKEEPER_S3_ACCESS_KEY_ID` / `_SECRET_ACCESS_KEY` (account 6.3), `ICEBERG_CATALOG_SIGNING_KEY` (ES256), `OPENFGA_PRESHARED_KEY`, secrets of the three technical clients of the `admin` realm | Infisical | Vincent's action |
| 6.5 | No cluster-scoped object, no ClusterRoleBinding: Lakekeeper's Kubernetes authentication stays off | — | — |

On the graal side (outside this record, to be planned):
- the CI image mirrors for the three images;
- the `lakekeeper` and `openfga` databases in `deploy/postgres`;
- the `deploy/graal` templates;
- the token endpoint and the JWKS in graal-api;
- the `graal` configuration injected by the scheduler into Spark, Flink, PyIceberg, Dask and notebooks.

## Consequences

- **A single technical source of truth.** Trino, the runs, and tomorrow external tools read the
  same catalog through the standard protocol. Synchronization of the `s_meta` business catalog is done by
  **periodic reconciliation by graal-api** (listing of namespaces and tables) in addition to the end
  of run. Lakekeeper's CloudEvents require NATS or Kafka, absent from the platform: an event
  bus is a later decision, with its quota cost.
- **The permission is enforced by the engine.** Trino decides through OPA on the grants graal has projected.
  The home-grown `EXPLAIN` check, tied to the plan format of Trino 483, disappears at step 5.
- **The exposure of the bucket key shrinks**: it goes from two components (Trino, graal-api) to
  one (Lakekeeper). A run receives STS credentials of at most one hour
  (`sts-token-validity-seconds`), bounded to **one table**, instead of a signer bounded to the tenant.
  All run I/O stops going through graal-api. **New risk**: a run keeps S3
  credentials valid until they expire, even after the run ends. The current facade
  cuts off at 20 s. To reduce the effect:
  - `sts-token-validity-seconds` is set to **900 s**;
  - credentials remain bounded to one table, under the bucket policy.
- **Row filters and column masks**: Trino 483 supports them through OPA
  (`opa.policy.row-filters-uri`, `opa.policy.column-masking-uri`, a single mask per column). Neither
  Lakekeeper's bridge nor OpenFGA provides them, and Lakekeeper's governance tags only weigh
  on access with Cedar, reserved for Lakekeeper Plus. The masks are therefore **Rego written by
  graal**, served by the same OPA, from the classification of `s_meta` (governance lot, outside this record).
- **Dependency on pre-1.0 software and a single vendor** (Vakamo). A version upgrade is a
  workstream: breaking changes in 0.14.0, OPA policies to redeploy along with the server. graal
  pins a version and replays criteria 2 to 6 at each upgrade.
- **Trino 484 is published** (2026-10-15). The cited `iceberg.rest-catalog.*` properties are
  identical in the 484 documentation, read on 2026-10-19. The upgrade remains a separate workstream (derived
  image, ADR 0030).
- Backup does not change in nature: the `lakekeeper` and `openfga` databases live in graal's
  PostgreSQL cluster, under the same WAL-G. A single restore point serves both, as upstream
  requires.

**Target Trino configuration (step 4)**, names checked in the Trino 483 documentation:

```properties
connector.name=iceberg
iceberg.catalog.type=rest
iceberg.rest-catalog.uri=http://graal-lakekeeper:8181/catalog
iceberg.rest-catalog.warehouse=graal
iceberg.rest-catalog.security=OAUTH2
iceberg.rest-catalog.oauth2.credential=${ENV:TRINO_CATALOG_CLIENT}
iceberg.rest-catalog.oauth2.server-uri=<keycloak>/realms/admin/protocol/openid-connect/token
iceberg.rest-catalog.oauth2.scope=lakekeeper
iceberg.rest-catalog.vended-credentials-enabled=true
iceberg.rest-catalog.nested-namespace-enabled=true
fs.s3.enabled=true
s3.endpoint=<RGW>
s3.region=us-east-1
s3.path-style-access=true
# access-control.properties
access-control.name=opa
opa.policy.uri=http://graal-opa:8181/v1/data/trino/allow
opa.policy.batched-uri=http://graal-opa:8181/v1/data/trino/batch
```

**Run clients** (same `graal` catalog everywhere):

| Client | Configuration |
|---|---|
| Spark | `spark.sql.catalog.graal.type=rest`, `uri`, `warehouse`, `credential`, `oauth2-server-uri`, `header.X-Iceberg-Access-Delegation=vended-credentials` |
| PyIceberg | `RestCatalog(uri=…, warehouse=…, credential=…, **{"oauth2-server-uri": …})` |
| Flink | `iceberg-flink-runtime` with `catalog-type=rest`. The image is on Iceberg 1.12.0, Trino on 1.11.0: gap to follow |
| DuckDB | `iceberg` extension, `CREATE SECRET (TYPE ICEBERG, CLIENT_ID, CLIENT_SECRET, OAUTH2_SERVER_URI)`, vended credentials only |

## What would change our mind

- **A red criterion 2, 3 or 4 of the POC with no upstream fix in sight**: Polaris (at the price of a Trino
  Rego to be written), or the hardened status quo (extended facade) if the need for an external catalog recedes.
- **A single Keycloak realm for all tenants** (change of identity model): Lakekeeper
  could validate Keycloak tokens directly, and graal-api's internal issuer would become useless.
- **Stable dynamic catalogs in Trino**, plus a need for per-tenant storage (ADR 0020
  §1, "the tenant's object storage"): one warehouse per tenant, one Trino catalog per
  warehouse.
- **An event bus accepted on the platform** (NATS): periodic reconciliation would give way
  to Lakekeeper's CloudEvents.
- **An indispensable function moved into the Plus edition** (already the case for Cedar and tag-based
  access control), or an untenable pace of breaking changes: Polaris.

## Implementation of lot 1 (2026-10-19) — deviations from the text and measurements

The record is applied as is, except for the points below, each decided by a measurement or a
reading of upstream's code (v0.14.1). Detail, evidence and actions: `docs/handoff/catalogue-lakekeeper.md`.

| # | Text of the record | Implementation | Why |
|---|---|---|---|
| 1 | graal-api, **named** provider with `REQUIRE_CONNECTED_ON_STARTUP=false` (§2) | graal-api is the **main** provider (`LAKEKEEPER__OPENID_PROVIDER_URI`), hence required at startup | (a) a named provider unreachable at startup is SKIPPED and never retried before the next restart, and if all are, Lakekeeper refuses to start (`service/authn.rs`, `build_oidc_authenticators`): Lakekeeper would run without accepting a single token; a required provider makes the pod restart until graal-api answers — the state that repairs itself. (b) Upstream's OPA bridge prefixes the Trino user with `oidc~` (`trino/user.rego`), the identifier of the main provider |
| 2 | Technical clients `trino-catalog`, `opa-bridge`, `graal-catalog-admin` in the `admin` realm (§2) | `trino-catalog` and `opa-bridge` receive their token from graal-api (`POST /iceberg/oidc/token`, secrets `LAKEKEEPER_TRINO_CLIENT_SECRET`, `LAKEKEEPER_OPA_CLIENT_SECRET`); no `graal-catalog-admin`: graal-api signs for itself (`oidc~graal-api`, bootstrapped `operator`, declared instance admin) | A second required provider would double the startup dependencies (point 1). Reconciliation of the `admin` realm (ADR 0034) does not create a confidential client added after the first import: three fewer Keycloak actions per environment. No new trust: whoever holds graal-api's key can already sign for any tenant |
| 3 | OPA bridge image (§1, criterion 1) | OPA image copied byte for byte; upstream policies **in the chart** (ConfigMap, `SHA256SUMS` replayed by `check-charts.sh`) + one graal rule (`ImpersonateUser` by `graal-api` towards `<tenant>~<id>` only) | The three digests are known before the merge and pinned from this lot on; "same version as the server" can be read in the repository |
| 4 | Criterion 2: "refuses tenant A's token on B's namespace (403)" | Lakekeeper returns **404** | Lakekeeper does not say that a namespace one cannot see exists: refusal without an existence oracle, stricter than 403 |
| 5 | Writing grants "on each assignment change" (§3) | Written on USE (token issuance, SQL query, 60 s cache) and **reconciled** every 5 min (leader replica): a grant whose principal has lost the permission is removed | The `iam` context emits no assignment event to `system`; wiring it touches files of another scope. To do: the event, to bring the revocation delay from 5 min down to zero |
| 6 | Dedicated RGW account from step 1 (§6.3) | Possible only from step 6, otherwise the warehouse account (`graal-trino-<env>`) | An account that does not own the bucket needs an `Allow` in the bucket policy; but graal-api REWRITES that policy every hour (`TenantS3Isolation#ensureBucketPolicy`, `Deny` only) as long as it keeps the facade |
| 7 | Prod quota exemption (§6.1) | Already done (2026-10-19): the host platform takes dev and prod to 24 CPU / 48 Gi of limits; `check-quota.py` with the catalog armed: dev 11.05/24, prod 14.75/24 | — |
| 8 | SQL jobs | Technical principal `<tenant>~graal-sql-jobs`, `select` on its namespace only | The equivalent of `graal-query`, bounded to the tenant by the engine; the permission to launch the job is still checked by graal-api |
| 9 | Upstream OPA bridge as is (§1) | A second graal rule: `SetSystemSessionProperty` allowed for `query_max_run_time` only, for tenant users | graal-api sets this cap on each connection; the upstream bridge grants no system property: **every** query failed before planning (k3d POC of 2026-10-19, OPA decision log) |
| 10 | Registration and rollback "by graal-api" (§5) | No route: flags `shadowRegister` (overwrites if the facade is frozen), `reverse` (rollback, jdbc mode only), run by the periodic pass on the leader replica of ITS own election | An off-contract admin route is refused by `RoutesOutsideContractTest` (the list can only shrink); the action goes through git and ArgoCD like everything else (rule 5) |

**Measurements of risk no. 1 (§5, criterion 3)**, RGW in a container (`dev/k3d/lakekeeper/rgw.sh`), Lakekeeper's
session policy reproduced byte for byte (`rgw-session-policy.py`): 100 MB multipart
upload **accepted on 20.2.4** (18/18 checks), **refused on 19.2.0** (`CreateMultipartUpload` 403).
Then end to end, credentials VENDED by Lakekeeper on 20.2.4 (`probe.sh`): 100 MB multipart
accepted, listing another tenant, writing outside the table and public ACL refused (403). The
RGW of `data` has been on 20.2.4 since 2026-10-02: the risk is lifted by the version. **Not measured**:
the real RGW of `data` (command ready, handoff §3).

## Security review of lot 1 (2026-10-20) — fixes and red criterion

Orchestrator review on `feat/catalogue-lakekeeper`: 1 blocker, 4 major, 7 minor, 2 questions
to measure. Measurements on the probe stack (`dev/k3d/lakekeeper/probe.sh --security`, Lakekeeper
v0.14.1, OPA 1.19.1, Trino 483, RGW 20.2.4); proofs with graal-api: `poc-k3d.py`.

| # | Finding | Fix |
|---|---|---|
| B1 | OPA on 8181 (Lakekeeper port open to runs), API open: `GET /v1/data/configuration` returned opa-bridge's secret (hence a `security_admin`), `PUT /v1/policies` replaced the rules | OPA on **8182**, outside `GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS`; `--authentication=token --authorization=basic` + `system.authz` (`files/opa-bridge/graal/authz.rego`): only `POST /v1/data/trino/{allow,batch}` and `GET /health`. Egress of `graal-run` to `graal`: `podSelector: {app: graal-lakekeeper}` (action G2) |
| M2 | `reverse()` copied back any `metadata_location` | Only `t_<existing tenant>`; metadata.json, `location` and location properties under the namespace; each snapshot later than the switchover goes through the facade's check file by file; any discrepancy is a failure |
| M3 | CTAS of SQL jobs written under graal-api (operator) | Rest mode: as `<tenant>~graal-sql-jobs` (`select`, `create`, `modify` on its namespace only); EXPLAIN check still done for a CTAS. **Measured**: Trino talks to Lakekeeper under ITS identity (`trino-catalog`), never under the session's ("`can_create_table` forbidden" without permission) — `trino-catalog` therefore receives `create`+`modify` on the warehouse, and OPA bounds each session (CTAS in another tenant: `Access Denied`) |
| M4 | RFC 8693 exchange of technical clients without expiry or secret | Refused (client_credentials only); Trino with `oauth2.token-exchange-enabled=false`: Iceberg then asks again through client_credentials (read in `OAuth2Util`, iceberg 1.11) |
| M5 | Only the namespace assignments were reconciled | **Measured**: Lakekeeper gives ownership to the creator of a table, view or sub-namespace. Reconciled: only a tenant principal with `/catalog/delete` keeps an ownership; any other object grant is removed; tenant deleted: all its grants removed |
| m6 | Exchange of a run token without bound | Refused if `graal_run_iat` + maximum lifetime of the run token is exceeded |
| m7 | 409: removals lost, permissions marked fresh | Re-read and replay of the difference, once; a second 409 is propagated |
| m8 | jdbc mode: Lakekeeper tokens and port 8181 open to runs | 501 `feature_disabled`; port open to runs in rest mode only |
| m9 | OpenFGA HTTP on 8080 (graal-api's port, open to runs) | HTTP turned off, gRPC probes |
| m10 | STS without a role; warehouse profile frozen | chart `fail`; difference in the existing profile logged as ERROR |
| m11 | Rotation of the issuer key | `ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY` published in the JWKS (never signing); lifetime capped at 1 h |
| m12 | `register` created any namespace | Only `t_<existing tenant>`, created like `ensureTenantNamespace` |
| Q1 | Does `DESCRIBE OUTPUT` go through `SelectFromColumns`? | **Yes, measured**: B → `Access Denied: Cannot select from columns […]` on A's table |

### RED criterion: a table's location is not bounded to its namespace

**Measured on v0.14.1** (probe, 2026-10-20 and 2026-10-21):
- a user A, `create` on `t_A`, creates a table of `t_A` whose `location` is under `t_B/` → **200**;
- they register (`register`) in `t_A` a metadata.json that Lakekeeper does not know, stored under `t_B/`
  → **200**, and **read an object of B** with the credentials vended for their table;
- refused, on the other hand: a location equal to, or under, that of an existing table (`LocationAlreadyTaken`),
  and the metadata.json of an already registered table (same `table-uuid`);
- a warehouse with a prefix (`key-prefix`) refuses any location outside it ("not a valid sublocation of
  the storage profile") — the boundary exists, at the WAREHOUSE level only.

`register` and creation go through Lakekeeper directly (PyIceberg, Spark, Trino), not through
graal-api: graal cannot prevent it. It **reports** it (ERROR log at each reconciliation
pass) without acting (dropping the table would purge objects that may be B's).
**Consequence: step 4 of the switchover (runs and Trino on Lakekeeper) is BLOCKED**, as §5 provides
for a red criterion. Steps 1 to 3 remain safe: in jdbc mode no run or user
receives a Lakekeeper token (point m8), and Trino only reads the shadow catalog read-only, under the
rules of jdbc mode. Ways out, to be decided in a record: (a) an upstream option that bounds a tabular's
location to that of its namespace (to be requested from Lakekeeper, with the measurement); (b) one warehouse per
tenant (`key-prefix` = `t_<tenant>`), which requires one Trino catalog per tenant; (c) a
local patch of Lakekeeper. Residual exposure even with (a): none as long as all objects
under `t_B/` belong to a registered table — step 2 must finish with no failure other than orphan.

Another residual, named: graal-api's own Trino identity (`graal-api` → `oidc~graal-api`, operator)
can do everything; no path of graal-api uses it in rest mode (sessions opened as the caller or the
SQL jobs principal).

## Sources (consulted on 2026-10-19)

- Lakekeeper:
  - versions: [GitHub releases](https://github.com/lakekeeper/lakekeeper/releases) (v0.14.1 of 2026-10-16, v0.14.0 of 2026-10-07, breaking changes of 0.14.0);
  - license, language, NATS / Kafka, OPA: [README](https://github.com/lakekeeper/lakekeeper);
  - [authentication](https://docs.lakekeeper.io/docs/latest/authentication/) (multiple providers, Keycloak, Kubernetes authentication and `system:auth-delegator`);
  - [configuration](https://docs.lakekeeper.io/docs/latest/configuration/) (`LAKEKEEPER__OPENID_PROVIDERS__<IDP_ID>__*`, `LAKEKEEPER__AUTHZ_BACKEND`, NATS / Kafka, `LAKEKEEPER__DEFAULT_PROJECT_ID`, `x-project-id`);
  - [concepts](https://docs.lakekeeper.io/docs/latest/concepts/) (project, warehouse, nested namespaces);
  - [storage](https://docs.lakekeeper.io/docs/latest/storage/) (reservation about Ceph RGW before 19.2.6 / 20.2.4) and [S3](https://docs.lakekeeper.io/docs/latest/storage-s3/) (`flavor`, `sts-enabled`, `sts-role-arn`, `remote-signing-enabled`, `allow-alternative-protocols` "via the register endpoint");
  - session policy code: [`crates/lakekeeper/src/service/storage/s3.rs`](https://github.com/lakekeeper/lakekeeper/blob/main/crates/lakekeeper/src/service/storage/s3.rs) (`get_sts_policy_string`, `permission_to_actions`, `main` branch);
  - [authorization](https://docs.lakekeeper.io/docs/latest/authorization/) and [OpenFGA](https://docs.lakekeeper.io/docs/latest/authorization-openfga/) (≥ 1.11, inheritance, managed access, `openfga reconcile`);
  - [OPA bridge](https://docs.lakekeeper.io/docs/latest/opa/);
  - [engines](https://docs.lakekeeper.io/docs/latest/engines/) (Trino, Spark, PyIceberg, DuckDB properties; DuckDB without remote signing);
  - [production](https://docs.lakekeeper.io/docs/latest/production/) and [gotchas](https://docs.lakekeeper.io/docs/latest/gotchas/) (PostgreSQL ≥ 15);
  - [storage layout](https://docs.lakekeeper.io/docs/latest/storage-layout/) (namespace `location` property);
  - [tags](https://docs.lakekeeper.io/docs/latest/tags/) (preview; no effect on OpenFGA);
  - [chart values](https://github.com/lakekeeper/lakekeeper-charts/blob/main/charts/lakekeeper/values.yaml).
- Trino:
  - [REST catalog, 483 documentation](https://trino.io/docs/483/object-storage/metastores.html);
  - [OPA, 483 documentation](https://trino.io/docs/483/security/opa-access-control.html);
  - [catalog management, 483 documentation](https://trino.io/docs/483/admin/properties-catalog.html) ("experimental only");
  - [release notes](https://trino.io/docs/current/release.html) (484 of 2026-10-15).
- Apache Polaris:
  - [downloads](https://polaris.apache.org/downloads/) (1.8.0 of 2026-09-28);
  - [ASF announcement](https://news.apache.org/foundation/entry/the-apache-software-foundation-graduates-two-open-source-projects-from-incubator) (top-level project);
  - [identity providers, 1.7.0](https://polaris.apache.org/releases/1.7.0/managing-security/external-idp/);
  - [OPA, 1.7.0](https://polaris.apache.org/releases/1.7.0/managing-security/external-pdp/opa/) (preview);
  - [vended credentials, `main`](https://github.com/apache/polaris/blob/main/site/content/in-dev/unreleased/vended-credentials.md) ("Polaris does not implement remote signing").
- Ceph:
  - [STS](https://docs.ceph.com/en/reef/radosgw/STS/) (effective permissions = intersection of the role policy and the session policy);
  - version of the RGW of `data`: the operator's documentation (Tentacle 20.2.4, measured on 2026-10-02);
  - CVE-2026-54330 (RGW SigV4 verification) fixed in 19.2.6 / 20.2.4: the operator's documentation, which cites the [Ceph announcement](https://ceph.io/en/news/blog/2026/v20-2-4-v19-2-6-combo-released/) (**not re-read here**).
- graal:
  - `deploy/graal/templates/trino.yaml` and `values*.yaml` (`trino` block);
  - `docs/handoff/sql-trino-iceberg.md` and `docs/handoff/gestes-vincent-iceberg.md` (STS set on the dev and prod RGWs on 2026-10-05);
  - catalog analysis of 2026-10-19 (orchestrator session, not versioned);
  - prod quota: orchestrator's memory, release of 2026-10-17, **to be re-measured** by `deploy/check-quota.py` before the infra PR.
