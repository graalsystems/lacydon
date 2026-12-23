# lowcode/ — import notes (J1)

Imported from the old monorepo (`platform/application/low-code`)
(path corrected on 2026-09-24: this workstation mounts the legacy at
the old monorepo) **as-is**, no
refactoring. Only changes: secrets scrubbed (see below) and removal of the
caches (no `__pycache__`/`.venv`/`.git` present in the legacy — nothing to exclude on
that point). 216 files, 2.2 MB. `gitleaks dir lowcode --redact --no-banner` → **0**
(also checked with the repo's `.gitleaks.toml`, stricter: 0 as well).

## Scrubbed secrets

| File | Before | After |
|---|---|---|
| `prod.env`, `test.env` | Only carried paths (`CODE_FOLDER_PATH`, `RESULT_FOLDER_PATH`), no real secret. But `docker-compose{,.test}.yaml` already load a generic `.env` (gitignored) — two partial and unwired env files were misleading. | Removed. Replaced by a consolidated `.env.example` (all the variables read by the app, found by grep on `config(...)`/`os.getenv`). |
| `src/etl/liquibase.properties` | `url: jdbc:postgresql://db:5432/admin`, `username: admin`, `password: admin` in clear text | `url: ${LOWCODE_DB_URL}`, `username: ${LOWCODE_DB_USER}`, `password: ${LOWCODE_DB_PASSWORD}` |
| `query.bash` (curl example of the `/code` endpoint) | Dummy S3 keys in clear text (`access_key`/`secret_key`/`session_token`) in an example payload | Replaced by `EXAMPLE_ACCESS_KEY` / `EXAMPLE_SECRET_KEY` / `EXAMPLE_SESSION_TOKEN` |
| `tests/e2e/resources/dags/{sql_con,sql_connector_no_write}.json` + `tests/e2e/components/postgre_spec.py` | `password: "postgresql_docker_test"` (password of an **ephemeral** test Postgres container, not a real secret, but it triggers the repo's gitleaks rule because it looks like a real password) | `"changeme-docker-test"` (replaced on both sides to stay consistent: the e2e component launches the container with this password, the JSON fixtures connect to it) |
| `tests/e2e/resources/dags/azure_con.json` + `tests/unit/dag/test_service.py` | `"sas_token": "sas_token"` | `"changeme-sas-token"` (replaced on both sides) |

Nothing else found: no `.pem/.key/.p12/.jks`, no kubeconfig, no tfstate.
The occurrences of `password`/`secret`/`access_key` in `src/etl/dag/visitors/**` are
code generation templates (f-strings interpolating the fields of a
**user-provided** connector into the generated Pandas/PySpark/Java/Flink/Beam)
— these are field names, not literal secrets, nothing to scrub.


---

# J2 modernization (2026-09-24)

Branch `lowcode/modernisation`. Three workstreams: raise the versions, cut
the dependencies listed at J1, harden the image. Plus **the investigation** of the
question of call conventions, which cannot be decided here alone.

## 1. Versions — before / after

All read on PyPI on 2026-09-24 before being set.

| Component | Before (frozen 2023) | After |
|---|---|---|
| Python | `^3.9` (image `3.11-slim-bullseye`) | `>=3.13` — `.python-version`: `3.13` |
| Manager | poetry 1.4.2 + exported `requirements.txt` | **uv 0.11.27**, `uv.lock` |
| Packaging | `[tool.poetry]`, `packages=[{include="src"}]` | PEP 621 + hatchling, package `etl` installed |
| fastapi | 0.95.1 | **0.141.1** |
| pydantic | **1.10.7** | **2.13.5** |
| uvicorn | 0.22.0 | 0.53.0 |
| hypercorn | 0.14.4 (2nd ASGI server) | *removed* |
| starlette (transitive) | 0.26.1 | 1.7.0 |
| starlette-exporter | 0.15.1 | 0.24.0 |
| pandas | 2.0.1 | 2.3.3 (bounded `<3`, see below) |
| pyarrow | 12.0.0 | 25.0.1 |
| sqlalchemy | 2.0.19 | 2.0.54 |
| networkx | 3.1 | 3.7 |
| multipledispatch | 0.6.0 | 1.0.0 |
| psycopg2-binary | 2.9.7 | 2.9.13 |
| adlfs | 2023.4.0 | 2026.8.0 |
| pytest / pytest-cov | 7.3 / 4.1 | 9.1.1 / 7.1.0 |
| pyliquibase | 2.0.13 | *removed* |
| `graalsystems` SDK | git | *removed* |
| oauthlib / requests-oauthlib | 3.2.2 / 1.3.1 | *removed* |
| boto3, docker, azure-mgmt-*, python-dotenv | runtime dependencies | moved to the `e2e` group |
| fastparquet | 2023.4.0 | *removed* (no import) |
| ruff | — | 0.16.8, configured and green |

**Why not Python 3.14** (available on the workstation and on PyPI): 3.13 is what
the instruction asked for, it is the version of the pinned `python:3.13-slim`
image, and it is already installed locally — hence no dependency on the
outbound network, which is slow on this workstation. Moving to 3.14 will be done by changing
two lines (`.python-version`, base digest) and replaying the tests.

**Why pandas is bounded to `<3`**: pandas 3 switches the default dtype of
text columns (PDEP-14). The types returned by `POST /tasks/{task_id}/metadata`
— hence what the console editor displays — depend on it directly. This is
a separate migration, to be done with the reference schemas of the e2e tests.

### The pydantic 2 trap to know about

In pydantic 1, `field: Optional[X] = Field(description=…)` **without `default`**
implicitly meant `None`. In pydantic 2 the field becomes **required**.
**12 fields** were in this case: `S3ConnectorOptions.session_token` /
`.endpoint` / `.region_name`, `DBConnector.options`, `SQLConnector.options`,
`ParquetWriter.partition_by` / `.mode` / `.compression`, `PrintParams.number_of_lines`,
`PrintTask.params`, `ValidityAction.language`, `NotNullFilter.right`. Without an
explicit `default=None`, perfectly valid DAGs would have failed with 422 —
and nothing would have failed at startup to signal it.

> The message of commit `fbc9bd1` announces 11 fields: that is a counting error,
> there are indeed 12 (the list it gives contains 12).

The rest of the migration: `__root__` → `RootModel` (`.root`), `@validator` →
`@field_validator` + `@classmethod`, `.dict()` → `.model_dump()`,
`update_forward_refs()` → `model_rebuild()`, `conlist(min_items=…)` →
`min_length=`, `PrivateAttr()` + `Config.underscore_attrs_are_private`
removed. **The JSON on the wire is unchanged.**

## 2. The dependencies to cut — the fate of each

| # (J1) | Dependency | Fate |
|---|---|---|
| 1 | SDK `github.com/graalsystems/sdk` | **Removed.** Its only caller was `src/etl/session/*`. Goes with it. |
| 2 | GitHub catalog sync (`marketplace/**`, `OWNER=graalsystems`, pinned tree SHA, `/github/webhook`, `/github/sync`) | **Removed**, with the whole `marketplace` module. It was the service's only route requiring a secret (`GITHUB_TOKEN`). The template gallery is "hidden" in the v1 scope; when it comes back, its place is in graal-api. See [ADR 0009](../docs/adr/0009-lowcode-stateless-service.md). |
| 3 | Zeppelin sessions (`session/**`, `sessions` table, `apache/zeppelin:0.10.0` container) | **Removed.** "Live preview" = remove, in the v1 scope. `docker-compose.test.yaml` disappears too. |
| 4 | Embedded JDK 11 (`apt-get install -y openjdk-11-jdk`) | **Removed.** It was only there for `pyliquibase`. `command -v java` in the image no longer returns anything. |
| 5 | Dockerfile without `USER` (runs as root) | **Fixed**: `USER 10001`, read-only rootfs, bases by digest. Details in §3. |
| 6 | `s_lowcode` schema + Liquibase (`db/changelog/**`, `liquibase.properties`, `init.sql`, `postgres.Dockerfile`) | **Removed.** They only existed for items 2 and 3. The service is now **stateless**. |
| 7 | FastAPI 0.95 / pydantic 1.10 | **Migrated** (§1). |
| 8 | Azure dependencies | **Kept, but slimmed down.** `adlfs` remains a runtime dependency (Azure connector, `connectors.py:468`). `azure-mgmt-resource`, `azure-mgmt-storage`, `azure-storage-blob` and `python-dotenv` were imported **only** by `tests/e2e/components/azure_blob_spec.py`: moved to the `e2e` group. Only those that `adlfs` really pulls in remain in the image. |

**Also found, and dealt with:**

| # | Finding | Fate |
|---|---|---|
| 9 | `logging.conf` wrote `low_code.log` **in the current directory** | **Fixed**: stdout only. This was the defect that would have crashed the pod at startup with a read-only rootfs — and it invalidated the chart's bet "nothing writes outside /tmp". |
| 10 | `run.py` ignored the `PORT` variable injected by the chart's ConfigMap, and launched **8** uvicorn **workers** for 500m of CPU | **Fixed**: `HOST`/`PORT`/`WORKERS` read from the environment, 1 worker by default. |
| 11 | `boto3`, `docker`, `fastparquet`, `jinja2`, `httpx`, `requests`, `pyyaml` declared as runtime, **no import** in `src/` | **Removed** from runtime (dev/e2e or deleted). |
| 12 | The tests imported `src.etl.*` while the app imported `etl.*`: **two module trees**, hence two sets of pydantic models, and a `patch("src.etl…")` that did not touch the served app | **Fixed**: everything goes through the installed `etl` package. `src/__init__.py` removed. |
| 13 | `HTTPException(detail=<exception object>)` | **Fixed** to `str(exception)`: an exception object is not serializable, the response failed at encoding and returned an opaque 500 instead of the expected 400. |
| 14 | `FlinkIOVisitor.visit(ParquetReader)` did `structure.items()` on a **list** | **Fixed** (dedicated commit). Every Flink export of a parquet read with a schema returned a 400. A legacy defect, not a regression. |
| 15 | The generators produced `include = '\.pyi?$'` from a non-raw f-string | **Fixed** (`rf"""`). SyntaxWarning in 3.12+, **error** in 3.15. |
| 16 | 4 tests of `test_router.py` passed a bare `APIRouter` to `TestClient` | **Fixed**: they mount a real application. It only worked by accident on FastAPI 0.95. |

**What is explicitly KEPT**: all the DAG → code visitors, the six
languages, the code export, `POST /tasks/{task_id}/metadata`, and
`Dag.get_notebook_code()` — which returns the code line by line rather than as an archive.
Its old caller was Zeppelin, but it is the form the console
editor will need: cutting a DAG → code visitor because it served the
preview would have been a mistake.

## 3. The image

`registry.example.com/graal/graal-lowcode:<tag>`. **Not pushed**: local
`:dev` tag only.

| | Before | After |
|---|---|---|
| Base | `python:3.11-slim-bullseye` (floating tag) | `python:3.13-slim` **by digest** `sha256:8d9d0b8b…` |
| Build | single-stage, poetry installed in the image | multi-stage, `uv sync --locked --no-dev --no-editable`, only `/opt/venv` is copied |
| User | **root** (no `USER` directive) | `USER 10001` (numeric uid + `/etc/passwd` entry) |
| Rootfs | writable (and the service wrote a log there) | **read-only**, `HOME=/tmp`, `TMPDIR=/tmp`, `WORKDIR /tmp` |
| JDK | `openjdk-11-jdk` | none |
| Build context | the whole folder (including `.venv/` and e2e data) | allowlist `.dockerignore` |
| Probe | none | `HEALTHCHECK` on `/health/readiness` |

**Measured** (development workstation, 2026-09-24): build **56 s**, image **557 MB** (7 layers,
of which **439 MB** for `/opt/venv` — pyarrow and the azure dependencies of `adlfs` make up
most of it). The size of the legacy image **was not measured**: it
was not rebuilt.

**Smoke** (`--read-only --tmpfs /tmp --user 10001:0 --cap-drop ALL
--security-opt no-new-privileges`): container `healthy` in 7 s;
`/health/liveness`, `/health/readiness`, `GET /tasks/actions` → `["code","verify"]`,
`/metrics`, `/openapi.json` answer; `POST /tasks/actions`
`{"type":"code","language":"pyspark"}` on `local_con.json` → **200
`application/zip`, 1030 bytes**, valid archive, correct PySpark `src/code.py`;
`touch /opt/venv/x` → "Read-only file system".

**For the owner of `deploy/`**: the chart's probes hit `/docs` with
a comment "not verified". `/health/liveness` and `/health/readiness`
exist, are excluded from the metrics, and do not depend on the generated doc —
prefer them. The chart's forced `runAsUser: 10001` can be removed; it remains
harmless since the image carries the same uid.

## 4. HTTP API — what the service exposes today

Read from `/openapi.json` of the running image, not from the code.

| Method | Route | Notes |
|---|---|---|
| POST | `/tasks/actions` | **The route that matters.** Body `{"type": "verify"\|"code", "language": <LanguageType>, "dag": {…}}`. `verify` returns `[schema, frameworks]` as JSON; `code` returns an `application/zip` archive. |
| GET | `/tasks/actions` | `["code","verify"]` |
| POST | `/tasks/{task_id}/metadata` | Schema inference: **reads a sample of the user's source** |
| POST | `/code?language=<LanguageType>` | **DEPRECATED since 2023-10-31.** No caller left in this repository (see §5). |
| GET | `/`, `/health`, `/health/liveness`, `/health/readiness` | — |
| GET | `/metrics` | Prometheus, prefix `low_code` |

`LanguageType`: `pyspark`, `pandas`, `java`, `dask`, `beam`, `flink`.

**Gone** routes: `/templates/**`, `/renders/**`, `/github/**`,
`/sessions/**`, `/workspace/**`.

## 5. The 3 call conventions — investigation and recommendation

> This section replaces the J1 note. It relies on a re-reading of the
> legacy old monorepo (HEAD `f8e77e7e9`, 2026-02-10) and of its
> history. **It decides nothing on the `backend/` side**: it gives the proofs,
> the recommendation, and what must change on each side.

### 5.1 What J1 took for a divergence was a chain

There are not three callers of the same service. There is **an intermediate Java
microservice that J1 had not seen** — `platform/application/api/code/`
("code-api", Spring WebFlux, port 8088) — and **a fourth caller**, the
front end. Neither (1) nor (2) talk to the FastAPI.

```
JobManager.java:340
  └─> RemoteCodeVerifierAdapterImpl ──POST {urls.code.url}/code?verify──┐
                                                                        ├─> code-api (Java, 8088)
init-container low-code.yaml.ftl:32 ──POST {api-endpoint}/api/v1/code?download──> gateway ──┘
                                                                        │
                                                         CodeManager ─> EtlInterpreter
                                                                        │
                        ┌───────────────────────────────────────────────┴──────────────┐
                        ▼                                                              ▼
        POST {etl.url}/tasks/actions  (validation)              POST {etl.url}/code?language=  (generation)
                        └──────────────────> FastAPI low-code (8000) <──────────────────┘

+ parallel path: Angular UI ─> gateway (/api/v1/tasks/**, StripPrefix=2) ─> FastAPI DIRECTLY
```

The proofs, with paths and lines in the old monorepo:

| Fact | Proof |
|---|---|
| `urls.code.url` **already contains `/api/v1`** and points to the Java code-api, not to the Python | `platform/iac/helm/templates/shared-api-configmap.yml:35-36`: `url: http://platform-code-api-svc.<ns>.svc.cluster.local:80/api/v1`; local profile `api/system/server/src/main/resources/shared-api.yml:23-24` |
| `?verify` and `?download` are the **route discriminants of the Java code-api**, not of the Python | `api/code/extensions/rest-api/…/RestApiConfig.java:75-91`: `.POST("", r -> r.queryParams().containsKey("verify") && …, codeHandler::verifyCode)` |
| The code-api itself carries the `/api/v1` prefix | `api/code/extensions/rest-api/…/Constants.java:17-18` + `RestApiConfig.java:76` |
| The gateway **does not rewrite** `/api/v1/code/**` | `platform/iac/helm/templates/gateway-api-configmap.yml:239-243`: route `code-service`, no filter |
| The gateway **strips** `/api/v1` for `tasks`, `templates`, `renders`, `sessions`, `github` | `gateway-api-configmap.yml:217-238`, `StripPrefix=2` |
| The code-api calls the FastAPI **at the root**, without prefix | `api/code/extensions/etl-interpreter/…/EtlInterpreter.java:45-47` + `iac/helm/templates/code-api-configmap.yml:30-31`: `etl.url = http://platform-low-code-svc.<ns>:8000` |
| The FastAPI has **no `root_path`** | `grep -rn "root_path" platform/application/low-code/` → 0 results; `run.py:18-25`; `main.py:67-75`; no `prefix=` on the `include_router` calls |
| `?verify` / `?download` **never existed** on the Python side | `git log -S "?verify" -- platform/application/low-code` → **0 commits**. Same for `?download`. |
| The header is **`X-Tenant`**, not `X-Tenant-Id` | `api/shared/rest-api-core/…/TenantUtils.java:18`: `X_TENANT_ID = "X-Tenant"` (the Java constant has a different name from its value — that is what misled J1) |
| The `low-code-ui` front end **makes no HTTP call** | `grep -rn "fetch(\|axios" platform/application/low-code-ui/src` → 0. It is an iframe that talks by `postMessage` to the Angular UI, which calls for it. |
| The Angular UI uses **both paths**, depending on the action | `ui/src/app/draw/draw.component.ts:612-632` (`verify_code` → `tasksService.applyTask`) and `:123-137` (`export_code` → `applyTask` type `code`) vs `:379-388` (`add_code_to_workspace` → `codeService.downloadCode`) |

### 5.2 Dating: who is behind whom

| Date | Commit | Event |
|---|---|---|
| 2023-05-31 | `cb5b24394` | The init container gains `POST …/api/v1/code?download&source=etl&destination=${mode}` |
| 2023-06-20 | `11fc8325b` | `RemoteCodeVerifierAdapterImpl` gains `/code?verify&…` and **the generated Feign client `CodeApiClient` is removed** in favor of a hand-written `WebClient` — the commented-out remnant (`:140-156`) dates from then |
| **2023-10-31** | **`da0361a66`** | **Break on the Python side**: `/dags/actions` disappears, `POST /tasks/actions` appears, and `# ----- DEPRECATED -----` is placed above `POST /code` |
| 2023-11-07 | `1eb39428f` | The Java catches up for **validation**: `/dags/actions` → `/tasks/actions`. Commit titled "quick fix", 7 days late, without a ticket |
| — | — | **The Java has NEVER caught up for generation**: `EtlInterpreter.java:63-66` still calls `/code?language=` at HEAD (2026-02-10). **2 years and 3 months.** |
| 2025-03-27 | `62f07234f` | Last touch of `low-code.yaml.ftl`: a `--user-agent` added. The URL is unchanged since 2023 |

**Why `/code` survived**: no Python test covered `/tasks/actions`,
while the e2e helper (`dag.py:300`) hit the deprecated route. The only
safety net kept alive precisely what had to be removed.
**Fixed on this branch**: `tests/unit/dag/test_code_export.py` covers
`/tasks/actions` (verify + code, six languages) and the e2e helper has been ported.
`grep -rn '/code?' src tests` now returns only a comment.

### 5.3 Recommendation

**The winning route: `POST /tasks/actions`, at the root of the FastAPI.**

Reasons: it is the only one that is not deprecated; it carries **both** actions
(`verify` and `code`); it is already what the console used; and `?verify` /
`?download` belong to a service — the Java code-api — that graal **does not
keep** (13 microservices → 1 monolith). These two forms therefore do not need to
be ported: they never described a contract of the low-code engine.

**What `graal-api` must call**:

```
POST  ${LOWCODE_URL}/tasks/actions
Content-Type: application/json
Accept: application/zip          (for type=code; otherwise application/json)

{"type": "verify" | "code",
 "language": "pyspark" | "pandas" | "java" | "dask" | "beam" | "flink",
 "dag": { … }}
```

- `LOWCODE_URL` already exists in `deploy/graal/templates/api-configmap.yaml:66`
  and is `http://<release>-lowcode-svc` — **without a path**. That is the right
  value: add nothing to it.
- **No authentication header, no `X-Tenant`.** The service is
  ClusterIP, without a public route, and the chart mounts no secret into it: it has
  nothing to verify a token with. Checking the tenant and the permissions belongs to
  `graal-api`, upstream. Sending it `X-Tenant` would only maintain
  the illusion of a check on the low-code side.
- **Prefix**: low-code has no `root_path` and answers on `/`. It is therefore up
  to `graal-api` to strip its own prefix before calling — exactly what
  the gateway's `StripPrefix=2` did. If the backend prefers to
  forward the prefix, the service can absorb it: set
  `LOWCODE_ROOT_PATH=/api/v1` in the ConfigMap (`values.yaml`,
  `lowcode.config`). **Empty by default.**

**What must change on each side**:

| Side | Change | State |
|---|---|---|
| `lowcode/` | `/tasks/actions` covered by tests; last internal caller of `/code?language=` ported; `LOWCODE_ROOT_PATH` knob added | **done** |
| `lowcode/` | Remove `POST /code` (router `dag/router.py:98-157`) | **to do, once `graal-api` no longer calls it.** Deliberately not done here: the contract has a second end, outside this worktree |
| `backend/` | `RemoteCodeVerifierAdapterImpl`: `POST {code-api}/code?verify&source&destination` multipart → `POST {LOWCODE_URL}/tasks/actions` JSON `{"type":"verify", "language": destination, "dag": …}`. The `source` parameter disappears: it only served to choose an interpreter (`EtlInterpreter.isSupported` = `"etl".equalsIgnoreCase(source)`), and there was only one | to do |
| `backend/` | The role of the code-api (validation + generation) returns to `graal-api`. `EtlInterpreter.translate()` must move from `/code?language=` to `/tasks/actions` with `type=code` | to do |
| `backend/` | **`mode` ≠ `LanguageType`**: the `low-code.yaml.ftl` template accepts `pyspark\|pandas\|flink\|ray\|apache_beam\|dask`. Low-code knows neither `ray` nor `apache_beam` (it is `beam`). A `ray` or `apache_beam` job currently ends in 422. **An explicit mapping table is needed, or the two lists must be aligned** | to be decided |
| `backend/` | The `low-code.yaml.ftl` init container fetches its code **itself**, on the public API, with a client-credentials token and a `curl -k`. Proposal: `graal-api` generates the archive when the job is created and supplies it to the pod. That removes the token, the outbound call and the `-k` | to be decided |
| `backend/` | Header: `X-Tenant` (the Java constant is called `X_TENANT_ID`, its value is `X-Tenant`) | to be fixed in any note that says `X-Tenant-Id` |
| `backend/protocol` | If `merged.yaml` keeps `downloadCode` / `applyTask` (operations of `code-v100.yaml`), the public paths **do not change**: only the implementation moves to another service. That is what allows this switchover without touching the front end's generated client | to be verified at S4 |

**What is not verified**: none of this has been confronted with a deployed
instance. `graal-api` does not start yet, and the legacy is no longer online
(its deployment was removed on 2026-09-01). The recommendation relies on
reading the code and the history, plus the **measured** behavior of the
modernized FastAPI running here.

## 6. Running locally

```bash
cd lowcode
uv sync                      # creates .venv (Python 3.13)
uv run python -m etl.run     # http://127.0.0.1:8000 — docs at /docs
uv run pytest tests/unit -q  # 51 tests
uv run ruff check src tests
./query.bash                 # one DAG -> etl_code_archive.zip
```

Or in a container: `docker compose up --build` (a single service, no more Postgres
or Zeppelin).

The **e2e** tests (`tests/e2e/`) run the generated code in real
containers (MinIO, Postgres, Azurite, Spark/Flink/Beam runtimes). They require
a Docker daemon and `uv sync --group e2e`. **They were not replayed** during
this modernization.

## 7. What is NOT verified

- **The e2e tests have not run** (neither before nor after): they pull Spark/Flink/Beam
  images and an Azure account. The visitors are therefore covered through
  generation (the archive is produced and its content checked for Pandas), not
  through **execution** of the generated code.
- **No Kubernetes deployment**: the image has not been submitted to a real
  PSA admission controller, only to the equivalent constraints in Docker
  (`--read-only`, `--user`, `--cap-drop ALL`, `no-new-privileges`).
- **The image is not pushed** to Harbor.
- **The size of the legacy image was not measured**: it was not
  rebuilt (JDK + poetry + slow network).
- **`POST /tasks/{task_id}/metadata` has not been exercised against a real SQL or
  Azure source**: only on a local file (unit tests) and on the example
  DAG. The `sqlalchemy` path (`params.py:331-347`) is not covered.
- **pandas 3 has not been tried**; the `<3` bound is a motivated precaution,
  not an observed failure.
- **Nothing has been confronted with the backend**: the recommendation of §5 is an
  investigation, not an integration.
