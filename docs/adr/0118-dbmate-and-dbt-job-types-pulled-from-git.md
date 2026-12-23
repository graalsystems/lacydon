# ADR 0118 — `dbmate` and `dbt` job types pulled from git: no more customer image for client360 jobs

**Date**: 2026-11-14 · **Status**: accepted · **Builds on**: [ADR 0110](0110-dlt-job-type-pulled-from-git.md)
(the pattern: git repository cloned by the `git-clone` init container, platform image),
[ADR 0109](0109-jobs-bind-their-connections.md) (bound connections: the target database),
[ADR 0025](0025-one-secret-per-run-owned-by-its-job.md) (run Secret),
[ADR 0015](0015-tenant-secrets-are-encrypted-in-the-database.md) (sealing) · **Does not touch**: the client360
repository, `dev/smoke/client360/`, the data warehouse.

## Context

After `dlt` (ADR 0110), two client360 jobs still run in a customer image: the SQL migrations
(`dbmate --migrations-dir database/migrations --no-dump-schema up`, then `python database/scripts/apply_role_passwords.py`
which reads `DATABASE_URL` or `POSTGRES_*` and the `BI_*_PASSWORD` secrets) and the `dbt` transformations. The `dbt` type
existed, but it assumes the project is in the customer image (absolute `project_dir`). Goal: these two jobs pull their
code from a git repository and run in a platform image.

## Decision

1. **`dbmate` type** (`DbmateOptions`, additive `DbmateOptions` contract). Fields: `repository` (`GitLibrary`, same rules
   as `dlt`: https, password sealed in the job, `GitRepositories`), `migrations_dir` (relative to the repository, default
   `db/migrations`), `command` from a **closed list** `up` (default), `migrate` (synonym), `status`, `rollback` —
   never `drop` nor `create`: a job neither destroys nor creates a database —, `no_dump_schema` (true by default), `after`
   (a `.py` from the repository run after successful migrations, refused with `status` and `rollback`), `python_path`.
2. **The target database**: the `destination` binding of `connection_bindings` (ADR 0109) — its `<prefix>_URL` variable
   becomes `DATABASE_URL`, read by dbmate from the environment, never as an argument — or, without a binding, a
   `DATABASE_URL` variable or secret of the job. Neither: 400 on write. A binding that is not PostgreSQL: the run stops
   (code 2).
3. **Execution** (`dbmate.run.sh.ftl`, model `DbmateRunModel`): clone by the `git-clone` init container (dlt image, the
   only holder of the git password), then dbmate, then the `after` script. **Exit code = dbmate's; if it is zero, that of
   the `after` script.** dbmate's output is kept and a `GRAAL_RUN_RESULTS` line (tool, command, status, migrations
   applied or rolled back) is emitted. Every variable value goes through `shq` (no shell interpretation).
4. **`runtime-images/dbmate` image**: dbmate 2.37.0 pinned (2.27.0 refused by the CI scan, 2026-11-14), sha256 checked per architecture, python 3.12 + psycopg 3
   (`requirements.lock`), uid 10001, tini, read-only rootfs, `smoke.sh`. Chart value
   `graal.runtime.images.dbmate` (`GRAAL_RUNTIME_IMAGE_DBMATE`) **empty until the first build by CI**:
   a dbmate job then answers **501 `feature_disabled` `runtime-image/dbmate`** (never 404). The CI is declared like
   dlt's (the CI triggers, trigger `graal-runtime-dbmate-trigger`).
5. **`dbt` pulled from git**: `repository` (`GitLibrary`) becomes optional in `DbtOptions`; with it, `project_dir` and
   `profile` are **relative to the clone** (`DbtGit` rules: no leading `/`, no `..` segment) and the platform's dbt image
   (without git) receives the clone from the `git-clone` init container. **Without `repository`, nothing changes**
   (absolute path in the customer image).
6. **Console and MCP**: `dbmate` descriptor in the job type registry (fr/en), not "proven" (no badge
   lifted); the MCP creation tool accepts `type: dbmate` with the same checks as the server, and refuses any
   git password carried by an agent (dlt's airlock rule).

## Consequences

- client360 no longer has a customer image for its dlt, dbmate and dbt jobs, subject to the dbmate image being built
  by CI and then its digest being set (operator's action, outside this lot).
- Contract: additive only (`DbmateOptions`, `DbtOptions.repository`); web client regenerated identically
  (`web/packages/api/contract/merged.yaml` = `backend/protocol/.../merged.yaml`).
- The `dbmate` type cannot destroy a database: the difference from a manual `dbmate drop` is intended.
- Security surface: the `after` script is repository code executed with the job's secrets; it runs in the same
  restricted pod (PSA restricted, non-root, read-only rootfs) and network egress stays limited to the job's connections.

## Evidence

- Tests: `DbmateProgramsTest`, `GoldenTemplatesTest` (goldens `dbmate`, `dbmate-git`, `dbt-git`),
  `TemplateComplianceTest` (PSA restricted), `ShellInjectionTemplatesTest`, `JsonTypeNamesTest`, `ContractStabilityTest`
  (457 schemas), `OpenApiContractCoverageTest`; web: `job-types.test.ts`, typecheck and lint, MCP tests.
- `./deploy/check-charts.sh graal`: helm lint and kubeconform green.

## Not verified

- No real run on a cluster (neither k3d nor dev): the dbmate image is not yet published by CI.
- The behavior of `apply_role_passwords.py` is not replayed here: it depends on the client360 repository.
- `dbt` pulled from git: covered by golden and compliance tests, not by a real run.

## Security review (2026-11-14)

- **Pin `revision` in prod** to a full commit (40 characters): code pulled from a branch runs with the job's
  secrets; a moving branch lets anyone who can push to it execute it.
- `rollback` is **not exposed to MCP agents** (tool enum): console and API only; the backend accepts it.
- A DSN with a password goes into a `DATABASE_URL` **secret**, never into `options.env` (refused with 400).
- Cloning only allows https, without redirects; the GIT_ASKPASS helper lives in memory in the init container only.
