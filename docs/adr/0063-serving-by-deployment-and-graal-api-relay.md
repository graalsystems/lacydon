# ADR 0063 — Serving is back: one Deployment and one Service per endpoint in graal-run, MLServer behind an Envoy guard, called only by graal-api

**Date**: 2026-10-11 · **Status**: proposed (lot L03 of the "complete graal" program, technical decision made
by the lot, to be validated by Vincent at review) · **Scope**: `backend/app` (`KubernetesEndpointSchedulerAdapter`,
`EndpointManager`, `ServingModelHandler`, `EndpointKeys`, `endpoint.*.yaml.ftl` templates, `DisabledAdapters`),
`backend/protocol` (`Endpoint`: `model_id`, `model_version`, `replicas`; responses of `callProxyInfer` and
`callProxyMetadata`), `web/apps/console` (endpoint screens), `web/apps/mcp` (five tools), `deploy/graal`
(`mlserver` and `unit-guard` images) · **Builds on** [ADR 0018](0018-graal-orchestrates-its-runs-without-crds.md)
(no CRD), [ADR 0019](0019-one-networkpolicy-per-run.md) (one NetworkPolicy per run) and [ADR 0042](0042-notebooks-sessions-and-models-on-mlflow.md)
(model registry on MLflow)

## Context

`EndpointSchedulerAdapter` had been answering 501 since workstream C3 (2026-09-27): its only adapter created a
KServe `InferenceService`, a cluster CRD that ADR 0018 rules out. The contract, the `s_system.endpoint` table,
`EndpointManager`, the console screens and the `graal-runtime/mlserver` image (MLServer 1.7.1, sklearn,
xgboost, lightgbm and mlflow runtimes, without Alibi, which is under BSL) existed; what was missing was the part
that serves a model. An endpoint pointed to an uploaded "library", with no link to the model registry.

Four constraints frame the solution: no CRD and no operator (ADR 0018); `graal-run` in PSA `restricted` and
without any Secret (rule 4 of the repository); one NetworkPolicy per workload (ADR 0019); and the model registry
has been MLflow's since ADR 0042.

## Decision

1. **An endpoint serves ONE registry version**: `model_id` (`<project>.<name>`, the identifier from ADR 0042)
   and `model_version`, with `replicas` replicas (0 to 10; 0 = stopped). The three fields are added to the
   `Endpoint` schema (additive) and to the table (changelog `1.13-endpoint-model`). The model, its version, the
   type and the instance type no longer change after creation (400 `ENDPOINT_INVALID`): the endpoint is
   recreated. A model from another project is refused (400), so is a missing version, and the version must be
   readable **with the caller's permission** (`ModelManager.findModelVersion`): one does not serve what one
   cannot read. A type other than `mlflow`, `sklearn`, `xgboost`, `lightgbm` answers 501 before any write.
2. **Objects** (`KubernetesEndpointSchedulerAdapter`), in `graal-run`, named `ep-<sig40(id)>` (DNS-1035),
   labeled `tenant_id`, `project_id`, `endpoint_id`, `graal.systems/run-id`:
   - a **Deployment** of three containers, all read-only, non-root, `drop: ALL`, seccomp
     `RuntimeDefault`, `automountServiceAccountToken: false`, account `graal-runner`: the
     **`fetch-model`** init container (`mlserver` image, Python `-I`) downloads the version's archive and writes
     `model-settings.json` (runtime `mlserver_mlflow.MLflowRuntime`); **`server`** (MLServer) listens on
     `127.0.0.1:8080` only; **`guard`** (`unit-guard` image, Envoy 1.39) is the pod's only port
     (8443);
   - a **Service** `ep-…:8443`;
   - one **NetworkPolicy** per endpoint (same template as runs and workspaces, ADR 0019): ingress from the
     `graal-api` pods of the platform namespace only, egress to DNS and graal-api.
   Scaling is a `PATCH` of `spec.replicas`; deletion removes by labels. The status is read from the Deployment
   and its pods: `stopped` (0 replicas), `failed` (image not found, restart loop), `running` (all replicas
   ready), `starting`, otherwise `unknown` — and reading an endpoint does not depend on the cluster (a silent
   cluster yields `unknown`, not an error).
3. **No Secret in graal-run: two DERIVED credentials per endpoint** (`EndpointKeys`, HMAC-SHA256 of the
   already present key `graal.secrets.salt-key`, by usage, tenant and endpoint):
   - **MODEL**, passed to `fetch-model` in its environment: presented as `X-Graal-Endpoint-Token` to the
     **off-contract** route `GET /serving/<tenant>/<endpoint>/model.zip` (`ServingModelHandler`, public at the
     security filter, like `/mlflow`). Wrong, missing, unknown endpoint or endpoint without a model: 404 without
     saying which. The archive is read under the tenant's SYSTEM identity: the user's permission on the model
     was checked at creation. A dedicated header, not `Authorization`: the security chain would look for a JWT
     there;
   - **SERVE**, written into the Envoy configuration: the guard admits only `Authorization: Bearer <SERVE>`,
     **removes** it before MLServer, and answers 401 to everything else. Only graal-api can recompute it.
   Constant-time comparisons. A leaked credential is only good for ONE endpoint and ONE usage.
4. **graal-api is the relay, and the only caller**: `POST /projects/{p}/endpoints/{e}/proxy/infer` and
   `GET …/proxy/metadata`, under the **read** permission on the endpoint (querying a model is reading what it
   knows). The body (a JSON object, otherwise 400) goes to `http://ep-…​.graal-run.svc:8443`: V2 protocol
   tensors (`inputs` of `{name, shape, datatype}`) to `/v2/models/model/infer`, any other shape
   (`dataframe_split`, `dataframe_records`, `instances`) to MLflow's `/invocations`. A 4xx from the model
   comes back as 400 `ENDPOINT_INFERENCE_INVALID` with its message; a missing, stopped or failing pod yields
   503 (`ServiceUnavailableException`), to be retried. `public_url` is the relayed route: the pod is never
   exposed, neither by Ingress nor by the application gateway.
5. **Images**: `graal-runtime/mlserver` and `graal-runtime/unit-guard`, pulled by digest
   (`GRAAL_RUNTIME_IMAGE_MLSERVER`, `GRAAL_RUNTIME_IMAGE_UNIT_GUARD`, defaults at SHA `9ff29ca0` published by
   CI); a missing image yields 501 `runtime-image/<name>` at creation.
6. **Surfaces**: the console picks a version among those of the project's models (option
   `<model_id>@<version>`), sets the replicas in the definition, and the "Test" tab sends a request in the
   MLflow shape. The MCP server gains five tools (amends [ADR 0033](0033-mcp-catalog-templates-workspaces-social.md)):
   `list_endpoints`, `get_endpoint` (and the model signature), `predict` (read: no side effect),
   `create_endpoint`, `scale_endpoint` (notified writes, 0 stops — reversible, hence not destructive).
   No tool deletes an endpoint. Catalog: 63 tools, 44 reads, 19 writes, 4 destructive.

## Consequences

- `EndpointSchedulerAdapter` leaves `DisabledAdapters`; its eight operations respond.
- graal-api's Role in `graal-run` must allow `deployments` create/patch/delete, `services` create/delete and
  `networkpolicies` create/delete: the k3d mirror has them (`20-role-graal-scheduler.yaml`), and these are the
  verbs of workspaces (Deployment + Service + NetworkPolicy). The `patch` of Deployments on the paved road
  (`platform/graal-runtime`) is **not verified** by this lot.
- **No autoscaling**: `replicas` is set by the user. An HPA is an object the chart does not create (and that
  graal-api has no right to create); that is a separate decision.
- **A single model per pod** and no GPU lot: `instance_type` sets the CPU and memory of the `server` container.
- The relay goes through graal-api: an endpoint's inference throughput is bounded by graal-api's
  (`graal.serving.timeout`, 60 s by default; responses up to 16 MiB). Massive production traffic would
  require authenticated direct exposure, which is not part of this decision.
- An endpoint's CPU/memory metrics come from the sampler of ADR 0053 (PR #75) (label `endpoint_id`), once
  both PRs are merged.

## Evidence

- `EndpointTemplateComplianceTest` (PSA of the three containers, guard, NetworkPolicy, status, inference path),
  `TemplateComplianceTest`, `ServiceNamesAreDns1035Test`;
- `ServingContextTest` (real context, simulated MLflow, simulated guard): creation refused before any write
  (fields, model from another project, missing version, replicas, type not served, permission), read and
  `unknown` status, immutable fields, relay with the SERVE credential to `/invocations` and `/v2/…`, model
  error as 400, refusal without permission and without relaying, model archive refused without the right MODEL
  credential; `EndpointManagerChecksTest`;
- console: `endpoint-forms.test.ts`, `l5-handlers.test.ts`, `handlers.contract.test.ts`, smoke
  `e2e/l5-admin.spec.ts` ("endpoints de serving") and screenshots `docs/design/routes/l5-endpoint*.png`;
- MCP: `test/tools-more.test.ts` ("endpoints de serving"), `test/audit.test.ts`, `test/contract.test.ts`;
- **real run on k3d**: `dev/smoke/serving-k3d.py` (a graal run trains a model and logs it to MLflow, the API
  adds it to the registry, an endpoint serves it, the prediction comes back through the API, the guard returns
  401 without a credential, 0 replicas → `stopped` and 503, deletion leaves nothing behind) — result recorded
  below.

### k3d run

_To be recorded._

## Update of 2026-10-19 — `tfserving` and `torchserve` served (branch `feat/serving-tfserving-torchserve`)

The legacy served them through KServe; here they take the SAME envelope (Deployment, Service, NetworkPolicy,
guard, relay), and no longer answer 501 `endpoints/<type>`. The rest of the decision is unchanged.

- **Images**: `graal-runtime/tfserving` (TF Serving 2.20.0) and `graal-runtime/torchserve` (TorchServe 0.12.0,
  upstream project archived), SHA `33c100ea`, by digest (`GRAAL_RUNTIME_IMAGE_TFSERVING`, `…_TORCHSERVE`,
  `api.runtimeImages.{tfserving,torchserve}`). The `fetch-model` init container stays in the `mlserver` image
  (Python), required for all types; a missing image yields 501 `runtime-image/<name>`.
- **What the version's archive must contain**: for `tfserving`, a SavedModel (`saved_model.pb`, the shallowest
  one), placed in `/models/model/<version>` (the directory name if it is numeric, otherwise `1`); for
  `torchserve`, a `.mar` archive (torch-model-archiver, the shallowest one), placed in `/models/model.mar` and
  loaded under the name `model` (`--models model=model.mar`). Otherwise `fetch-model` fails and says so.
- **Relay**: TF Serving `POST /v1/models/model:predict` (the MLflow `dataframe_split` / `dataframe_records`
  shapes translated into `instances`, V2 tensors into columnar `inputs` restored to their `shape`, native
  `instances` / `inputs` unchanged) and `GET /v1/models/model/metadata`; TorchServe
  `POST /predictions/model` (body unchanged, the handler is what reads it; a non-object response is placed under
  `predictions`, the contract returns an object) and `GET /models/model` — the only route of the management API
  (127.0.0.1:8081) that the guard opens, as an exact `GET`.
- **Accepted deviation**: TF Serving has no option for the listen address; its REST listens on `0.0.0.0:8080`.
  The Service only carries 8443 (the guard), but the endpoint's NetworkPolicy does not open by port: graal-api
  (and, as long as the host platform's baseline NetworkPolicy opens `graal-run`'s intra-namespace traffic, any
  `graal-run` pod) can reach 8080 without the SERVE credential — prediction and metadata only, no write.
- **Evidence**: `EndpointTemplateComplianceTest` (PSA of the three containers for each type, server image,
  TorchServe guard, 501), `EndpointRelayByServerTest` (paths, translations, responses, per server);
  **local docker replay of the rendered Deployments** (images `33c100ea`, read-only root, `--cap-drop=ALL`,
  uid 10001, guard in the server's network namespace): TF Serving `[2.5, 3.0, 4.5]` through the guard, 401
  without a credential, 400 from the model; TorchServe `21.0`, model named `model`, management `PUT`/`DELETE`
  → 404 through the guard. **No run on a cluster** (neither k3d nor dev).

## What would change our mind

- A need for **autoscaling** (on load or to zero): that would take an HPA, hence one more permission for
  graal-api and a decision on who creates it, or scaling by graal-api itself.
- **Inference traffic** that saturates graal-api: direct exposure through the application gateway, with a
  graal token verified at the guard (the guard already knows how to remove the header).
- Models that do not fit in MLServer (LLM, GPU): another runtime, under the same envelope (Deployment,
  Service, guard, relay).

## Addendum of 2026-12-27: the derived credentials and the rotation of the root

The two credentials of decision 3 were derived from the current root only and written once, when the endpoint was
created. After the first step of a rotation ([ADR 0039](0039-the-tenant-vault-root-rotates-by-envelope.md)) the relay
presented a key the guard of a running pod did not know (503 for the caller), and a pod that restarted could no
longer download its model (404).

- **While a previous root is listed** (`GRAAL_SECRETS_PREVIOUS_SALT_KEYS`), the model route accepts the MODEL
  credential of that root too, and the relay, when the guard answers 401 to the current SERVE credential, tries those of
  the previous roots. It goes through the list three times at most: while the pods are replaced, old and new ones answer
  behind the same Service, and the next try may meet the other kind. No other answer is retried.
- **The rotation pass writes the Deployments again** (`ServingKeysRotation`, at start-up by the leader and on
  `POST /secrets-rotation`): only the two credentials change in the pod template, which replaces the pods. A change of
  replicas does the same.
- **`GET /secrets-rotation`** names in `endpoints_on_previous_key` the endpoints whose Deployment or running pods still
  carry a credential of a previous root, and answers `complete: false` while there is one.

Nothing is stored: the cluster is read, so endpoints created before this addendum are covered, as long as the root
that wrote them is listed among the previous ones. With a root that is no longer listed, their credentials match
nothing the platform can derive: they are not reported and the relay gets a 503. Put that root back in
`GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, restart, wait for `complete: true`, then remove it again. An endpoint whose
cluster cannot be read is listed, since nothing shows that the old root can go. The price: while a previous root is
listed, `GET` asks the cluster of each deployed endpoint (15 s at most each, eight at a time); with none listed the
cluster is not asked. An infrastructure that does not answer is waited for once in a pass: its other endpoints are
listed without asking it. A column or annotation recording the root was set aside: it says what was written, not which
pods are still running.
