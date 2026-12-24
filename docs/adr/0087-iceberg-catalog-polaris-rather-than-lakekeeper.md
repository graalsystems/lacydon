# ADR 0087 — graal's Iceberg REST catalog is Apache Polaris, not Lakekeeper: the red criterion of ADR 0084 is closed by upstream, measured

**Date**: 2026-10-23 · **Status**: **accepted** on 2026-10-23 (Vincent: "ok, go, do it all, follow your recommendations").
Lakekeeper, OpenFGA and the OPA bridge are **removed** in the Polaris lot, once the k3d POC with graal-api is green;
until then they stay in the code, disarmed (`enabled: false` everywhere). If the POC is red on a blocking point,
the fallback is option B (relay in front of Lakekeeper) ·
**Scope**: `deploy/graal` (component `polaris` instead of `lakekeeper`, `openfga` and `opa`; `trino` block),
`deploy/postgres` (one database instead of two), `backend/app` (`system.iceberg`: client, projection, reconciliation) ·
**Amends**: [ADR 0084](0084-iceberg-rest-catalog-lakekeeper.md). If this record is accepted, it replaces its
product choice (§1, §3 and the Trino part of §5). The rest of 0084 stands: the goal, the invariants, the
graal-api issuer (§2), the namespace model (§4, option B′ of ADR 0032), the reversible switchover behind `graal.iceberg.catalog`.

## Context

The security review of lot 1 (ADR 0084, "RED criterion", 2026-10-20 and 2026-10-21) established this on
Lakekeeper v0.14.1:
- A user of tenant A creates in `t_A` a table whose `location` is under `t_B/`. Lakekeeper answers 200.
- They can also register (`register`) a metadata.json stored under `t_B/`, then **read an object of B** with the
  credentials vended for their own table.
- Lakekeeper only bounds the location to the **warehouse**. The code of v0.14.1 confirms it:
  - `require_allowed_location` (`service/storage/mod.rs` l.1341) is called in six places: creation (`server/tabular.rs` l.308), register (`server/tables.rs` l.388 and 426), commit (l.1759), namespace (`server/namespace.rs` l.1166) and view (`server/views/commit.rs` l.244);
  - none of these calls compares the location with that of the namespace.
- Since v0.14, the default layout is **flat** (`docs/docs/storage-layout.md`). Bounding to the namespace
  is foreign to upstream's model, and no fix is visible on `main` as of 2026-10-23.

Step 4 of the switchover (runs and Trino on the REST catalog) has been blocked since 2026-10-20.

## Options studied

Two studies were conducted in parallel on 2026-10-23:
- a market study, by reading the code of twelve candidates at their latest tag;
- a costing of the home-grown options, by reading graal's code.

The **measurements** below then come from a single replayable probe:
- bench: `dev/k3d/catalog-alternatives/probe.sh`;
- storage: the RGW 20.2.4 with STS of the Lakekeeper probe (`dev/k3d/lakekeeper/rgw.sh`), that is, the version of the RGW of `data`;
- attack: that of `dev/k3d/lakekeeper/probe/security.py`.

### The red criterion, measured (2026-10-23)

| # | A, in `t_a`, tries… | Lakekeeper v0.14.1 (2026-10-21) | **Polaris 1.8.0** (defaults) | Gravitino 1.3.0 (REST server) |
|---|---|---|---|---|
| 1 | creation, `location` under `t_b/` | 200 | **403** "not in the list of allowed locations: [.../t_a]" | 200; A **reads** B's object with the vended credentials |
| 2 | `register` of a forged metadata.json under `t_b/` | 200; A **reads** B's object | **403** | 500 (in-memory backend of the probe: file not found, inconclusive) |
| 3 | `set-location` commit to `t_b/` | refused (`SetLocationNotAllowed`, `commit_tables.rs` l.136-149: code reading, not measured) | **403** | 200 |
| 4 | sub-namespace of `t_a` with `location` under `t_b/` | 200 | **400** "custom location, which is not enabled" | 200 |
| 5 | table at the EXACT location of a table of B | refused (`LocationAlreadyTaken`) | **403** | 200 |
| 6 | Trino 483: `CREATE TABLE`, then CTAS `WITH (location under t_b/)` | not measured | **refused** (`ForbiddenException: Invalid locations`), including for Trino's principal, which has `CATALOG_MANAGE_CONTENT` on the whole catalog | — |
| 7 | climbing `t_a/../t_b/x` (also `%2e%2e`, `./..`) | not measured | **accepted** (string comparison), **with no effect**: RGW treats the key literally. GET → `NoSuchKey`, PUT → new object at the literal key; B's object remains intact | — |

Polaris bounds by **default** (`FeatureConfiguration` of 1.8.0):

| Option | Default | Effect |
|---|---|---|
| `ALLOW_UNSTRUCTURED_TABLE_LOCATION` | `false` | confines a table or a view to the parent namespace |
| `ALLOW_TABLE_LOCATION_OVERLAP` | `false` | forbids overlap between tables |
| `ALLOW_NAMESPACE_LOCATION_OVERLAP` | `false` | forbids overlap between namespaces |
| `ALLOW_EXTERNAL_METADATA_FILE_LOCATION` | `false` | forbids a metadata.json outside the table directory, at register as elsewhere |
| `ALLOW_NAMESPACE_CUSTOM_LOCATION` | `false` | forbids a namespace location chosen by the client |

Its threat model (`SECURITY-THREAT-MODEL.md`) classifies any bypass of these bounds as a
vulnerability. Three 2026 advisories concern this surface (CVE-2026-42812, CVE-2026-64640 and
CVE-2026-97395): all are fixed **before** 1.8.0.

### The rest of the need, measured on Polaris 1.8.0

| # | Need (ADR 0084) | Result |
|---|---|---|
| 1 | Credentials vended by STS `AssumeRole` on RGW 20.2.4, bounded to the table | **Yes**. Session key vended; reading an object of B refused (`AccessDenied`); writing outside the table refused. **`kmsUnavailable: true`** is required in the profile: without this setting, Polaris puts `kms:DescribeKey` in some session policies, which RGW's STS rejects (400, measured at `set-location`) |
| 2 | Real write | **Yes**. PyIceberg 0.10 under A's principal: append then read back; **100 MB multipart upload** accepted. This was risk no. 1 of ADR 0084, lifted here without `AbortMultipartUpload` in the policy |
| 3 | Single graal-api issuer, a tenant created on the fly | **Yes**, without restart, with EXTERNAL authentication only (`POLARIS_AUTHENTICATION_TYPE=external`, internal token refused: 501); graal-api administers as `root` with ITS token (`polaris-prod` probe); `QUARKUS_OIDC_*` to the issuer. The subject `<tenant>~<id>` is accepted as a principal name. A tenant created after startup works immediately |
| 4 | No permission without projection | **Yes**: unknown principal → 401; token claiming a role not granted → 401; token without a role → 403. The principal **must exist** in Polaris: graal-api creates it in its projection, as it creates the OpenFGA tuples today |
| 5 | Trino 483 in `type=rest`, OAuth2, vended credentials, without a static key | **Yes**: `SHOW SCHEMAS`, `CREATE`, `INSERT`, `SELECT`, CTAS, `$snapshots`, `DROP`. The `DROP` purges, which Polaris refuses by default: `polaris.config.drop-with-purge.enabled=true` is needed on the catalog |
| 6 | Footprint at rest | Polaris about **660 MB**, with no other component. Lakekeeper required three components: Lakekeeper, OpenFGA and OPA |
| 7 | Logical isolation | A on B's namespace → 403 `LIST_TABLES` |

### The options

| Option | Red criterion | Cost | What remains |
|---|---|---|---|
| **A. Polaris 1.8.0** (proposed) | **Closed by upstream, for all clients** (runs, Trino, external BI), on all five paths | **8 to 12 d** (estimate), see "Consequences" | no OPA bridge for Trino; JVM; one `kmsUnavailable` setting and one `drop-with-purge` setting |
| B. Lakekeeper + validating relay in graal-api (M1) | Closed for `graal-run` clients only. Trino and the platform stay direct | 5 to 7 d | the defect stays upstream; a pre-1.0 upstream (5 breaking changes in 0.14.0); a single vendor; ≈ 6 more off-contract routes |
| C. Lakekeeper + local Rust patch (M2) | Closed for all | 7 to 9 d, then 0.5 to 1 d **per version** | a nightly Rust fork to maintain (Rust is outside the team's skills), an image built instead of a signed copy, against the grain of upstream's flat layout |
| D. graal facade extended into a full catalog (M3) | Closed | 30 to 40 d, then 2 to 4 d per month | graal becomes a catalog vendor (already rejected by 0084) |
| E. Gravitino 1.3 | **Not bounded at all**, worse than Lakekeeper (measurements 1, 3, 4 and 5) | — | rich governance (tags, lineage, policies), but a single metalake per REST server, and REST server access control in auxiliary mode only |

The candidates eliminated by reading the code at the latest tag:

| Candidate | Reason for elimination |
|---|---|
| Nessie 0.109 | not bounded; merge into Polaris announced |
| Unity Catalog OSS 0.7 | no configurable S3 or STS endpoint, hence no Ceph; neither register nor transactions |
| Hive Metastore 4.2.1 REST | not bounded; vends no credential |
| DataHub 1.8 | not bounded; catalog in beta, "AWS S3 only" |
| Amoro 0.8.1 | API without authentication |
| OpenHouse | does not expose the Iceberg REST API |
| Altinity ice, Pangolin, Rustberg | experimental, or a single contributor |
| Managed offerings (Glue, S3 Tables, Open Catalog, R2, BigLake) | not self-hostable |

## Proposed decision

1. **Polaris 1.8.0** (pinned version **≥ 1.8.0**) replaces Lakekeeper, OpenFGA and the OPA bridge of 0084 §1.
   - Image: signed Harbor copy of `apache/polaris`, by digest (mirrored like the CI's image mirrors).
   - Persistence: PostgreSQL (`relational-jdbc`, `public` schema of the `polaris` database, owned by its role: no DBA action). The realm is bootstrapped by Polaris's administration tool, in an idempotent initContainer (measured: the second pass says "already bootstrapped; skipping"). This replaces the `lakekeeper` and `openfga` databases.
2. **One `graal` catalog of type `INTERNAL` per environment**, with this profile:
   - `default-base-location` at the root of the bucket: namespaces fall back to `t_<tenant>/`;
   - `allowedLocations` limited to the bucket;
   - S3 with RGW's STS, `kmsUnavailable: true`, `pathStyleAccess`;
   - `endpoint` for clients and `endpointInternal` for Polaris if they differ;
   - `polaris.config.drop-with-purge.enabled=true`.

   Forbidden, and checked by graal-api's reconciliation:
   - no `polaris.config.allow.unstructured.table.location` override;
   - no `CATALOG_MANAGE_METADATA` permission given to a tenant.
3. **Identity**: we keep 0084 §2. graal-api is the single issuer (`IcebergOidcIssuer`). Polaris runs with external authentication ONLY; graal-api administers it as `root` (the principal the bootstrap creates, whose internal secret is generated then thrown away);
   the principal is the subject `<tenant>~<id>`, and the roles are carried by the token (`PRINCIPAL_ROLE:<role>`),
   each checked against Polaris's grants.
4. **Authorization**: graal's RBAC is **projected** into Polaris's RBAC. The projection replaces the one towards OpenFGA:

   | graal object | Polaris object |
   |---|---|
   | a tenant | a principal role plus a catalog role on `t_<tenant>` |
   | a project (B′) | a catalog role on `t_<tenant>.p_<id>` |
   | a permission | `NAMESPACE_*` and `TABLE_*` privileges |

   Principals are created ON USE (issuance of a run token); periodic reconciliation removes the roles of a lost permission.
5. **Trino**: platform principal `trino`, with `CATALOG_MANAGE_CONTENT`. The location bound applies to it too
   (measurement 6). For **per-user** authorization in Trino, Polaris has no bridge:
   - **until step 5**, graal-api's `EXPLAIN` check stays in place (`JdbcDataWarehouseSqlAdapter#checkPlan`);
   - **afterwards**, graal-api itself serves Trino's OPA protocol (`opa.policy.uri`) from its RBAC. This is a small home-grown piece (estimated at 3 or 4 d) that replaces upstream Lakekeeper's Rego.
6. **Duplicate defense**: the bucket policy set by graal-api (`TenantS3Isolation#bucketPolicy`) refuses
   `PutObject` on keys containing `/../` or `/./`. Test 7 shows that these keys have no effect; we simply make
   them unusable. The normalization defect is reported to Polaris privately.
7. **Switchover**: the six steps of 0084 §5, unchanged in form, with Polaris instead of Lakekeeper.
   - Steps 1 to 3 (shadow catalog in `jdbc`) are replayed on Polaris.
   - Step 4 is no longer blocked by the red criterion. It needs the proof from the POC (below).

## Consequences

- **The lot 1 code that is kept**:
  - the issuer (`IcebergOidcIssuer`, 348 lines);
  - the `graal.iceberg.catalog` flag;
  - the namespace model;
  - reconciliation in passes (`LakekeeperReconciler`, 118 lines, to be renamed);
  - the probe (`dev/k3d/lakekeeper/rgw.sh`).
- **What is rewritten**:
  - `LakekeeperClient` (446 lines) and the projection part of `LakekeeperCatalog` (1,033 lines): Polaris's management API replaces OpenFGA's;
  - the chart: `polaris.yaml` replaces `lakekeeper.yaml` and `opa.yaml`;
  - the Trino block: `/api/catalog`, `oauth2.server-uri` and `scope` change;
  - the security probe: it is already written for Polaris (`polaris.py`).
- **Estimate: 8 to 12 d.** It breaks down as follows:

  | Lot | Duration |
  |---|---|
  | client and projection | 4 to 5 d |
  | chart and migration | 1.5 d |
  | Trino | 0.5 d |
  | k3d POC with graal-api | 1.5 d |
  | security review | 1 d |
  | Trino OPA bridge served by graal-api (step 5 only) | 3 to 4 d |

  This is not measured: it is a costing from the size of the lot 1 code.
- **Actions outside the repository**: those of 0084 §6 are carried over as they are.
  - G2 becomes "runs reach Polaris (8181)".
  - The quota (G5) goes down: one component instead of three.
  - Infisical: `POLARIS_S3_ACCESS_KEY_ID` and `POLARIS_S3_SECRET_ACCESS_KEY` (the RGW account of the AssumeRole) and `POLARIS_TRINO_CLIENT_SECRET` replace the six `LAKEKEEPER_*` keys and `OPENFGA_PRESHARED_KEY`; no Polaris secret (throwaway bootstrap, external authentication).
- **What we lose**:
  - upstream's OPA bridge, which included Lakekeeper's column filter (to be redone, point 5);
  - Lakekeeper's CloudEvents (graal reconciles in passes anyway);
  - remote signing (Polaris does not implement it; 0084 §4.5 left it disabled).
- **Upstream's pace**: about one version per month, each with a "Breaking changes" section. That is the same order as
  Lakekeeper, under ASF governance instead of a single vendor.

## Evidence required before step 4

| # | Evidence | Status |
|---|---|---|
| 1 | `dev/k3d/catalog-alternatives/probe.sh polaris`, `polaris-oidc` and `polaris-trino` green | **done** (2026-10-23, reports in `dev/data/catalog-alternatives/`, gitignored) |
| 2 | The k3d POC **with graal-api**: projection, run token as PyIceberg `credential`, a run of more than 960 s, Trino through graal-api, register of the stack A tables | **done** (2026-10-24, `dev/k3d/polaris/`, **15/15**, run `complete` in 984 s, red criterion refused in the run; handoff `catalogue-polaris.md` §3 B). Spark is not covered by this POC |
| 3 | `cd backend && ./mvnw -T1C verify` green, with the projection and client covered | **done** (2026-10-23, 2196 + 354 + 92 tests) |
| 4 | Risk no. 1 replayed on the real RGW of `data` (action G4 of 0084) with Polaris's session policy | Vincent's action |
| 5 | A real run on dev in `rest` mode, `complete` | to do |

## What would change our mind

- **A Polaris defect at the k3d POC** on the projection or on runs: option B (relay in front of Lakekeeper), the cheapest.
- **An upstream option at Lakekeeper** that bounds to the namespace, before the end of the POC: stay on Lakekeeper.
  We would then keep the OPA bridge, and only the probe work would be lost.
- **A need for governance of the catalog itself** (tags, lineage, catalog-side policies): Gravitino **on top of**
  Polaris, as a federated catalog. It does not replace Polaris, since it bounds nothing.

## Clarification of 2026-11-11 — deviation from §1: the server image is DERIVED, no longer copied as is

**Vincent's decision (2026-11-11)**: derived image that only updates `ca-certificates`; accepted
deviation from point 1 of the decision ("signed Harbor copy of `apache/polaris`, by digest").

- **Reason**: `apache/polaris:1.8.0` (Red Hat UBI 9 base, `ubi9/openjdk-21-runtime` 1.24) carries
  `ca-certificates` 2025.2.80, vulnerable to **CVE-2026-114406** (CRITICAL: compromised eMudhra
  intermediates, same affair as CVE-2026-114820, openjdk.org/emudhra). Red Hat publishes the fix
  (2026.2.92) in the UBI repositories the image declares; Apache Polaris has published no version
  after 1.8.0. The `.trivyignore.yaml` exception had covered the server, armed in dev and prod, since
  2026-10-25.
- **What changes**: `runtime-images/polaris/Dockerfile`, `FROM` the copy `graal/polaris:1.8.0` at the
  SAME digest (the CI's image mirrors remain the source, its `VALUES` now points to the
  Dockerfile, as for `trino`); switch to root; `ca-certificates-2026.2.92_v9.0.319-90.3.el9_8`
  only; removal of the remaining eMudhra/emSign anchors by Red Hat blocklist + `update-ca-trust`
  (the fixed package keeps five of them, including "emSign Root CA - G1" in the TLS bundle and the JRE's
  cacerts); build guard; back to `10000:10001`. Built, scanned, signed and published by the runtime
  image chain (`graal-runtime/polaris:<SHA>`). Identity, command, configuration and
  behavior unchanged. Detail and measurements: `runtime-images/README.md`, section "polaris".
- **Measured on 2026-11-11** (outside the cluster): Docker and Kaniko builds green; Trivy 0.75.0 without
  exception, 0 CRITICAL (upstream: 1, CVE-2026-114406); eMudhra = 0 in the system store, the
  PEM bundles and the JRE's cacerts; startup in the chart's form (PostgreSQL, bootstrap twice,
  external authentication, read-only rootfs): health 200, API 401 without a token.
- **What does not change**: the administration tool (`polaris-admin-tool`, bootstrap initContainer)
  remains a direct copy; the CVE-2026-114406 exception is restricted to its exact package (purl),
  expiry 2026-12-07.
- **Condition for returning to the upstream image**: a Polaris version **> 1.8.0** whose base carries
  `ca-certificates` ≥ 2026.2.92 (and no eMudhra anchor — to be measured, the Dockerfile guard says so):
  bump `polaris.env` and `polaris-admin-tool.env`, delete `runtime-images/polaris` and its Trigger,
  put back `VALUES=deploy/graal/values.yaml:polaris.image`, repoint `polaris.image` to the copy.
- **Not yet done**: the first CI build, then repointing `polaris.image` in
  `deploy/graal/values.yaml` (orchestrator) and the prod sync (Vincent).
- **Addition of 2026-11-12** ([ADR 0116](0116-derived-images-for-tls-trust.md), Vincent's decision
  "continue"): the administration tool also becomes a derived image, same Dockerfile
  (`runtime-images/polaris-admin-tool`, base the copy `graal/polaris-admin-tool:1.8.0` at the same digest;
  `polaris-admin-tool.env` points to this Dockerfile). Measured outside the cluster on 2026-11-12: Trivy 0.75.0 without
  exception 0 CRITICAL, eMudhra = 0 everywhere, bootstrap twice against PostgreSQL 17 with a read-only rootfs.
  The CVE-2026-114406 exception remains for both COPIES (scanned by the copy pipeline); repoint
  `polaris.adminToolImage` after the first green CI build (orchestrator).

## Sources (consulted on 2026-10-23)

- Code at tags `apache-polaris-1.8.0`, `v1.3.1` (Gravitino), `v0.14.1` (Lakekeeper), `nessie-0.109.0`, `v0.7.0`
  (Unity Catalog), `rel/release-4.2.1` (Hive), `v1.8.0` (DataHub), `v0.8.1-incubating` (Amoro). In particular:
  - Polaris: `polaris-core/.../config/FeatureConfiguration.java`, `PolarisStorageConfigurationInfo.forEntityPath`, `SECURITY-THREAT-MODEL.md`;
  - Lakekeeper: `crates/lakekeeper/src/server/tabular.rs` l.295-310, `tables.rs` l.388-426 and l.1759.
- Polaris:
  - [downloads](https://polaris.apache.org/downloads/);
  - [graduation to ASF top-level project](https://polaris.apache.org/blog/2026/02/19/apache-polaris-graduates-to-top-level-project/);
  - [external identity providers](https://polaris.apache.org/in-dev/unreleased/managing-security/external-idp/);
  - advisories: [CVE-2026-64640](https://seclists.org/oss-sec/2026/q3/461), [CVE-2026-42812](https://feedly.com/cve/CVE-2026-42812), [CVE-2026-97395](https://mend.io/vulnerability-database/CVE-2026-97395/).
- Gravitino: [1.3.0 release notes](https://gravitino.apache.org/blog/gravitino-1-3-0-release-notes).
- Trino 483: [metastores](https://trino.io/docs/483/object-storage/metastores.html).
- Images measured:

  | Image | Digest |
  |---|---|
  | `apache/polaris` | `sha256:347615e7…` (1.8.0) |
  | `apache/gravitino-iceberg-rest` | `sha256:80136ae7…` (1.3.0) |
  | `quay.io/ceph/ceph:v20.2.4` | `sha256:6bb1c8a4…` |
