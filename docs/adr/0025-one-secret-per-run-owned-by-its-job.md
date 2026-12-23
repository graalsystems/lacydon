# ADR 0025 — One Secret per run, owned by its Job, is the only exception to rule 9 for runs

**Date**: 2026-09-29 · **Status**: accepted · **Scope**: `backend/app` (Kubernetes scheduler),
`deploy/`, `backend/CLAUDE.md` rule 9 · **Amends**: rule 9 of `backend/CLAUDE.md`

## Context

Rule 9 of `backend/CLAUDE.md` says: "`graal-run` receives no Secret. A workspace
runs user code: any Secret materialized there is readable by it."

Yet a run needs two secret things before user code starts:

1. the **client secret of the job's identity**, to obtain a token and call graal-api back
   (`pull-secrets-and-files` drops `unseal.properties`, `low-code` downloads the generated code);
2. the **S3 credentials of the libraries**, so that `prepare-s3` can copy the job's code.

Until 2026-09-28, the rule was followed to the letter and violated in fact: these values
were written **into the pod spec** (`args` of two init containers, literal `env` of
`prepare-s3`), hence readable through `kubectl get pod -o yaml`, and the identity's secret came out in
clear text in `kubectl logs` (`set -x`, `curl -vvv`). Observed on dev for the identity
`previsions-runner`.

R0.3 (commits `dc3955a8`, `1544a25f`) moved these values into one Kubernetes Secret per run.
This is a deliberate breach of rule 9, which must be decided: keep it, or move to another
mechanism.

## Options

| | Option | Reliability | Durability | Cost |
|---|---|---|---|---|
| A | **One Secret per run** `<key>-run-credentials`, created after the Job with an `ownerReference`, read through `secretKeyRef` in the init containers only | The kubelet retries as long as the Secret does not exist; Kubernetes GC deletes it with the Job, without any additional RBAC verb. Proven on k3d and on dev (act 4, runs `6f7c28b5` and following) | Standard Kubernetes mechanism, no component to maintain | Done |
| B | **Single-use token** issued by graal-api at run creation, placed in the Secret instead of the client secret | A short token (5 min by default in Keycloak) expires if the pod waits in the queue (quota, heavy image, full node): the run fails at startup, intermittently. A long token brings nothing more than a secret | Requires an issuing service, revocation and expiry management in graal-api | L |
| C | Go back to the pod spec | — | — | Refused: it is the observed leak |

## Decision

**Option A.** One Secret per run, and only one:

1. **Name** `<key>-run-credentials`, where `key = sig40(jobId, runId)`; run **labels**
   (`tenant_id`, `project_id`, `job_id`, `run_id`); **`ownerReference`** to the object that carries the
   pods (Job, Deployment, TFJob…), set at creation. Created by `create` only (the infra Role
   does not grant `update`).
2. **Minimal content**: the job's identity; the S3 credentials **only** if the run has a
   `FileLibrary`. Nothing else goes in without a new record.
3. **Consumers**: the platform's init containers (`pull-secrets-and-files`, `low-code`,
   `prepare-s3`), through `secretKeyRef`. **Never** the user container: it has neither a reference to the
   Secret nor a ServiceAccount token (`automountServiceAccountToken: false`), and the SA
   `graal-runner` has no Role.
4. **Lifetime** = that of its owner. No run Secret without an `ownerReference`.
5. Rule 9 becomes: "`graal-run` receives no Secret, **except** the Secret of its run
   (ADR 0025) and the platform's pull secret (ADR 0021, D-O4)."

## Consequences

- **Guardrails required of the code**, and tested: `RunCredentialsSecretTest` (ownerReference, minimal
  content), `TemplateComplianceTest` (no secret in `args`, literal `env` or logs; identity through
  `secretKeyRef`), `options.env` values quoted and escaped (otherwise a newline injects a
  `secretKeyRef` to another run's Secret, predictable by its name).
- **What A does not protect**: a user who obtained the `get secrets` permission on
  `graal-run` would read the Secrets of running runs. That permission is only given to the SA `graal-api`.
- **Scope of the S3 keys**: unchanged by this record. It falls under ADR 0021 (D-O9: RGW STS
  after a spike). Until then, the keys handed out are the tenant's, and that is displayed.
- **Left outside this record** (secrets still in clear text in other templates, to be handled before
  re-enabling those runtimes): SAS (`job.yaml`, `pod.yaml`), `database-migration.run.sh`,
  `workflow.yaml`, `metastore.proxy.config`, the `runtime` build registry, CronJob (outside `run()`).
- **Revision**: move to B only if Keycloak allows a token bound to the pod (ServiceAccount token
  projection federated to Keycloak), which would remove every secret from the namespace.

## Update of 2026-09-29 — the S3 credentials of a low-code run (`fix/lowcode-definition`)

**Finding.** A low-code DAG that reads or writes S3 carried its keys in its connector
(`access_key`, `secret_key`). They were stored in clear text in the job options, copied by
`preLowCode` into `job.metadata.definition`, pasted by `low-code.yaml.ftl` into the init
container's **command** (readable through `kubectl get pod -o yaml` from `graal-run`), then emitted as literals
in the generated code.

**Decision** (security review of 2026-09-30 integrated):

1. **The definition no longer goes into the pod.** The `low-code` init container sends to `POST /code?download`
   (existing operation, contract unchanged) only the reference of its run, two form fields
   `job_id` and `run_id`. The definition is **frozen in the run at launch** (run metadata,
   existing contract field: `lowcode_definition`, its SHA-256 digest `lowcode_definition_sha256`,
   `lowcode_identity_id`, `lowcode_mode`); graal-api translates **that version**, verifies
   the digest, rechecks the credentials rule, and returns the code only to the frozen identity. Any
   discrepancy (unknown run, other identity, other language, wrong digest) returns the **same 404**.
2. **The DAG carries neither key nor endpoint**, only the references with fixed names
   `${AWS_ACCESS_KEY_ID}`, `${AWS_SECRET_ACCESS_KEY}` (and `${AWS_SESSION_TOKEN}`); `endpoint` is absent
   or `${AWS_ENDPOINT_URL}`. Any other value is refused by the engine (422, `extra="forbid"`) and by
   graal-api when a job or graph is written (metadata re-read even when stored as a JSON string) and
   when a run is launched (400 `LOWCODE_LITERAL_CREDENTIALS`). The endpoint comes from the **bucket**; an endpoint
   URL that carries credentials is refused (it would be in clear text in the pod spec).
3. **The principal checked is the JOB'S IDENTITY, never the person launching the run.** The bucket that the
   DAG names is only handed over if it carries the label `graal.systems/project` equal to the job's project, and if
   the job's identity has, **through its own assignments only** (`("client", identity_id)`, without
   administrator or internal token), `/bucket/read` — and `/bucket/edit` if the DAG writes to it. An
   administrator or an agent launching someone else's job therefore lends it no permission.
   The bucket's two secrets (tenant vault, ADR 0015) are then opened and go into the
   run Secret: `LOWCODE_S3_ACCESS_KEY_ID`, `LOWCODE_S3_SECRET_ACCESS_KEY`. A single bucket per DAG;
   any refusal → 400 `LOWCODE_S3_BUCKET`, without saying which criterion is missing.
4. **New exception, limited to `LOWCODE_S3_*`.** Point 3 of the decision ("never the user
   container") is amended: the main container of a low-code run reads **these two keys, and these
   alone**, through `secretKeyRef` (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`). It has no reference
   to the job's identity. Justification: the code running there is generated by the platform from the
   DAG (rule 9 of `lowcode/`) and needs these keys to read and write the bucket; previously they
   arrived there in clear text, in the code itself.

**Limits, stated**:
- the keys handed over are the bucket's, **read-write**, on the whole bucket: the run's code
  (hence a malicious DAG accepted by the job's identity) can do anything there — scope to be reduced by STS
  (ADR 0021, D-O9);
- once in the container, the keys are readable by everything running there, and by anyone with
  `get secrets` on `graal-run` (only the SA `graal-api`);
- the attachment to the project is a **label** (no project column, frozen contract): it is worth what
  the permission to modify the bucket is worth;
- Spark executors in cluster mode (pod templates) do not receive these variables;
- the DAG's `password` (SQL) and `sas_token` (Azure) remain literals (debt 34 of
  `backend/CLAUDE.md`).

## Update of 2026-10-01 — external cluster (device, ADR 0027)

The run Secret is created on the run's **target** cluster (same client as its Job). When that
target is a **device**, the cluster is controlled by a member of the tenant, not by the platform:
everything the Secret carries is readable by them (security review of 2026-10-01, point 3). Therefore:

1. **The tenant's RGW keys NEVER leave for a device**, trusted or not: a run with a
   file library or a low-code S3 source is refused (400 `DEVICE_S3_UNSUPPORTED`,
   `JobManager.deviceRunViolation`), and the scheduler removes these keys from the Secret of a
   run on a device anyway (`RunOnDeviceTest`);
2. **the job's identity** (its client secret) only leaves for a device marked **`trusted`** —
   a flag that only the platform administrator sets (column `s_system.device.trusted`,
   false by default; neither the device by its signature nor a tenant member can
   change it); otherwise 400 `DEVICE_NOT_TRUSTED`. Same rule (follow-up review of 2026-10-01) for the
   **warehouse password** of a database migration job (rendered into the run's ConfigMaps) and
   the **registry credentials** of a Docker job (Secret `kubernetes.io/dockerconfigjson`);
3. a run with neither identity nor file library (the smoke test case) creates no Secret, and can
   target any enrolled device whose apiserver is allowed (ADR 0027, M11).


## Update of 2026-10-02 — database migration (`database-migration`)

**Finding.** A `database-migration` job (Liquibase to a warehouse) wrote IN CLEAR TEXT into its
run's ConfigMaps: the target database password (`liquibase.properties`, decrypted from the
vault), the identity's secret and the git repository password (`run.sh`). These ConfigMaps stay
in `graal-run` after the run (no `ownerReference`, debt 21): each run left behind
credentials readable by anyone who reads the namespace's ConfigMaps. The script also called
`curl -vvv -k`: the token in the pod log, and TLS not verified.

**Decision.** These three values go through the run Secret (`GRAAL_DATABASE_PASSWORD`,
`GRAAL_IDENTITY_ID`/`GRAAL_IDENTITY_SECRET`, `GRAAL_GIT_PASSWORD` if there is one), read through
`secretKeyRef` in the **main container** of the migration run — second limited exception
after `LOWCODE_S3_*`, for the same reason: it is this container that opens the connection to the database and
publishes the changelog. Liquibase reads its password from `LIQUIBASE_COMMAND_PASSWORD`. Without an
identity (hence without a run Secret), the run is refused (400 `MISSING_PARAMETER identity_id`) instead
of a broken rendering. No more `-vvv` or `-k`. Proof: `TemplateComplianceTest
#databaseMigrationKeepsItsSecretsOutOfConfigMaps`, golden files regenerated.

**Remaining.** The git password lives in the job options, in clear text in the database (same family as
debt 34); the user's Liquibase changelog runs in the container that sees these
variables (`executeCommand` lets it read the environment there) — these are its own credentials.

## Update of 2026-10-02 (2) — the secrets of a low-code DAG (debt 34)

**Finding.** A SQL connector's `password` and an Azure connector's `sas_token` were
literals of the DAG: in the database (job options, a graph's metadata), in the generated code, in
the archive and in the pod — the flaw that `fix/lowcode-definition` had closed for S3.

**Decision.** These two fields only accept a reference `${secret:<id>}` to a platform
secret (ADR 0015): 400 `LOWCODE_LITERAL_CREDENTIALS` on write and on launch on the
graal-api side, 422 on the engine side, without echoing the value. At launch, `LowCodeSecrets` reads the
run's **frozen** definition and hands over each referenced secret if — and only if — the **job's
identity** holds `/secret/read` on it through its own assignments (the launcher does not enter the
decision, as for S3); never a bucket secret (label `bucket`), never to a device, at
most 16. Any refusal: 400 `LOWCODE_SECRET`, without saying which criterion is missing. The value goes into the
run Secret under `LOWCODE_SECRET_<ID>`, read through `secretKeyRef` in the **main container** —
third limited exception, after `LOWCODE_S3_*` and database migration: it is this container that
opens the connection. Proof: `LowCodeSecretsTest`, `LowCodeCredentialsTest`, low-code golden files
regenerated, `lowcode/tests/unit/dag/test_secret_references.py`.

**Measured.** On dev on 2026-10-02: 0 jobs and 0 graphs (out of 4 and 1) carry `password` or
`sas_token` — nothing to purge. Prod not counted (read access reserved).

**Security review of the same day (security-reviewer, "not mergeable" then fixed).**
- *Identity*: a job's `identity_id` requires `/identity/use` on it (role "Identity User"); a
  run keeps its identity frozen (`fix/secrets-identite`, on main).
- *Project*: a secret is only handed over if it carries `graal.systems/project` = the job's project — the
  identity's permission alone is not enough (inheriting a tenant role would open everything). Stated
  choice: this label is REQUIRED; the alternative "direct assignment on the secret" is not adopted.
- *Destination*: the secret carries `lowcode-host` (`host:port`, or `account.blob.core.windows.net`),
  set at creation, **immutable** (`SecretManager`, like `bucket` and the project), compared with the
  frozen definition before any handover; a secret referenced by two destinations is refused. The DAG
  can no longer divert the host: `url`, `db`, `storage_name`, `container` have a closed form,
  checked on both sides (400 / 422).
- *SQLAlchemy URL*: `URL.create`, the password outside the string.

**Not verified.** No real Azure run; the console does not build these connectors yet.

**Reachable (2026-10-02, `fix/lowcode-sql-joignable`).** The run's NetworkPolicy opens egress to
the ONLY destinations of the secrets handed over (`lowcode-host` resolved at launch: one `/32` or
`/128` entry per address, on its port); nothing without a secret handed over; loopback, link-local and
multicast refused. Stated limit: a DNS change DURING the run is not followed (the
connection fails, it never reaches anything else). Measured on k3d: the linked database is reached (run
`complete`, three rows read back, `12.5`/`7.25`/`3.0`), an arbitrary host is refused at launch, and
the only egress added is `<ip>/32:5432`.

