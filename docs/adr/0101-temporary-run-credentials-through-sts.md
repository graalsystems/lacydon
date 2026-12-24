# ADR 0101: Runs receive temporary S3 credentials (STS AssumeRole) scoped to what they read, under an RGW load cap

**Date**: 2026-11-01 · **Status**: **accepted** (armed on dev on 2026-11-02, #508: `issued` then `cached`, out-of-scope object in 403; armed in prod the same day). Decision of principle by Vincent (2026-11-01: replace the tenant's
PERMANENT keys in pods with temporary per-run credentials), with a hard constraint: "care must be
taken that this does not affect Ceph, I do not want to crash the service because of a large number of temporary
keys". Code shipped **disarmed** (`graal.storage.sts.enabled=false`); arming awaits the actions in §6 ·
**Amends**: [ADR 0025](0025-one-secret-per-run-owned-by-its-job.md) (content of the run Secret),
[ADR 0088](0088-infrastructure-by-kubeconfig-and-namespace.md) (refusal of key holders on an untrusted
infrastructure) · **Related**: [ADR 0029](0029-iceberg-rest-facade-in-graal-api.md) (STS for the Iceberg facade, already in service on the
`data` RGW)

## Context

1. **What a pod receives today.** The run Secret (ADR 0025) carries the tenant's PERMANENT keys
   (`libraries-blob-storage-access-*`) for the `prepare-s3` init container (file libraries), and, for a `hadoop`
   job, the lake keys (`datalake-blob-storage-*`) read by the `fetch-job-xml` init container. These keys open
   ALL the tenant's buckets, for writing, with no expiry. A leak (log, image, malicious run
   on an untrusted infrastructure) amounts to permanent access until manual rotation.
2. **The RGW is shared.** Dev and prod serve the same RGW (`<gateway-rgw>`, `data` cluster, **Ceph Tentacle 20.2.4**:
   the operator's documentation, measured on 2026-10-02 with `ceph versions`). STS is **already active** on it
   for Iceberg (`rgw_sts_key`, `rgw_s3_auth_use_sts=true`, roles `graal-iceberg-tenant[-prod]`,
   `docs/handoff/gestes-vincent-iceberg.md` §A). A defect on the graal-api side that floods this RGW affects both
   environments and the platform's other tenants.

## 1. What RGW does with an AssumeRole: sources (tag `v20.2.4` of `ceph/ceph`)

| Question | Answer | Source |
|---|---|---|
| What does AssumeRole read? | the role, by name (`role->load_by_name`), then the trust policy | `src/rgw/rgw_sts.cc` l. 281-297 (`getRoleInfo`), l. 389-409 (`STSService::assumeRole`); `rgw_rest_sts.cc` l. 830 (`RGWREST_STS::verify_permission`) |
| What does it write? | **nothing in RADOS**: random keys + `SessionToken` (keys, expiry, session policy, role, caller) encrypted with `rgw_sts_key` (`encrypt_ext`) and returned as base64 | `rgw_sts.cc` l. 46-137 (`Credentials::generateCredentials`) |
| What does each signed S3 request then cost? | token decryption, expiry and signature check, `role->load_by_id` (read, cached) | `rgw_rest_s3.cc` l. 7009-7036 (`get_session_token`), l. 7054-7148 (`STSEngine::authenticate`) |
| Limits | session policy ≤ **2048** bytes (`MAX_POLICY_SIZE`), session name ≤ 64, default duration 3600 s | `rgw_sts.h` l. 15-20 |
| Duration | ∈ [`rgw_sts_min_session_duration` = 900 s, the role's `max_session_duration`]; global cap `rgw_sts_max_session_duration` 43200 s; a role is born at 3600 s | `rgw_sts.cc` l. 193-278 (`validate_input`); `src/common/options/rgw.yaml.in` l. 3589, 3601; `doc/radosgw/role.rst` l. 55, 319-338 |
| Effective permissions | session policy ∩ role policy (a session never widens the role) | `rgw_common.cc` l. 1183-1208 (`evaluate_iam_policies`) |
| Disabled by default | `rgw_s3_auth_use_sts` is `false`; `rgw_sts_key` has no default | `rgw.yaml.in` l. 3568, 3581 |

**Consequence**: a temporary credential is not an RGW object. There is nothing to purge, nothing that grows with
the number of runs; the cost is CPU (encryption, one `load_by_name` per call), paid at issuance.

## 2. Measurements (DISPOSABLE RGW 20.2.4, local container; never the shared Ceph)

Test bench: `quay.io/ceph/ceph:v20.2.4`, single daemon, scripts in the session scratchpad (`sts-bench/`). Platform
role `graal-run`, caller `graal-sts`, two tenants `t1`/`t2`.

| Measurement | Result |
|---|---|
| 5000 AssumeRole, concurrency 8 | **18.1 s (277/s)**; **0 RADOS objects created** in any pool; reads of the `meta` pool +0 (role cached); write counter of the `log` pool +38 during the run, −122 at rest over the same duration: background noise, not one write per call |
| Isolation (session = one object of `t1-libraries`) | GET of the object 200; another key 403; PUT 403; `t2` bucket 403; LIST 403; AssumeRole with `t1`'s permanent key 403; duration 43201 s 400 |
| Session token size | 536 characters |
| Policy of 30 short resources (1841 B) | accepted |
| Policy of 45 resources (2711 B) | 400 `PackedPolicyTooLarge`, RGW alive |
| **ONE resource of ≥ 1024 characters** (768 passes) | **radosgw DIES**: connection cut, process terminated, no crash dump |
| **BUCKET policy** (`PutBucketPolicy`, owner's PERMANENT key, without STS) with a resource of 1100 characters (512 passes) | **radosgw DIES** likewise |

**The last point is not specific to STS.** Likely cause: `ARN::parse` evaluates each resource with `std::regex`
(`rgw_arn.cc` l. 165-178), whose recursion overflows the coroutine stack on a long string. **Not proven by
a trace** (no dump). Any holder of a key that has the permission to set a policy (the owner of a bucket,
hence every tenant and every managed bucket) can stop the shared RGW with one request. This is an RGW flaw to
report upstream (§6), independent of this ADR; this workstream makes it harder to reach (pods no longer hold
a permanent key) and never goes through it itself (§3.4).

## Decision

### 3.1 A platform role, not a role or a user per run

- **One** RGW user `graal-sts` (the caller, held by graal-api alone) and **one** role `graal-run` whose
  trust policy names only that user. The role policy bounds the worst case: objects of the `*-libraries`
  and `*-datalake` buckets, read-only (v1). Created **once**, by Vincent, never by graal-api.
- The SESSION policy, computed by graal-api for each run, names only what the run reads: each file library
  object (`s3:GetObject`), and for a hadoop job the lake staging prefix
  `tmp/hadoop-yarn/staging/<user>/.staging/<job>/` (`GetObject` + `ListBucket` conditioned on
  `s3:prefix`). Permissions = session ∩ role (§1). Another bucket, another key, a write: 403 (§2).
- MinIO (k3d, vanilla): no role; the caller is a MinIO user whose policy serves as the role,
  `GRAAL_STORAGE_STS_ROLE_ARN` empty.
- **Rejected: one RGW user per run.** It writes to RADOS (user, keys, index) at every run, requires a
  cleanup that can fail (orphans forever, like the C3 realms), and turns a burst of runs into a burst
  of administration writes on the shared RGW: exactly the forbidden load. It does not exist, even behind
  a flag: nothing calls for it as long as the RGW serves STS.

### 3.2 The `RunStorageCredentials` broker: RGW load is bounded in all cases

| Bound | Mechanism | Setting (default) |
|---|---|---|
| At most one call per run | called once in `submit`, BEFORE any Kubernetes object | — |
| Reuse | cache by (tenant, **audience**, normalized scope), audience = `trusted`, or `untrusted:<infrastructure>`: credentials handed to an untrusted cluster are never used elsewhere; reused as long as their expiry covers the run + margin | `cache-max-entries` 1000, `reuse-margin` PT5M |
| No concurrent duplicate | *single-flight*: identical simultaneous runs wait for the same call | — |
| Concurrency | semaphore | `max-concurrent` **4** |
| Rate | slot reservation (one token per 1/rate) | `rate-per-second` **10** |
| Bounded wait | beyond it, refusal WITHOUT a call (`THROTTLED`) | `acquire-timeout` PT5S |
| Retries | only on a transient error (5xx, network, `SlowDown`), exponential backoff + jitter; NEVER on a refusal | `retries` 2, `backoff` PT0.2S |
| Circuit breaker | after N consecutive transient failures, refusal WITHOUT a call during the window | `circuit-failures` 5, `circuit-open` PT30S |
| Duration | `clamp(run timeout + 2 × margin, 900 s, max-duration)` | `max-duration` PT1H (≤ the role's `max_session_duration`) |
| Size | policy ≤ 2048 bytes; beyond that, objects of the same bucket are grouped by their common prefix **only if this prefix is ≥ 16 bytes** (library keys are UUIDs at the root of the bucket: their common prefix is empty, and grouping would open the whole bucket), otherwise refusal; **no resource or condition value > 512 UTF-8 bytes is ever sent** (§2) | constants `SessionPolicy.MAX_BYTES`, `MAX_ARN_BYTES`, `MIN_COLLAPSED_PREFIX_BYTES` |
| Shape of values | granted key in ASCII `[A-Za-z0-9._/-]` only (≤ 400 bytes, no `.`/`..` segment or empty segment; a prefix ends with `/`, never empty); library key = the one the STORAGE confirmed at resolution (metadata read in the tenant's libraries bucket), not the job's string; hadoop staging user = the one GRAAL computes for THIS job (`graal-` + 26 hex characters of SHA-256(tenant:job), shape `^[a-z_][a-z0-9_-]{0,31}$`): a `hadoop-user` declared by the author must equal it (absent or empty: accepted), never another one (3b review of 2026-11-01, an author of the same tenant can no longer name another job's staging); job id (that of the Hadoop client, which graal does not issue) `^job_[0-9]{1,20}_[0-9]{1,10}$`, it only opens UNDER this job's directory; otherwise 400 `RUN_STORAGE_CREDENTIALS_REFUSED` (`INVALID_SCOPE`), without a call | `RunStorageScope.Grant`, `RunStorageScopes` |
| SDK | `AwsRetryStrategy.doNotRetry()` (retries are the broker's, counted), timeouts 3 s / 10 s / 15 s | — |

Worst case, whatever the number of runs launched: **10 AssumeRole/s, 4 in flight, per replica** of graal-api (two in
prod: 20/s), that is < 10% of the throughput measured on a single daemon (§2), with no RADOS write. Keys are held in
memory (never in the database, never logged: redacted `toString`).

**This cap does NOT cover all of graal-api's AssumeRole calls.** The Iceberg facade (`TenantS3Isolation`, ADR 0029)
calls AssumeRole on its own, OUTSIDE this broker: without a limiter or *single-flight*, with its own cache by
tenant prefix (1 h session, renewed 5 min before expiry). Its steady-state load is bounded by the number
of tenants that sign (≈ one call per tenant per hour per replica); simultaneous requests from
the same tenant at renewal may each make their own call. Not measured; bringing it under this broker is a
possible follow-up, not done here.

### 3.3 Explicit failure, no storm

The run fails BEFORE any Kubernetes object, with no automatic retry by graal-api:
- transient (`THROTTLED`, `UNAVAILABLE`, `CIRCUIT_OPEN`) → **503 `RUN_STORAGE_CREDENTIALS_UNAVAILABLE`** + `Retry-After`;
- permanent (`DENIED`, `SCOPE_TOO_LARGE`, `NOT_ON_PLATFORM_STORE`) → **400 `RUN_STORAGE_CREDENTIALS_REFUSED`**.

A scheduled trigger that replays a refused run goes through the same bounds again: it cannot exceed the rate.
Metric `graal.storage.sts.calls{outcome}` (`issued`, `cached`, `joined`, `refused`, `unavailable`, `throttled`,
`circuit_open`, `invalid_scope`): an alert on `throttled`/`circuit_open` says the cap is being used.

### 3.4 Run Secret and consumers

- With STS armed, the run Secret carries TEMPORARY `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` + `AWS_SESSION_TOKEN`,
  and for hadoop temporary `GRAAL_DATALAKE_*` + `GRAAL_DATALAKE_SESSION_TOKEN`; no permanent key.
- Consumers reviewed: `prepare-s3` and `fetch-job-xml` (aws-cli, reads `AWS_SESSION_TOKEN`); `prepare-s3` no longer runs
  `aws s3 ls` (the session has no `ListBucket` on the whole bucket). Templates `job.yaml.ftl`, `pod.yaml.ftl`.
- **Out of scope for v1**: the `LOWCODE_S3_*` BUCKET keys (low-code DAG, hadoop's `s3a://` through `HadoopS3Access`,
  SAS output, YARN containers): these are per-bucket keys, not the tenant's; they stay permanent.
  S3A (`EnvironmentVariableCredentialsProvider`, SDK v2) and boto3/s3fs read `AWS_SESSION_TOKEN`: the follow-up is
  possible without changing tools.

### 3.5 Untrusted infrastructure: one choice, plus a hard rule

`graal.storage.sts.allow-untrusted` (**false** by default, Vincent's decision): when true, a run on an untrusted
infrastructure receives its libraries and its lake under bounded temporary credentials, instead of being refused
(`INFRASTRUCTURE_NOT_TRUSTED`). Holders of bucket keys (low-code, SAS with S3 output) remain refused.

## Consequences

- Pods without a permanent tenant key (libraries, lake) as soon as armed; a leak = reading a few objects
  for ≤ 1 h.
- A new launch dependency: RGW STS unavailable ⇒ runs with libraries in 503 (after the circuit breaker,
  without a call). STS disarmed: previous behavior, byte for byte (tests `RunCredentialsSecretTest`,
  `TemplateComplianceTest` unchanged).
- REST contract: **no change** (two explicit error codes, on 400/503 responses already declared).
- Chart: `api.s3.sts.*` (nothing is emitted when disarmed), two optional Infisical `/app` keys
  `STORAGE_STS_ACCESS_KEY_ID` / `STORAGE_STS_SECRET_ACCESS_KEY` (`backend/ENV.md`).
- Proofs: `SessionPolicyTest`, `RunStorageCredentialsTest` (*single-flight*, cap, rate, circuit breaker, retries,
  cache), `RunStorageCredentialsMinioTest` (real MinIO: isolation 200/403, **16 runs over 4 scopes → 4 calls**,
  cap of 2 held), `RunStorageSessionTest`, `RunStorageCredentialsRgwLiveTest` (skipped without
  `GRAAL_TEST_RGW_STS_ENDPOINT`; green against the disposable RGW 20.2.4: platform role session reading a bucket
  of another user, long ARN refused BEFORE the RGW, which stays alive).
- **Not verified**: the shared `data` RGW (no role created, no write: instruction), a real run on k3d,
  the Iceberg facade (`TenantS3Isolation`) whose session policy does not explicitly bound the length of its
  prefix (tenant id): to be verified.
- **Measured on dev on 2026-11-03 (workstream 7c, #504)**, `docs/handoff/preuve-hadoop-staging-sts.md`,
  `dev/smoke/hadoop-staging-sts-dev.sh`:
  - **3b review proven**: a `hadoop` job whose declared `hadoop-user` differs from the computed user is refused
    (400 `RUN_STORAGE_CREDENTIALS_REFUSED`, `INVALID_SCOPE`, which names the expected user, equal to the local computation
    `graal-` + 26 hex of SHA-256(tenant:job)), with no Kubernetes object and no STS call (counter unchanged on
    both replicas).
  - **The YARN bridge is NOT covered, and that is consistent with §3.4**: its runs are `bash` jobs
    (`YarnApplications.createJob`), which receive the keys of the bridge's BUCKET, permanent. A stock Hadoop client that
    submits to the bridge therefore never produces STS credentials. Bringing them in would require writing in the `graal-run` role
    (the ApplicationMaster writes output and history in `s3a`): not decided.
  - **The raw `hadoop` type does not run on dev**: Kyverno (`tenant-guardrails`, `only-harbor-images`) refuses the
    Job, because the `fetch-job-xml` init container pulls `amazon/aws-cli:2.7.21`. The STS call happens BEFORE this refusal (credentials
    issued for nothing); without a `command` or a `graal.systems/x-hadoop-job-id` label, the launch returns 500 after the STS call.
    No job of this type exists on dev. **Vincent's decision (2026-11-03): cut it off.** Creation, update,
    launch and execution answer 501 `feature_disabled` (`job-type/hadoop`, `HadoopOptions.FEATURE`), before any
    credential: the staging scope (§3b) no longer has a live path, its code remains covered by its unit tests.

## 6. Vincent's actions (on the storage node, in this order)

```bash
# 0. STS is already active (Iceberg): check, without changing anything:
ceph config get client.rgw rgw_s3_auth_use_sts          # expected: true
ceph config get client.rgw rgw_sts_max_session_duration # ≥ 3600
ceph config get client.rgw rgw_enable_ops_log; ceph config get client.rgw rgw_enable_usage_log  # true = one write per request: know this before arming
# 1. The caller (a single one, for dev and prod, or one per env.); its keys go into Infisical /app
#    STORAGE_STS_ACCESS_KEY_ID / STORAGE_STS_SECRET_ACCESS_KEY, nowhere else:
radosgw-admin user create --uid=graal-sts --display-name="graal-api STS"
# 2. The role:
radosgw-admin role create --role-name=graal-run --max-session-duration=3600 \
  --assume-role-policy-doc='{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":["arn:aws:iam:::user/graal-sts"]},"Action":["sts:AssumeRole"]}]}'
radosgw-admin role-policy put --role-name=graal-run --policy-name=tenant-read \
  --policy-doc='{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket"],"Resource":["arn:aws:s3:::*-libraries","arn:aws:s3:::*-libraries/*","arn:aws:s3:::*-datalake","arn:aws:s3:::*-datalake/*"]}]}'
# 3. Check: radosgw-admin role get --role-name=graal-run
```

Then `values-dev.yaml`: `api.s3.sts.enabled: true`, `roleArn: arn:aws:iam:::role/graal-run`; a run with a library
on dev; read `graal_storage_sts_calls_total`. Decide on `allowUntrusted`. **Report upstream** the crash of §2
(Ceph tracker, security category) and, in the meantime, know that a tenant can stop the shared RGW with
`PutBucketPolicy`.

## What would change our mind

- An AssumeRole that writes to RADOS in a future version (re-read `generateCredentials` at every Ceph
  upgrade) → tighten rate and cache.
- Runs whose scope exceeds 2048 B even grouped → a scope at bucket prefix level, or a second role.
- The need to write (job outputs) → extend the role and `Grant.writePrefix`, already provided, after a measurement.

## Addendum of 2026-11-06: a second role, `graal-bridge`, for the client of a YARN bridge

**Context.** The Hadoop client of a workstation that submits to the YARN bridge (ADR 0054, ADR 0105 lot H11) reads and writes
anywhere in the bridge's bucket: inputs, staging, output. The `graal-run` role only reads `*-libraries` and
`*-datalake`, and `SessionPolicy` refuses a whole bucket by construction: it does not fit. The
`GetSessionToken` route signed with the bucket keys is refused by the RGW (AccessDenied, measured on 2026-11-06 on
`graal-app-dev` then on a dedicated user): RGW requires an IAM `sts:GetSessionToken` policy on the user,
which Ceph 20.2.4 does not set from the command line (only managed policies).

**Decision.** A second role, distinct from `graal-run`: `arn:aws:iam:::role/graal-bridge`, assumed by
`graal-sts` ALONE (the same caller), session of 12 h at most (`rgw_sts_max_session_duration` = 43200). Role permission:
objects (`GetObject`, `PutObject`, `DeleteObject`, multipart uploads) on `arn:aws:s3:::*/*`, and
`ListBucket`, `ListBucketMultipartUploads`, `GetBucketLocation` on `arn:aws:s3:::*`. The SESSION policy, written
by graal-api (`YarnS3SessionTokens#bucketPolicy`), bounds to a single bucket: the bridge's, named by its metadata
and granted to the bridge identity (`/bucket/read` + `/bucket/edit`, `LowCodeS3Credentials`). Nothing widens beyond
one bucket; no wildcard in the session policy; bucket name matching the S3 pattern or refusal.

**What it costs, and why it is accepted.** Before the session policy, the role carries access to the objects of
ALL the buckets of the shared RGW: only `graal-sts` assumes it, and graal-api already holds RGW administration keys
(`graal-app-{dev,prod}`, caps `users=*`, `buckets=*`) that give more. A compromise of graal-api gains
nothing from it; a bridge client, for its part, now only receives temporary keys bounded to the bucket.

**Measurement (shared Ceph, 2026-11-06).** `radosgw-admin role create --role-name=graal-bridge --max-session-duration=43200`
(trust: `arn:aws:iam:::user/graal-sts`) then `role-policy put --policy-name=bridge-bucket`. AssumeRole of
`graal-sts` with the session policy of `energie-demo`: accepted (12 h); `put`/`get`/`delete` and listing in
`energie-demo` through the VIP `<rgw>:7480`; `graal-iceberg` and `graal-admin-libraries` refused (AccessDenied).

**Setting.** `yarnBridge.s3Sts.endpoint` (the STS, same host as the buckets) + `yarnBridge.s3Sts.roleArn` →
`GRAAL_YARN_S3_ROLE_ARN`. Role or caller keys absent: the previous mode. Fail closed.
