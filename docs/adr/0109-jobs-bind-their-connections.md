# ADR 0109: A job BINDS its project's connections: role, prefix, run variables

**Date**: 2026-11-05 · **Status**: proposed (Vincent's feedback of 2026-11-05: "connections are declared but
are of no use") · **Completes**: [ADR 0071](0071-data-connections-of-a-project.md) (connections of a project),
[ADR 0108](0108-connection-of-every-managed-resource.md) (connection of every managed resource),
[ADR 0025](0025-one-secret-per-run-owned-by-its-job.md) (one Secret per run) · **Does not touch**: `options.connections`
(network egress only, lot L1), the `connection_id` connection of a Sqoop job, the job's secrets (`secrets`).

## Context

A project connection (ADR 0071) can be tested and inspected from graal-api, and `options.connections` opens its
destination in the run's NetworkPolicy. But **no run reads its credentials**: apart from Sqoop (`connection_id`) and
low-code (`${secret:<id>}`), a job that wants to reach its database or API has to copy host, user and password
into its own secrets. This is what the client360 jobs do (Entra and Google Analytics tokens, DSN of the
`analytics` database): the connection and the job secret say the same thing twice, and only the latter is used.

Vincent decided: **a binding with a role (source or destination) and a variable prefix**.

## Decision

1. **Contract (additive).** Common options of a job: `connection_bindings: [{connection_id, role, prefix}]`,
   at most **16**. `role` ∈ {`source`, `destination`}. `prefix`: `^[A-Z][A-Z0-9_]{0,47}$`, unique within the job,
   neither a prefix reserved by the platform (`GRAAL`, `LOWCODE`, `OTEL`, `AWS`, `KRB5`, `HADOOP`, `SPARK`, `JDK`, `JAVA`,
   `PYTHON`, `LIQUIBASE`, `POD`, `NODE`, `VIDEO` and their sub-prefixes `X_…`), nor the extension of another prefix
   of the job (`A` and `A_BASE` would both produce `A_BASE_URL`). Schema `ConnectionBinding`, `NON_EMPTY` field.
   **A binding implies `connections`**: the bound connection opens the run's network egress like a referenced connection
   (union of the two lists, 16 at most).

2. **Writing the job** (`JobManager.checkConnectionBindings`, creation and PATCH, before the check of referenced
   connections): shape above, then each connection read through the connections port **under the caller's permission**
   (`/project/read`, the read rule of connections) within the **job's project** (a connection of another project or
   another tenant does not exist there), of a supported type, with its fields (host of a database, `base_url`,
   `bucket_id`), and none of whose variable names is already set by `options.env`. Any refusal: **400 `JOB_INVALID`** that
   names the binding (`connection_bindings[i]: …`). Nothing is opened at write time.

3. **The names: one rule.** `<prefix><sep><SUFFIXE>`, `sep` = `__` if the prefix already contains `__`, `_` otherwise.
   - `SOURCE_PG` → `SOURCE_PG_HOST`, `SOURCE_PG_PASSWORD`…;
   - `DESTINATION__POSTGRES` → `DESTINATION__POSTGRES__HOST`…, and **`DESTINATION__POSTGRES__CREDENTIALS`, the DSN that
     dlt reads** for its `postgres` destination. The DSN is always set twice, `_URL` and `_CREDENTIALS` (same
     value): no special "if dlt" case.

   | Family | In clear in the Job | In the run Secret (`secretKeyRef`) | Mounted file |
   |---|---|---|---|
   | Database (`postgresql`, `mysql`, `mariadb`, `sqlserver`, `oracle`) | `TYPE`, `ROLE`, `HOST`, `PORT`, `DATABASE`, `SCHEMA`, `USER`, `SSLMODE` (libpq vocabulary: `disable`, `require`, `verify-full`), `JDBC_URL` (without password) | `PASSWORD`, `URL` and `CREDENTIALS` = DSN `<scheme>://user:pass@host:port/database[?sslmode=…&sslrootcert=…]` (RFC 3986 encoded; TLS parameters for PostgreSQL, and for MySQL/MariaDB when a certificate is pinned, see 5; schemes `postgresql`, `mysql`, `mariadb`, `mssql`, `oracle`) | — |
   | MANAGED database (`data_warehouse_id`, ADR 0108) | same, **host and port of the WAREHOUSE** re-read at launch, `SSLMODE=verify-full` | same, pinned DSN (`sslrootcert`; `ssl_ca` + `ssl_check_hostname` for MySQL/MariaDB) | `SSLROOTCERT` = path of the warehouse certificate, `/etc/graal-connections/<NAME>.pem` |
   | `http` | `TYPE`, `ROLE`, `BASE_URL`, `URL` (= `BASE_URL`, added on 2026-11-06: client360 reads `BOOND_API_URL`, `WEBFLOW_API_URL`, `PENNYLANE_<ACCOUNT>_API_URL`; a `BOOND_API` prefix provides them), `USER` (basic), `AUTH_HEADER_NAME` | `TOKEN` (bearer, named header), `PASSWORD` (basic), `AUTH_HEADER` (the header ready to send: `Bearer …`, `Basic …`, or the raw value) | — |
   | `s3` (`bucket_id`) | `TYPE`, `ROLE`, `ENDPOINT_URL`, `BUCKET`, `REGION`, `PATH`, `URL` (`s3://bucket/path`) | `ACCESS_KEY_ID`, `SECRET_ACCESS_KEY` (the BUCKET keys) | — |

   The variables of a binding are set **after** `options.env` (and writing refuses a name set on both sides).
   Consequence of adding `URL` to `http` (2026-11-06): a job that already set `<P>_URL` in `options.env` alongside
   an `http` binding with prefix `<P>` is now refused (400 `JOB_INVALID`, at PATCH as at launch): remove
   the variable from `env`, the binding provides it. No collision between bindings: `<P>_URL` of a prefix `P` only meets
   the name of another binding if one of the prefixes extends the other, which the shape already refuses.

4. **Launch** (`scheduler.k8s.ConnectionBindings`, which **generalizes `SqoopConnections`** to all job types):
   resolved **before** everything else in the launch (identity, target, Kubernetes objects): a refusal leaves nothing behind.
   - **Who decides: the job's IDENTITY, never the launcher**, through `LowCodeSecrets.boundSecret`: the identity has
     `/secret/read` on the connection's secret, and the secret carries the immutable labels `graal.systems/project` = the
     job's project and `lowcode-host` = the connection's destination. **Without exception** (review of 2026-11-05): the
     **platform** connection of a managed warehouse (`managed: true`, companion secret created by graal, ADR 0108) follows
     the same rule: `/secret/read` of the identity on this secret, and its labels. Reading the warehouse is NOT enough to
     receive the password of `graal_ro`.
   - **Any connection that designates a warehouse** (`data_warehouse_id`, managed or not, with or without `secret_id`) requires
     IN ADDITION `/datawarehouse/read` of the identity on that warehouse, checked BEFORE re-reading the warehouse, opening its
     host to egress and mounting its certificate. A readable warehouse not managed by graal remains refused.
   - A bucket: its keys, under the rules of `LowCodeS3Credentials` (project label on the bucket, `/bucket/read`, and
     **`/bucket/edit` for a destination**). A job without an identity receives no secret. Refusal: **400
     `RUN_CONNECTION_INVALID`** that names the binding, the missing permission and the expected labels, never the value.
   - **Every secret value goes through the run Secret** (`<key>-run-credentials`, ADR 0025: `ownerReference` to
     its Job), under the key `binding.<NAME>`: the dot, which no variable name contains, separates these keys from those
     of the platform by construction. The main container reads them by `secretKeyRef`; the certificate of a managed
     warehouse is mounted read-only (`secret` volume, `items` = only the `binding.*` file keys, 0444). No
     init container sees them.
   - **Never to a tenant cluster**: a binding that carries a secret value or a file to an
     untrusted infrastructure or a device returns **400 `INFRASTRUCTURE_NOT_TRUSTED`** (like the keytab, the Sqoop
     password or the lake keys); a run on a device is refused from resolution (`RUN_CONNECTION_INVALID`), a device in
     agent mode by `DEVICE_IDENTITY_UNSUPPORTED`.
   - **Scope**: the main container of `job.yaml.ftl` (all ordinary job types). A **continuous** job or
     an image build refuses its bindings at launch (400 `RUN_CONNECTION_INVALID`), rather than leaving without
     them; secondary pods (distributed Spark workers, Flink TaskManagers) do not receive them.

5. **Managed database: pinning in runs.** The "Not covered" of ADR 0108 ("runs encrypt without pinning") is
   closed for runs that BIND the connection: `SSLMODE=verify-full`, `SSLROOTCERT` (file), DSN and JDBC URL
   (`sslrootcert` for pgjdbc, `serverSslCert` for the MariaDB driver) target the warehouse certificate. A managed
   database predating TLS (without a certificate) keeps the connection's `ssl_mode`. Sqoop (`connection_id`) and low-code
   do not change.
   - **Pinned MySQL/MariaDB DSN** (review of 2026-11-05: without a parameter, `_URL` and `_CREDENTIALS` left without
     TLS): `mysql://…/base?ssl_ca=/etc/graal-connections/<P>_SSLROOTCERT.pem&ssl_check_hostname=true` (same for
     `mariadb://`). This is the form of the **SQLAlchemy MySQLdb** dialect, shared by `mysql+pymysql://`,
     `mariadb+pymysql://` and `mysql://` (mysqlclient): the `ssl_*` keys of the URL become the `ssl` dictionary of the
     driver; with `ca`, PyMySQL requires the certificate (`CERT_REQUIRED`) and verifies the name. **mysql-connector-python
     does not accept it** (`ssl_check_hostname` is unknown to it, it refuses the argument): with it, read `_HOST`,
     `_PORT`, `_USER`, `_PASSWORD` and pass `ssl_ca=<_SSLROOTCERT>`, `ssl_verify_identity=True`. Read in the driver
     sources, **not executed** against a real database.

## Alternatives ruled out

- **Fixed names per type** (`PGHOST`, `PGPASSWORD`…): a job that reads two databases (source and destination) cannot.
- **Prefix derived from the connection name**: a rename in the console would break the job code; the prefix is a
  contract of the JOB, chosen by its author.
- **Opening the secret under the LAUNCHER's permissions**: an administrator who launches an author's job would hand the pod a
  secret the author cannot read (same reasoning as the review of 2026-09-30 on low-code S3 keys).
- **Mounting the whole run Secret as files** (`envFrom`/whole volume): would hand the user's code
  the job identity and the init containers' credentials. Each key is referenced one by one.
- **A DSN in clear when the connection has no password**: two rules instead of one; the DSN always goes to the
  run Secret.
- **Computing an OAuth or JWT token on the graal-api side and handing it to the run**: a token expires during a long run and
  would make graal-api an issuer of third-party tokens; ruled out, see "What remains".

## Security

- No secret value in the rendered Job, nor in a ConfigMap, nor in a log (`toString` of resolutions without
  values, error messages without values): `TemplateComplianceTest#boundConnectionsCarryNoSecretInTheJob`.
- The decision only depends on the job identity and on immutable labels: neither the launcher nor the job body can
  send a password to a destination other than that of its connection.
- Reserved prefixes and the ban on nesting prevent a binding from replacing a platform variable
  (`GRAAL_*`, low-code `AWS_*`, `KRB5*`) or another binding.
- `backend/CLAUDE.md`, rule 9: a new written and bounded exception.
- **What the bound is NOT** (review of 2026-11-05):
  - **A `source` binding of a bucket receives the RW keys of the bucket.** `role` only decides the permission required
    (`/bucket/read`, plus `/bucket/edit` for `destination`); the keys handed over are the same, those of the bucket, which
    write. There is today no read-only key per bucket: job code bound as `source` can
    write into the bucket.
  - **For arbitrary code, the `lowcode-host` label no longer bounds the use of the secret.** In low-code, graal
    writes the code that opens the connection: the label guarantees that the password only goes to its destination. A
    bound job executes its author's code, which receives the value as a variable and can send it wherever its egress allows.
    The real boundary is therefore **"identity holding `/secret/read` + project label"**: **whoever can edit a job
    carrying identity X obtains the project secrets that X reads** (they bind the connection, launch, and read the variable).
    Granting `/identity/use` on X, or `/job/edit` on a job that carries it, is granting those secrets. The
    `lowcode-host` label remains required (it prevents handing a secret over with a connection of ANOTHER destination), but does not
    protect against the job author.
  - At modification, the connections (bound, then listed in `connections`) are only read AFTER the check of the
    permission to edit the job (`updateJob`: within `doIfAnyPermissions`); before, a project reader received 400
    `RUN_CONNECTION_INVALID` "… is not a data connection of project" for a PATCH they had no permission to
    make (`ConnectionBindingsContextTest#bindingsAreReadAfterTheEditRight`).

## What remains

- ~~OAuth `client_credentials` (Entra) and JWT RS256 (Google Analytics service account): not implemented.~~ **Decided
  and done by [ADR 0112](0112-oauth-token-of-an-http-connection-obtained-by-the-run.md)** (2026-11-05): the token is obtained
  by a platform init container, the main container sees neither the client secret nor the key; the proposal
  above ("the run does the exchange itself", key mounted in the main container) is ruled out.
- Non-bindable types: `sftp`, `hdfs`, `hive-metastore`, `trino`, `kafka`, `pulsar` (400 at write; they remain
  listable in `connections`).
- Network egress of an `s3` connection to an endpoint outside the platform: as for low-code, not opened by the
  binding.
- Continuous jobs, secondary pods of distributed types, image build: no binding (explicit refusal).
- Console: the job edit screen (choose a connection, a role, a prefix; show the variables): next
  workstream. Front client regenerated from the contract (`web/packages/api`, generated, not tracked by git).
- Not verified: a real run on k3d (run Secret, `secretKeyRef`, certificate mount, `verify-full` connection to
  a managed database), dev, prod, client360's dlt job itself.

## Tests

- `ConnectionBindingsTest` (resolver, real `LowCodeSecrets` and real `LowCodeS3Credentials`, RBAC and vault mocked):
  all families, dlt convention, managed database (warehouse host, certificate; `/datawarehouse/read` alone →
  refusal, `/secret/read` also required; pinned managed MySQL), any connection with `data_warehouse_id` without
  `/datawarehouse/read` → refusal before any read of the warehouse, refusals (identity without permission, without identity, secret
  bound elsewhere, other project, device, S3 destination without `/bucket/edit`).
- `TemplateComplianceTest#boundConnectionsCarryNoSecretInTheJob`: no secret value in the rendered Job;
  `secretKeyRef` to the run Secret only; read-only mount of the file keys only.
- `ConnectionBindingsContextTest` (real context): write refused for a connection of another project and of another
  tenant, invalid or reserved prefix; binding read back as is; identity without permission → refusal at launch;
  PATCH by a project reader → 403 before any read of connections.
