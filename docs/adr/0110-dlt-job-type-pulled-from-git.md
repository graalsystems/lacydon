# ADR 0110: `dlt` job type: a dlt pipeline pulled from git, in the platform image

**Date**: 2026-11-05 · **Status**: proposed (request from Vincent of 2026-11-05: "the client360 jobs are custom
docker; I want them to use dlt directly and rely on a git repo: a generic dlt job, no need
for a custom image") · **Builds on**: [ADR 0109](0109-jobs-bind-their-connections.md) (bound
connections), [ADR 0072](0072-run-artifacts-lineage-quality-preview.md) and lot L4 of
[ADR 0083](0083-operating-a-customer-pipeline-in-graal-run.md) (`GRAAL_*` log lines),
[ADR 0025](0025-one-secret-per-run-owned-by-its-job.md) (run Secret), [ADR 0015](0015-tenant-secrets-are-encrypted-in-the-database.md)
(sealing) · **Does not touch**: the client360 repository, workflows, run metrics (lot F, plugged in since: §7).

## Context

The client360 jobs (Entra, Google Analytics…) are `docker` jobs: one image per customer, built and pushed
at every change, which embeds dlt, the code and its dependencies. graal only sees a container: neither rows loaded,
nor tables, nor lineage. Yet the code of a dlt pipeline is ordinary Python in a git repository, and dlt can describe itself
(traces of `pipeline.run()`). The platform's `runtime-images/dlt` image exists (b5d6f41b: python 3.12, dlt
1.29.1, git, uid 10001, `DLT_DATA_DIR=/tmp/graal-dlt`, telemetry off).

## Decision

1. **Contract (additive).** `DltOptions` on the `Options` discriminator (`type: dlt`): `repository` (`GitLibrary`: https
   URL, revision, user, password), `project_dir`, `python_path`, `module` OR `file`, `parameters` (≤ 100),
   `pipeline_name`; and, like any job, `connections` and `connection_bindings` (ADR 0109). In `merged.yaml`,
   `system-v100.yaml` and the `web/packages/api` copy.

2. **Writing rules** (`DltPrograms.check`, 400 `INVALID_DEFINITION` that names the field): repository required,
   rules of a SAS project's repository **moved out into `GitRepositories`** (https without credential in the URL, revision
   without a leading `-`, no control character); `repository.path` refused (`project_dir` takes its place);
   `project_dir`, `python_path`, `file` relative, `[A-Za-z0-9._/-]`, without a `..` segment; exactly one of `module`
   (dotted name) and `file` (`.py`); non-null parameters, without NUL, 4 KiB each; `pipeline_name`
   `[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}`. No GPU. The git password is **sealed in the job** like that of a
   SAS project (`SasGitPasswords`, generalized: a GET only returns `enc:v1:…`).

3. **The repository is cloned by the platform, not by the customer's code.** Init container `git-clone` (`job.yaml.ftl`),
   **platform** dlt image even if the job sets `docker_image`, read-only rootfs: `git init`, `fetch
   --depth 1` of the revision, `checkout --detach`, into the `emptyDir` `/workspace/repo`; commit recorded in
   `/workspace/.graal-git-commit`. It is the **only** holder of `GRAAL_GIT_PASSWORD` (`secretKeyRef` to the run
   Secret, added by `putGitPassword` to `RUN_SECRET_ALWAYS`), passed to git through a `GIT_ASKPASS` written in `/tmp` and
   erased on exit: never in a URL, an argument, `.git/config` or the log. The main container sees
   neither the password nor a URL carrying one (`TemplateComplianceTest#dltGitPasswordStaysInTheGitCloneInitContainer`).
   Rule 9 of `backend/CLAUDE.md`: new written exception.

4. **Network egress to the git host: the existing mechanism.** The run's NetworkPolicy only opens the destinations
   of referenced (`options.connections`) or bound connections. **What the user declares**: an `http` connection of the
   project whose `base_url` is the repository host (`https://git.example.fr`), referenced in `connections`; likewise for each
   API read by the pipeline (or bound as `source`, ADR 0109). A refused clone says so in the `git-clone` log.

5. **The run** (`dlt.run.sh.ftl`, main container, platform dlt image or `docker_image`): job secrets
   as variables, `cd <repository>/<project_dir>`, `PYTHONPATH=<platform folder>:<repository>/<python_path>`, read-only
   rootfs, `DLT_DATA_DIR=/tmp/graal-dlt`, `RUNTIME__DLTHUB_TELEMETRY=false`, then `python -m <module>` or
   `python <file>` with the parameters (options, job, run), each passed through `shq`. **The exit code is that of the
   customer's program.** `NORMALIZE__WORKERS` stays at the dlt default: beyond that, dlt starts a "spawn" pool that
   re-imports the customer's main module.

6. **Capturing every `pipeline.run()` without touching the code**: a platform `sitecustomize.py`, at the head of
   `PYTHONPATH`, hooks a module onto dlt's tracking hook (`dlt.pipeline.trace.TRACKING_MODULES`, after the import
   of `dlt.pipeline`, which reassigns it) and writes one JSON line per end of step (`extract`, `normalize`, `load`, `run`)
   into `/tmp/graal-dlt/graal/traces.jsonl`: tables and rows, load packages, failed jobs, schema,
   destination (schema, host, port, database or file: **never** the user or password). Verified in
   the `graal-rt-test/dlt:1.29.1` image, read-only rootfs (`DltRunTest`).

7. **At the end of the run, whatever the exit code**, two stdlib scripts launched by `python3 -I` (neither the
   customer's `PYTHONPATH` nor the sitecustomize), never blocking:
   - `GRAAL_RUN_RESULTS`: `type: dlt`, status (`success`, `failure`, `warning` if a load job failed,
     `no_pipeline`), rows loaded per table (excluding `_dlt_*`), packages, failed jobs (≤ 50), destinations, commit;
   - `GRAAL_RUN_REPORT`: `producer: dlt`, one invocation per `pipeline.run()`, **one step per table and per phase**
     (`extract`, `normalize`, `load`), `depends_on` on the previous phase, normalized outcome;
   - `GRAAL_OPENLINEAGE`: START and COMPLETE|FAIL of the graal run, one terminal event per `pipeline.run()`; outputs =
     loaded tables, **named like dbt sources** (openlineage-dbt 1.55) so that dlt and dbt join up:
     `postgres://<host>:<port>` and `<base>.<dataset>.<table>`; DuckDB `duckdb://<file>`, `<name>.<dataset>.<table>`;
     filesystem `s3://<bucket>`, `<path>/<dataset>/<table>`; inputs = connections bound as `source`
     (ADR 0109), without ever reading a secret value. Validated against the OpenLineage 2-0-2 schema and its facets
     (`DltLineageTest`).
   - `GRAAL_RUN_METRICS` (ADR 0111, added on 2026-11-06): `dlt.rows_loaded` (total, WITHOUT dimension: the series of a
     job sums the dimensions of an additive unit, hence a separate name for tables), `dlt.table.rows_loaded`
     (dimension `table`, and `pipeline` if there are several; biggest first, the rest summed under
     `table=(others)` to fit in 200 points and 64 KiB), `dlt.tables`, `dlt.load_packages`, `dlt.failed_jobs`,
     `dlt.pipeline_runs`, `dlt.phase_seconds` (dimension `phase`: extract, normalize, load, summed over the
     `pipeline.run()` calls). No point when no `pipeline.run()` happened (a zero would distort the curve);
   - **a failure always has its report** (2026-11-06): a program that exits in error without any dlt step saying so
     (exception of the source at startup, `sys.exit(n)`, or failure after successful pipelines) gains a failed
     `program` step (name = `python -m <module>` or `python <file>`, without parameters), whose message is the
     LAST line of the exception ("Type: first line of the message"), captured by a `sys.excepthook` hook of the
     sitecustomize (chained: the Python traceback stays in the log) into `$GRAAL_DLT_EXCEPTION`, then redacted (values of
     the job's secrets, of the mounted tokens and of variables with secret-like names, `user:pass@` of a URL, query
     parameters and `Bearer`/`Basic` headers) and truncated to 300 characters. The other messages of the report and results go
     through the same redaction. The same message goes into `GRAAL_RUN_RESULTS.error`.
   `pipeline_name` restricts the three lines to pipelines of that name.

8. **Image**: `graal.runtime.images.dlt` (`GRAAL_RUNTIME_IMAGE_DLT`, chart `api.runtimeImages.dlt`, **empty** as long as
   the image is not published in Harbor); without an image, the launch answers **501 `runtime-image/dlt`** (ADR 0016).
   Local mode (`LocalRuntimeMode`, one pod): billing and quota of a local run, on `instance_type`.

9. **Console and MCP**: type `dlt` in `features/jobs/job-types.ts` (repository like `sas`, directory, Python path,
   module or file, pipeline name, network connections; bindings read as JSON when editing), icon `simple-icons:dlthub`,
   **not proven** ("coming soon" badge, outside `PROVEN_JOB_TYPES`); `create_job` of the MCP server accepts `type: dlt`
   (object `dlt`, no git password through MCP, like sas).

## Consequences

- A client360 pipeline becomes a `dlt` job: its repository, `project_dir` (where `.dlt/` lives), `module`, an `http`
  connection to the git host and the APIs, its credentials through job secrets or ADR 0109 bindings
  (`DESTINATION__POSTGRES__CREDENTIALS…`). No more image to build per customer. Migrating the client360 repository
  is **not** done here.
- graal finally sees what a pipeline loads: results, report and lineage, joined to the dbt tables of the same database.
- The customer's code runs with the packages of the platform dlt image. A dependency absent from the image is set
  through `docker_image` (a customer image derived from the dlt image): the clone is still done by the platform image.

## What would change our mind

- dlt removes or changes its tracking hook (`TRACKING_MODULES`): the sitecustomize no longer writes anything, the three
  lines say `no_pipeline` without breaking the run; we would then have to read `pipeline.last_trace` in the state
  directory (`DLT_DATA_DIR`) after the program.
- Customer repositories that require dependencies outside the dlt image in most cases: an installation
  step (`requirements.txt` into a `venv` under `/tmp`, egress to a declared PyPI mirror) would become
  the rule rather than `docker_image`.

## What remains

- ~~dlt image in Harbor, first real run on k3d, then dev, before `PROVEN_JOB_TYPES`~~: done. Run `complete` on k3d by the
  native binary (`backend/tools/native/dlt-native.sh`, 12/12) then on dev on 2026-11-09 (`ef417a78`, `dev/smoke/balayage_cve_dev.py
  --types dlt`); `dlt` is in `PROVEN_JOB_TYPES`. PRIVATE repository proven on dev on 2026-11-10: run `505ea1a1` `complete` in 20 s,
  42 rows (`dlt.rows_loaded`), private GitHub repository read with a fine-grained token *Contents: Read-only* passed as
  the git password (`GRAAL_DLT_DEPOT`… of the sweep); the token appears in no log of `graal-api` or
  `graal-lowcode`. **Proven in PROD on 2026-11-10** (`dev/smoke/balayage-prod.sh`, under `platform-admin`: `graal-seed`
  does not exist in the prod admin realm): run `4e8ed0d1` `complete` in 20 s, 122 rows in 4 tables, 12 steps;
  egress to github.com open in prod as on dev. Prod console (`app.graal.systems`, "New job" wizard):
  "dlt pipeline" tile without the "soon" badge, no more "soon" type, 0 console errors.
- ~~`GRAAL_RUN_METRICS` at the merge of lot F~~: emitted since 2026-11-06 (§7). Python dependencies declared by the repository (`requirements.txt`): not
  installed (read-only rootfs, no egress to PyPI): to be decided.
