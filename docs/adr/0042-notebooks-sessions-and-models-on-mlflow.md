# ADR 0042 — graal's model registry and experiments are MLflow's; a notebook is a run, a session a workspace

**Date**: 2026-10-10 · **Status**: proposed (lot L02 of the "graal complete" program, technical decision made
by the lot, to be validated by Vincent at review) · **Scope**: `backend/app` (`system.mlflow`, `ModelManager`,
`ModelHandler`), `backend/protocol` (schemas `Model`, `ModelVersion`), `web/apps/console` and `web/apps/mcp`
(registry screens and tools) · **Lot**: L02 "Notebooks, sessions and models"

> This record is written in stages, one per PR of the lot, in merge order: §1 model registry,
> §2 experiments, §3 MLflow by default, §4 notebook job, §5 interactive sessions, §6 MCP tools.

## Context

Two registries coexisted without seeing each other:

- **the "home-grown" registry `/api/v1/models`** (contract tag `model`, 11 operations): switched off at 501 on
  2026-10-02 (debt 56 of `backend/CLAUDE.md`). It had never worked (SQL without a schema, versions table
  without `model_id`), checked no permission, and three of its operations (`updateModel`,
  `createModelVersion`, `updateModelVersion`) did not even have a router;
- **MLflow's registry** behind the proxy `/mlflow/<tenant>/<project>/**` (decision D3, opened on
  2026-10-03): names prefixed `<tenant>.<project>.`, ownership tags `graal.tenant` / `graal.project`
  imposed, version created only from a source of the project, project `/experiment/*` permissions. Proven
  by the real `mlflow` 3.16.1 client (`register_model`, `load_model("models:/…")`).

Yet the console has its registry screens written against `/api/v1/models` (`features/ml/models`), and
serving (F7.4, lot L03) needs a registry readable through the API to know what to serve.

## Options (registry)

| | Option | A single truth | Cost |
|---|---|---|---|
| A | Reopen the home-grown registry (tables `s_system.model`, `modelversion`, own S3 storage, roles `/model/*`) | **No**: a model registered by `mlflow.register_model` does not appear in `/api/v1/models`, and conversely — two registries to synchronize | L, plus synchronization |
| B | `/api/v1/models` as a **facade of MLflow's registry**, with the proxy's conventions | **Yes**: the `mlflow` client and the API see the same models | M |
| C | Remove `/api/v1/models` from the product | — | Forbidden: the contract never loses an operation (rule 1), and both the console and serving need it |

## Decision

### §1 — The model registry `/api/v1/models` is MLflow's (option B)

1. **A single registry.** `ModelManager` (domain) goes through the port `ModelRegistryAdapter`, implemented by
   `system.mlflow.MlflowModelRegistryAdapter` on the internal MLflow server (`graal.mlflow.url`, the same as
   the proxy). A graal model **is** the registered MLflow model `<tenant>.<project>.<name>`, carrying the
   tags `graal.tenant` and `graal.project`; a version **is** the MLflow version, numbered by MLflow. What
   the `mlflow` client registers through the proxy can be read in `/api/v1/models`, and conversely
   (`ModelRegistryContextTest#theProxyAndTheApiShareOneRegistry`). The naming conventions are copied
   (two adapters do not depend on each other) and compared by `MlflowNamesAgreementTest`.
2. **Identifier**: `<project>.<name>` (a project identifier carries no dot; MLflow refuses `/` and
   `:` in a name). It follows the name: renaming changes the identifier (`PATCH` response). The full
   MLflow name derives from it: `<tenant>.<identifier>`, i.e. `models:/<tenant>.<project>.<name>/<version>`.
3. **Contract (additions, `NON_EMPTY`)**: `Model.project_id` (mandatory at creation, immutable);
   `ModelVersion.model_id`, `project_id`, `source`, `run_id`, `experiment_id`, `stage`
   (`None`/`Staging`/`Production`/`Archived`), `status`, `aliases`. The console's convention
   (`metadata.stage`, `metadata.run_id`, `metadata.experiment_id`, `metadata.project_id`, `metadata.source`)
   is **also** filled on read and read on write: existing screens work without changing the
   data model.
4. **Permissions: those of the project's experiments**, like the proxy (choice already written on 2026-10-03: "a registered
   model extends a project's runs; no separate roles") — read `/experiment/read`, create and
   modify `/experiment/edit`, delete `/experiment/delete`, always on the owning **project**. A
   model one cannot read is **absent** (404, and the list filters it out): no oracle. The write
   permission is checked BEFORE any body validation (`RightBeforeValidationTest`).
5. **A version is only born from a source of the project**: `runs:/<run>/<path>`, `mlflow-artifacts:/<experiment>/…`
   or `models:/<logged model>`, whose experiment carries the project's tags (same rule as
   `MlflowProxyHandler#ensureSource`). An arbitrary `s3://` URI is refused (400 `MODEL_INVALID`): otherwise the
   registry would serve to publish, under the project's name, someone else's weights. Source and run are immutable.
6. **Artifacts**: `GET /models/{id}/versions/{v}` (`downloadModel`) returns the version's SERVED artifacts
   as a **zip archive produced as a stream** (listed by the `mlflow-artifacts` API, bounded: 10,000 files and
   8 GiB by default, `graal.mlflow.models.max-artifact-files|bytes`); `…/metadata` returns the archive name,
   the cumulative file size and `application/zip`. This is what serving (L03) consumes through the port
   `ModelManagerInputPort` (`findModelVersion`, `downloadModel`).
7. **Outages**: no server configured → **501 `feature_disabled: mlflow`** (rule 2), like the proxy;
   server unreachable or 5xx → **503 `SERVICE_UNAVAILABLE`** (`ServiceUnavailableException`, new
   branch of `RefusalStatus`), never 500. MLflow is **enabled by default** in the chart (§3): the product's
   default path serves the registry.
8. **The home-grown registry leaves the path**: `R2dbcModelMetadataRepositoryAdapterImpl` now only serves the
   cross-cutting search (`ResultManager`), the S3 storage `system.s3-model-blob-storage` no longer has a caller
   (its flag is kept, measured at the port by `FeatureFlagsContractTest`, to be removed with it), and the
   out-of-contract upload `POST /models/{id}/versions/{v}` no longer exists.

### §2 — The experiments `/api/v1/experiments` are MLflow's; a job run writes to them through the proxy

1. **A single truth, like the registry.** When `graal.mlflow.url` is configured,
   `system.mlflow.MlflowExperimentRepositoryAdapter` (`@Primary`) replaces the R2DBC experiment repository:
   a graal experiment **is** the MLflow experiment `<tenant>/<project>/<name>` (tags `graal.tenant`,
   `graal.project`), an experiment run **is** the MLflow run, its metrics and parameters are those of
   MLflow. What the `mlflow` client writes through the proxy can be read in `/api/v1/experiments/**`, and conversely
   (`MlflowExperimentsContextTest`). Without MLflow (tests, workstation without container), the R2DBC repository stays in place:
   the screens and permission sweeps do not depend on it.
2. **Permissions**: the proxy's, `/experiment/read|create|edit|delete` on the project. Reading a run asked for
   `/experiment/write`, an action that does not exist in the catalog: it is now `/experiment/read`. The
   project roles had **no** `/experiment/*` action (403 for any project identity): IAM
   changelog 1.5 adds them (Project Owner `/experiment/*`, Contributor read/create/edit, Reader
   read).
3. **A job run writes to MLflow without a secret of its own**: the run token (ADR 0029, `grt1.`) is extended to the
   paths `/mlflow/<t>/<p>/api/2.0/mlflow(-artifacts)/**`, **only** from the cluster (a request that
   carries `X-Real-IP`, `X-Forwarded-For` or `Forwarded` came through the ingress and refuses it). The init container
   `pull-secrets-and-files` requests it at `POST /mlflow/<t>/<p>/run-token` with the job identity's token
   (permission `/experiment/read` on the project) and writes `MLFLOW_TRACKING_URI` / `MLFLOW_TRACKING_TOKEN` into
   `/workspace/secrets/mlflow.env`, sourced by the python, bash and notebook templates. The token carries the
   claim `graal_job`: a `runs/create` automatically receives the tags `graal.job_id` / `graal.job_run_id`
   (the caller's are removed, `graal.*` stays reserved), exposed as `ExperimentRun.job_id|job_run_id`
   (contract addition) — the console links an experiment run to the job run that produced it.

### §3 — MLflow is deployed and enabled by default

1. `deploy/graal/values.yaml`: `mlflow.enabled: true`, Harbor image pinned by digest
   (`graal-runtime/mlflow`, SHA bbf97e28), database `mlflow` of the postgres chart, S3 artifacts in the bucket
   `graal-mlflow`, `--serve-artifacts` (artifacts go through the server, hence through the proxy: the client
   never has an S3 key). PSA restricted, read-only rootfs, no Secret or NetworkPolicy in `deploy/`.
2. **dev and prod stay at `false` in `values-<env>.yaml`** as long as the RGW bucket and the Infisical keys
   `MLFLOW_S3_ACCESS_KEY_ID` / `MLFLOW_S3_SECRET_ACCESS_KEY` (`/app`) do not exist: that is an action for
   Vincent, not a flaw of the default path. Disabled, the API answers 501 `feature_disabled: mlflow` on the
   registry and keeps experiments in PostgreSQL.
3. k3d (`dev/k3d/platform`) deploys it like the chart: image built by `build-images.sh mlflow`, bucket
   created by `up.sh`, SeaweedFS S3 keys. End-to-end proof: `dev/smoke/mlflow-k3d.py` (a bash job
   logs an MLflow run through the proxy with the run token, read back through the proxy and the API with its
   `job_id`, registered in the registry from `runs:/…`, moved to `Production`, zip archive read back).

### §4 — The `notebook` job executes an `.ipynb` as a run (F3.4)

1. **One more job type, not one more service.** `NotebookOptions` (`type: notebook`, contract
   addition): `notebook` (path in the job's files) **or** `source` (the `.ipynb` inline, 512 KiB at
   most), `parameters` (JSON object), `kernel` (default `python3`), `cell_timeout_seconds` (default 600),
   `experiment` (default `notebooks`). The run goes through the common path (`KubernetesJobSchedulerAdapter`,
   ConfigMap `run.sh`, run NetworkPolicy, PSA restricted) on the image `graal-runtime/jupyter` pinned
   by digest.
2. **Execution by nbclient, papermill-style parameters**: an `injected-parameters` cell is inserted
   after the cell tagged `parameters` (or at the top), values written by `repr` of a decoded JSON — never
   interpolated into the shell (base64 in the FreeMarker model). nbclient rather than papermill: it is already
   in the image (nbconvert dependency), papermill only brings the injection, rewritten in twenty lines.
3. **Outputs kept**: the executed notebook (`executed-<name>.ipynb`) and its HTML rendering go into the artifacts
   (`notebook/`) of an MLflow run of the project (tag `notebook`, never `graal.*`: reserved, refused by the proxy) when `MLFLOW_TRACKING_URI` is present (§2); the summary (`mlflow_run_id`, cells
   executed, last output, error) goes out in the `GRAAL_RUN_RESULTS` line → `run.metadata.results`. A
   cell in error makes the run fail (`failed`), with the partial notebook logged anyway.

### §5 — An interactive session is a `kernel` workspace; graal-api relays each cell

**Options**: (A) a kernel pod specific to sessions, with its own permissions, quotas, NetworkPolicy and idle
shutdown; (B) a **workspace** (ADR 0028) of type `kernel`; (C) Zeppelin, like the legacy code.
(C) is set aside (unmaintained image, one server per tenant, no PSA restricted). **(B)** is adopted:
everything (A) would have to rewrite already exists and is proven for workspaces.

1. **`POST /sessions`** creates a `kernel` workspace (`WorkspaceManager.createWorkspace`: permission
   `/workspace/create` or `/project/edit`, tenant quotas, NetworkPolicy "ingress from graal-api
   only", idle shutdown) then the row `s_system.session` (changelog job 1.14, renumbered at the integration of 2026-10-14). Parameters of the
   legacy contract (`workspace_name`, `infrastructure_id`, `instance_type`), plus `project_id` and `kernel`
   (additions).
2. **The pod**: the image `graal-runtime/jupyter` (already pinned, already PSA restricted), command
   `python3 /opt/graal/graal_kernel_server.py`. This server (standard library + `jupyter_client`, shipped
   in graal-api's jar, mounted from a read-only ConfigMap `ws-<sig40>-kernel`, owned by
   the Deployment) starts ONE kernel and exposes `POST /execute|/interrupt|/restart` and `GET /health` on 8080.
   It requires `Authorization: token <credential derived from the workspace>` (`WorkspaceKeys.toolCredential`,
   HMAC of the workspaces secret): only graal-api knows it, and only graal-api reaches the pod. No CRD, no
   operator, no new image.
3. **`POST /sessions/{id}`** executes, **in graal-api** (`KubernetesKernelAdapter`, upstream
   `platform.workspace.upstream`): a cell (`Content-Type: …sessioncell+json`, `{code, timeout_seconds}`,
   1 MiB and 3,600 s at most) or a low-code DAG (the legacy body, translated into pandas by the low-code engine,
   `src/code.py`). Permission: **open** the workspace (`/workspace/edit` or `/project/edit`) — executing code
   is opening it. The user's token never leaves graal-api. Response: status, counter,
   nbformat outputs (`SessionResult`). Each execution counts as workspace activity.
4. **`GET /sessions`**, **`GET /sessions/{id}`** (status of the workspace pod as a JSON string, like the legacy code;
   the whole session with `Accept: …session+json`), **`DELETE /sessions/{id}`** (deletes the workspace, hence the
   pod, the ConfigMap and the NetworkPolicy, then the row). Without read permission on the workspace: 404, the list
   filters it out.
5. **Outages**: kernel unreachable or in error → 503 `SERVICE_UNAVAILABLE`; code refused by the kernel → 400
   `SESSION_INVALID`. Sessions have no flag of their own: they require what workspaces require
   on the API side — the workspaces key (`GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`, key `WORKSPACE_SESSION_KEY`
   of Infisical) and the image `api.runtimeImages.kernel` —, otherwise 501 `feature_disabled`; but **not** the
   wildcard DNS nor the chart's `workspaces.enabled`: no browser reaches a session's pod.
6. **The objection of 2026-10-06** (`backend/CLAUDE.md`, "Decided 501 fallback operations": building
   sessions on workspaces would force graal-api to "drive an interpreter in a user's
   pod", the opposite of ADR 0028) targeted the legacy model: a permanent Zeppelin, driven by a
   SERVICE token. Here the pod is the user's OWN workspace (their permissions, their quota), graal-api only
   relays there what the user has the right to execute there (the permission to open the workspace, the same as
   that of the Jupyter relay of ADR 0028), and no service token enters it: it is the ADR 0028 relay
   applied to an API instead of a web interface. Previewing a DAG (F2.4) also remains possible on an
   ephemeral run; the session is its interactive version.

### §6 — Six more MCP tools (58 → 64), amending the count of ADR 0033

`web/apps/mcp/src/tools/ml-sessions.ts`: read `list_sessions`; write `create_session`,
`run_session_cell` (executes code in the kernel, with the permissions of the session's workspace),
`register_model_version` (creates the project's model if needed, then the version from `runs:/…`; a
source outside `runs:/`, `mlflow-artifacts:/`, `models:/` is refused before the network) and
`set_model_version_stage` (stage, alias); destructive, registered only with
`GRAAL_MCP_ALLOW_DESTRUCTIVE=1`: `delete_session`. Counts: **42 reads, 22 writes of which
5 destructive, 64 tools, 59 by default** (`test/contract.test.ts`). `list_models` also returns
`project_id`, and for a version `source`, `run_id`, `experiment_id`, `stage`, `aliases`, `status`.
The notebook job has no tool of its own: an agent goes through the API (`create_job` stays limited to the
python, spark, lowcode and bash types of ADR 0012).

## Consequences

- The 3 operations `updateModel`, `createModelVersion`, `updateModelVersion` leave the 501 fallback
  (`operations-without-router.txt`), and the 8 others of the `model` tag stop answering 501 as soon as MLflow is
  configured.
- The model registry has MLflow's availability: MLflow down, the registry answers 503 (not the
  other features).
- Experiments have MLflow's availability when it is configured (503 if it goes down); without it, they
  stay in PostgreSQL. Experiments already written in the database are **not** migrated to MLflow at
  activation (not measured: how many there are on dev and prod; MLflow is still disabled there).
- A job run needs no MLflow secret: its run token is enough, and does not leave the cluster.
- The 5 `/sessions` operations leave the 501 fallback; a session costs a workspace (`workspaces`
  quota) and stops like one when idle. The kernel runs in the jupyter image: a session's
  libraries are those of that image (plus whatever the cell installs in the pod).
- The registry's permissions are those of experiments: one cannot grant "read the models but not the
  experiments" of a project. Accepted (D3); dedicated `/model/*` roles would remain a possible addition.

## Proof

- `ModelRegistryContextTest` (real context, simulated MLflow): creation, list, PATCH, version from its run,
  stage and alias (field and console convention), zip archive read back entry by entry, rename, deletion;
  refusals (Carole without assignment: absent or 403; Bob from another tenant: absent; source from another project
  or arbitrary: 400); cross-visibility with the proxy.
- `ModelManagerTest` (rules), `MlflowNamesAgreementTest` (shared conventions), `OpenApiContractCoverageTest`.
- §2: `MlflowExperimentsContextTest` (experiment and run written through the proxy, read back through the API with their
  `job_id`, and conversely), `RunTokenChainTest` (run token accepted on `/mlflow/…/api/2.0/mlflow/**`
  from the cluster, refused behind the ingress and on `/run-token`), `GoldenTemplatesTest`
  (`mlflow.env` in the templates).
- §3: `deploy/check-charts.sh` (rendering with `mlflow.enabled: true`); real run on k3d,
  `dev/smoke/mlflow-k3d.py` (report `dev/data/mlflow-k3d/summary.json`, recorded in
  `docs/strategy/gap-register.md`, F7.3).
- §4: `TemplateComplianceTest#notebookJobIsCompliantAndInert` (PSA restricted, user values
  inert), `NotebookJobValidationTest`, `GoldenTemplatesTest`; real run on k3d,
  `dev/smoke/notebook-session-k3d.py` (step 1).
- §5: `SessionContextTest` (real context: cell and DAG relayed to the simulated kernel with the credential
  derived from the workspace, never the user's token; Carole and Bob: 404, nothing reaches the kernel;
  creation refused without `/workspace/create`), `TemplateComplianceTest#aKernelWorkspaceIsCompliant`,
  `OpenApiContractCoverageTest` (the 5 `/sessions` outside the fallback), permission sweeps; real run on
  k3d, `dev/smoke/notebook-session-k3d.py` (step 2: PSA restricted pod, state kept between two
  cells, Python error returned as a result, complete deletion).

## What would change our mind

- A need for **distinct** permissions on the models and experiments of a same project (model reader
  only, for an operations team): `/model/*` roles to add to the catalog, checked in addition to
  experiment permissions, by the proxy as by the API.
- A registry that must survive MLflow (change of tracking server): the port `ModelRegistryAdapter`
  is the place to plug in another store, without touching the contract or the domain.
