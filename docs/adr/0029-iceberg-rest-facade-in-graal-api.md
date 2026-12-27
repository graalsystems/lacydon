# ADR 0029 — graal-api's Iceberg REST facade: `/iceberg/<tenant>/v1/**`, outside the contract, remote S3 signing

**Date**: 2026-10-02 · **Status**: accepted · **Scope**: `backend/app` (`graal.systems.system.iceberg`,
`GraalSecurityConfig` for the run token),
`pull-secrets-and-files` template, `deploy/graal` (`trino` block), `dev/` · **Implements**: [ADR 0021](0021-design-decisions-of-09-27.md) D-O1
(amendment A-3 of [ADR 0020](0020-iceberg-jdbc-catalog.md) §2)

## Context

ADR 0020 puts the Iceberg catalog in PostgreSQL (JDBC catalog, database `iceberg` of the graal
cluster), read by the chart's Trino. D-O1 of ADR 0021 settles the access of runs (PyIceberg, Spark):
**a REST facade in graal-api**, so that no run ever reaches `graal:5432`. A run executes
user code (rule 9 of `backend/CLAUDE.md`): giving it the catalog's PostgreSQL address and role,
or the warehouse's S3 keys, would give it the tables of **all** tenants.

Still to be set: where the routes live, who authenticates with what, what the facade serves, and how
a run reads and writes S3 files without a key.

## Decision

1. **Routes `/iceberg/<tenant>/v1/**`, outside the `/api/v1` contract** (`merged.yaml` unchanged), like
   `/mlflow/**` and `/push`. The prefix follows the Iceberg REST specification (the client appends `/v1/...` to
   the `uri` it is given); the tenant is in the **path**, copied into `X-Tenant` by
   `IcebergTenantHeaderFilter` before the security chain (same pattern as `MlflowTenantHeaderFilter`):
   an Iceberg client cannot set an arbitrary header.
2. **Internal only.** No VirtualServer routes `/iceberg`: the facade is reached through the Service
   `graal-api` from `graal-run` (`GRAAL_API_INTERNAL_URL`). Opening it to the outside requires a
   new decision.
3. **A RUN token, not the identity's Keycloak token.** The init container `pull-secrets-and-files`,
   with the `client_credentials` token of the job's identity (ADR 0025), calls
   `POST /iceberg/<tenant>/run-token` `{"job_id", "run_id"}` and writes the response to
   `/workspace/secrets/iceberg.json` (`umask 077`): `{"uri", "namespace", "token"}`. The run passes
   `uri` and `token` to `RestCatalog` (Spark: `token` of the `rest` catalog). The run token:
   - `grt1.<payload>.<HMAC-SHA256>`; the payload names the tenant, the job, the run and the identity. Key:
     **dedicated**, `ICEBERG_RUN_TOKEN_KEY` from Infisical (`graal.iceberg.run-token-key`), mounted in graal-api
     ONLY, at least 32 bytes (shorter: graal-api refuses to start; absent: no token, runs
     have no catalog). Derivation from the warehouse S3 key is only a fallback for the
     local loopback, explicitly allowed (`run-token-key-derivation-allowed`, false by default);
   - **valid as long as the run is ACTIVE**: each use re-reads the run state (20 s cache) against an
     **accept list** (`unknown` — creation status —, `created`, `pending`, `scheduled`,
     `queued`, `starting`, `started`, `running`); any other status, terminal or unknown, revokes.
     `unknown` — which the watcher also returns when the Job is absent or the API errors — is only accepted for
     **15 min** after the run's creation. Never beyond the **job timeout** (+ 10 min) since
     issuance. Ceiling `graal.iceberg.run-token-max-lifetime`: **24 h**;
   - issued only to the **run's job identity** (Keycloak CLIENT token whose `azp` = `job.identity_id`,
     permission `/catalog/read`), never to a user, never in exchange for another run token;
   - accepted **only under `/iceberg/`** (converter AND resolver of `GraalSecurityConfig`);
     elsewhere the request is anonymous (401). The RAW path must be `/iceberg/<tenant>/v1/...`, without
     `.`/`..` segments, double slash, `;`, or encoding of `.`, `/`, `\`, `%` or NUL. The call is made under the job's identity, with ITS
     assignments: the token grants no permission the identity does not have.

   **Why not the identity's secret in the run** (`credential` + `oauth2-server-uri`, which
   PyIceberg can renew): ADR 0025 forbids the user container the run Secret. The
   secret would outlive the run and give the identity everywhere, on the whole API, until it is rotated. The
   run token, on the other hand, dies with the run and only serves the facade. **Why not the Keycloak token**:
   it expires in 5 minutes (realm duration); a longer Spark or dbt run lost the catalog
   midway (observed on the first version of this record).

   RBAC is that of the catalog: `/catalog/read` to read, `/catalog/edit` to write, on the
   **tenant** (roles `Catalog Reader` / `Catalog Contributor` / `Catalog Owner`, `0049`/`0048`/`0047`).
   **Tenant Member no longer has `/catalog/read`** (changeset `updates-0.9-tenant-member-without-catalog-read`,
   2026-10-02): reading the catalog requires an explicit Catalog Reader role.
4. **One tenant, one namespace: `t_<tenant>`** — the same schema as Trino
   (`TenantSchemas`, shared with the SQL adapter). Any other namespace is refused (403), including
   a sub-namespace. Subset served (what PyIceberg and Spark need to read, create,
   append, read back): `config`, namespaces (list, creation of its own, read, existence), tables
   (list, create, read, existence, commit, delete), `metrics`. The rest has no route.
5. **No S3 key goes to a run: remote signing.** `config`/`loadTable` return
   `s3.signer=S3V4RestSigner`, `s3.signer.uri=<api>/iceberg/<tenant>` (and `signer.uri`,
   `signer.endpoint`, the only names Iceberg Java 1.12 reads) and `s3.remote-signing-enabled=true`, never a key. The client sends each S3 request to
   `POST /iceberg/<tenant>/v1/aws/s3/sign`; graal-api signs it in SigV4 (`UNSIGNED-PAYLOAD`) with
   the warehouse keys **after** checking that it targets the warehouse bucket under
   `t_<tenant>/` (path style or virtual host, without `..`), and, at bucket level, only a
   **list** bounded to that prefix. Multi-delete (`POST ?delete`) is refused: its body would name
   keys that the signature does not see. Allow lists (security review of 2026-10-02): methods `GET`,
   `HEAD`, `PUT`, `DELETE`, and `POST` only for `?uploads` / `?uploadId=`; object parameters
   `versionId`, `partNumber`, `uploadId`, `uploads`, list parameters `list-type`, `prefix`,
   `delimiter`, `max-keys`, `continuation-token`, `start-after`, `encoding-type`, `marker` — any other,
   including the sub-resources `acl`, `policy`, `tagging`, `retention`, `legal-hold`, is refused (403), a
   duplicated parameter too (400). Refused headers (403): `x-amz-copy-source*` (copying another
   tenant's key), `x-amz-acl`, `x-amz-grant-*` (public object), `x-amz-website-*`, `x-amz-tagging`,
   `x-amz-object-lock-*`, `x-amz-bypass-governance-retention`. Only `host`, `range`, `content-type`,
   `content-md5`, `x-amz-checksum-*`, `x-amz-sdk-checksum-algorithm` and the two headers that graal-api
   sets enter into a signature.

   **But the run sends the final request itself, and can ADD unsigned headers to it.**
   Measured on 2026-10-02 on a real Ceph RGW 19.2.0 (Squid, `quay.io/ceph/demo:latest-squid`): RGW
   does not check that the `x-amz-*` present are signed. Signed with the key of the whole warehouse, a
   request `PUT …/t_a/x` + `x-amz-copy-source: graal-iceberg/t_b/secret` (unsigned) returned
   `200 CopyObjectResult` with B's data; `UploadPartCopy`, `x-amz-acl: public-read`,
   `x-amz-grant-read` and `?acl` got through too. Hence **per-tenant S3 isolation**, two layers,
   because neither is enough on its own (measured):
   - **per-tenant STS credentials** (`TenantS3Isolation`): each signature is made with
     `AssumeRole` credentials on the role `graal.iceberg.sts-role-arn`, whose **session
     policy** bounds everything to `t_<tenant>/` (plus `s3:PutObject` on the bucket ARN: RGW evaluates
     `CreateMultipartUpload` on the bucket). Copy from another prefix (PUT and UploadPartCopy),
     read, write, delete, list outside the prefix: 403. Cached until 5 min before expiry
     (1 h), `x-amz-security-token` signed;
   - **bucket policy** (set by graal-api, rechecked every hour): `Deny` on
     `s3:x-amz-copy-source`, non-private canned ACLs, each `s3:x-amz-grant-*` (one statement
     per key), `PutObjectAcl`. Under STS alone, a public ACL on one's own prefix still got through.
     Verified forms: `StringLike "*"`; `Null: false` and `StringNotEquals "private"` ALSO refuse
     normal PUTs on RGW.
   Proof with production code: `TenantS3IsolationRgwTest` (skipped without a test RGW), 7 attacks
   at 403, normal PUT/GET/UploadPart at 200. **Fail closed**: role absent ⇒ `/aws/s3/sign` answers 501
   (`iceberg.tenant-isolation`), STS or policy down ⇒ 503; never the whole warehouse key,
   unless `graal.iceberg.tenant-isolation-required=false`, reserved for the local loopback (SeaweedFS has no
   STS) and written at startup. RGW prerequisites: `rgw_s3_auth_use_sts=true`, `rgw_sts_key`, the role
   (`docs/handoff/sql-trino-iceberg.md`).
6. **Guards on commit.** The namespace location, a table location, a `write.*.path`, the
   manifest and data files of an `AddSnapshot` and the statistics files
   (`SetStatistics`, `SetPartitionStatistics`) must stay under `s3://<bucket>/t_<tenant>/`: without
   this a tenant would make Trino (which reads the whole warehouse) re-read another's files.
7. **One `trino` warehouse = the whole tenant (v1, orchestrator's decision of 2026-10-02).** The schema
   `t_<tenant>` holds all the tenant's Iceberg tables, without split by project: whoever can
   query the warehouse reads all these tables. The SQL screen says so. A schema per project is a
   dated debt (`backend/CLAUDE.md`, debt 42).
8. **Internal, for real.** graal-api answers 404 to any `/iceberg/**` request that came through an ingress
   (`X-Real-IP`, `X-Forwarded-For` or `Forwarded` present), before any authentication; the
   workspaces VirtualServer (wildcard host `*.ws.<domain>`, which relays everything else to
   graal-api) returns 404 on `/iceberg`. A run reaches the Service directly.

## Consequences

- Proof on k3d (2026-10-02, `dev/seed/iceberg_run.py`): a python run of `graal-run` creates
  `t_energie_demo.proof_facade`, appends three rows, reads the table back, reads back
  `temperature_quotidienne` written by Trino, is refused another tenant's namespace; it
  reaches neither PostgreSQL nor any port 5432, and has no S3 key in its environment. Trino then
  reads back `proof_facade` through `POST /datawarehouses/{id}/queries`.
- Proof of the run token on k3d (2026-10-02, `dev/seed/iceberg_run.py --wait-s 660`): run
  `0be2a1e3…` `complete` in 682 s; the SAME PyIceberg client, with the token read at startup, still writes
  after 660 s of waiting (9 → 12 rows), where the 5 min Keycloak token failed. The short run
  (`b7aca77b…`, 26 s) stays green. The refusals (finished run, other tenant, other identity, token outside
  `/iceberg/`, forged token) are covered by `RunTokensTest` and `RunTokenChainTest`, not live.
- graal-api now carries the warehouse S3 keys (`GRAAL_ICEBERG_S3_*`, the same as Trino) and the
  catalog's PostgreSQL role `trino` (`GRAAL_ICEBERG_JDBC_*`, Secret of the Zalando operator). Without
  `GRAAL_ICEBERG_JDBC_URL`, the facade answers 501 `feature_disabled` (`iceberg`).
- Iceberg Java 1.11.0 (the version of Trino 483) enters the jar: `iceberg-core`, `iceberg-aws`,
  `url-connection` HTTP client of the AWS SDK.
- The catalog RBAC becomes load-bearing: the seed's `/catalog/*` permissions targeted the
  Experience roles; `iam-updates-0.9` rewires them, by identifier then by content.

**Limits, accepted**:
- a run token stays valid up to 20 s after the end of its run (state cache), and as long as the
  run keeps an active status: a run whose end the watcher does not see keeps the facade until the
  ceiling (24 h);
- whoever reads `/workspace/secrets/iceberg.json` during the run (the user's code, by
  construction) acts on the catalog under the job's identity: that is the goal, bounded to the run and to the facade;
- the local loopback (SeaweedFS) signs with the whole warehouse key: per-tenant isolation is not
  exercised there, only by `TenantS3IsolationRgwTest` against an RGW;
- PyIceberg with STS credentials is **proven end to end** on 2026-10-02: RGW 19.2 on the
  k3d network (STS enabled, role created by the commands of `docs/handoff/sql-trino-iceberg.md` §1bis),
  local stack facade pointed at it with isolation REQUIRED, python run `23700a0b…` `complete`
  in 16 s, `t_energie_demo.proof_sts` 0 → 3 rows, 5 objects under `t_energie_demo/proof_sts/`, the
  bucket policy (8 refusals) set by graal-api
  (`dev/seed/iceberg_run.py --table proof_sts --without-trino`, `GRAAL_API_EXTRA_ENV` to the RGW);
- the published python runtime image must embed `pyiceberg` (done in `runtime-images/python`,
  republication to be done);
- Spark (`S3FileIO` with `s3.remote-signing-enabled`) is **not proven**: only PyIceberg is.

## What would change our mind

- STS on the RGW (temporary S3 tokens bounded to `t_<tenant>/`): remote signing
  would become unnecessary, at the price of a dependency on the platform.
- A third-party REST catalog (Polaris, Lakekeeper) accepted on the platform and able to delegate
  authentication to Keycloak per tenant.
- A need for external access (analyst workstation, BI tool outside the cluster): `/iceberg` would have to be routed,
  hence a new decision on exposure and rate limiting.
