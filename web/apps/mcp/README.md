# `@graal/mcp` — graal MCP server

The server that makes the platform **drivable by an AI agent**. It is the promise of the
positioning ("sovereign data & AI platform, drivable by your agents"), hence a mandatory
piece, not an option: it is also act 7 of the demo.

## What is true, measured on 2026-09-25 against the real `graal-api`

> The server talked to the **real** `graal-api` (`main`, `localhost:8080`) and the **real** Keycloak
> (`localhost:8089`), tenant `graal-admin`, with a machine token (`graal-seed`, `platform-admin`)
> and a user token (`platform-admin`, forwarded). The 13 (original) tools were played one by one;
> the suite `test/live.test.ts` (`GRAAL_MCP_LIVE=1`) replays everything and returns **16/16**. The
> tool-by-tool detail, with HTTP codes and bodies, is in
> `docs/handoff/J3-15.md`.

> **Historical record, not to be copied as a current state.** The 2026-09-27 review (C15, finding
> CW-09) showed that this "16/16" counted failures as green: `search` in 501,
> `list_bucket_files` in 400 for the agent, `get_costs` at €0, `upload_code` and `run_job` in 500,
> `schedule_job` with no effect. The live suite has been **strict** since 2026-09-27 (see
> [Verify](#verify)) and has **not yet been replayed** against the real `graal-api`: it writes,
> so it is Vincent's move on their stack.

| Tool                | Against the real backend   | Detail                                                                                                                          |
| ------------------- | -------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| `list_projects`     | green                      | 200; this is the preflight smoke                                                                                                |
| `search`            | green (legitimate 501)     | `feature_disabled`, rendered as such, hint "do not retry"                                                                       |
| `list_jobs`         | green                      | Spring page, `total`/`page`/`pages`                                                                                             |
| `get_job`           | green                      | clean 404 `JOB_NOT_FOUND` on an unknown id                                                                                      |
| `get_run`           | green                      | backend gap: `/runs` of an unknown job answers 200 `[]`, not 404 → `run: null`                                                  |
| `get_run_logs`      | green                      | clean 404; `X-Cursor` cursor not tested (no real run)                                                                           |
| `list_catalog`      | green                      | 200 `[]` on `graal-admin` (no layer seeded)                                                                                     |
| `list_bucket_files` | green                      | 200 `[]`; unknown bucket → 404 `BUCKET_NOT_FOUND`                                                                               |
| `get_costs`         | green                      | 200; the body carries `amount`/`currency` where the contract says `total` (rendered raw)                                        |
| `upload_code`       | **blocked, workstream 11** | 400 `TENANT_CONFIGURATION_ERROR` "Tenant is misconfigured": the tenant's S3 credentials lived in Vault (`docs/handoff/J2.md`)   |
| `create_job`        | green                      | 201 in Application mode (machine token + `owner`) and with a forwarded token (user); notification received by the project owner |
| `run_job`           | **blocked, workstream 12** | 500 "Need at least an infrastructure or a device" (API log): no infrastructure on the local stack                               |
| `schedule_job`      | green                      | `PATCH` JSON Patch `replace /schedule` → 200, `GET /jobs/{id}` returns the cron                                                 |

### The five gaps found at the first hookup, and closed here

| #   | Measured gap                                                                                                                                                                                                                                                                                    | Fix                                                                                                                                                                                                                                                                                                                                   |
| --- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1   | The base is **`/api/v1`**: the contract declares no `servers:`, and `GET /projects` → 404                                                                                                                                                                                                       | `GRAAL_API_URL` defaults to `http://localhost:8080/api/v1` (prefix included)                                                                                                                                                                                                                                                          |
| 2   | `POST /notifications`: `vars` must be an **object** (400 with a string) and `to` is the **internal id of a user** — the backend files by `to`, `GET /notifications` only returns those of the logged-in user (a machine token gets 400 `UNAUTHORIZED` there). `to: <tenant>` was read by nobody | `vars` object; recipient = **owner of the affected project** (`GET /projects/{id}` → `owner`) + `GRAAL_MCP_NOTIFY_TO`; one notification per recipient; `notified_users` in the result. Since 2026-12-27, `vars.project_id` names that project: a writer of a project tells the people who read it; anybody else takes `/tenant/admin` |
| 3   | A job without `options.instance_type` → 400 `MISSING_PARAMETER` "instanceType is mandatory"                                                                                                                                                                                                     | Resolved: argument, else `GRAAL_MCP_INSTANCE_TYPE`, else the smallest of `GET /instance-types`                                                                                                                                                                                                                                        |
| 4   | A job without `identity_id` → **500** (`NOT NULL` column, R2DBC binding without `bindNull`)                                                                                                                                                                                                     | Resolved: argument, else `GRAAL_MCP_IDENTITY_ID`, else the first of `GET /identities`; none → `precondition_failed` that names the move                                                                                                                                                                                               |
| 5   | A **machine** token must name `owner` on a job and on a run (400 `MISSING_OWNER`, `JobManager`); the `job-owner` assignment is set on `('client', owner)`                                                                                                                                       | `owner` = `client_id` (the `azp`) in Application mode; omitted for a forwarded user token (the resolver's exact rule: `azp == graal-ui` ⇒ user; the `user` claim no longer counts since R2.1)                                                                                                                                         |

And a false positive to know about: an **unknown** `X-Tenant` makes `graal-api` answer **500**
("No provider found for class BearerTokenAuthenticationToken": empty `idToTenant` in
`TenantBasedReactiveAuthenticationManagerResolver.doIt`). It is not an intermittent outage,
it is a misspelled tenant — to be fixed on the backend side (workstream 11).

## The 146 tools

**146 tools: 100 read, 46 write, of which 7 destructive** that are only registered if
the operator sets `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`. A default server therefore exposes **139**, and
none deletes anything or stops a run (`stop_workspace` and `stop_datastore` pause a workspace or
a data store, files and volumes kept: reversible, hence not destructive). Decision and rationale:
[ADR 0022](../../../docs/adr/0022-extended-mcp-catalog.md), which replaces the count of
[ADR 0012](../../../docs/adr/0012-thirteen-mcp-tools.md) (13 tools) and takes into account
[ADR 0026](../../../docs/adr/0026-removal-of-the-search-tool.md). The move from 50 to 58 (2026-10-06:
low-code templates, `query_sql`, starting and stopping a workspace, social panel) is
[ADR 0033](../../../docs/adr/0033-mcp-catalog-templates-workspaces-social.md), **proposed**. The move from
58 to 113 comes from the lots of the "complete graal" program, merged together on 2026-10-14 (`integ/complete`); the 114th, `set_job_notifications`, from workstream P2 "product alerts" (2026-10-19):

| Lot                               | Tools                                                                                                                                                                                                                                                                                               | Decision                                                                                 |
| --------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------- |
| Global search                     | `search` (back, filtered by permission)                                                                                                                                                                                                                                                             | [ADR 0043](../../../docs/adr/0043-global-postgres-search-filtered-by-permission.md)      |
| Usage metrics                     | `get_usage_metrics`                                                                                                                                                                                                                                                                                 | [ADR 0053](../../../docs/adr/0053-usage-metrics-and-opentelemetry-traces.md)             |
| Serving                           | `list_endpoints`, `get_endpoint`, `predict` · `create_endpoint`, `scale_endpoint`                                                                                                                                                                                                                   | [ADR 0063](../../../docs/adr/0063-serving-by-deployment-and-graal-api-relay.md)          |
| Sessions and model registry (L02) | `list_sessions` · `create_session`, `run_session_cell`, `register_model_version`, `set_model_version_stage` · _`delete_session`_                                                                                                                                                                    | [ADR 0042](../../../docs/adr/0042-notebooks-sessions-and-models-on-mlflow.md) §6         |
| Billing (L01)                     | six reads (`list_invoices`, `get_invoice`, `list_transactions`, `get_transaction`, `list_payment_methods`, `get_payment_provider`)                                                                                                                                                                  | [ADR 0036](../../../docs/adr/0036-manual-payment-provider-by-default-stripe-optional.md) |
| Security and identity (L09)       | `get_costs_by_project`, `export_audit_actions`, `list_identity_providers`, `get_mfa_policy`                                                                                                                                                                                                         | gap register (F8.8, F8.10, F8.12)                                                        |
| Orchestration (L06)               | `get_backfill`, `get_workflow_run_steps`, `list_triggers`, `list_trigger_events` · `schedule_workflow`, `create_backfill`, `create_trigger` · _`cancel_backfill`_, _`delete_trigger`_                                                                                                               | [ADR 0049](../../../docs/adr/0049-mcp-catalog-orchestration.md)                          |
| Governed AI and agents (L08)      | the twelve of [Governed AI and agents](#governed-ai-and-agents-adr-0080), all reads                                                                                                                                                                                                                 | [ADR 0080](../../../docs/adr/0080-llm-gateway-rag-and-governed-agents.md) §7             |
| Connectors and data (L07)         | `list_connections`, `inspect_connection`, `search_catalog`, `list_lineage_datasets`, `get_lineage`, `get_run_lineage`, `get_run_quality`, `get_preview` (+ `get_run_report`, lot L4) · `test_connection` (write since 2026-11-26: launches a test run), `create_connection`, `preview_lowcode_step` | [ADR 0081](../../../docs/adr/0081-mcp-catalog-113-tools.md) §2                           |
| Job alerts (P2)                   | `set_job_notifications` (signed webhooks: secret returned ONCE)                                                                                                                                                                                                                                     | [ADR 0081](../../../docs/adr/0081-mcp-catalog-113-tools.md), amendment of 2026-10-19     |
| Edge devices (E5)                 | `list_devices`, `get_device` (reads; `device_id` is passed to `run_job`)                                                                                                                                                                                                                            | [ADR 0085](../../../docs/adr/0085-event-driven-edge-mqtt.md)                             |

The count of 127 is set by [ADR 0081](../../../docs/adr/0081-mcp-catalog-113-tools.md) (**proposed**, amended on 2026-10-19: `set_job_notifications`), which amends ADR 0033; `get_run_report` is added to it (lot L4, 2026-10-21, [ADR 0083](../../../docs/adr/0083-operating-a-customer-pipeline-in-graal-run.md) §4), as are `list_devices` and `get_device` (lot E5, [ADR 0085](../../../docs/adr/0085-event-driven-edge-mqtt.md)), noted in the history of ADR 0081. The list
The move from 117 to **127** (2026-10-19, catalog governance layer, contract 929e8437: +5 reads, +5 writes) is described
in [Catalog governance](#catalog-governance-2026-10-19); **its ADR remains to be written** (it will amend ADR 0081: `docs/adr/` is outside the scope of this workstream). The actuallist, operation by operation, comes from `pnpm -C web/apps/mcp tools`.

Two tools from the original branch (`feat/mcp-outils`, 2026-09-28) were **replaced** when carried over
to `main` (2026-10-02), to keep 50 tools that answer:

| Removed       | Why                                                                                                                                                                                                               | Replaced by          |
| ------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------- |
| `search`      | ADR 0026: `GET /search` answers 501, and its backend enriches the results without per-object RBAC                                                                                                                 | `list_audit_actions` |
| `get_metrics` | `getMetricsForRun`, `getMetricsForJob` and `getMetricsForProject` **always answer 501** `feature_disabled: metrics`: `MetricRepositoryAdapter` has no adapter (`DisabledAdapters`, VictoriaMetrics removed at S0) | `get_experiment`     |

And `create_workspace` now only accepts `jupyter` and `vscode`: the only types whose image is
pinned by the platform (`RuntimeImageResolver.MANAGED_WORKSPACES`); the other six pull a
`docker.io` image (backend debt C13).

The 12 original tools (the 13 of ADR 0012 minus `search`) keep their name, order and
behavior (`get_job` and `get_run` gain an optional flag, `include_stats` and
`include_events`; since 2026-12-09 (issue 1048), `get_run` also reports `failure`, the explicit reason of a failed
run read from `metadata.failure` — `DEADLINE_EXCEEDED` with `max_duration_seconds` for a run cut at its maximum
duration). These are the only ones that the live suite tests against the real backend
(`test/live-tools.ts`); the others are only verified against the fake (`test/tools-more.test.ts`,
`test/tools-ai.test.ts`, `test/agents.test.ts`), except those of the dedicated live suites cited below
(orchestration, AI, security).

### Read (70, plus the 12 AI ones and the 2 device ones below)

| #   | Domain                       | Tool                      | Contract operation(s)                                                                                                                                                                                                                                                                                                                       |
| --- | ---------------------------- | ------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1   | Projects                     | `list_projects`           | `GET /projects` (`findProjects`)                                                                                                                                                                                                                                                                                                            |
| 2   | Jobs and runs                | `list_jobs`               | `GET /projects/{projectId}/jobs` (`findJobsByProjectId`) · `GET /jobs` (`findJobs`)                                                                                                                                                                                                                                                         |
| 3   | Jobs and runs                | `get_job`                 | `GET /jobs/{jobId}` (`findJobByJobId`) · `GET /jobs/{jobId}/stats` (`getStatsByJobId`)                                                                                                                                                                                                                                                      |
| 4   | Jobs and runs                | `get_run`                 | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `GET /jobs/{jobId}/runs` (`findRunsByJobId`) · `GET /jobs/{jobId}/runs/{runId}/events` (`findEventsByJobIdAndRunId`)                                                                                                                                                          |
| 5   | Jobs and runs                | `get_run_logs`            | `GET /jobs/{jobId}/runs/{runId}/logs` (`getLogs`)                                                                                                                                                                                                                                                                                           |
| 6   | Catalog                      | `list_catalog`            | `GET /layers` (`findLayers`) · `GET /layers/{layer_name}/databases` (`findDatabases`) · `GET /layers/{layer_name}/databases/{database_name}/tables` (`findTables1`) · `GET /layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields` (`findFields`)                                                                        |
| 7   | Buckets and files            | `list_bucket_files`       | `GET /buckets` (`findBuckets`) · `GET /buckets/{bucketId}/data` (`getDataFiles`)                                                                                                                                                                                                                                                            |
| 8   | Quotas, usage, costs         | `get_costs`               | `GET /costs` (`getCosts`)                                                                                                                                                                                                                                                                                                                   |
| 9   | Projects                     | `get_project`             | `GET /projects/{projectId}` (`findProjectById`) · `GET /projects/{projectId}/stats` (`getStatsByProjectId`)                                                                                                                                                                                                                                 |
| 10  | Jobs and runs                | `list_runs`               | `GET /jobs/{jobId}/runs` (`findRunsByJobId`) · `GET /projects/{projectId}/runs` (`findLatestRunsByProjectId`) · `GET /runs` (`findLatestRuns`)                                                                                                                                                                                              |
| 11  | Jobs and runs                | `list_run_files`          | `GET /jobs/{jobId}/runs/{runId}/files` (`getRunFiles`)                                                                                                                                                                                                                                                                                      |
| 12  | Jobs and runs                | `read_run_file`           | `GET /jobs/{jobId}/runs/{runId}/files/{filename}` (`getFile`)                                                                                                                                                                                                                                                                               |
| 13  | Workflows                    | `list_workflows`          | `GET /projects/{projectId}/workflows` (`findWorkflowsByProjectId`) · `GET /workflows` (`findWorkflows`)                                                                                                                                                                                                                                     |
| 14  | Workflows                    | `get_workflow`            | `GET /workflows/{workflowId}` (`findWorkflowById`) · `GET /workflows/{workflowId}/stats` (`getStatsByWorkflowId`)                                                                                                                                                                                                                           |
| 15  | Workflows                    | `get_workflow_run`        | `GET /workflows/{workflowId}/runs/{runId}` (`findRunByWorkflowIdAndRunId`) · `GET /workflows/{workflowId}/runs/{runId}/events` (`findEventsByWorkflowIdAndRunId`) · `GET /workflows/{workflowId}/runs` (`findRunsByWorkflowId`)                                                                                                             |
| 16  | Buckets and files            | `read_bucket_file`        | `GET /buckets/{bucketId}/data?download` (`downloadFile`)                                                                                                                                                                                                                                                                                    |
| 17  | Catalog                      | `get_table`               | `GET /layers/{layer_name}/databases/{database_name}/tables/{table_name}` (`findTableById`) · `GET …/fields` (`findFields`) — enriched on 2026-10-19, see [Catalog governance](#catalog-governance-2026-10-19)                                                                                                                               |
| 18  | Data warehouses              | `list_datawarehouses`     | `GET /datawarehouses` (`findDataWarehouses`)                                                                                                                                                                                                                                                                                                |
| 19  | Data warehouses              | `get_datawarehouse`       | `GET /datawarehouses/{datawarehouseId}` (`findDataWarehouseById`) · `GET /datawarehouses/{datawarehouseId}/tables` (`findTables`)                                                                                                                                                                                                           |
| 20  | Low-code                     | `verify_lowcode`          | `POST /code?verify` (`verifyCode`)                                                                                                                                                                                                                                                                                                          |
| 21  | Low-code                     | `generate_lowcode_code`   | `POST /code?download` (`downloadCode`)                                                                                                                                                                                                                                                                                                      |
| 22  | Workspaces                   | `list_workspaces`         | `GET /workspaces` (`findWorkspaces`)                                                                                                                                                                                                                                                                                                        |
| 23  | Workspaces                   | `get_workspace`           | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `GET /workspaces/{workspaceId}/logs` (`getLogsForWorkspace`)                                                                                                                                                                                                                        |
| 24  | ML                           | `list_experiments`        | `GET /projects/{projectId}/experiments` (`findExperiments`)                                                                                                                                                                                                                                                                                 |
| 25  | ML                           | `get_experiment`          | `GET /projects/{projectId}/experiments/{experimentId}` (`findExperimentById`) · `GET /projects/{projectId}/experiments/{experimentId}/metrics` (`getExperimentById`)                                                                                                                                                                        |
| 26  | ML                           | `list_experiment_runs`    | `GET /projects/{projectId}/experiments/{experimentId}/runs` (`findRunsForExperiment`)                                                                                                                                                                                                                                                       |
| 27  | ML                           | `get_experiment_run`      | `GET /projects/{projectId}/experiments/{experimentId}/runs/{runId}` (`findExperimentRunById`) · `GET /projects/{projectId}/experiments/{experimentId}/runs/{runId}/metrics` (`getExperimentRunMetrics`) · `GET /projects/{projectId}/experiments/{experimentId}/runs/{runId}/params` (`getExperimentRunParams`)                             |
| 28  | ML                           | `list_models`             | `GET /models` (`findModels`) · `GET /models/{modelId}/versions` (`findVersionsForModel`)                                                                                                                                                                                                                                                    |
| 29  | Libraries and secrets        | `list_libraries`          | `GET /libraries` (`findLibraries`)                                                                                                                                                                                                                                                                                                          |
| 30  | Libraries and secrets        | `list_secrets`            | `GET /secrets` (`findSecrets`)                                                                                                                                                                                                                                                                                                              |
| 31  | Infrastructures and runtimes | `list_infrastructures`    | `GET /infrastructures` (`findInfrastructures`)                                                                                                                                                                                                                                                                                              |
| 32  | Infrastructures and runtimes | `list_runtimes`           | `GET /runtimes` (`findRuntimes`) · `GET /runtimes/{runtimeId}/versions` (`findVersionsForRuntime`)                                                                                                                                                                                                                                          |
| 33  | Infrastructures and runtimes | `list_instance_types`     | `GET /instance-types` (`findInstanceTypes`)                                                                                                                                                                                                                                                                                                 |
| 34  | Quotas, usage, costs         | `list_quotas`             | `GET /quotas` (`findQuotas`)                                                                                                                                                                                                                                                                                                                |
| 35  | Quotas, usage, costs         | `list_usages`             | `GET /usages` (`findUsages`)                                                                                                                                                                                                                                                                                                                |
| 36  | Quotas, usage, costs         | `get_costs_by_project`    | `GET /costs/projects` (`getCostsByProject`, `/tenant/admin`)                                                                                                                                                                                                                                                                                |
| 37  | Activity                     | `list_activity`           | `GET /auditlogs` (`getAuditLogs`) · `GET /notifications` (`findNotifications`) · `GET /activities` (`get_activities_from_timeline`, `kind: project`, `X-Cursor` cursor)                                                                                                                                                                     |
| 38  | Activity                     | `list_audit_actions`      | `GET /audit/actions` (`findAuditActions`)                                                                                                                                                                                                                                                                                                   |
| 39  | Activity                     | `export_audit_actions`    | `GET /audit/actions/export?format=json` (`exportAuditActions`, `application/json` response)                                                                                                                                                                                                                                                 |
| 40  | Identity                     | `list_identity_providers` | `GET /identity-providers` (`findIdentityProviders`, without `client_secret`)                                                                                                                                                                                                                                                                |
| 41  | Identity                     | `get_mfa_policy`          | `GET /mfa-policy` (`getMfaPolicy`, `/tenant/admin`, read back from the Keycloak realm)                                                                                                                                                                                                                                                      |
| 42  | Low-code                     | `list_templates`          | `GET /templates` (`findTemplates`) · `GET /templates/{name}/versions` (`findTemplateVersions`) · `GET /templates/{name}/versions/{version}` (`findTemplateMetadata`)                                                                                                                                                                        |
| 43  | Low-code                     | `render_template`         | `POST /renders/{name}/versions/{version}` (`GenerateTemplate`, stateless) · `GET /templates/{name}/versions` (version omitted)                                                                                                                                                                                                              |
| 44  | Low-code                     | `verify_dag`              | `POST /tasks/actions` (`applyTask`, `type: verify`, stateless)                                                                                                                                                                                                                                                                              |
| 45  | Data warehouses              | `query_sql`               | `POST /datawarehouses/{datawarehouseId}/queries` (`queryDataWarehouse`, stateless) · `GET /datawarehouses` (`findDataWarehouses`, warehouse omitted: the one of type trino)                                                                                                                                                                 |
| 46  | Search                       | `search`                  | `GET /search` (`search`)                                                                                                                                                                                                                                                                                                                    |
| 47  | Quotas, usage, costs         | `get_usage_metrics`       | `GET /jobs/{jobId}/runs/{runId}/metrics` (`getMetricsForRun`) · `GET /jobs/{jobId}/metrics` (`getMetricsForJob`) · `GET /projects/{projectId}/metrics` (`getMetricsForProject`) · `GET /workspaces/{workspaceId}/metrics` (`getMetricsForWorkspace`) · `GET /projects/{projectId}/endpoints/{endpointId}/metrics` (`getMetricsForEndpoint`) |
| 48  | Serving                      | `list_endpoints`          | `GET /projects/{projectId}/endpoints` (`findEndpointsByProjectId`)                                                                                                                                                                                                                                                                          |
| 49  | Serving                      | `get_endpoint`            | `GET /projects/{projectId}/endpoints/{endpointId}` (`findEndpointByIdAndProjectId`) · `GET /projects/{projectId}/endpoints/{endpointId}/proxy/metadata` (`callProxyMetadata`)                                                                                                                                                               |
| 50  | Serving                      | `predict`                 | `POST /projects/{projectId}/endpoints/{endpointId}/proxy/infer` (`callProxyInfer`)                                                                                                                                                                                                                                                          |
| 51  | Interactive sessions         | `list_sessions`           | `GET /sessions` (`GetSessions`) · `GET /sessions/{session_id}` (`CreateNotebook`, the whole session as `session+json`)                                                                                                                                                                                                                      |
| 52  | Billing                      | `list_invoices`           | `GET /invoices` (`findInvoices`, `status` filter, paginated)                                                                                                                                                                                                                                                                                |
| 53  | Billing                      | `get_invoice`             | `GET /invoices/{invoiceId}` (`findInvoiceById`) · `GET /invoices/{invoiceId}?download` (`downloadInvoiceById`, `include_pdf`: the PDF in base64, bounded)                                                                                                                                                                                   |
| 54  | Billing                      | `list_transactions`       | `GET /transactions` (`findTransactions`, `status` filter, paginated)                                                                                                                                                                                                                                                                        |
| 55  | Billing                      | `get_transaction`         | `GET /transactions/{transactionId}` (`findTransactionById`)                                                                                                                                                                                                                                                                                 |
| 56  | Billing                      | `list_payment_methods`    | `GET /paymentmethods` (`findPaymentMethods`, IBAN masked even if the server returned it in clear)                                                                                                                                                                                                                                           |
| 57  | Billing                      | `get_payment_provider`    | `GET /stripe/public-key` (`stripePublicKey`: `manual` by default, bank transfer details; the Stripe publishable key is not returned)                                                                                                                                                                                                        |
| 58  | Orchestration                | `get_backfill`            | `GET /jobs/{jobId}/backfills/{backfillId}` (`findJobBackfill`) · `GET /workflows/{workflowId}/backfills/{backfillId}` (`findWorkflowBackfill`) · without an id: `GET /jobs/{jobId}/backfills` (`findJobBackfills`) · `GET /workflows/{workflowId}/backfills` (`findWorkflowBackfills`)                                                      |
| 59  | Orchestration                | `get_workflow_run_steps`  | `GET /workflows/{workflowId}/runs/{runId}/steps` (`findWorkflowRunSteps`) — every attempt, and the last one per task                                                                                                                                                                                                                        |
| 60  | Orchestration                | `list_triggers`           | `GET /projects/{projectId}/triggers` (`findProjectTriggers`) — webhook URLs, never their secret                                                                                                                                                                                                                                             |
| 61  | Orchestration                | `list_trigger_events`     | `GET /triggers/{triggerId}` (`findTriggerById`, project guard) · `GET /triggers/{triggerId}/events` (`findTriggerEvents`)                                                                                                                                                                                                                   |
| 62  | Data connections             | `list_connections`        | `GET /projects/{projectId}/connections` (`findConnections`) · `GET /projects/{projectId}/connections/{connectionId}` (`findConnectionById`, `connection_id` provided)                                                                                                                                                                       |
| 63  | Data connections             | `test_connection`         | `POST /projects/{projectId}/connections/{connectionId}/test` (`testConnection`; **write** since 2026-11-26: a kerberized or in-run `http` connection is tested by an ephemeral run, quota included)                                                                                                                                         |
| 64  | Data connections             | `inspect_connection`      | `POST /projects/{projectId}/connections/{connectionId}/inspect` (`inspectConnection`, no writing)                                                                                                                                                                                                                                           |
| 65  | Catalog                      | `search_catalog`          | `GET /tables` (`searchCatalogTables`) · `GET /tables/facets` (`findCatalogTableFacets`, `facets: true`) — facets on 2026-10-19                                                                                                                                                                                                              |
| 66  | Lineage and quality          | `list_lineage_datasets`   | `GET /lineage/datasets` (`findLineageDatasets`)                                                                                                                                                                                                                                                                                             |
| 67  | Lineage and quality          | `get_lineage`             | `GET /lineage/graph` (`findLineageGraph`)                                                                                                                                                                                                                                                                                                   |
| 68  | Lineage and quality          | `get_run_lineage`         | `GET /jobs/{jobId}/runs/{runId}/lineage` (`findRunLineage`)                                                                                                                                                                                                                                                                                 |
| 69  | Lineage and quality          | `get_run_quality`         | `GET /jobs/{jobId}/runs/{runId}/quality` (`findRunQuality`)                                                                                                                                                                                                                                                                                 |
| 114 | Jobs and runs                | `get_run_report`          | `GET /jobs/{jobId}/runs/{runId}/report` (`getRunReport`) — the report DECLARED by the run, whatever the tool; steps with a normalized outcome, failures first                                                                                                                                                                               |
| 70  | Low-code                     | `get_preview`             | `GET /jobs/{jobId}/previews/{previewId}` (`findLowCodePreview`)                                                                                                                                                                                                                                                                             |

### Edge devices (ADR 0085, lot E5)

Two reads, backed by the contract of 2026-10-19 (`online`, `last_seen`, `agent_version` read-only;
`target.mode` is `agent` or `kubeconfig`). Strict projection: neither `private_key`, nor the target's `kubeconfig` or
`context`, nor `properties`, nor `metadata`; the safety net additionally masks `device_certificate`,
`private_key`, `install_command` and any enrollment `code` (`XXXX-XXXX`). `GET /devices` only offers `page`
and `size`: no "online" or tag filter (tags come out, sorting is left to the agent).
Enrolling, toggling `trusted` and deleting remain human moves (ADR 0027 M12): no tool
calls `createDevice`, `createEnrollment`, `enrollEdgeDevice`, `updateDevice` or `deleteDeviceById` (tested).

| #   | Domain  | Tool           | Contract operation(s)                                                      |
| --- | ------- | -------------- | -------------------------------------------------------------------------- |
| DV1 | Devices | `list_devices` | `GET /devices` (`findDevices`, `page`, `size`)                             |
| DV2 | Devices | `get_device`   | `GET /devices/{deviceId}` (`findDeviceByDeviceId`); 404 `DEVICE_NOT_FOUND` |

`run_job` takes a `device_id` in place of `infrastructure_id` (both together: refused before the
network, since the backend takes the infrastructure first and would ignore the device). An `agent` device
only runs `python`, `docker`, `bash` and `notebook` (otherwise 400 `DEVICE_JOB_TYPE_UNSUPPORTED`).
**Not tested against the real backend**: the proof on dev is lot E6.

### Governed AI and agents (ADR 0080)

Twelve more **reads** (2026-10-10), backed by graal-api's `ai` context. The `POST`s create
nothing (a **proposed** completion, search, DAG or description); they consume the
project's token budget and are logged by graal-api (LLM usage, audit log, agent
activity feed). `describe_table` always sends `apply: false`: writing remains `set_table_description`.

| #    | Domain     | Tool                  | Contract operation(s)                                                                                    |
| ---- | ---------- | --------------------- | -------------------------------------------------------------------------------------------------------- |
| IA1  | Gateway    | `llm_chat`            | `POST /llm/v1/chat/completions` (`createChatCompletion`, `X-Graal-Project` header); returns `pii_masked` |
| IA2  | Gateway    | `list_llm_models`     | `GET /llm/v1/models` (`listLlmModels`)                                                                   |
| IA3  | RAG        | `list_rag_indexes`    | `GET /rag/indexes` (`findRagIndexes`)                                                                    |
| IA4  | RAG        | `search_documents`    | `POST /rag/indexes/{indexId}/query` (`queryRagIndex`)                                                    |
| IA5  | RAG        | `ask_documents`       | `POST /rag/indexes/{indexId}/chat` (`askRagIndex`); returns `cited` and `sourced`                        |
| IA6  | Assistants | `generate_pipeline`   | `POST /graphs/generate` (`generateGraph`); `status` valid / invalid / unverified                         |
| IA7  | Assistants | `describe_table`      | `POST /assist/tables/describe` (`describeTable`, `apply: false` always)                                  |
| IA8  | Drift      | `get_drift`           | `GET /endpoints/{endpointId}/drift` (`getEndpointDrift`); returns `drifting`                             |
| IA9  | Governance | `list_agents`         | `GET /agents` (`findAgents`)                                                                             |
| IA10 | Governance | `list_agent_activity` | `GET /agent-activity` (`findAgentActivity`)                                                              |
| IA11 | Governance | `get_approval_status` | `GET /approvals/{approvalId}` (`findAgentApprovalById`) — never the sealed body of the action            |
| IA12 | Agents     | `run_agent`           | `POST /llm/v1/chat/completions` at each step, then the operations of the allowlisted tools               |

No tool exposes the decision on an approval, the administration of policies,
revocation, project keys or budgets: these are human moves (tested).

#### Governance: `pending_approval` and replay

graal-api applies each agent's policy (`AgentPolicyWebFilter`); the MCP server makes
what it decides readable (`src/tools/governance.ts`, applied to **all** tools):

- a request subject to approval receives **202** `approval_required` and is not executed: the tool
  returns a result (not an error) `{status: "pending_approval", approval_id, approval_url,
replay_header, operation, next_steps}`, without notification;
- **every write accepts `approval_id`**: called again with the SAME arguments, it replays the same
  request (same body) with `X-Graal-Approval: <id>`, set on the write request **only** (neither
  the prior reads, nor the notification — the fingerprint must be identical and the approval is
  only used once);
- refusals are explicit `kind`s: `agent_revoked` (403 `AGENT_REVOKED`), `agent_not_allowed`
  (`AGENT_OPERATION_NOT_ALLOWED`, `AGENT_PROJECT_NOT_ALLOWED`), `agent_outside_hours`,
  `agent_rate_limited` (429, `Retry-After` 60 s: no automatic replay), the COMPUTE guardrails of the
  policy, judged when a run is launched — `agent_compute_not_allowed` (403 `AGENT_JOB_TYPE_NOT_ALLOWED`,
  `AGENT_INSTANCE_TYPE_NOT_ALLOWED`, `AGENT_RUN_DURATION_UNENFORCEABLE`), `agent_cost_limit` (403
  `AGENT_RUN_COST_EXCEEDED`, `AGENT_RUN_COST_UNBOUNDED`, `AGENT_RUN_COST_UNKNOWN`), `agent_capacity_limit` (429
  `AGENT_CONCURRENT_RUNS_EXCEEDED`, `AGENT_DAILY_COST_EXCEEDED`, with `Retry-After`) —, `approval_pending`
  (409), `approval_rejected`, `approval_invalid` (`APPROVAL_MISMATCH`, `APPROVAL_ALREADY_USED`,
  `APPROVAL_EXPIRED`, `APPROVAL_NOT_FOUND`), and `llm_quota_exceeded` (the gateway's 429, OpenAI
  format read). `src/api/errors.ts` now carries **26** `kind` values.

The `@graal/api` mutator does not read the body of a 202 (`readBody`): `GraalApiClient` reads it
again itself, and only raises `ApprovalRequiredError` if `code == "approval_required"` (a business 202,
like starting a workspace, remains a success).

#### Built-in agents (`src/agents/`)

A tool-using agent loop (OpenAI `tools` / `tool_calls` format) on the graal gateway, which
runs the MCP tools **in process**: same handlers (`invokeTool`, same explicit errors, same
`redactSecrets` safety net), same REST client, hence same identity and same policy as the session.

| Agent           | Allowlist (reads only)                                                               | Returns                                                                                                                                   |
| --------------- | ------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------- |
| `exploitation`  | `get_run`, `get_run_logs`, `list_runs`, `get_job`, `list_run_files`, `read_run_file` | `probable_cause`, `evidence` (quoted log lines), `proposed_action`, `run_id`, `job_id`                                                    |
| `data-engineer` | `list_catalog`, `get_table`, `generate_pipeline`, `verify_dag`, `list_templates`     | `explanation`, `tables_used`, and the DAG **as seen by the engine** (last valid `generate_pipeline` or `verify_dag`), never a created job |

Guardrails: tool outside the list → `tool_not_allowed` returned to the model, nothing executed; `project_id`
removed from the offered functions and set by the runtime (another project → `out_of_scope`); arguments
validated by the tool's zod schema; `max_steps` (default 8, cap 12) and cumulative token budget
(40,000); a `pending_approval` **stops** the loop and bubbles up as is. Statuses: `completed`,
`max_steps`, `token_limit`, `pending_approval`, `llm_error`.

```bash
pnpm -C web/apps/mcp build
# same variables as a stdio session (GRAAL_API_URL, GRAAL_MCP_TENANT, GRAAL_MCP_CLIENT_ID…)
pnpm -C web/apps/mcp agent exploitation --project prj_conso --input "Why did run X fail?"
pnpm -C web/apps/mcp agent data-engineer --project prj_conso --input "Grand Est consumption as parquet" --max-steps 6
# JSON output on stdout; codes: 0 concluded · 1 error · 2 arguments · 3 approval expected · 4 cap
```

**Real trial on a small model (2026-10-10).** Fake graal-api for the tools
(`serve-fake-api.ts`, port 7391), **real** model for the loop: Ollama behind a socat proxy
(`GRAAL_AGENT_LLM_URL=http://127.0.0.1:11435/v1`), `qwen2.5:0.5b` (Apache-2.0, Q4_K_M, 494 M
parameters), temperature 0, the `pnpm agent …` command above. Honest record:

| Agent           | What the model did                                                                                                                                                                                                                                                                                     | Status                         |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------ |
| `exploitation`  | Step 1: called `get_run_logs` with **valid** arguments (`job_id`, `run_id` taken from the request). Step 2: concluded in prose ("The run … has a problem. Check the logs with `get_run_logs`."), **without** the requested JSON, without quoting a line: `result: null`. 2,955 tokens, 28 s.           | `completed`, useless diagnosis |
| `data-engineer` | Step 1: called `generate_pipeline` with a description rephrased in English and `language: pandas`. Step 2: summarized the report in Markdown, not in JSON. The runtime still returns the DAG validated by the (fake) engine (`dag_status: valid`, `dag_source: generate_pipeline`). 2,778 tokens, 3 s. | `completed`                    |

What this says: the mechanics (functions derived from zod, Ollama's `tool_calls`, in-process
execution, returning to the model, stopping) work with a real model; a 0.5 B model can choose
**one** tool and its arguments, not chain a diagnosis or respect an output format. That is
why the DAG returned by `data-engineer` is the engine's and not the model's. A larger model
on the gateway (vLLM, GPU) is still to be tried. `GRAAL_AGENT_LLM_URL` is a **test bench**:
refused outside the loopback, it bypasses the gateway's budget, masking and log.

### Write (25)

| #   | Domain               | Tool                      | Contract operation(s)                                                                                                                                                                                                                                             |
| --- | -------------------- | ------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 83  | Jobs and runs        | `upload_code`             | `POST /libraries` (`uploadLibrary`)                                                                                                                                                                                                                               |
| 84  | Jobs and runs        | `create_job`              | `POST /projects/{projectId}/jobs` (`createJobForProject`) · `GET /instance-types` (`findInstanceTypes`) · `GET /identities` (`findIdentities`)                                                                                                                    |
| 85  | Jobs and runs        | `run_job`                 | `POST /jobs/{jobId}/runs` (`createRunForJob`, `device_id` or `infrastructure_id`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                                                |
| 86  | Jobs and runs        | `schedule_job`            | `GET /jobs/{jobId}` (`findJobByJobId`) · `PATCH /jobs/{jobId}` (`updateJob`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                                                     |
| 87  | Jobs and runs        | `rerun_run`               | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `POST /jobs/{jobId}/runs` (`createRunForJob`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                      |
| 88  | Workflows            | `run_workflow`            | `GET /workflows/{workflowId}` (`findWorkflowById`) · `POST /workflows/{workflowId}/runs` (`createRunForWorkflow`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                |
| 89  | Buckets and files    | `upload_bucket_file`      | `POST /buckets/{bucketId}/data` (`uploadFile`)                                                                                                                                                                                                                    |
| 90  | Catalog              | `set_table_description`   | `GET /layers/{layer_name}/databases/{database_name}/tables/{table_name}` (`findTableById`) · `PATCH /layers/{layer_name}/databases/{database_name}/tables/{table_name}` (`updateTable`)                                                                           |
| 91  | Workspaces           | `create_workspace`        | `POST /workspaces` (`createWorkspace`) · `GET /instance-types` (`findInstanceTypes`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                                             |
| 92  | Workspaces           | `start_workspace`         | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `POST /workspaces/{workspaceId}/start` (`startWorkspace`)                                                                                                                                                 |
| 93  | Workspaces           | `stop_workspace`          | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `POST /workspaces/{workspaceId}/stop` (`stopWorkspace`) — files kept, non-destructive                                                                                                                     |
| 94  | Activity             | `comment_activity`        | `POST /activities/{activity_id}/comments` (`create_comment_for_activity`)                                                                                                                                                                                         |
| 95  | Activity             | `follow_resource`         | `POST /<type>s/{<type>_id}/followers` (`create_<type>_follower`, 9 types: project, job, workflow, experiment, endpoint, catalog, database, table, user)                                                                                                           |
| 96  | Serving              | `create_endpoint`         | `POST /projects/{projectId}/endpoints` (`createEndpointForProject`) · `GET /instance-types` (`findInstanceTypes`) · `GET /infrastructures` (`findInfrastructures`) · `GET /projects/{projectId}` (`findProjectById`) · `POST /notifications` (`sendNotification`) |
| 97  | Serving              | `scale_endpoint`          | `PATCH /projects/{projectId}/endpoints/{endpointId}` (`updateEndpointByIdAndProjectId`) · `GET /projects/{projectId}` (`findProjectById`) · `POST /notifications` (`sendNotification`)                                                                            |
| 98  | Interactive sessions | `create_session`          | `POST /sessions` (`CreateSession`) · `GET /instance-types` · `GET /infrastructures` (defaults)                                                                                                                                                                    |
| 99  | Interactive sessions | `run_session_cell`        | `GET /sessions/{session_id}` (project guard) · `POST /sessions/{session_id}` (`RunSession`, `sessioncell+json` → `sessionresult+json`)                                                                                                                            |
| 100 | ML                   | `register_model_version`  | `GET /models/{modelId}` (`findModelById`) · `POST /models` (`createModel`, missing model) · `POST /models/{modelId}/versions` (`createModelVersion`)                                                                                                              |
| 101 | ML                   | `set_model_version_stage` | `PATCH /models/{modelId}/versions/{versionId}` (`updateModelVersion`, JSON Patch `/stage`, `/aliases`)                                                                                                                                                            |
| 102 | Workflows            | `schedule_workflow`       | `GET /workflows/{workflowId}` (`findWorkflowById`) · `PATCH /workflows/{workflowId}` (`updateWorkflow`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                          |
| 103 | Orchestration        | `create_backfill`         | `GET /jobs/{jobId}` or `GET /workflows/{workflowId}` (guard, cron) · `POST /jobs/{jobId}/backfills` (`createJobBackfill`) · `POST /workflows/{workflowId}/backfills` (`createWorkflowBackfill`)                                                                   |
| 104 | Orchestration        | `create_trigger`          | `POST /projects/{projectId}/triggers` (`createTrigger`) — webhook: secret returned ONCE (rule 2)                                                                                                                                                                  |
| 105 | Data connections     | `create_connection`       | `POST /projects/{projectId}/connections` (`createConnection`) — `secret_id` only, never a value                                                                                                                                                                   |
| 106 | Low-code             | `preview_lowcode_step`    | `GET /jobs/{jobId}` (`findJobByJobId`) · `POST /jobs/{jobId}/previews` (`createLowCodePreview`, 202: an ephemeral run)                                                                                                                                            |
| 107 | Alerts               | `set_job_notifications`   | `GET /jobs/{jobId}` (`findJobByJobId`, guard, existing webhooks) · `PATCH /jobs/{jobId}` (`updateJob`, `add /notifications`) — secret of a new webhook returned ONCE (rule 2)                                                                                     |

### Destructive — registered only with `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` (7)

| #   | Domain               | Tool                  | Contract operation(s)                                                                                                                                                                                                                    |
| --- | -------------------- | --------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 108 | Jobs and runs        | `cancel_run`          | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `PATCH /jobs/{jobId}/runs/{runId}` (`updateRun`)                                                                                                                           |
| 109 | Workflows            | `cancel_workflow_run` | `GET /workflows/{workflowId}/runs/{runId}` (`findRunByWorkflowIdAndRunId`) · `PATCH /workflows/{workflowId}/runs/{runId}` (`updateRunByWorkflowIdAndRunId`)                                                                              |
| 110 | Workspaces           | `delete_workspace`    | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `DELETE /workspaces/{workspaceId}` (`deleteWorkspaceById`)                                                                                                                       |
| 111 | Buckets and files    | `delete_bucket_file`  | `DELETE /buckets/{bucketId}/data` (`deleteFiles`)                                                                                                                                                                                        |
| 112 | Interactive sessions | `delete_session`      | `GET /sessions/{session_id}` · `DELETE /sessions/{session_id}` (`DeleteSession`)                                                                                                                                                         |
| 113 | Orchestration        | `cancel_backfill`     | `GET` of the target (guard) · `GET …/backfills/{backfillId}` before and AFTER · `DELETE /jobs/{jobId}/backfills/{backfillId}` (`cancelJobBackfill`) · `DELETE /workflows/{workflowId}/backfills/{backfillId}` (`cancelWorkflowBackfill`) |
| 114 | Orchestration        | `delete_trigger`      | `GET /triggers/{triggerId}` (`findTriggerById`) · `DELETE /triggers/{triggerId}` (`deleteTriggerById`, 202 without a body)                                                                                                               |

Each write also calls `GET /projects/{projectId}` (the owner, the recipient) then
`POST /notifications` (`sendNotification`). `test/contract.test.ts` checks each of these pairs
against `merged.yaml`, **and** that none appears in the list of operations without a router (those that
answer 501 through the contract fallback, `test/fixtures/operations-without-router.txt`).

### Catalog governance (2026-10-19)

Ten more tools (5 reads, 5 writes, none destructive) backed by contract 929e8437, in
`src/tools/catalog.ts`. The goal: that an agent goes from discovery to query **without guessing** —
`search_catalog` → `get_table` (columns, `qualified_name`) → `preview_table` → `query_sql` with this
`qualified_name` (the description of `query_sql` says so). The numbers follow those of the tables
above (1-113).

| #   | Domain  | Tool                        | Contract operation(s)                                                                                                                                   |
| --- | ------- | --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 114 | Catalog | `preview_table`             | `GET …/tables/{table_name}/preview` (`previewTable`, `limit` 1-100, through Trino under the caller's permissions; 400 `TABLE_WITHOUT_ENGINE`)           |
| 115 | Catalog | `get_table_statistics`      | `GET …/tables/{table_name}/statistics` (`findTableStatistics`, Iceberg metadata, no scan)                                                               |
| 116 | Catalog | `get_table_history`         | `GET …/tables/{table_name}/snapshots` (`findTableSnapshots`, `limit` 1-500)                                                                             |
| 117 | Catalog | `list_glossary_terms`       | `GET /glossary/terms` (`findGlossaryTerms`)                                                                                                             |
| 118 | Catalog | `get_glossary_term`         | `GET /glossary/terms/{term_id}` (`findGlossaryTermById`) · `GET …/assets` (`findGlossaryTermAssets`) · by name or synonym: `GET /glossary/terms?search` |
| 119 | Catalog | `set_table_owner`           | `GET` then `PATCH …/tables/{table_name}` (`findTableById`, `updateTable`, JSON Patch `/owner`)                                                          |
| 120 | Catalog | `set_table_tags`            | same, JSON Patch `/tags` (`add` / `remove` on the existing ones, or the whole list)                                                                     |
| 121 | Catalog | `set_column_classification` | `GET` then `PATCH …/fields/{field_name}` (`findFieldById`, `updateField`, JSON Patch `/classification`; `none` → `remove`)                              |
| 122 | Catalog | `certify_table`             | `GET` then `PATCH …/tables/{table_name}` (JSON Patch `/certification`: `status`, `note`; `by` and `at` set by the server)                               |
| 123 | Catalog | `synchronize_catalog`       | `POST /layers/{layer_name}/synchronization` (`synchronizeLayer`, `iceberg` layer by default; 400 `LAYER_NOT_SYNCHRONIZED` for another)                  |

Changed the same day: `get_table` also returns the columns (type, Trino type, nullable, description,
classification, tags), `qualified_name`, `engine`, owner, stewards, tags, certification, glossary,
quality status (`metadata.quality_status`), status (`dropped`) and `query` (queryable or why not);
`search_catalog` takes the contract's facets (layer, format, tag, owner, certification,
quality, classification, column, `include_dropped`) and returns their counts on request.

**Designating a level**: graal-api only resolves a layer, database, table or column by its
`id` or its `technical_name` (the displayed name "Raw" answers 404). `list_catalog`, `get_table`, the
tools above and `set_table_description` now also accept the **displayed name**: on a 404,
they re-read the lists of the level (`findLayers`, `findDatabases`, `findTables1`, `findFields`), take
the name if it is unique (case-insensitive) and replay ONCE; the result says so (`resolved_from`). The common
case (exact key) costs no extra call. A level that cannot be found returns a 404 whose `hint`
names what exists.

The five writes follow `set_table_description`: read before patch, "nothing to change" refusal
without writing (`out_of_scope`), "Agent" notification (recipients: `GRAAL_MCP_NOTIFY_TO`, no
catalog write touches a project), and the agent's policy applied by graal-api (202 →
`pending_approval`, replay through `approval_id`, header on the `PATCH`/`POST` only). A table location
with credentials (`s3://key:secret@…`, secret containing `/` included) is masked by `scrubUriCredentials`, like
the parameters of a presigned URL (`X-Amz-Signature`, `sig`, `token`…); a table property with a
secret name in the Iceberg style (`s3.secret-access-key`, `adls.sas-token.*`) is masked by `scrubCatalog`,
which the `redactSecrets` safety net (names with `_`) would not see. A write resolves its keys BEFORE writing:
an approved replay (`approval_id`) is never spent on a 404.

**Not verified against the real backend**: as of 2026-10-19 only the contract exists, the routes are not
served by a deployed graal-api. Fake: `src/testing/fake-catalog.ts`; tests:
`test/tools-catalog.test.ts`. The live chain is **prepared, never launched**:
`GRAAL_MCP_LIVE_TABLE=<technical_name> pnpm -C web/apps/mcp test:live:catalogue` (`test/live-catalog.test.ts`).

### Writing workflows (ADR 0102, 2026-11-03)

Four more tools (1 read, 3 writes, none destructive) on 2026-11-03, a fifth (read) on 2026-11-04, in `src/tools/workflows.ts`: an agent
writes, validates and drives a complete workflow. The input schema describes the **14 step types** of the
contract's `Task` discriminant (`start`, `end`, `job`, `script`, `workflow`, `time`, `condition`, `error`,
`http`, `agent`, `inference`, `catalog`, `wait`, `approval` — `test/tools-workflows.test.ts` compares the list
to the contract), as strict objects: an unknown field is refused, not dropped. The `{{ … }}` templates and their
references (`steps.<n>.outputs|status|error`, `params`, `item`, `item_index`, `run.*`, `workflow.*`,
`attempt`) are explained in the description of `create_workflow`.

| #   | Tool                     | Class                   | Contract operation(s)                                                                                                                                                                                                                                                                                                                                                                       |
| --- | ------------------------ | ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 130 | `validate_workflow`      | read (stateless `POST`) | `POST /projects/{projectId}/workflows/validate` (`validateWorkflow`, `application/json`): `valid`, `errors`, `levels`                                                                                                                                                                                                                                                                       |
| 131 | `create_workflow`        | write                   | `POST /projects/{projectId}/workflows` (`createWorkflowForProject`, `workflow` media type); `GET /identities` if `identity_id` is omitted, `GET /infrastructures` for a schedule without a target                                                                                                                                                                                           |
| 132 | `update_workflow`        | write, idempotent       | `GET /projects/{projectId}/workflows` (the existing workflow, by name) then `PUT /projects/{projectId}/apply/workflows/{name}` (`applyWorkflowByName`, the server's **only** `PUT`)                                                                                                                                                                                                         |
| 133 | `decide_workflow_step`   | write, notified         | `GET /workflows/{workflowId}/runs/{runId}` (project guard) then `POST …/steps/{taskName}/decision` (`decideWorkflowRunStep`); 409 `workflow_step_not_waiting`                                                                                                                                                                                                                               |
| 134 | `get_workflow_revisions` | read (2026-11-04, §6)   | Without `revision`: `GET /workflows/{workflowId}/revisions` (`findWorkflowRevisions`, `application/json`), most recent first, `limit` (default 20); with: `GET …/revisions/{revision}` (`findWorkflowRevision`), the bounded definition (`max_definition_chars`, default 20000, `definition_truncated`); `GET /workflows/{workflowId}` before the list if the agent is limited to a project |

- **Before the network** (`definitionProblems`): unique step names, known dependencies, no cycle,
  "exactly one of" (`connection_id`/`url`, `duration_seconds`/`until`, `job_id`/`workflow_id`), field required
  by provider or action, `for_each` refused on `approval`, milestones, `condition` and `error`, headers
  `Authorization`, `Cookie`, `Host`, `Proxy-*` and any credential header, parameter with a secret name,
  duplicate inputs or default outside `enum`, 5-field cron. `validate_workflow` then returns `checked_by: "mcp"`
  without a call; the rest (templates, cited ancestors, permissions on references) is graal-api's verdict.
- **`update_workflow` is an apply by name, not an edit**: `tasks` is always the whole list. An
  omitted field (`description`, `inputs`, `max_parallel_tasks`, `max_active_runs`, `schedule`) keeps its value
  (`kept_from_current`); alerts, SLAs, tags and identity are always carried over — otherwise the apply would
  erase them, and removing a schedule remains a human move. The body is deterministic (ADR 0080 replay).
- **`decide_workflow_step`** is not destructive but is notified; its description says to call it only
  on a human's explicit instruction. **Since 2026-11-12 (G5')**, graal-api refuses the decision to any
  machine token (this server in Application mode, an agent, a job identity), named in `approvers` or not
  (403): only a forwarded user token decides. And an `approvers` that names an Application or an
  identity is refused at write, validation and launch time (400 `WORKFLOW_INVALID`).
- **2026-11-04 (ADR 0102 §6)**: `get_workflow_revisions` (read; restoring = `update_workflow` with the
  definition read back, which becomes a revision) and `forbid_self_approval` on the `approval` step (the run's
  launcher cannot decide it, 403).
- Changed the same day: `get_workflow_run_steps` returns `progress` and, for the last attempt of each
  step, its `outputs` shortened in a readable way (`max_output_chars`, default 1500: strings cut with
  their length, lists and objects summarized, `outputs_truncated`); `run_workflow` accepts `parameters`
  (list `name=value` or object; secret name refused).
- **Nothing has been tested against the real backend**: the engine of the new step types is being written in
  parallel; only the fake (`src/testing/fake-workflows.ts`, decision in `fake-orchestration.ts`) serves them.

### Oozie import (ADR 0105, lot H5): +1 write — 135 tools, 128 by default

| #   | Tool           | Class | Contract operation(s)                                                                                                                                                                                                                                                                                                                                                                            |
| --- | -------------- | ----- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 135 | `import_oozie` | write | `POST /projects/{projectId}/imports/oozie` (`importOozie`); `GET /identities` and `GET /infrastructures` to complete a real import. Dry run by default (`dry_run: true`, nothing is written); with `dry_run: false` and an `instance_type`, the jobs then the workflow are applied by name (a re-import updates them). The report lists what is not translated (`untranslated`), with its reason |

### Managed Kerberos (ADR 0114, lot KG2e, 2026-11-09): +2 reads — 137 tools, 130 by default

| #   | Tool                     | Class | Contract operation(s)                                                                                                                                                                                       |
| --- | ------------------------ | ----- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 136 | `kerberos_kdc_status`    | read  | `GET /kerberos/kdc` (`getManagedKdc`, `application/json`, `/tenant/admin`): `realm`, `state`, `sso_users` (absent = `false`), `infrastructure_id`, `host`, `port`, `created` — never the id of the root key |
| 137 | `kerberos_client_config` | read  | `GET /kerberos/kdc/me/client-config` (`getKerberosClientConfig`, `application/json`): `realm`, `principal`, `kdc`, `proxy_url`, `ca_pem` (PUBLIC anchor), `krb5_conf` — nothing is created                  |

- **Never any issuance for an agent** (addendum of 2026-11-08): no tool calls `POST /kerberos/kdc/me/certificate`
  (`issueKerberosUserCertificate`), nor creates, modifies or deletes the KDC or a principal, nor downloads a keytab
  (`test/contract.test.ts`). The PKINIT certificate is requested from the workstation (`graal kinit`, `web/apps/cli`).
- `kerberos_client_config` only answers a HUMAN of the tenant's realm (token of the claude.ai connector, `graal-ui`
  client by default, or of the CLI): in Application mode (`client_credentials`), graal-api returns 403, and the `hint`
  sends the user to the "Kerberos" tab of their profile or to `graal login` / `graal kinit`. 404 and 409
  (`KERBEROS_SSO_USERS_DISABLED`) have their `hint` (the console's "Settings > Kerberos").
- Strict projection (first barrier): the fake ALSO returns a private key, a user certificate and
  the id of the root key (`PLANTED_SECRETS.kerberos*`), which do not come out (`test/tools-more.test.ts`).
- `redactSecrets` safety net widened the same day (`security-reviewer` review): `keytab` and `root_secret_id` masked by their
  name, and any string carrying a PEM private key masked by its VALUE, whatever its field (a certificate or
  a public key, like `ca_pem`, is not).
- **Not tested against the real backend**: only the fake serves these two tools (2026-11-09).

### Managed data stores (ADR 0120, lot 5, 2026-11-14): +3 reads, +4 writes — 144 tools, 137 by default

| #   | Tool                     | Class | Contract operation(s)                                                                                                                                                                                                                                                                                                                                                           |
| --- | ------------------------ | ----- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 138 | `list_datastores`        | read  | `GET /datastores` (`findDataStores`, `application/json`): engine, family, state, version, replication, instance type, project, `connection_id` — never an account or a secret; filtered by `GRAAL_MCP_PROJECT_ID`                                                                                                                                                               |
| 139 | `get_datastore`          | read  | `GET /datastores/{id}` (`findDataStoreById`): in addition, `endpoints` (in the cluster), options (edition, `replication_factor`) and the PUBLIC certificate to pin; `include_contents`: `GET …/inspect` (`inspectDataStore`)                                                                                                                                                    |
| 140 | `list_datastore_engines` | read  | `GET /datastore-engines` (`findDataStoreEngines`): availability and reason, the tenant's EFFECTIVE policy (min, default, max, copies, editions, scope), engine capability (forbidden values, scale-down)                                                                                                                                                                        |
| 141 | `create_datastore`       | write | `GET /datastore-engines` (bounds checked BEFORE the network), then `POST /datastores` (`createDataStore`, `application/json`, `owner` of the machine token); notified                                                                                                                                                                                                           |
| 142 | `scale_datastore`        | write | `GET /datastores/{id}` (project guard), `GET /datastore-engines`, then `PATCH /datastores/{id}` (`updateDataStore`, JSON Patch of `replication.*`); scale UP only: a scale-down (replicas < current replicas) is refused by the tool before any write, with an explicit message — it deletes PVCs, a human move through the console or the API (review of 2026-11-14); notified |
| 143 | `start_datastore`        | write | `GET /datastores/{id}` then `POST …/start` (`startDataStore`, 202); notified                                                                                                                                                                                                                                                                                                    |
| 144 | `stop_datastore`         | write | `GET /datastores/{id}` then `POST …/stop` (`stopDataStore`, 202): zero replicas, volumes KEPT, reversible with `start_datastore` — not destructive (`REVERSIBLE`, like `stop_workspace`); notified                                                                                                                                                                              |

- **Human moves** (`test/contract.test.ts`): deleting a store (`deleteDataStore`, volumes included) and setting the
  engine policy (`setDataStoreEngineDefaultPolicy`, `setDataStoreEngineTenantPolicy`,
  `deleteDataStoreEngineTenantPolicy`: platform administrator, Neo4j Enterprise license attestation) — in the
  console only.
- Tested against the fake only (`src/testing/fake-datastores.ts`, `test/tools-datastores.test.ts`): not verified
  against the real `graal-api`.

### Kerberos realms and identities (ADR 0114, lot K2, PR 5, 2026-11-25): +2 reads — 146 tools, 139 by default

| #   | Tool                       | Class | Contract operation(s)                                                                                                                                                                                                                                                                                                          |
| --- | -------------------------- | ----- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 145 | `list_kerberos_realms`     | read  | `GET /kerberos/realms` (`findKerberosRealms`, `application/vnd.graal.systems.v1.kerberos-realm+json`, `/tenant/admin` or `/project/edit` on a project): `id`, `name`, `kdcs`, `enctypes` (absent = the contract's AES default), `managed` (absent = `false`) — neither `domain_realm`, nor `capaths`, nor lifetimes, nor owner |
| 146 | `list_kerberos_identities` | read  | `GET /projects/{projectId}/kerberos-identities` (`findKerberosIdentities`, `…kerberos-identity+json`, `/project/read`): `id`, `name`, `principal`, `realm` (taken from the principal), `source`, `kvno`, `expires_at`, `state` (computed: `valid`, `expiring_soon` < 14 days, `expired`, `no_expiry_declared`)                 |

- `create_connection` accepts `kerberos_identity_id` (hdfs, hive-metastore); it excludes `kerberos_principal`,
  `kerberos_kdcs` and `secret_id`, refused BEFORE the network. `kerberos_principal` and `kerberos_kdcs` are described as
  deprecated (accepted on write for the whole v1, PR 1 contract); `kerberos_service_principal` is not.
- **No writing of a realm or identity**: `createKerberosRealm`, `updateKerberosRealm`, `deleteKerberosRealm`,
  `createKerberosIdentity`, `updateKerberosIdentity`, `deleteKerberosIdentity` remain human (`test/contract.test.ts`).
- **Never where the key lives**: an identity's `secret_id`, `infrastructure_id`, `secret_name`, `secret_key` do not come out
  (the fake plants them, `PLANTED_SECRETS.kerberosIdentitySecretId`, `…ClusterSecretName`, `…ClusterSecretKey`). `id` comes out:
  it is the value of `kerberos_identity_id`.
- **501 as long as backend PR 2 is not merged**: graal-api's 501 `feature_disabled` ("The feature
  'kerberos.realms' is not enabled…") is returned as `kind: feature_disabled` with a `hint` that names the reason
  (`kerberos.realms`, `kerberos.identities`) and says not to retry; a `create_connection` with
  `kerberos_identity_id` refused with 501 points to the deprecated path.
- Tested against the fake only (`test/tools-more.test.ts`): not verified against the real `graal-api`.

### Excluded operations, and why

| Excluded                                                                                                                                                                                            | Reason                                                                                                                                                                                                               |
| --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `operations-without-router.txt`: **empty** since the integration of 2026-10-14 (L02 serves sessions and the model registry, L01 serves Stripe and removes `POST /unused`)                           | No router: they answer **501** `feature_disabled`                                                                                                                                                                    |
| `GET /secrets/{id}` (`findSecretById`), `GET /secrets/{id}?data` (`findSecretDataById`)                                                                                                             | They return the **value** of a secret. `list_secrets` only returns names                                                                                                                                             |
| Paying an invoice (`POST /transactions`), adding or removing a payment method, changing the favorite, generating an invoice (`POST /invoices`), settling a transaction (`PATCH /transactions/{id}`) | Money moves: human, in the console (lot L01). The six billing tools are READS                                                                                                                                        |
| Creating and deleting secrets, identities, roles, assignments, applications, users, groups, identity providers                                                                                      | Permission administration: an agent does not grant itself permissions, and these bodies carry secret values                                                                                                          |
| Deleting projects, jobs, workflows, buckets, tables, databases, layers, models, experiments, libraries                                                                                              | Irreversible and without a safety net. The only deletions exposed are a workspace (stop) and files, as an option                                                                                                     |
| Tenants, style, billing (invoices, payments, subscriptions, prices, transactions, estimates), firewall, tickets, devices                                                                            | Outside data/AI operations, or reserved for platform administration                                                                                                                                                  |
| Creating or modifying infrastructures, runtimes, bridges, streams, graphs, warehouses; modifying and deleting a serving endpoint (`create_endpoint` and `scale_endpoint` exist)                     | Platform configuration or objects outside the v1 scope: read-only when it serves the agent, nothing otherwise                                                                                                        |
| `PATCH /workspaces/{id}`                                                                                                                                                                            | The backend does not start or stop a workspace through `PATCH` (`WorkspaceManager.updateWorkspace` only writes the row): that is `start_workspace` / `stop_workspace` (`POST …/start` and `…/stop`, backend debt 58) |
| `POST /workspaces/{id}/files`                                                                                                                                                                       | Uploading into an ephemeral workspace: `upload_bucket_file` uploads where the data stays                                                                                                                             |
| `POST /jobs/{id}/runs/{runId}/events`, `POST …/experiments/…/runs/{runId}/metrics` and `…/params`                                                                                                   | Writes reserved for the runtimes themselves (the run logs, not the agent)                                                                                                                                            |
| `POST /search/history`, `POST /history`, `POST /messages`, `POST /actions`                                                                                                                          | Interface history, messaging or generic actions without a body contract useful to an agent                                                                                                                           |

### Design rules

1. **Nothing destructive by default.** The 7 tools that stop or delete (`cancel_run`,
   `cancel_workflow_run`, `delete_workspace`, `delete_bucket_file`, `delete_session`, `cancel_backfill`,
   `delete_trigger`) carry `destructive: true`,
   are announced as `destructiveHint: true` (and `idempotentHint: true`), and `src/server.ts` only
   registers them if `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`. A test requires that `DELETE` be called only
   by them. They go through the same chain as any write: project guard, `owner`,
   notification. The live suite cleans up its jobs with a **raw** `DELETE`, outside the MCP server.
2. **No secret value comes out.** Outputs are projections (a secret loses `data`, a
   warehouse its credentials, an infrastructure its kubeconfig, an audit user their
   password), and `src/api/redact.ts` goes over **every** output again, success as well as error: a value
   stored under `password`, `secret_key`, `access_key`, `kubeconfig`, `token`… becomes `[redacted]`.
   **Two explicit exceptions**: `set_job_notifications` (2026-10-19, amended ADR 0081) returns **only
   once** the signing secret of each NEW webhook alert of a job (`new_webhooks[].secret`,
   wrapped; never that of a webhook kept by its `id`, never in the notification), for the same
   reason as the first; and (2026-10-10) `create_trigger` returns **only once** the HMAC secret
   of a webhook it has just created — the backend only returns it at creation, masking it would
   lose it. The secret comes out wrapped (`RevealedSecret`), honored only for the tool declared
   `revealsSecret` (`test/contract.test.ts`: `create_trigger` and `set_job_notifications`, those alone); the trigger's `secret`
   as the API returns it remains masked, the notification does not carry it, and no other
   tool (including `list_triggers`) lets it out, even planted by the fake. With it: the URL
   `<GRAAL_API_URL>/triggers/{id}/hooks` and the signature rule (`X-Graal-Timestamp` in seconds,
   `X-Graal-Signature: sha256=<hex HMAC-SHA256(secret, timestamp + "." + body)>`). A lost secret
   is rotated in the console (`rotateTriggerSecret` is not a tool).
3. **Every write pushes a notification** to the console (`POST /notifications`,
   actor `agent-mcp`), addressed to the **owner of the affected project** — they are the one watching the
   console. A failing notification does **not** make the action fail: the tool's result
   then carries `notified: false` and the reason.
4. **The tenant is never a tool argument.** It comes from the session's credentials.
5. **Contract errors come back as they are.** A `501 feature_disabled` is a legitimate
   answer (feature cut by the v1 scope), not an outage: the tool returns
   `{"kind": "feature_disabled", "status": 501, …}` with the hint "do not retry" — including
   for a binary download, whose error body is read back. Conversely: a **503
   `DATABASE_BUSY` / 504 `DATABASE_TIMEOUT`** (database momentarily busy) returns
   `{"kind": "unavailable", "retry_after_seconds": N, …}` with the hint "retry in N s, once". A **429** (rate limited) is replayed **once** by the client after the announced
   `Retry-After` (1 s if absent, 10 s at most); a second refusal, or a longer wait, returns
   `{"kind": "rate_limited", "retry_after_seconds": N, …}`. A refused SQL query (read-only, or outside
   the warehouse: `DATAWAREHOUSE_QUERY_INVALID`/`FORBIDDEN`) returns `query_refused`, an engine failure
   (`…_FAILED`/`…_TIMEOUT`) `query_failed`. **15** `kind` values in total
   (`src/api/errors.ts`).
6. **The `create_job` runtimes are a closed list** (`JOB_TYPES`, `src/tools/write.ts`): the four of
   the v1 scope (`python`, `spark`, `bash`, `lowcode`), the JVM, streaming and Hadoop types of lot L04, those of
   lot L05 (distributed training, `knime`, `airflow`, `sql`), `ray` (LOCAL by default: one pod; distributed with `number_workers` >= 2: head + workers; no GPU), `sas` (L12) and `hadoop-assess` (ADR 0105, H6:
   `assess_sources`, report through `get_run_report`) `hdfs-copy` (H3: `hdfs_copy`) `iceberg-migration` (H4: `iceberg_migration`) `compare` (H8: `compare`, `equal` verdict in the run results) and `kafka-mirror` (H10: `kafka_mirror`), then `dlt` (ADR 0110: `dlt` object, https repository without password, exactly one of `module` / `file`; a private repository is created from the console). Everything else is refused before
   any network call. `mode` serves both the low-code language AND the table of a `sql` job (`create`/`replace`):
   each value is checked according to the type. `connection_id` (2026-10-19, ADR 0045 and 0071): for
   `apachesqoop` only, a data connection of the project that provides `--connect`, `--username` and the
   password; refused with `--connect`/`--username` on the line or `password_env`, and on any other type.
   Not tested against a real API (unit tests only).
7. **Nothing is made up to get a write through.** An instance type, an identity and an
   infrastructure are chosen among what the platform knows; otherwise the tool returns
   `precondition_failed` and names the human move.
8. **Identifiers validated before the network**: an identifier only admits letters, digits, `.`,
   `_`, `:` and `-`; a bucket path is absolute and without `..`; a file name is not a
   path. Tool and argument descriptions are in English, for the model.
9. **`verify_lowcode`, `generate_lowcode_code`, `render_template`, `verify_dag` and `query_sql` are reads**
   although they call a `POST` (rendering a template creates nothing; `render_template` does not create a
   graph: the console stores the editor's drawing, not the DAG, ADR 0033 §3): the backend relays the DAG to the low-code engine, stateless (ADR 0009), which validates or
   translates without recording anything. The archive returned by generation is unpacked (`src/api/zip.ts`)
   and its files returned as text.
10. **`schedule_job` and `schedule_workflow` write nothing when the requested schedule is already that of the target**: they return
    `out_of_scope` ("already carries exactly this schedule", hint "no write emitted") without
    `PATCH` or notification. It is not an outage:
    replaying the same schedule has no effect (debt 5 of `CLAUDE.md`, documented on 2026-10-06).
11. **A data connection never receives the value of a secret** (lot L07): `create_connection`
    only takes `secret_id` (a platform secret, bound to the project and to `host:port`), and the names
    an agent would be tempted to use (`password`, `secret`, `secret_value`, `token`, `api_key`,
    `private_key`, `credentials`, `value`) are **declared in order to be refused** by the schema — zod
    would otherwise silently drop the key. A `base_url` that carries `user:pass@` is refused. On output,
    a connection is reduced to the fields of the `DataConnection` schema; an OpenLineage URI that would carry
    credentials has its secret part masked (`scrubUriCredentials`, `src/tools/lineage.ts`).
12. **`preview_lowcode_step` is a write**: it launches an ephemeral run (`/run/create` permission, quotas,
    project secrets), with project guard and notification. Without `infrastructure_id` or
    `GRAAL_MCP_INFRASTRUCTURE_ID`, it does not call `GET /infrastructures`: the backend takes
    the infrastructure of the job's last run (400 `MISSING_PARAMETER` if there is none).
13. **Replacing a cron schedule keeps what the caller does not restate** (defect fixed on
    2026-10-10): since `schedule` is replaced as a whole, changing the time erased the time zone, the
    `catch_up` (none|last|all, validated before the network) and the `device_id`, and reset the infrastructure
    to the first exposed one. An omitted field now keeps the current value (`kept_from_current` says
    so); the infrastructure is only resolved (configuration, then `GET /infrastructures`) if the
    current schedule has none.
14. **Orchestration in `application/json`**: backfills, step attempts and triggers only
    declare this media type (the router has no predicate); the tools set it as `Accept` and
    `Content-Type` (`JSON_MEDIA`), the fake refuses any other (406/415). The mutator does not read the body
    of a `202`: `cancel_backfill` reads the backfill again after the `DELETE`. The bounds of a backfill
    (`start` < `end`, `end` not in the future, `max_parallel` 1-5) and the fields required per trigger
    type are refused before the network.

## Resources: the catalog for a knowledge base (ADR 0123)

In addition to the tools, the server publishes the catalog as **MCP resources**: each table
(`graal://catalog/<layer>/<base>/<table>`) and each glossary term (`graal://glossary/<id>`), in Markdown
under an Open Knowledge Format header. A knowledge base that reads an MCP server's resources copies and
follows them. The list is complete or it fails (beyond
5,000), `lastModified` comes from graal-api's `updated`, an unknown resource answers `-32002`, and no location
or Iceberg property comes out.

Verified on 2026-11-19: `test/resources.test.ts` (fake API); the built server, served over HTTP on the fake
graal-api, read end to end by an external knowledge base that pulls the MCP resources (3 tables, 2 terms, 5 read). **Not verified**: against
the real graal-api — the fake does not return `updated` in the table list (each table would be re-read there at each
synchronization if the real one does not return it either).

## Authentication

Two modes, one invariant: **an agent token cannot leave its tenant**.

| Mode                  | Who holds the secret | How the tenant is chosen                        | When                                              |
| --------------------- | -------------------- | ----------------------------------------------- | ------------------------------------------------- |
| **forwarded token**   | the caller           | the **realm** carried by the token              | this is what the "Connect an agent" screen offers |
| **graal Application** | the MCP server       | `X-Graal-Tenant` header (or `GRAAL_MCP_TENANT`) | plan mode (P9); **loopback only**                 |

The second mode is convenient (no token to handle during the demo) but **whoever reaches the
port gets the agent's permissions**. `startHttp` therefore refuses to listen off the loopback without
`GRAAL_MCP_REQUIRE_BEARER=1`, which turns this mode off completely.

### claude.ai connector (OAuth), alongside the agent token (2026-10-27)

Two entries, a single server, **the Claude Code agent token has not changed**:

| Client                       | URL                                   | Authentication                                                                       |
| ---------------------------- | ------------------------------------- | ------------------------------------------------------------------------------------ |
| Claude Code, SDK, `curl`     | `https://mcp.<domain>/mcp`            | `Authorization: Bearer <token>` (unchanged; the tenant comes from the token's realm) |
| claude.ai (custom connector) | `https://mcp.<domain>/t/<tenant>/mcp` | OAuth 2.1 + PKCE S256, automatic discovery, **without entering a client id**         |

Active if `GRAAL_MCP_PUBLIC_URL` is set (chart: `mcp.oauth.enabled`); if absent, none of these routes exists (404).
Keycloak is the **only** authorization server, **with its real `issuer`** (`https://identity.<domain>/realms/<realm>`, the one it
returns in `iss`, RFC 9207: claude.ai refuses the connection if the two differ); it creates no client. The MCP server only
publishes the resource (RFC 9728) and replaces **a single key** of Keycloak's metadata, registration (Keycloak's DCR, refused to anonymous callers).

1. `POST /t/<tenant>/mcp` without a token, with an unreadable or expired token or one of another realm: **401** with
   `WWW-Authenticate: Bearer [error="invalid_token", …,] resource_metadata="<…>/.well-known/oauth-protected-resource/t/<tenant>/mcp"`
   (RFC 9728 §5.1), before any reading of the body. A 401 from `/mcp` only announces `Bearer realm="graal-mcp"`.
2. `GET /.well-known/oauth-protected-resource/t/<tenant>/mcp`: `resource`, `authorization_servers` = `[<keycloak public>/realms/<realm>]` (the real issuer).
3. `GET <keycloak public>/.well-known/oauth-authorization-server/realms/<realm>` (RFC 8414 §3: the issuer path is inserted after
   `.well-known/…`): **on the identity host**, the VirtualServer of `deploy/keycloak` (`mcpUpstream`) routes this ONLY path to this server
   (`Host` forced to the MCP host). Answer = the document that Keycloak publishes (read through `GRAAL_KEYCLOAK_INTERNAL_URL`, 60 s cache), `issuer`
   included, with as the only change `registration_endpoint` = `<public>/t/<tenant>/register`, and only for a known tenant's realm
   (static list, otherwise graal-api); other realm: document returned as is. 404 if Keycloak does not know the realm, 503 if it is unreachable.
   The former facade `/.well-known/oauth-authorization-server/t/<tenant>` (and `openid-configuration`) no longer exists: 404.
4. `POST /t/<tenant>/register` (RFC 7591) **creates nothing**: it returns the existing public client (`graal-ui`, without a secret) if
   **all** the `redirect_uris` are in the allowlist (exact equality): `https://claude.ai/api/mcp/auth_callback`,
   `https://claude.com/api/mcp/auth_callback`, the loopback pattern `http://(localhost|127.0.0.1|[::1]):<port>/callback`, plus
   `GRAAL_MCP_OAUTH_REDIRECT_URIS`. Otherwise **400 `invalid_redirect_uri`** (the refused value is never repeated). No open registration.
5. On the Keycloak side, the `graal-ui` client of each realm must accept these callbacks: the backend's `keycloak.ui-extra-redirect-uris`
   (at creation) and `KeycloakRealmSync` / `UiClientRedirects` (additive union on existing realms: never a removal,
   `directAccessGrantsEnabled` and `webOrigins` untouched).

Guards: `Host` applies to all routes. `Origin` is still checked as before on `/mcp` **and** `/t/<tenant>/mcp`
(allowlist unchanged, empty). The metadata `GET`s are public (`Access-Control-Allow-Origin: *`); only `POST /register`
admits an `Origin`, and **only** `https://claude.ai` / `https://claude.com` (otherwise 403). No token is logged or quoted.

Tenants of `/t/<tenant>/…`: the realm is **looked up** in graal-api (`GET <GRAAL_API_URL>/tenants/<tenant>?attribute=realm`,
public, without a token) for any tenant that `GRAAL_MCP_TENANTS` does not name; the list remains an optional override, consulted
FIRST. Name validated (`^[a-z0-9][a-z0-9-]{0,62}$`) before any call; cache of 5 min (positive) and 30 s (negative); unknown tenant
= 404; graal-api unreachable or unexpected answer = **503** (never a false 404, nothing is cached). On
`/t/<tenant>/mcp`, an agent token as Bearer is accepted if its `iss` designates this realm, otherwise **403** (unreadable or
expired token: 401 + `WWW-Authenticate`). `/mcp` is unchanged: static list, realm deduced from the token.

Known limits: on `/mcp` (Claude Code Bearer) the `GRAAL_MCP_TENANTS` list remains static; the audience of `graal-ui`
tokens is not bound to the MCP server (`resource` is not enforced by Keycloak), it is graal-api that validates signature and permissions on each call.

### HTTP transport guards (2026-09-27 review, C2 (c))

Before any session, any token and any API call, `POST /mcp` goes through three guards
(`src/transport/guard.ts`); each refusal is logged on stderr:

| Guard    | Rule                                                                                                          | Refusal |
| -------- | ------------------------------------------------------------------------------------------------------------- | ------- |
| `Host`   | the **name** (port ignored) must be in `GRAAL_MCP_ALLOWED_HOSTS` — default: `localhost`, `127.0.0.1`, `[::1]` | 403     |
| `Origin` | if present, it must be in `GRAAL_MCP_ALLOWED_ORIGINS` — default: **none**; `null` always refused              | 403     |
| size     | body ≤ `GRAAL_MCP_MAX_BODY_BYTES` (1,048,576), announced or observed in `chunked`; `Connection: close`        | 413     |
| JSON     | unreadable body → JSON-RPC parse error `-32700`                                                               | 400     |

This is the protection against **DNS rebinding**: a hostile page that has
`attacker.example` resolve to 127.0.0.1 does reach the port, but its browser sends
`Host: attacker.example`. Measured before the fix: 200, `list_projects` executed with the agent's
token. MCP clients (Claude Code, Claude Desktop, the SDK) send no `Origin`.
`*` is refused in both lists. Listening on `0.0.0.0` or `::` **without**
`GRAAL_MCP_ALLOWED_HOSTS` makes startup fail: the public name (`mcp.<domain>`) is declared.

`GET /healthz` escapes the guards (Kubernetes probes target the pod IP) and says nothing about
the configuration: `{"status":"ok","server":"graal","version":"0.1.0","tools":12}`, neither tenants nor
authentication mode.

In both cases, the token is refused **before any API call** if its `iss` does not designate the
tenant's realm (`<keycloak>/realms/<realm>`, cf. `dev/keycloak/README.md` §6). The signature is not
verified here: that is `graal-api`'s job.

What the mode changes for **writes**: a machine token writes under its `client_id`
(`owner`, required by `graal-api`); a forwarded user token sends no `owner`, the
backend takes the user. Verified in both modes on 2026-09-25 (`create_job` → 201).

The "graal Application" is the contract's `Application` scheme; on the Keycloak side, a confidential client of the
tenant's realm, in `client_credentials`, whose **`clientId` is the Application's `id`**
(`KeycloakRemoteApplicationRegistryAdapter`: `setClientId(application.getId())`). `remote_application_id`
is the client's INTERNAL id in Keycloak, not its `client_id`. `graal-seed` (realm `admin`,
tenant `graal-admin`) carries `platform-admin`, that is, **all** permissions (`backend/SECURITY.md` §1):
perfect for finding contract gaps, unusable for proving governance. An Application
limited to ONE project, without `graal-seed`, is described below.

### A third-party MCP client limited to one project (`client_credentials`, 2026-11-12)

An MCP client that is not graal (another product, an in-house agent) operates ONE project under an
**Application** of the tenant, with a role on this project and an agent policy. Nobody needs
`platform-admin`: a tenant user creates the Application, then whoever holds `/project/grant` on
the project (its Project Owner, or a Tenant Administrator) and `/agent/admin` on the tenant (a Tenant
Administrator) limits it.

1. **Create the Application** — console, or `POST /api/v1/applications` (media type
   `application/vnd.graal.systems.v1.application+json`, body `{"name": "…", "description": "…"}`). The
   response carries `id` (the `client_id` to use) and `remote_application_secret`, the client's secret,
   **returned at creation only** (`GET /applications` does not read it back). The Keycloak client only has the
   service account: no standard flow, no implicit flow, no password. The Application **is born without any
   permission**: it does not inherit from its creator.
2. **Limit it to the project** — `POST /api/v1/assignments` (media type `application/vnd.graal.systems.v1.assignment+json`):
   `{"role_id": "0000-0000-0000-0007", "principal_type": "client", "principal_id": "<id>", "resource_type": "project", "resource_id": "<project>"}`
   (`…0007` Project Reader; `…0005` Project Contributor to write: jobs, runs, project description).
3. **Its agent policy** — `POST /api/v1/agent-policies`:
   `{"principal_id": "<id>", "allowed_projects": ["<project>"], "allowed_operations": ["find*", "createRunForJob"], "max_requests_per_hour": 120}`.
   Outside the project, graal-api refuses **before** RBAC: 403 `AGENT_PROJECT_NOT_ALLOWED`. **Without
   `approval_operations` (the default), no request is put on hold**: never a 202
   `approval_required`. To require a human approval on an operation, list it there; the 202 is then read
   as `pending_approval` on the MCP server side (rule 10 of `CLAUDE.md`). Revoking:
   `POST /api/v1/agent-policies/{policyId}/revocation` — 403 `AGENT_REVOKED` from the very next request,
   whatever the token.
4. **Get a token** from the tenant's Keycloak (the `realm` is read without a token:
   `GET <api>/tenants/<tenant>?attribute=realm`):

   ```bash
   curl -s "https://identity.<domain>/realms/<realm>/protocol/openid-connect/token" \
     -d grant_type=client_credentials -d client_id="$GRAAL_APP_ID" -d client_secret="$GRAAL_APP_SECRET" \
     | jq -r .access_token
   ```

   Lifetime: that of the realm (Keycloak: 5 min by default; graal does not change it). No refresh
   token in `client_credentials`: request again on expiry. The secret lives in the MCP client's
   vault, never in git or in a displayed variable.

5. **Call the MCP server with a forwarded token** — `POST https://mcp.<domain>/mcp` with
   `Authorization: Bearer <token>`: the tenant comes from the token's realm, whose `iss` is verified before any
   call; graal-api verifies the signature, RBAC and policy on each call. Writes go out under
   `owner` = `azp` = the Application's `id`. This server's "graal Application" mode (which holds
   the secret itself) remains reserved for the loopback: a third-party client presents ITS token.

What the Application does not do, whatever its role: grant itself permissions (`POST /assignments`,
`POST /agent-policies`, `POST /applications` → 403), leave its tenant (`iss`), decide a
human approval. Proof: `backend/app/src/test/java/graal/systems/app/context/ApplicationLimitedToAProjectContextTest.java`
(real context, real PostgreSQL, a Tenant Administrator's token, no `platform-admin`; the harness has
no Keycloak administration: the Keycloak client is simulated and the `client_credentials` token is signed by
the harness's JWKS). **Not verified**: actual issuance by Keycloak, dev, and the deployed MCP server.

## Getting started

```bash
pnpm -C web install
pnpm -C web/apps/mcp build          # esbuild → dist/graal-mcp.mjs

# HTTP (demo, preflight) — port 7332, credentials in the server's environment, never in git
GRAAL_API_URL=http://localhost:8080/api/v1 GRAAL_KEYCLOAK_URL=http://localhost:8089 \
GRAAL_MCP_TENANT=energie-demo GRAAL_MCP_REALM=energie-demo \
GRAAL_MCP_CLIENT_ID=agent-mcp GRAAL_MCP_CLIENT_SECRET=… GRAAL_MCP_PROJECT_ID=<id of previsions> \
  pnpm -C web/apps/mcp start:http
pnpm -C web/apps/mcp smoke          # "smoke MCP : ok — …", code 0

# stdio (dogfooding), same variables
pnpm -C web/apps/mcp start

# the list of tools and the operation behind each, without starting anything
pnpm -C web/apps/mcp tools
```

Fallback measured this weekend, without `energie-demo`: `GRAAL_MCP_TENANT=graal-admin GRAAL_MCP_REALM=admin
GRAAL_MCP_CLIENT_ID=graal-seed GRAAL_MCP_CLIENT_SECRET=$GRAAL_SEED_CLIENT_SECRET` (value in `dev/.env`,
to be read from the environment) and `GRAAL_MCP_PROJECT_ID` = a project created by a **user** (a
machine token cannot create one: `MISSING_OWNER`).

> **Why a bundler.** `@graal/api` is consumed as **TypeScript source** and its relative
> imports have no extension (`./http-error`): Node cannot resolve them. `pnpm build`
> goes through esbuild, which inlines `@graal/api`; the MCP SDK and zod stay external. `pnpm start`
> runs the built file, not the sources.

### Ports

| Service                       | Port     |
| ----------------------------- | -------- |
| console                       | 5173     |
| site                          | 4321     |
| **MCP server (HTTP)**         | **7332** |
| **fake `graal-api` (trials)** | **7333** |

### Environment variables

| Variable                        | Default                                     | Role                                                                                                                                                                                                     |
| ------------------------------- | ------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GRAAL_API_URL`                 | `http://localhost:8080/api/v1`              | `graal-api` base, **`/api/v1` prefix included**                                                                                                                                                          |
| `GRAAL_KEYCLOAK_URL`            | `http://localhost:8089`                     | Keycloak base (sets the expected `iss`)                                                                                                                                                                  |
| `GRAAL_MCP_TENANTS`             | —                                           | JSON array of tenants (multi-tenant)                                                                                                                                                                     |
| `GRAAL_MCP_TENANT`              | —                                           | Single-tenant form                                                                                                                                                                                       |
| `GRAAL_MCP_REALM`               | = the tenant                                | Keycloak realm (`admin` for `graal-admin`)                                                                                                                                                               |
| `GRAAL_MCP_CLIENT_ID`           | —                                           | the Application's `id` (the `clientId` of its Keycloak client, not `remote_application_id`); it is also the `owner` of writes                                                                            |
| `GRAAL_MCP_CLIENT_SECRET`       | —                                           | `remote_application_secret` (useless in forwarded token mode)                                                                                                                                            |
| `GRAAL_MCP_PROJECT_ID`          | —                                           | Limits the agent to one project (client-side guardrail); its owner receives the notification of an `upload_code`                                                                                         |
| `GRAAL_MCP_IDENTITY_ID`         | first of `GET /identities`                  | `identity_id` of created jobs                                                                                                                                                                            |
| `GRAAL_MCP_INSTANCE_TYPE`       | smallest of `GET /instance-types`           | `options.instance_type` of created jobs                                                                                                                                                                  |
| `GRAAL_MCP_INFRASTRUCTURE_ID`   | first of `GET /infrastructures`             | Infrastructure for runs (`run_job`, `rerun_run`, `run_workflow`), schedules (`schedule_job`) and workspaces (`create_workspace`); without it, these tools call `GET /infrastructures` and take the first |
| `GRAAL_MCP_DEFAULT_TENANT`      | the only tenant, if there is only one       | Tenant of a session that asks for none (multi-tenant)                                                                                                                                                    |
| `GRAAL_MCP_NOTIFY_TO`           | —                                           | Ids of users notified in addition to the owner (commas); they must read the project touched                                                                                                              |
| `GRAAL_MCP_REQUIRE_BEARER`      | `0`                                         | `1`: requires the caller's token                                                                                                                                                                         |
| `GRAAL_MCP_HOST` / `_PORT`      | `127.0.0.1` / `7332`                        | HTTP listening                                                                                                                                                                                           |
| `GRAAL_MCP_ALLOWED_HOSTS`       | loopback (+ the listen address if specific) | Names admitted in `Host` (commas, port ignored); **mandatory** if listening on `0.0.0.0`/`::`; replaces the defaults                                                                                     |
| `GRAAL_MCP_ALLOWED_ORIGINS`     | none                                        | `https://…` origins admitted in `Origin` (commas)                                                                                                                                                        |
| `GRAAL_MCP_PUBLIC_URL`          | empty (OAuth off)                           | Public origin `https://mcp.…` (host in `ALLOWED_HOSTS`): enables the claude.ai connector (`/t/<tenant>/mcp`, metadata)                                                                                   |
| `GRAAL_MCP_OAUTH_CLIENT_ID`     | `graal-ui`                                  | Public Keycloak client returned by `/register`                                                                                                                                                           |
| `GRAAL_MCP_OAUTH_REDIRECT_URIS` | none                                        | Exact callbacks in addition to those of claude.ai / claude.com (https or loopback, no wildcard)                                                                                                          |
| `GRAAL_MCP_MAX_BODY_BYTES`      | `1048576`                                   | Maximum size of a request body; beyond, 413                                                                                                                                                              |
| `GRAAL_MCP_NOTIFY`              | `1`                                         | `0`: no longer sends notifications (do not do this in a demo)                                                                                                                                            |
| `GRAAL_MCP_ALLOW_DESTRUCTIVE`   | `0`                                         | `1`: registers the 7 destructive tools (stopping a run or backfill, deleting a workspace, session, trigger and files). Any value other than `0`/`1`/`true`/`false` makes startup fail                    |
| `GRAAL_MCP_METRICS_PORT`        | empty (no listener)                         | Port of the Prometheus `GET /metrics` listener, separate from `GRAAL_MCP_PORT` (refused if equal to it)                                                                                                  |
| `GRAAL_MCP_TRACE_SAMPLE_RATIO`  | `0.1`                                       | Share of tool calls whose `traceparent` propagated to graal-api is marked sampled (0 to 1)                                                                                                               |
| `GRAAL_AGENT_MODEL`             | the gateway's default model                 | Model alias of the built-in agents (`run_agent`, `pnpm agent`) when the call names none                                                                                                                  |
| `GRAAL_AGENT_LLM_URL`           | — (the graal gateway)                       | **Test bench**: an OpenAI-compatible server on the loopback (e.g. `http://127.0.0.1:11435/v1`); refused outside the loopback; bypasses budget, masking and log                                           |
| `GRAAL_AGENT_LLM_KEY`           | —                                           | Optional key of that local server                                                                                                                                                                        |

See [`.env.example`](.env.example). **No secret in git**: the real values live in
Infisical or in a gitignored local `.env`.

## Record of 2026-11-05: orchestration and ADR 0102 against the real graal-api (k3d)

`dev/smoke/orchestration.sh mcp` (`test/live-orchestration.test.ts`, `orchestration.sh up` stack, k3s v1.31.14,
graal-api built from `main`): **17/17 tools green, 13 tests**. The 10 orchestration ones (`schedule_workflow`,
`schedule_job`, `get_workflow_run_steps`, backfills, triggers) and, added that day, `validate_workflow` (levels;
unknown dependency reported), `create_workflow` (declared parameter), `run_workflow` (`parameters`),
`decide_workflow_step` (`rows`/`files` outputs, `for_each` of 2 elements under a lock, approval), `update_workflow`
(by name, same workflow), `get_workflow_revisions` (revision 1 keeps the old condition) and `cancel_workflow_run`
(a `forbid_self_approval` approval refused with 403 to the launcher, then the run cancelled → `killed`).
**Defect found and fixed**: `cancel_workflow_run` returned 501 — `PATCH /workflows/{id}/runs/{id}` declared
`jobrun+json` as response, the route only accepted `workflowrun+json`, the compliant request fell to the contract fallback.
The route now accepts both, and `OpenApiContractCoverageTest` sends each declared 2xx type as `Accept`.

## Verify

```bash
pnpm -C web/apps/mcp typecheck
pnpm -C web/apps/mcp lint
pnpm -C web/apps/mcp test            # 756 tests (fake API, 2026-10-10); the live suites are skipped,
                                     # but live-strict.test.ts RUNS live.test.ts against the fake (see below)
pnpm -C web/apps/mcp build
pnpm -C web/apps/mcp exercise        # built server + fake API, on real ports
                                     # (GRAAL_MCP_PORT / GRAAL_FAKE_API_PORT if 7332/7333 are taken)

# against the REAL graal-api (dev/compose.yaml stack + API on :8080) — the check that counts.
# IT WRITES (a job created, launched, scheduled, then deleted): never on a shared stack without agreement.
GRAAL_MCP_CLIENT_SECRET=$GRAAL_SEED_CLIENT_SECRET GRAAL_MCP_LIVE_PROJECT_ID=<a user's project> \
GRAAL_MCP_LIVE_USER=platform-admin GRAAL_MCP_LIVE_PASSWORD=$PLATFORM_ADMIN_PASSWORD \
  pnpm -C web/apps/mcp test:live     # tool-by-tool table, "N/12 tools green", declared debts

# the ADR 0080 tools against the REAL graal-api: writes nothing, but consumes the project's tokens
# (variables in the header of test/live-ai.test.ts: GRAAL_MCP_LIVE_RAG_INDEX_ID, _MODEL, _ENDPOINT_ID, _TABLE)
GRAAL_MCP_CLIENT_SECRET=… GRAAL_MCP_LIVE_PROJECT_ID=<project where the Application has /llm/use> \
  pnpm -C web/apps/mcp test:live:ia

# the preflight smoke (scenario §6, check 6), MCP server already running
GRAAL_MCP_SMOKE_PROJECT=previsions pnpm -C web/apps/mcp smoke
```

`test:live` has been **strict** since 2026-09-27: any unexpected tool error makes it
fail (501 included), and each tool must return a **business result** — the project is visible
through `list_projects`, the run goes all the way to success and its log carries the script's output, the schedule
**triggers** a run (daily cron at H+90 to 150 s, UTC), `get_costs` is non-zero, a bucket has
content. The only refusals admitted are expected ones with the exact code of the contract (unknown id →
404), except for two **declared debts** (2026-09-29): `get_run` on an unknown job returns 400
`JOB_NOT_FOUND`, and an unknown bucket 400 `UNAUTHORIZED` — accepted only with that exact status and
`code`, shown in the final table ("declared debts") and carried by two `it.todo`. It fails
finally if the 12 original tools (`live-tools.ts`) do not each have a green test, or if cleanup fails.
`GRAAL_MCP_LIVE_PROJECT_ID` is mandatory; adjustable waits (`GRAAL_MCP_LIVE_RUN_TIMEOUT_S`,
`GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S`, `GRAAL_MCP_LIVE_POLL_MS`, see the file header).

That this suite really fails is proven by `test/live-strict.test.ts`: it runs it in a child
vitest against the fake API, healthy (→ code 0, 12/12) then made faulty one failure at a time
(`list_jobs` 501, bucket 400, costs at €0, silent schedule, run 500, upload 500, 400 instead
of 404 outside the debt, debt with another `code`) → code 1, on the test of the faulty tool; and the exact
debt passes its test while showing up in the table.

`smoke` exit codes (for `dev/seed/preflight.sh`): 0 green · 1 `list_projects` in error ·
2 MCP server unreachable · 3 session refused (unknown tenant, token required) · 4 expected project absent.

### What the fake models, and that the console mocks do not

`src/testing/fake-api.ts` reuses the ids and the "stateful" mechanics of the console's MSW
mocks (`web/apps/console/src/mocks/db.ts`) — a created run progresses `queued → running → succeeded`
according to elapsed time, without a timer — and, since 2026-09-25, **the refusals measured from the real
backend** (`instanceType is mandatory`, `MISSING_OWNER`, 500 without `identity_id`, `vars` object).
It adds three levers that act 7 depends on:

- `fake.disable(operationId)` → the operation answers `501 feature_disabled`;
- `fake.respond(operationId, response)` → the operation returns exactly this response (a 400, costs
  at €0…) — this is how `live-strict.test.ts` replays the false greens of the review;
- `fake.revoke()` → the API answers `403` (act 7b, "and if I remove its role…");
- `fake.breakKeycloak()` → the token endpoint refuses;
- `fake.setRunTimings()` / `fake.simulateScheduler()` → a run that completes quickly, a cron
  schedule that triggers on the next read of the runs. This proves that the suite CAN observe a
  trigger, not that the real scheduler will produce one.

`startFakeApi()` counts its requests (`requests()`): the guard tests thus prove that a
refused request never reaches the API.

## Image

A single file (`build:standalone` inlines everything, licenses of the 11 third-party packages included) on
`gcr.io/distroless/nodejs24-debian13:nonroot` (Debian 12 until 2026-10-15), pinned by digest: no shell, no apt or npm,
`USER 65532:65532`, code owned by root, read-only. The image sets `GRAAL_MCP_HOST=0.0.0.0`
and `GRAAL_MCP_REQUIRE_BEARER=1`; `GRAAL_MCP_ALLOWED_HOSTS` has no default, and without it the server
refuses to start.

```bash
pnpm -C web/apps/mcp build:standalone
docker build -t graal-mcp:dev web/apps/mcp
docker run --rm --read-only --cap-drop ALL --security-opt no-new-privileges -p 127.0.0.1:17340:7332 \
  -e GRAAL_MCP_ALLOWED_HOSTS=localhost,127.0.0.1 \
  -e GRAAL_MCP_TENANTS='[{"tenant":"energie-demo","realm":"energie-demo","clientId":"agent-mcp"}]' \
  graal-mcp:dev
curl -s http://127.0.0.1:17340/healthz   # {"status":"ok","server":"graal","version":"0.1.0","tools":12}
```

Measured on 2026-09-27 (local image, no push): process as UID/GID 65532 (`docker top`), no
`/bin/sh`, `/healthz` 200 and Docker health `healthy`, foreign Host 403, foreign Origin 403,
body of 1 MiB + 1 → 413, without a token → 401. Deployment (chart `mcp.<domain>`, image
pipeline) remains to be done (C15).

## Connecting an agent

The `.mcp.json` at the repository root references the server over **loopback HTTP**: Claude only sees
a URL and the requested tenant; the credentials stay in the environment of the server
process, started separately.

```json
{
  "mcpServers": {
    "graal": {
      "type": "http",
      "url": "http://127.0.0.1:7332/mcp",
      "headers": { "X-Graal-Tenant": "${GRAAL_MCP_TENANT:-energie-demo}" }
    }
  }
}
```

Monday morning move, in order: start the server (`start:http`, variables above) →
`pnpm -C web/apps/mcp smoke` green → open Claude Code in the repository, fresh conversation →
`/mcp` shows `graal` connected, 137 tools (144 with `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`) → allow `mcp__graal` (`/permissions`) → paste the
prompt from `docs/strategy/demo-act-7-prompts.md`.

**claude.ai**: Settings › Connectors › Add custom connector, URL
`https://mcp.<domain>/t/<tenant>/mcp`, no client id (the console's "Connect an agent" panel gives the address
of the current tenant, and `graal-ui` if claude.ai asks for one). See "claude.ai connector" above.

In "forwarded token" mode (the agent brings its token), add `"Authorization": "Bearer ${GRAAL_MCP_BEARER}"`
to `headers`: the tenant then comes from the token's realm.

## What is not verified

- **The 10 catalog governance tools, and the four enriched tools** (`get_table`,
  `search_catalog`, `list_catalog`, `set_table_description`, 2026-10-19) have only been played against the fake
  (`src/testing/fake-catalog.ts`), written from contract 929e8437: none of these routes is served by a
  deployed graal-api at this date. In particular not tested: the real shape of `metadata.quality_status`, the
  `qualified_name` returned for a tenant whose name carries a hyphen, and the 200 status of `synchronizeLayer`
  for an `iceberg` layer that does not exist yet. Live chain ready: `test/live-catalog.test.ts`.
- **The 11 tools of lot L07** (`list_connections`, `test_connection`, `inspect_connection`,
  `create_connection`, `search_catalog`, `list_lineage_datasets`, `get_lineage`, `get_run_lineage`,
  `get_run_quality`, `get_preview`, `preview_lowcode_step`, 2026-10-10) have only been played against the fake
  (`src/testing/fake-data.ts`), written from the contract and the backend handlers
  (`DataConnectionHandler`, `LineageHandler`, `LowCodePreviewManager`). **Gap recorded**: the
  `@graal/api` mutator reads no **202** body (`readBody`), yet `createLowCodePreview` returns one;
  `preview_lowcode_step` reads the stream again itself (`acceptedBody`) — to be removed when the mutator reads
  202s (owner: `packages/api`).
- **The 9 orchestration tools**: tested against the REAL `graal-api` on 2026-10-10 at 23:01 UTC
  (`dev/smoke/orchestration.sh mcp`, image of branch `complete/orchestration`, tenant `orch-demo`
  on k3d, forwarded token of a user): 10/10 green — `schedule_workflow` sets then replaces the
  `/schedule` of a workflow (time zone, infrastructure and `catch_up` kept, read back by `GET /workflows/{id}`),
  `schedule_job` read back by `GET /jobs/{id}`, step attempts of a real run (b#1 failed, b#2 succeeded),
  workflow backfill 2/2 then cancelled job backfill, webhook and run-end triggers, signed call
  to the webhook → 202, same delivery → 200, badly signed → 401, after deletion → 401. **Not tested**:
  Application mode (machine token) on these tools, and the public webhook URL seen from outside
  (replay of 2026-10-11 14:05: the API returns `hook_url` = `https://app.graal.localhost/api/v1/triggers/…/hooks`,
  the chart's `app.` host, which `create_trigger` reuses; the test's signed call targets the local API).

- **The 12 tools of ADR 0080 and governance** (2026-10-10) are only proven against the fake
  (`src/testing/fake-ai.ts`: `tools-ai.test.ts`, `agents.test.ts`). `test/live-ai.test.ts` is
  written, **never executed** against graal-api: it is to be replayed on k3d. The full loop
  202 → decision of a re-authenticated human → `X-Graal-Approval` replay cannot be automated on the
  MCP side (it requires the console); the fake computes the fingerprint on the re-serialized JSON body, the real one
  on the received bytes — identical as long as the tool builds the same object, which is the case for
  all current writes (no timestamp or randomness in the bodies), but not measured for real.
- **The built-in agents on the real gateway**: the loop has only run with the scripted fake
  model and, once, with `qwen2.5:0.5b` directly (see the trial above), never through
  graal-api's `POST /llm/v1/chat/completions` (agent policy, budget, masking).

- **The 38 tools added by ADR 0022** (including `list_audit_actions` and `get_experiment`, added at the 2026-10-02 carry-over) have only been played against the fake `graal-api`
  (`test/tools-more.test.ts`, `scripts/exercise.ts`). The shapes come from the contract and the backend
  handlers (`WorkflowManager`, `WorkspaceManager`, `CodeHandler`…), not from a real
  call. In particular: the routing of `GET /buckets/{id}/data?download` according to `Accept`, the shape of
  `GET /jobs/{id}/runs/{runId}/files`, the shape of an experiment's metrics (`getExperimentById`),
  the `X-Cursor` header of `GET /audit/actions` (the agent's `/audit/read` role is set by the seed, "application" step), and the
  response of the low-code engine behind `POST /code?download`.
- **The three tools of 2026-10-10** (`get_costs_by_project`, `export_audit_actions`,
  `list_identity_providers`) and the `actor` / `kind` filters of `list_audit_actions` have only been played
  against the fake; their shapes come from `merged.yaml` and the backend handlers
  (`CostHandler.findCostsByProject`, `AuditActionHandler.exportAuditActions`,
  `IdentityProviderHandler`), not from a real call. The amount of `ProjectCost` is read as a number or a
  string (a `BigDecimal` serialized as text): the real shape is not measured. `list_identity_providers`
  never copies `client_secret` (the backend unseals it on read) and the safety net masks a
  `bind_credential` key of `metadata`; without `/tenant/admin` or `/identity-provider/read`, the backend returns an
  **empty** list, not a 403.
- **A project's `get_costs` and `list_usages`** sent `for=<id>`, which the backend refuses (400
  `WRONG_TYPE_PARAMETER`: `for` names the dimension); they have sent `for=project&project=<id>` since
  2026-10-10. Proven against the fake, which now refuses the old form like the backend
  (`CostHandler.findCosts`, `UsageHandler.findUsages`); not replayed on a real stack.
- **The list of operations without a router** is authoritative in
  `backend/app/src/test/resources/contract/operations-without-router.txt` (frozen by
  `OpenApiContractCoverageTest`); `contract.test.ts` reads it first, the copy in `test/fixtures/`
  (copied on 2026-10-02) only serves sparse clones. It does not see **ports without an
  adapter** (501 raised by the domain, not by the fallback): this is how `get_metrics` slipped
  through on the original branch. Their list lives in `backend/app/…/app/disabled/DisabledAdapters.java`.

- **The strict live suite against the real `graal-api`**: written and proven against the fake
  (`live-strict.test.ts`), never replayed on a real stack (it writes). Expected at the first
  execution, according to the review: failures on `list_bucket_files` (400), `get_costs`
  (€0), scheduling (no run triggered) and `get_run` of an unknown job (400 instead of 404).
- **PSA "restricted" admission** of the image by a real cluster: only the Docker equivalent is
  measured (numeric non-root, `--read-only`, `--cap-drop ALL`, `no-new-privileges`).

- **`run_job` all the way**: creating the run answers 500 as long as no infrastructure exists
  (workstream 12). Follow-up (`get_run`, `get_run_logs` with `X-Cursor`) has therefore never seen a real run.
- **`upload_code`**: 400 `TENANT_CONFIGURATION_ERROR` as long as the tenant secret store
  is not replaced (workstream 11) — `POST /libraries` has never returned a real `BlobMetadata`.
- **Revocation (act 7b)**: `graal-seed` carries `platform-admin`, which RBAC cannot
  remove. To be replayed with `agent-mcp` limited to `previsions` as soon as it exists.
- **The `energie-demo` tenant**: everything was measured on `graal-admin` (realm `admin`). A tenant realm
  should behave the same — that is what the contract says, not what has been seen.
- **The badge in the console**: the notification does arrive in `GET /notifications` of the
  project owner (measured), but the "Agents" feed that displays it is in workstream 13. The
  backend keeps these notifications **in memory** (`NotificationManager`, `static Map`): a
  `graal-api` restart erases them.
- **The frozen contract of `web/packages/api/contract/merged.yaml` differs** from the backend's.
  The tools are verified against the backend's, which is authoritative.

## Read-only profile (`?profile=read`)

Adding `?profile=read` to the MCP URL (`/mcp` or `/t/<tenant>/mcp`) exposes only the non-destructive read-only tools; it can only restrict. Unknown value: 400. Usage: agents of other products (Choregos, the "Talk to your data" journey, see `docs/strategy/talk-to-your-data-journey.md`).
