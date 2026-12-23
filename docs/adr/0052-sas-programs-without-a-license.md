# ADR 0052 — SAS programs run without a SAS license, through graal-sas (Python, pandas, DuckDB)

**Date**: 2026-10-10 · **Status**: accepted (lot L12 of the "graal complete" program) ·
**Replaces**: the target "Beam interpreter in Java 21" of the document `docs/design/sas-port.md` §3
(proposal of 27/09, never committed to) · **Links**: [ADR 0016](0016-runtime-image-resolution.md),
[ADR 0018](0018-graal-orchestrates-its-runs-without-crds.md), [ADR 0025](0025-one-secret-per-run-owned-by-its-job.md),
[ADR 0029](0029-iceberg-rest-facade-in-graal-api.md), [ADR 0030](0030-supply-chain-sbom-blocking-scan-signature-digest.md).

## Context

The job type `sas` existed in the contract (`SASOptions.lines`) with nothing to execute it: the init container
`sas-code` called `/api/v1/code?source=sas&destination=beam` (adapter absent since the import), compiled the
result with `javac` in the pod, "repaired" a failure by adding a brace, pulled a non-public, root Docker Hub
image, and `sas.run.sh` swallowed the JVM's exit code. The document `sas-port.md` measured the legacy
transpiler (`team:…/sas-lang`, `sas-interpreter`): **2 conforming probes out of 35, 0 public programs
out of 51**, a grammar half of whose lines come from a repository without a license. There was nothing to port in the
sense of moving code; what remained was an idea (SAS without a SAS license) and a list of constructs.

The 10/10 brief asks for a `sas` type that runs DATA step, PROC SQL/SORT/MEANS/FREQ/PRINT, simple macros,
LIBNAME to Iceberg/S3/JDBC and `.sas7bdat` reading, **without a SAS license**, through an interpreter to
Python/pandas or Spark SQL, and only if no serious compatible open source engine exists.

## Assessment of existing engines (2026-10-10)

| Candidate | Nature | License | Verdict |
|---|---|---|---|
| Altair SLC (formerly WPS) | Complete SAS language compiler | **Proprietary** (per-core license) | Set aside: that is a license, not "without a license" |
| SAS 9.4 / Viya, SAS OnDemand | The product | Proprietary; OnDemand forbids use outside training | Set aside |
| SASPy, `sas_kernel` | Drive a SAS server | Apache-2.0, but require a licensed SAS installation | Set aside |
| Carolina (Dulles Research), SPROCKET, SAS2PY | SAS → Java/Python converters | Proprietary or services | Set aside |
| `xueqilsj/sas-grammar` (origin of the legacy grammar) | Partial ANTLR grammar | **No license** (GitHub API `license: null`) | Set aside (`sas-port.md` §6) |
| Legacy transpiler (`team`) | ANTLR visitor → Java Beam | Internal, grammar derived without a license | Set aside: 2/35 probes, 0/51 programs |
| pandas `read_sas`, `pyreadstat`, `parso` | `.sas7bdat` / XPORT readers | BSD-3 / Apache-2.0 | **Adopted for reading** (`pandas.read_sas`, no extra dependency) |

No serious open source engine executes the SAS language (search of 2026-10-10: only commercial
products, WPS/Altair SLC, or tools that require SAS). Hence the decision.

## Decision

1. **graal-sas, an interpreter written for graal**, in Python 3.11, in `runtime-images/sas/graal_sas/`
   (≈ 9,000 lines): macro preprocessor, hand-written lexer and statement parser (**no
   grammar taken** from the legacy code or from a third party), DATA step compiled into Python closures over a PDV, PROCs on
   pandas, PROC SQL translated to **DuckDB** (MIT) through **sqlglot** (MIT). No code generation, no `eval`,
   no JVM. The choice of the 27/09 document (Beam, Java 21, 177 to 272 days) is replaced: Python/pandas is
   one of the two targets the brief allows, it reuses graal's `python` image (same base and same
   versions of pandas, pyarrow, pyiceberg, s3fs), and one pod is enough (D1: all types in local mode).
2. **Zero false green** (criterion K1 of the document): a recognized construct outside the published list raises
   `ERROR: <construct> is not supported by graal-sas (see the published list)` and the program exits with
   **code 3**; a program ERROR with **code 2**; an untranslated exception with **code 1** (engine failure,
   never presented as a success). After an ERROR, the following steps do not execute (like SAS's "syntax
   check" mode in batch). The log has the shape of a SAS log (`NOTE:`, `WARNING:`,
   `ERROR:`), in French, without text copied from SAS; its first line says that SAS is a trademark of SAS Institute.
3. **Execution in graal** (ADR 0018, PSA restricted, without CRD): the program goes into the run's ConfigMap
   (`program.sas`, escaped YAML string, mounted read-only at `/etc/graal-sas/program.sas`); `sas.run.sh`
   ends with `graal-sas run …`, the last command under `errexit`, so its code is the container's; the Job
   carries a **`podFailurePolicy`** `FailJob` on codes 2 and 3 (a wrong program is not rerun, even
   with `max_retries` > 0). The init container `sas-code` is removed, along with its call to `/api/v1/code`, its `javac`
   and its Docker Hub image. Read-only rootfs. The run summary (`GRAAL_RUN_RESULTS`, ERROR, WARNING,
   WORK tables) is the last line of the log, stored by graal in `run.metadata.results`.
4. **Libraries** (`LIBNAME`): WORK in memory; directory (reading `.sas7bdat` / `.xpt` / Parquet,
   writing Parquet with the SAS attributes in the schema metadata); `S3` (s3fs); `ICEBERG` through the
   graal-api REST facade and the run token (ADR 0029: no S3 key, remote signing); `POSTGRES` and
   `JDBC` (`jdbc:postgresql://` URL only, psycopg2 driver). **A credential is never written in clear text**:
   `password=` and `secretkey=` only accept `"${secret:<name>}"`, resolved in `unseal.properties` (the job's
   secrets, ADR 0025); a literal is an ERROR (the legacy code copied the password into the generated Java).
   Oracle, SQL Server, ODBC, Teradata, Hadoop, CAS, XLSX: outside the list (code 3).
5. **Image** `runtime-images/sas` (uid 10001, tini, hash-pinned pip lock, same pyiceberg fix as
   `python`); the **conformance bench is replayed at build time**: an image whose corpus is not green does not
   build. Key `graal.runtime.images.sas` (`GRAAL_RUNTIME_IMAGE_SAS`), chart `api.runtimeImages.sas`.
6. **Coverage measured**, not declared:
   - graal corpus (`runtime-images/sas/corpus/`, 115 programs as of 2026-10-10): each program carries its
     expected outputs, computed by hand from the documented semantics of SAS, and the expected exit
     code; 30 "outside the list" programs check code 3, 12 error programs code 2;
   - SAS Institute's public corpus (`sassoftware/sas-code-examples`, Apache-2.0, 51 programs), not copied:
     `bench/corpus_public.py` runs them with **substitute** SASHELP tables (published schema, generated
     values: SAS tables cannot be redistributed) and publishes the distribution of exit codes.
   The published list is `runtime-images/sas/COVERAGE.md`.
7. **What graal-sas is not**: a clone of SAS. The statistical procedures (REG, LOGISTIC, GLM, MIXED,
   SURVEY*, UNIVARIATE…), graphics (SG*), REPORT, TABULATE, FCMP, PICTURE, HASH objects, MODIFY/UPDATE,
   LINK/GOTO, `%GOTO`, ODS other than the listing destination, are outside the list and say so (code 3). Random
   numbers (RAND, RANUNI) do not reproduce the SAS sequence.

## Consequences

- The `sas` type stops being a de facto 501 (image absent) and a false start (`sas-code` init): it runs
  by default, as soon as the image `graal-runtime/sas` is published by CI (Trigger per folder of
  `runtime-images/`). As long as the SHA is not published, the default value is the readable tag `sas:1.0.0`,
  to be replaced by `sas:<SHA>@sha256:…` in `deploy/graal/values*.yaml` (an action for the orchestrator after merge).
- The seed `sas2.44.0` is disabled in favor of `sas1.0.0`; the example job `examples-sas-1` loses its
  Docker Hub `docker_image` (changelog `job-updates-l12-sas`).
- `POST /code?source=sas` remains refused (`LANGUAGE_CONFIGURATION_ERROR`): graal-api no longer transpiles anything.
- Maintaining the published list = adding a program to the corpus **before** adding the construct to
  `COVERAGE.md`. An engine regression makes the image build fail.

## What would change our mind

- A customer whose real corpus (criterion K4 of the document, ≥ 70% of outputs equal, measured with their SAS license)
  stays below the threshold for volume reasons: PROC SQL is already on DuckDB, the DATA step would then move
  to a columnar engine (DuckDB or Spark SQL) for the row-by-row stateless steps.
- A SAS-compatible engine published under an open license (Apache-2.0, MIT, BSD, MPL, EPL) and maintained.

## Update of 2026-10-19 — real projects, reports, parameters

§7 said constructs that real projects use were "outside the list". They are now in the published
list, each with its corpus programs (131/131):

- **Multi-file projects**: a zip archive (protected extraction) or an https git repository (dulwich, no
  git binary) becomes the run root; main program by its path; autocall macros
  (`SASAUTOS`, `MAUTOSOURCE`); `%INCLUDE` relative to the project.
- **Reference data and imports**: `PROC IMPORT/EXPORT DBMS=XLSX` (openpyxl, MIT), `PROC FORMAT CNTLIN=`.
- **Parameters**: job environment variables (`%SYSGET`, `SYSGET()`, `ENVLEN()`).
- **Reports**: ODS HTML (SVG charts), ODS EXCEL, ODS CSV; `PROC REPORT`, `PROC TABULATE`, `PROC SGPLOT`
  (published subsets, the rest gives code 3). PDF, RTF and PowerPoint remain outside the list.
- **Outputs**: everything the program writes into the output directory is published at the end of the run under
  `s3://<project bucket>/<prefix>/<job>/<run>` (credentials of the run Secret, low-code rules) and listed
  in `run.metadata.results.outputs`.

Proof outside graal: the unchanged CDC program on NHANES (`dev/demo-data/sas-nhanes`) and the project "regional
electricity report" (`dev/demo-data/sas-energy`, 62 steps on the ODRÉ 2024 data, 0 ERROR). §7
(statistics, `MODIFY`, `HASH`, `PICTURE`, ODS PDF) remains valid for what is not listed here.
