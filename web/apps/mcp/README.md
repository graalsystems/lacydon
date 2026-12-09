# `@graal/mcp` — serveur MCP de graal

Le serveur qui rend la plateforme **pilotable par un agent IA**. C'est la promesse du
positionnement (« plateforme data & IA souveraine, pilotable par vos agents »), donc une pièce
obligatoire, pas une option : c'est aussi l'acte 7 de la démo.

## Ce qui est vrai, mesuré le 2026-09-25 contre le vrai `graal-api`

> Le serveur a parlé au **vrai** `graal-api` (`main`, `localhost:8080`) et au **vrai** Keycloak
> (`localhost:8089`), tenant `graal-admin`, avec un jeton machine (`graal-seed`, `platform-admin`)
> et un jeton d'utilisateur (`platform-admin`, présenté). Les 13 outils (d'origine) ont été joués un par un ;
> la suite `test/live.test.ts` (`GRAAL_MCP_LIVE=1`) rejoue tout et rend **16/16**. Le détail
> outil par outil, avec les codes HTTP et les corps, est dans
> `docs/handoff/J3-15.md`.

> **Relevé historique, à ne pas recopier comme un état.** La revue du 2026-09-27 (C15, constat
> CW-09) a montré que ce « 16/16 » comptait des échecs comme verts : `search` en 501,
> `list_bucket_files` en 400 pour l'agent, `get_costs` à 0 €, `upload_code` et `run_job` en 500,
> `schedule_job` sans effet. La suite live est **stricte** depuis le 2026-09-27 (voir
> [Vérifier](#vérifier)) et n'a **pas encore été rejouée** contre le vrai `graal-api` : elle écrit,
> c'est un geste de Vincent sur sa pile.

| Outil               | Contre le vrai backend  | Détail                                                                                                                                     |
| ------------------- | ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------ |
| `list_projects`     | vert                    | 200 ; c'est le smoke du preflight                                                                                                          |
| `search`            | vert (501 légitime)     | `feature_disabled`, rendu comme tel, indice « ne pas réessayer »                                                                           |
| `list_jobs`         | vert                    | page Spring, `total`/`page`/`pages`                                                                                                        |
| `get_job`           | vert                    | 404 `JOB_NOT_FOUND` propre sur un identifiant inconnu                                                                                      |
| `get_run`           | vert                    | écart backend : `/runs` d'un job inconnu répond 200 `[]`, pas 404 → `run: null`                                                            |
| `get_run_logs`      | vert                    | 404 propre ; curseur `X-Cursor` non éprouvé (aucun run réel)                                                                               |
| `list_catalog`      | vert                    | 200 `[]` sur `graal-admin` (aucune couche seedée)                                                                                          |
| `list_bucket_files` | vert                    | 200 `[]` ; bucket inconnu → 404 `BUCKET_NOT_FOUND`                                                                                         |
| `get_costs`         | vert                    | 200 ; le corps porte `amount`/`currency` là où le contrat dit `total` (rendu brut)                                                         |
| `upload_code`       | **bloqué, chantier 11** | 400 `TENANT_CONFIGURATION_ERROR` « Tenant is misconfigured » : les identifiants S3 du locataire vivaient dans Vault (`docs/handoff/J2.md`) |
| `create_job`        | vert                    | 201 en mode Application (jeton machine + `owner`) et en jeton présenté (utilisateur) ; notification reçue par le propriétaire du projet    |
| `run_job`           | **bloqué, chantier 12** | 500 « Need at least an infrastructure or a device » (journal API) : aucune infrastructure sur la stack locale                              |
| `schedule_job`      | vert                    | `PATCH` JSON Patch `replace /schedule` → 200, `GET /jobs/{id}` rend le cron                                                                |

### Les cinq écarts trouvés au premier branchement, et fermés ici

| #   | Écart mesuré                                                                                                                                                                                                                                                                                                           | Correctif                                                                                                                                                                                                          |
| --- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 1   | La base est **`/api/v1`** : le contrat ne déclare pas de `servers:`, et `GET /projects` → 404                                                                                                                                                                                                                          | `GRAAL_API_URL` vaut `http://localhost:8080/api/v1` par défaut (préfixe compris)                                                                                                                                   |
| 2   | `POST /notifications` : `vars` doit être un **objet** (400 avec une chaîne) et `to` est l'**identifiant interne d'un utilisateur** — le backend range par `to`, `GET /notifications` ne rend que ceux de l'utilisateur connecté (un jeton machine y reçoit 400 `UNAUTHORIZED`). `to: <tenant>` n'était lu par personne | `vars` objet ; destinataire = **propriétaire du projet touché** (`GET /projects/{id}` → `owner`) + `GRAAL_MCP_NOTIFY_TO` ; une notification par destinataire ; `notified_users` dans le résultat                   |
| 3   | Un job sans `options.instance_type` → 400 `MISSING_PARAMETER` « instanceType is mandatory »                                                                                                                                                                                                                            | Résolu : argument, sinon `GRAAL_MCP_INSTANCE_TYPE`, sinon le plus petit de `GET /instance-types`                                                                                                                   |
| 4   | Un job sans `identity_id` → **500** (colonne `NOT NULL`, liaison R2DBC sans `bindNull`)                                                                                                                                                                                                                                | Résolu : argument, sinon `GRAAL_MCP_IDENTITY_ID`, sinon la première de `GET /identities` ; aucune → `precondition_failed` qui nomme le geste                                                                       |
| 5   | Un jeton **machine** doit nommer `owner` sur un job et sur un run (400 `MISSING_OWNER`, `JobManager`) ; l'affectation `job-owner` est posée sur `('client', owner)`                                                                                                                                                    | `owner` = `client_id` (l'`azp`) en mode Application ; omis pour un jeton d'utilisateur présenté (règle exacte du résolveur : `azp == graal-ui` ⇒ utilisateur ; la revendication `user` ne compte plus depuis R2.1) |

Et un faux positif à connaître : un `X-Tenant` **inconnu** fait répondre **500** à `graal-api`
(« No provider found for class BearerTokenAuthenticationToken » : `idToTenant` vide dans
`TenantBasedReactiveAuthenticationManagerResolver.doIt`). Ce n'est pas une panne intermittente,
c'est un tenant mal orthographié — à corriger côté backend (chantier 11).

## Les 146 outils

**146 outils : 100 en lecture, 46 en écriture, dont 7 destructifs** qui ne sont enregistrés que si
l'exploitant pose `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`. Un serveur par défaut en expose donc **139**, et
aucun ne supprime quoi que ce soit ni n'arrête un run (`stop_workspace` et `stop_datastore` mettent un espace ou
un magasin en pause, fichiers et volumes gardés : réversibles, donc pas destructifs). Décision et justification :
[ADR 0022](../../../docs/adr/0022-catalogue-mcp-etendu.md), qui remplace le compte de
l'[ADR 0012](../../../docs/adr/0012-treize-outils-mcp.md) (13 outils) et tient compte de
l'[ADR 0026](../../../docs/adr/0026-retrait-de-l-outil-search.md). Le passage de 50 à 58 (2026-10-06 :
gabarits low-code, `query_sql`, démarrage et arrêt d'un espace, volet social) est
l'[ADR 0033](../../../docs/adr/0033-catalogue-mcp-gabarits-espaces-social.md), **proposée**. Le passage de
58 à 113 vient des lots du programme « graal complet », fusionnés ensemble le 2026-10-14 (`integ/complet`) ; le 114ᵉ, `set_job_notifications`, du chantier P2 « alertes produit » (2026-10-19) :

| Lot                                   | Outils                                                                                                                                                                                                                                                                                                       | Décision                                                                                         |
| ------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------ |
| Recherche globale                     | `search` (revient, filtrée par droit)                                                                                                                                                                                                                                                                        | [ADR 0043](../../../docs/adr/0043-recherche-globale-postgres-filtree-par-droit.md)               |
| Métriques d'usage                     | `get_usage_metrics`                                                                                                                                                                                                                                                                                          | [ADR 0053](../../../docs/adr/0053-metriques-d-usage-et-traces-opentelemetry.md)                  |
| Serving                               | `list_endpoints`, `get_endpoint`, `predict` · `create_endpoint`, `scale_endpoint`                                                                                                                                                                                                                            | [ADR 0063](../../../docs/adr/0063-serving-par-deployment-et-relais-graal-api.md)                 |
| Sessions et registre de modèles (L02) | `list_sessions` · `create_session`, `run_session_cell`, `register_model_version`, `set_model_version_stage` · _`delete_session`_                                                                                                                                                                             | [ADR 0042](../../../docs/adr/0042-notebooks-sessions-et-modeles-sur-mlflow.md) §6                |
| Facturation (L01)                     | six lectures (`list_invoices`, `get_invoice`, `list_transactions`, `get_transaction`, `list_payment_methods`, `get_payment_provider`)                                                                                                                                                                        | [ADR 0036](../../../docs/adr/0036-fournisseur-de-paiement-manuel-par-defaut-stripe-en-option.md) |
| Sécurité et identité (L09)            | `get_costs_by_project`, `export_audit_actions`, `list_identity_providers`, `get_mfa_policy`                                                                                                                                                                                                                  | registre des écarts (F8.8, F8.10, F8.12)                                                         |
| Orchestration (L06)                   | `get_backfill`, `get_workflow_run_steps`, `list_triggers`, `list_trigger_events` · `schedule_workflow`, `create_backfill`, `create_trigger` · _`cancel_backfill`_, _`delete_trigger`_                                                                                                                        | [ADR 0049](../../../docs/adr/0049-catalogue-mcp-orchestration.md)                                |
| IA et agents gouvernés (L08)          | les douze de [IA et agents gouvernés](#ia-et-agents-gouvernés-adr-0080), toutes des lectures                                                                                                                                                                                                                 | [ADR 0080](../../../docs/adr/0080-passerelle-llm-rag-et-agents-gouvernes.md) §7                  |
| Connecteurs et données (L07)          | `list_connections`, `inspect_connection`, `search_catalog`, `list_lineage_datasets`, `get_lineage`, `get_run_lineage`, `get_run_quality`, `get_preview` (+ `get_run_report`, lot L4) · `test_connection` (écriture depuis le 2026-11-26 : lance un run de test), `create_connection`, `preview_lowcode_step` | [ADR 0081](../../../docs/adr/0081-catalogue-mcp-113-outils.md) §2                                |
| Alertes d’un job (P2)                 | `set_job_notifications` (webhooks signés : secret rendu UNE fois)                                                                                                                                                                                                                                            | [ADR 0081](../../../docs/adr/0081-catalogue-mcp-113-outils.md), amendement du 2026-10-19         |
| Devices edge (E5)                     | `list_devices`, `get_device` (lectures ; `device_id` se passe à `run_job`)                                                                                                                                                                                                                                   | [ADR 0085](../../../docs/adr/0085-edge-evenementiel-mqtt.md)                                     |

Le compte de 127 est fixé par l'[ADR 0081](../../../docs/adr/0081-catalogue-mcp-113-outils.md) (**proposée**, amendée le 2026-10-19 : `set_job_notifications`), qui amende l'ADR 0033 ; `get_run_report` s'y ajoute (lot L4, 2026-10-21, [ADR 0083](../../../docs/adr/0083-exploiter-un-pipeline-client-dans-graal-run.md) §4), de même que `list_devices` et `get_device` (lot E5, [ADR 0085](../../../docs/adr/0085-edge-evenementiel-mqtt.md)), notés dans l'historique de l'ADR 0081. La liste
Le passage de 117 à **127** (2026-10-19, couche de gouvernance du catalogue, contrat 929e8437 : +5 lectures, +5 écritures) est décrit
à [Gouvernance du catalogue](#gouvernance-du-catalogue-2026-10-19) ; **son ADR reste à écrire** (elle amendera l'ADR 0081 : `docs/adr/` est hors du périmètre de ce chantier). La listeréelle, opération par opération, sort de `pnpm -C web/apps/mcp tools`.

Deux outils de la branche d'origine (`feat/mcp-outils`, 2026-09-28) ont été **remplacés** au report
sur `main` (2026-10-02), pour garder 50 outils qui répondent :

| Retiré        | Pourquoi                                                                                                                                                                                                                    | Remplacé par         |
| ------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------- |
| `search`      | ADR 0026 : `GET /search` répond 501, et son backend enrichit les résultats sans RBAC par objet                                                                                                                              | `list_audit_actions` |
| `get_metrics` | `getMetricsForRun`, `getMetricsForJob` et `getMetricsForProject` répondent **toujours 501** `feature_disabled: metrics` : `MetricRepositoryAdapter` n'a pas d'adaptateur (`DisabledAdapters`, VictoriaMetrics retiré au S0) | `get_experiment`     |

Et `create_workspace` n'accepte plus que `jupyter` et `vscode` : les seuls types dont l'image est
épinglée par la plateforme (`RuntimeImageResolver.MANAGED_WORKSPACES`) ; les six autres tirent une
image `docker.io` (dette C13 du backend).

Les 12 outils d'origine (les 13 de l'ADR 0012 moins `search`) gardent leur nom, leur ordre et leur
comportement (`get_job` et `get_run` gagnent un drapeau facultatif, `include_stats` et
`include_events` ; depuis le 2026-12-09 (issue 1048), `get_run` remonte aussi `failure`, la raison nommée d'un run
en échec lue dans `metadata.failure` — `DEADLINE_EXCEEDED` avec `max_duration_seconds` pour un run coupé à sa durée
maximale). Ce sont les seuls que la suite live éprouve contre le vrai backend
(`test/live-tools.ts`) ; les autres ne sont vérifiés que contre le faux (`test/tools-more.test.ts`,
`test/tools-ia.test.ts`, `test/agents.test.ts`), sauf ceux des suites live dédiées citées plus bas
(orchestration, IA, sécurité).

### Lecture (70, plus les 12 de l'IA et les 2 des devices ci-dessous)

| #   | Domaine                     | Outil                     | Opération(s) du contrat                                                                                                                                                                                                                                                                                                                     |
| --- | --------------------------- | ------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1   | Projets                     | `list_projects`           | `GET /projects` (`findProjects`)                                                                                                                                                                                                                                                                                                            |
| 2   | Jobs et runs                | `list_jobs`               | `GET /projects/{projectId}/jobs` (`findJobsByProjectId`) · `GET /jobs` (`findJobs`)                                                                                                                                                                                                                                                         |
| 3   | Jobs et runs                | `get_job`                 | `GET /jobs/{jobId}` (`findJobByJobId`) · `GET /jobs/{jobId}/stats` (`getStatsByJobId`)                                                                                                                                                                                                                                                      |
| 4   | Jobs et runs                | `get_run`                 | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `GET /jobs/{jobId}/runs` (`findRunsByJobId`) · `GET /jobs/{jobId}/runs/{runId}/events` (`findEventsByJobIdAndRunId`)                                                                                                                                                          |
| 5   | Jobs et runs                | `get_run_logs`            | `GET /jobs/{jobId}/runs/{runId}/logs` (`getLogs`)                                                                                                                                                                                                                                                                                           |
| 6   | Catalogue                   | `list_catalog`            | `GET /layers` (`findLayers`) · `GET /layers/{layer_name}/databases` (`findDatabases`) · `GET /layers/{layer_name}/databases/{database_name}/tables` (`findTables1`) · `GET /layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields` (`findFields`)                                                                        |
| 7   | Buckets et fichiers         | `list_bucket_files`       | `GET /buckets` (`findBuckets`) · `GET /buckets/{bucketId}/data` (`getDataFiles`)                                                                                                                                                                                                                                                            |
| 8   | Quotas, usages, coûts       | `get_costs`               | `GET /costs` (`getCosts`)                                                                                                                                                                                                                                                                                                                   |
| 9   | Projets                     | `get_project`             | `GET /projects/{projectId}` (`findProjectById`) · `GET /projects/{projectId}/stats` (`getStatsByProjectId`)                                                                                                                                                                                                                                 |
| 10  | Jobs et runs                | `list_runs`               | `GET /jobs/{jobId}/runs` (`findRunsByJobId`) · `GET /projects/{projectId}/runs` (`findLatestRunsByProjectId`) · `GET /runs` (`findLatestRuns`)                                                                                                                                                                                              |
| 11  | Jobs et runs                | `list_run_files`          | `GET /jobs/{jobId}/runs/{runId}/files` (`getRunFiles`)                                                                                                                                                                                                                                                                                      |
| 12  | Jobs et runs                | `read_run_file`           | `GET /jobs/{jobId}/runs/{runId}/files/{filename}` (`getFile`)                                                                                                                                                                                                                                                                               |
| 13  | Workflows                   | `list_workflows`          | `GET /projects/{projectId}/workflows` (`findWorkflowsByProjectId`) · `GET /workflows` (`findWorkflows`)                                                                                                                                                                                                                                     |
| 14  | Workflows                   | `get_workflow`            | `GET /workflows/{workflowId}` (`findWorkflowById`) · `GET /workflows/{workflowId}/stats` (`getStatsByWorkflowId`)                                                                                                                                                                                                                           |
| 15  | Workflows                   | `get_workflow_run`        | `GET /workflows/{workflowId}/runs/{runId}` (`findRunByWorkflowIdAndRunId`) · `GET /workflows/{workflowId}/runs/{runId}/events` (`findEventsByWorkflowIdAndRunId`) · `GET /workflows/{workflowId}/runs` (`findRunsByWorkflowId`)                                                                                                             |
| 16  | Buckets et fichiers         | `read_bucket_file`        | `GET /buckets/{bucketId}/data?download` (`downloadFile`)                                                                                                                                                                                                                                                                                    |
| 17  | Catalogue                   | `get_table`               | `GET /layers/{layer_name}/databases/{database_name}/tables/{table_name}` (`findTableById`) · `GET …/fields` (`findFields`) — enrichi le 2026-10-19, voir [Gouvernance du catalogue](#gouvernance-du-catalogue-2026-10-19)                                                                                                                   |
| 18  | Entrepôts de données        | `list_datawarehouses`     | `GET /datawarehouses` (`findDataWarehouses`)                                                                                                                                                                                                                                                                                                |
| 19  | Entrepôts de données        | `get_datawarehouse`       | `GET /datawarehouses/{datawarehouseId}` (`findDataWarehouseById`) · `GET /datawarehouses/{datawarehouseId}/tables` (`findTables`)                                                                                                                                                                                                           |
| 20  | Low-code                    | `verify_lowcode`          | `POST /code?verify` (`verifyCode`)                                                                                                                                                                                                                                                                                                          |
| 21  | Low-code                    | `generate_lowcode_code`   | `POST /code?download` (`downloadCode`)                                                                                                                                                                                                                                                                                                      |
| 22  | Espaces de travail          | `list_workspaces`         | `GET /workspaces` (`findWorkspaces`)                                                                                                                                                                                                                                                                                                        |
| 23  | Espaces de travail          | `get_workspace`           | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `GET /workspaces/{workspaceId}/logs` (`getLogsForWorkspace`)                                                                                                                                                                                                                        |
| 24  | ML                          | `list_experiments`        | `GET /projects/{projectId}/experiments` (`findExperiments`)                                                                                                                                                                                                                                                                                 |
| 25  | ML                          | `get_experiment`          | `GET /projects/{projectId}/experiments/{experimentId}` (`findExperimentById`) · `GET /projects/{projectId}/experiments/{experimentId}/metrics` (`getExperimentById`)                                                                                                                                                                        |
| 26  | ML                          | `list_experiment_runs`    | `GET /projects/{projectId}/experiments/{experimentId}/runs` (`findRunsForExperiment`)                                                                                                                                                                                                                                                       |
| 27  | ML                          | `get_experiment_run`      | `GET /projects/{projectId}/experiments/{experimentId}/runs/{runId}` (`findExperimentRunById`) · `GET /projects/{projectId}/experiments/{experimentId}/runs/{runId}/metrics` (`getExperimentRunMetrics`) · `GET /projects/{projectId}/experiments/{experimentId}/runs/{runId}/params` (`getExperimentRunParams`)                             |
| 28  | ML                          | `list_models`             | `GET /models` (`findModels`) · `GET /models/{modelId}/versions` (`findVersionsForModel`)                                                                                                                                                                                                                                                    |
| 29  | Bibliothèques et secrets    | `list_libraries`          | `GET /libraries` (`findLibraries`)                                                                                                                                                                                                                                                                                                          |
| 30  | Bibliothèques et secrets    | `list_secrets`            | `GET /secrets` (`findSecrets`)                                                                                                                                                                                                                                                                                                              |
| 31  | Infrastructures et runtimes | `list_infrastructures`    | `GET /infrastructures` (`findInfrastructures`)                                                                                                                                                                                                                                                                                              |
| 32  | Infrastructures et runtimes | `list_runtimes`           | `GET /runtimes` (`findRuntimes`) · `GET /runtimes/{runtimeId}/versions` (`findVersionsForRuntime`)                                                                                                                                                                                                                                          |
| 33  | Infrastructures et runtimes | `list_instance_types`     | `GET /instance-types` (`findInstanceTypes`)                                                                                                                                                                                                                                                                                                 |
| 34  | Quotas, usages, coûts       | `list_quotas`             | `GET /quotas` (`findQuotas`)                                                                                                                                                                                                                                                                                                                |
| 35  | Quotas, usages, coûts       | `list_usages`             | `GET /usages` (`findUsages`)                                                                                                                                                                                                                                                                                                                |
| 36  | Quotas, usages, coûts       | `get_costs_by_project`    | `GET /costs/projects` (`getCostsByProject`, `/tenant/admin`)                                                                                                                                                                                                                                                                                |
| 37  | Activité                    | `list_activity`           | `GET /auditlogs` (`getAuditLogs`) · `GET /notifications` (`findNotifications`) · `GET /activities` (`get_activities_from_timeline`, `kind: project`, curseur `X-Cursor`)                                                                                                                                                                    |
| 38  | Activité                    | `list_audit_actions`      | `GET /audit/actions` (`findAuditActions`)                                                                                                                                                                                                                                                                                                   |
| 39  | Activité                    | `export_audit_actions`    | `GET /audit/actions/export?format=json` (`exportAuditActions`, réponse `application/json`)                                                                                                                                                                                                                                                  |
| 40  | Identité                    | `list_identity_providers` | `GET /identity-providers` (`findIdentityProviders`, sans `client_secret`)                                                                                                                                                                                                                                                                   |
| 41  | Identité                    | `get_mfa_policy`          | `GET /mfa-policy` (`getMfaPolicy`, `/tenant/admin`, relue dans le realm Keycloak)                                                                                                                                                                                                                                                           |
| 42  | Low-code                    | `list_templates`          | `GET /templates` (`findTemplates`) · `GET /templates/{name}/versions` (`findTemplateVersions`) · `GET /templates/{name}/versions/{version}` (`findTemplateMetadata`)                                                                                                                                                                        |
| 43  | Low-code                    | `render_template`         | `POST /renders/{name}/versions/{version}` (`GenerateTemplate`, sans état) · `GET /templates/{name}/versions` (version omise)                                                                                                                                                                                                                |
| 44  | Low-code                    | `verify_dag`              | `POST /tasks/actions` (`applyTask`, `type: verify`, sans état)                                                                                                                                                                                                                                                                              |
| 45  | Entrepôts de données        | `query_sql`               | `POST /datawarehouses/{datawarehouseId}/queries` (`queryDataWarehouse`, sans état) · `GET /datawarehouses` (`findDataWarehouses`, entrepôt omis : celui de type trino)                                                                                                                                                                      |
| 46  | Recherche                   | `search`                  | `GET /search` (`search`)                                                                                                                                                                                                                                                                                                                    |
| 47  | Quotas, usages, coûts       | `get_usage_metrics`       | `GET /jobs/{jobId}/runs/{runId}/metrics` (`getMetricsForRun`) · `GET /jobs/{jobId}/metrics` (`getMetricsForJob`) · `GET /projects/{projectId}/metrics` (`getMetricsForProject`) · `GET /workspaces/{workspaceId}/metrics` (`getMetricsForWorkspace`) · `GET /projects/{projectId}/endpoints/{endpointId}/metrics` (`getMetricsForEndpoint`) |
| 48  | Serving                     | `list_endpoints`          | `GET /projects/{projectId}/endpoints` (`findEndpointsByProjectId`)                                                                                                                                                                                                                                                                          |
| 49  | Serving                     | `get_endpoint`            | `GET /projects/{projectId}/endpoints/{endpointId}` (`findEndpointByIdAndProjectId`) · `GET /projects/{projectId}/endpoints/{endpointId}/proxy/metadata` (`callProxyMetadata`)                                                                                                                                                               |
| 50  | Serving                     | `predict`                 | `POST /projects/{projectId}/endpoints/{endpointId}/proxy/infer` (`callProxyInfer`)                                                                                                                                                                                                                                                          |
| 51  | Sessions interactives       | `list_sessions`           | `GET /sessions` (`GetSessions`) · `GET /sessions/{session_id}` (`CreateNotebook`, la session entière en `session+json`)                                                                                                                                                                                                                     |
| 52  | Facturation                 | `list_invoices`           | `GET /invoices` (`findInvoices`, filtre `status`, paginé)                                                                                                                                                                                                                                                                                   |
| 53  | Facturation                 | `get_invoice`             | `GET /invoices/{invoiceId}` (`findInvoiceById`) · `GET /invoices/{invoiceId}?download` (`downloadInvoiceById`, `include_pdf` : le PDF en base64, borné)                                                                                                                                                                                     |
| 54  | Facturation                 | `list_transactions`       | `GET /transactions` (`findTransactions`, filtre `status`, paginé)                                                                                                                                                                                                                                                                           |
| 55  | Facturation                 | `get_transaction`         | `GET /transactions/{transactionId}` (`findTransactionById`)                                                                                                                                                                                                                                                                                 |
| 56  | Facturation                 | `list_payment_methods`    | `GET /paymentmethods` (`findPaymentMethods`, IBAN masqué même si le serveur le rendait en clair)                                                                                                                                                                                                                                            |
| 57  | Facturation                 | `get_payment_provider`    | `GET /stripe/public-key` (`stripePublicKey` : `manual` par défaut, coordonnées de virement ; la clé publiable Stripe n'est pas rendue)                                                                                                                                                                                                      |
| 58  | Orchestration               | `get_backfill`            | `GET /jobs/{jobId}/backfills/{backfillId}` (`findJobBackfill`) · `GET /workflows/{workflowId}/backfills/{backfillId}` (`findWorkflowBackfill`) · sans identifiant : `GET /jobs/{jobId}/backfills` (`findJobBackfills`) · `GET /workflows/{workflowId}/backfills` (`findWorkflowBackfills`)                                                  |
| 59  | Orchestration               | `get_workflow_run_steps`  | `GET /workflows/{workflowId}/runs/{runId}/steps` (`findWorkflowRunSteps`) — chaque tentative, et la dernière par tâche                                                                                                                                                                                                                      |
| 60  | Orchestration               | `list_triggers`           | `GET /projects/{projectId}/triggers` (`findProjectTriggers`) — URL des webhooks, jamais leur secret                                                                                                                                                                                                                                         |
| 61  | Orchestration               | `list_trigger_events`     | `GET /triggers/{triggerId}` (`findTriggerById`, garde de projet) · `GET /triggers/{triggerId}/events` (`findTriggerEvents`)                                                                                                                                                                                                                 |
| 62  | Connexions de données       | `list_connections`        | `GET /projects/{projectId}/connections` (`findConnections`) · `GET /projects/{projectId}/connections/{connectionId}` (`findConnectionById`, `connection_id` fourni)                                                                                                                                                                         |
| 63  | Connexions de données       | `test_connection`         | `POST /projects/{projectId}/connections/{connectionId}/test` (`testConnection` ; **écriture** depuis le 2026-11-26 : une connexion kerbérisée ou `http` en run se teste par un run éphémère, quota compris)                                                                                                                                 |
| 64  | Connexions de données       | `inspect_connection`      | `POST /projects/{projectId}/connections/{connectionId}/inspect` (`inspectConnection`, sans écriture)                                                                                                                                                                                                                                        |
| 65  | Catalogue                   | `search_catalog`          | `GET /tables` (`searchCatalogTables`) · `GET /tables/facets` (`findCatalogTableFacets`, `facets: true`) — facettes le 2026-10-19                                                                                                                                                                                                            |
| 66  | Lignage et qualité          | `list_lineage_datasets`   | `GET /lineage/datasets` (`findLineageDatasets`)                                                                                                                                                                                                                                                                                             |
| 67  | Lignage et qualité          | `get_lineage`             | `GET /lineage/graph` (`findLineageGraph`)                                                                                                                                                                                                                                                                                                   |
| 68  | Lignage et qualité          | `get_run_lineage`         | `GET /jobs/{jobId}/runs/{runId}/lineage` (`findRunLineage`)                                                                                                                                                                                                                                                                                 |
| 69  | Lignage et qualité          | `get_run_quality`         | `GET /jobs/{jobId}/runs/{runId}/quality` (`findRunQuality`)                                                                                                                                                                                                                                                                                 |
| 114 | Jobs et runs                | `get_run_report`          | `GET /jobs/{jobId}/runs/{runId}/report` (`getRunReport`) — le rapport DÉCLARÉ par le run, tout outil ; étapes à issue normalisée, échecs d'abord                                                                                                                                                                                            |
| 70  | Low-code                    | `get_preview`             | `GET /jobs/{jobId}/previews/{previewId}` (`findLowCodePreview`)                                                                                                                                                                                                                                                                             |

### Devices edge (ADR 0085, lot E5)

Deux lectures, adossées au contrat du 2026-10-19 (`online`, `last_seen`, `agent_version` en lecture seule ;
`target.mode` vaut `agent` ou `kubeconfig`). Projection stricte : ni `private_key`, ni `kubeconfig` ni
`context` de la cible, ni `properties`, ni `metadata` ; le filet masque en plus `device_certificate`,
`private_key`, `install_command` et tout `code` d'enrôlement (`XXXX-XXXX`). `GET /devices` n'offre que `page`
et `size` : pas de filtre « en ligne » ni par étiquette (les étiquettes sortent, le tri reste à l'agent).
Enrôler, basculer `trusted` et supprimer restent des gestes humains (ADR 0027 M12) : aucun outil
n'appelle `createDevice`, `createEnrollment`, `enrollEdgeDevice`, `updateDevice` ni `deleteDeviceById` (test).

| #   | Domaine | Outil          | Opération(s) du contrat                                                     |
| --- | ------- | -------------- | --------------------------------------------------------------------------- |
| DV1 | Devices | `list_devices` | `GET /devices` (`findDevices`, `page`, `size`)                              |
| DV2 | Devices | `get_device`   | `GET /devices/{deviceId}` (`findDeviceByDeviceId`) ; 404 `DEVICE_NOT_FOUND` |

`run_job` prend un `device_id` à la place de `infrastructure_id` (les deux ensemble : refus avant le
réseau, car le backend prend l'infrastructure d'abord et ignorerait le device). Un device `agent`
n'exécute que `python`, `docker`, `bash` et `notebook` (sinon 400 `DEVICE_JOB_TYPE_UNSUPPORTED`).
**Non éprouvé contre le vrai backend** : la preuve sur dev est le lot E6.

### IA et agents gouvernés (ADR 0080)

Douze **lectures** de plus (2026-10-10), adossées au contexte `ai` de graal-api. Les `POST` ne créent
rien (une complétion, une recherche, un DAG ou une description **proposés**) ; ils consomment le
budget de jetons du projet et sont journalisés par graal-api (usage LLM, journal d'audit, fil des
agents). `describe_table` envoie toujours `apply: false` : écrire reste `set_table_description`.

| #    | Domaine     | Outil                 | Opération(s) du contrat                                                                                 |
| ---- | ----------- | --------------------- | ------------------------------------------------------------------------------------------------------- |
| IA1  | Passerelle  | `llm_chat`            | `POST /llm/v1/chat/completions` (`createChatCompletion`, en-tête `X-Graal-Project`) ; rend `pii_masked` |
| IA2  | Passerelle  | `list_llm_models`     | `GET /llm/v1/models` (`listLlmModels`)                                                                  |
| IA3  | RAG         | `list_rag_indexes`    | `GET /rag/indexes` (`findRagIndexes`)                                                                   |
| IA4  | RAG         | `search_documents`    | `POST /rag/indexes/{indexId}/query` (`queryRagIndex`)                                                   |
| IA5  | RAG         | `ask_documents`       | `POST /rag/indexes/{indexId}/chat` (`askRagIndex`) ; rend `cited` et `sourced`                          |
| IA6  | Assistants  | `generate_pipeline`   | `POST /graphs/generate` (`generateGraph`) ; `status` valid / invalid / unverified                       |
| IA7  | Assistants  | `describe_table`      | `POST /assist/tables/describe` (`describeTable`, `apply: false` toujours)                               |
| IA8  | Dérive      | `get_drift`           | `GET /endpoints/{endpointId}/drift` (`getEndpointDrift`) ; rend `drifting`                              |
| IA9  | Gouvernance | `list_agents`         | `GET /agents` (`findAgents`)                                                                            |
| IA10 | Gouvernance | `list_agent_activity` | `GET /agent-activity` (`findAgentActivity`)                                                             |
| IA11 | Gouvernance | `get_approval_status` | `GET /approvals/{approvalId}` (`findAgentApprovalById`) — jamais le corps scellé de l'action            |
| IA12 | Agents      | `run_agent`           | `POST /llm/v1/chat/completions` à chaque étape, puis les opérations des outils de la liste blanche      |

Aucun outil n'expose la décision sur une validation, l'administration des politiques, la
révocation, les clés de projet ni les budgets : ce sont des gestes humains (test).

#### Gouvernance : `pending_approval` et rejeu

graal-api applique la politique de chaque agent (`AgentPolicyWebFilter`) ; le serveur MCP rend
lisible ce qu'elle décide (`src/tools/governance.ts`, appliqué à **tous** les outils) :

- une requête soumise à validation reçoit **202** `approval_required` et n'est pas exécutée : l'outil
  rend un résultat (pas une erreur) `{status: "pending_approval", approval_id, approval_url,
replay_header, operation, next_steps}`, sans notification ;
- **toute écriture accepte `approval_id`** : rappelée avec les MÊMES arguments, elle rejoue la même
  requête (même corps) avec `X-Graal-Approval: <id>`, posé sur la **seule** requête d'écriture (ni
  les lectures préalables, ni la notification — l'empreinte doit être identique et la validation ne
  sert qu'une fois) ;
- les refus sont des `kind` nommés : `agent_revoked` (403 `AGENT_REVOKED`), `agent_not_allowed`
  (`AGENT_OPERATION_NOT_ALLOWED`, `AGENT_PROJECT_NOT_ALLOWED`), `agent_outside_hours`,
  `agent_rate_limited` (429, `Retry-After` 60 s : pas de rejeu automatique), les garde-fous de CALCUL de la
  politique, jugés au lancement d'un run — `agent_compute_not_allowed` (403 `AGENT_JOB_TYPE_NOT_ALLOWED`,
  `AGENT_INSTANCE_TYPE_NOT_ALLOWED`, `AGENT_RUN_DURATION_UNENFORCEABLE`), `agent_cost_limit` (403
  `AGENT_RUN_COST_EXCEEDED`, `AGENT_RUN_COST_UNBOUNDED`, `AGENT_RUN_COST_UNKNOWN`), `agent_capacity_limit` (429
  `AGENT_CONCURRENT_RUNS_EXCEEDED`, `AGENT_DAILY_COST_EXCEEDED`, avec `Retry-After`) —, `approval_pending`
  (409), `approval_rejected`, `approval_invalid` (`APPROVAL_MISMATCH`, `APPROVAL_ALREADY_USED`,
  `APPROVAL_EXPIRED`, `APPROVAL_NOT_FOUND`), et `llm_quota_exceeded` (429 de la passerelle, format
  OpenAI lu). `src/api/errors.ts` porte désormais **26** valeurs de `kind`.

Le mutator de `@graal/api` ne lit pas le corps d'un 202 (`readBody`) : `GraalApiClient` le relit
lui-même, et ne lève `ApprovalRequiredError` que si `code == "approval_required"` (un 202 métier,
comme démarrer un espace, reste un succès).

#### Agents intégrés (`src/agents/`)

Une boucle d'agent à outils (format OpenAI `tools` / `tool_calls`) sur la passerelle graal, qui
exécute les outils MCP **en processus** : mêmes handlers (`invokeTool`, mêmes erreurs nommées, même
filet `redactSecrets`), même client REST, donc même identité et même politique que la session.

| Agent           | Liste blanche (lectures seulement)                                                   | Rend                                                                                                                                  |
| --------------- | ------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------- |
| `exploitation`  | `get_run`, `get_run_logs`, `list_runs`, `get_job`, `list_run_files`, `read_run_file` | `probable_cause`, `evidence` (lignes de logs citées), `proposed_action`, `run_id`, `job_id`                                           |
| `data-engineer` | `list_catalog`, `get_table`, `generate_pipeline`, `verify_dag`, `list_templates`     | `explanation`, `tables_used`, et le DAG **vu par le moteur** (dernier `generate_pipeline` ou `verify_dag` valide), jamais un job créé |

Garde-fous : outil hors liste → `tool_not_allowed` rendu au modèle, rien d'exécuté ; `project_id`
retiré des fonctions proposées et posé par le runtime (un autre projet → `out_of_scope`) ; arguments
validés par le schéma zod de l'outil ; `max_steps` (défaut 8, plafond 12) et budget de jetons cumulé
(40 000) ; un `pending_approval` **arrête** la boucle et remonte tel quel. Statuts : `completed`,
`max_steps`, `token_limit`, `pending_approval`, `llm_error`.

```bash
pnpm -C web/apps/mcp build
# mêmes variables qu'une session stdio (GRAAL_API_URL, GRAAL_MCP_TENANT, GRAAL_MCP_CLIENT_ID…)
pnpm -C web/apps/mcp agent exploitation --project prj_conso --input "Pourquoi le run X a échoué ?"
pnpm -C web/apps/mcp agent data-engineer --project prj_conso --input "La conso du Grand Est en parquet" --max-steps 6
# sortie JSON sur stdout ; codes : 0 conclu · 1 erreur · 2 arguments · 3 validation attendue · 4 plafond
```

**Essai réel sur un petit modèle (2026-10-10).** Faux graal-api pour les outils
(`serve-fake-api.ts`, port 7391), **vrai** modèle pour la boucle : Ollama derrière un proxy socat
(`GRAAL_AGENT_LLM_URL=http://127.0.0.1:11435/v1`), `qwen2.5:0.5b` (Apache-2.0, Q4_K_M, 494 M
paramètres), température 0, commande `pnpm agent …` ci-dessus. Relevé honnête :

| Agent           | Ce que le modèle a fait                                                                                                                                                                                                                                                                                   | Statut                          |
| --------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------- |
| `exploitation`  | Étape 1 : a appelé `get_run_logs` avec des arguments **valides** (`job_id`, `run_id` tirés de la demande). Étape 2 : a conclu en prose (« Le run … a un problème. Vérifiez les logs avec `get_run_logs`. »), **sans** le JSON demandé, sans citer de ligne : `result: null`. 2 955 jetons, 28 s.          | `completed`, diagnostic inutile |
| `data-engineer` | Étape 1 : a appelé `generate_pipeline` avec une description reformulée en anglais et `language: pandas`. Étape 2 : a résumé le rapport en Markdown, pas en JSON. Le runtime rend quand même le DAG validé par le (faux) moteur (`dag_status: valid`, `dag_source: generate_pipeline`). 2 778 jetons, 3 s. | `completed`                     |

Ce que ça dit : la mécanique (fonctions dérivées de zod, `tool_calls` d'Ollama, exécution en
processus, rendu au modèle, arrêt) marche avec un vrai modèle ; un modèle de 0,5 B sait choisir
**un** outil et ses arguments, pas enchaîner un diagnostic ni respecter un format de sortie. C'est
pourquoi le DAG rendu par `data-engineer` est celui du moteur et non celui du modèle. Un modèle plus
grand sur la passerelle (vLLM, GPU) reste à essayer. `GRAAL_AGENT_LLM_URL` est un **banc d'essai** :
refusée hors boucle locale, elle contourne budget, masquage et journal de la passerelle.

### Écriture (25)

| #   | Domaine               | Outil                     | Opération(s) du contrat                                                                                                                                                                                                                                           |
| --- | --------------------- | ------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 83  | Jobs et runs          | `upload_code`             | `POST /libraries` (`uploadLibrary`)                                                                                                                                                                                                                               |
| 84  | Jobs et runs          | `create_job`              | `POST /projects/{projectId}/jobs` (`createJobForProject`) · `GET /instance-types` (`findInstanceTypes`) · `GET /identities` (`findIdentities`)                                                                                                                    |
| 85  | Jobs et runs          | `run_job`                 | `POST /jobs/{jobId}/runs` (`createRunForJob`, `device_id` ou `infrastructure_id`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                                                |
| 86  | Jobs et runs          | `schedule_job`            | `GET /jobs/{jobId}` (`findJobByJobId`) · `PATCH /jobs/{jobId}` (`updateJob`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                                                     |
| 87  | Jobs et runs          | `rerun_run`               | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `POST /jobs/{jobId}/runs` (`createRunForJob`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                      |
| 88  | Workflows             | `run_workflow`            | `GET /workflows/{workflowId}` (`findWorkflowById`) · `POST /workflows/{workflowId}/runs` (`createRunForWorkflow`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                |
| 89  | Buckets et fichiers   | `upload_bucket_file`      | `POST /buckets/{bucketId}/data` (`uploadFile`)                                                                                                                                                                                                                    |
| 90  | Catalogue             | `set_table_description`   | `GET /layers/{layer_name}/databases/{database_name}/tables/{table_name}` (`findTableById`) · `PATCH /layers/{layer_name}/databases/{database_name}/tables/{table_name}` (`updateTable`)                                                                           |
| 91  | Espaces de travail    | `create_workspace`        | `POST /workspaces` (`createWorkspace`) · `GET /instance-types` (`findInstanceTypes`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                                             |
| 92  | Espaces de travail    | `start_workspace`         | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `POST /workspaces/{workspaceId}/start` (`startWorkspace`)                                                                                                                                                 |
| 93  | Espaces de travail    | `stop_workspace`          | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `POST /workspaces/{workspaceId}/stop` (`stopWorkspace`) — fichiers gardés, non destructif                                                                                                                 |
| 94  | Activité              | `comment_activity`        | `POST /activities/{activity_id}/comments` (`create_comment_for_activity`)                                                                                                                                                                                         |
| 95  | Activité              | `follow_resource`         | `POST /<type>s/{<type>_id}/followers` (`create_<type>_follower`, 9 types : project, job, workflow, experiment, endpoint, catalog, database, table, user)                                                                                                          |
| 96  | Serving               | `create_endpoint`         | `POST /projects/{projectId}/endpoints` (`createEndpointForProject`) · `GET /instance-types` (`findInstanceTypes`) · `GET /infrastructures` (`findInfrastructures`) · `GET /projects/{projectId}` (`findProjectById`) · `POST /notifications` (`sendNotification`) |
| 97  | Serving               | `scale_endpoint`          | `PATCH /projects/{projectId}/endpoints/{endpointId}` (`updateEndpointByIdAndProjectId`) · `GET /projects/{projectId}` (`findProjectById`) · `POST /notifications` (`sendNotification`)                                                                            |
| 98  | Sessions interactives | `create_session`          | `POST /sessions` (`CreateSession`) · `GET /instance-types` · `GET /infrastructures` (défauts)                                                                                                                                                                     |
| 99  | Sessions interactives | `run_session_cell`        | `GET /sessions/{session_id}` (garde de projet) · `POST /sessions/{session_id}` (`RunSession`, `sessioncell+json` → `sessionresult+json`)                                                                                                                          |
| 100 | ML                    | `register_model_version`  | `GET /models/{modelId}` (`findModelById`) · `POST /models` (`createModel`, modèle absent) · `POST /models/{modelId}/versions` (`createModelVersion`)                                                                                                              |
| 101 | ML                    | `set_model_version_stage` | `PATCH /models/{modelId}/versions/{versionId}` (`updateModelVersion`, JSON Patch `/stage`, `/aliases`)                                                                                                                                                            |
| 102 | Workflows             | `schedule_workflow`       | `GET /workflows/{workflowId}` (`findWorkflowById`) · `PATCH /workflows/{workflowId}` (`updateWorkflow`) · `GET /infrastructures` (`findInfrastructures`)                                                                                                          |
| 103 | Orchestration         | `create_backfill`         | `GET /jobs/{jobId}` ou `GET /workflows/{workflowId}` (garde, cron) · `POST /jobs/{jobId}/backfills` (`createJobBackfill`) · `POST /workflows/{workflowId}/backfills` (`createWorkflowBackfill`)                                                                   |
| 104 | Orchestration         | `create_trigger`          | `POST /projects/{projectId}/triggers` (`createTrigger`) — webhook : secret rendu UNE fois (règle 2)                                                                                                                                                               |
| 105 | Connexions de données | `create_connection`       | `POST /projects/{projectId}/connections` (`createConnection`) — `secret_id` seulement, jamais une valeur                                                                                                                                                          |
| 106 | Low-code              | `preview_lowcode_step`    | `GET /jobs/{jobId}` (`findJobByJobId`) · `POST /jobs/{jobId}/previews` (`createLowCodePreview`, 202 : un run éphémère)                                                                                                                                            |
| 107 | Alertes               | `set_job_notifications`   | `GET /jobs/{jobId}` (`findJobByJobId`, garde, webhooks en place) · `PATCH /jobs/{jobId}` (`updateJob`, `add /notifications`) — secret d’un webhook nouveau rendu UNE fois (règle 2)                                                                               |

### Destructifs — enregistrés seulement avec `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` (7)

| #   | Domaine               | Outil                 | Opération(s) du contrat                                                                                                                                                                                                              |
| --- | --------------------- | --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 108 | Jobs et runs          | `cancel_run`          | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `PATCH /jobs/{jobId}/runs/{runId}` (`updateRun`)                                                                                                                       |
| 109 | Workflows             | `cancel_workflow_run` | `GET /workflows/{workflowId}/runs/{runId}` (`findRunByWorkflowIdAndRunId`) · `PATCH /workflows/{workflowId}/runs/{runId}` (`updateRunByWorkflowIdAndRunId`)                                                                          |
| 110 | Espaces de travail    | `delete_workspace`    | `GET /workspaces/{workspaceId}` (`findWorkspaceById`) · `DELETE /workspaces/{workspaceId}` (`deleteWorkspaceById`)                                                                                                                   |
| 111 | Buckets et fichiers   | `delete_bucket_file`  | `DELETE /buckets/{bucketId}/data` (`deleteFiles`)                                                                                                                                                                                    |
| 112 | Sessions interactives | `delete_session`      | `GET /sessions/{session_id}` · `DELETE /sessions/{session_id}` (`DeleteSession`)                                                                                                                                                     |
| 113 | Orchestration         | `cancel_backfill`     | `GET` de la cible (garde) · `GET …/backfills/{backfillId}` avant et APRÈS · `DELETE /jobs/{jobId}/backfills/{backfillId}` (`cancelJobBackfill`) · `DELETE /workflows/{workflowId}/backfills/{backfillId}` (`cancelWorkflowBackfill`) |
| 114 | Orchestration         | `delete_trigger`      | `GET /triggers/{triggerId}` (`findTriggerById`) · `DELETE /triggers/{triggerId}` (`deleteTriggerById`, 202 sans corps)                                                                                                               |

Chaque écriture appelle aussi `GET /projects/{projectId}` (le propriétaire, destinataire) puis
`POST /notifications` (`sendNotification`). `test/contract.test.ts` vérifie chacun de ces couples
contre `merged.yaml`, **et** qu'aucun ne figure dans la liste des opérations sans routeur (celles qui
répondent 501 par le repli du contrat, `test/fixtures/operations-sans-routeur.txt`).

### Gouvernance du catalogue (2026-10-19)

Dix outils de plus (5 lectures, 5 écritures, aucun destructif) adossés au contrat 929e8437, dans
`src/tools/catalog.ts`. Le but : qu'un agent aille de la découverte à la requête **sans deviner** —
`search_catalog` → `get_table` (colonnes, `qualified_name`) → `preview_table` → `query_sql` avec ce
`qualified_name` (la description de `query_sql` le dit). Les numéros suivent ceux des tableaux
ci-dessus (1-113).

| #   | Domaine   | Outil                       | Opération(s) du contrat                                                                                                                                   |
| --- | --------- | --------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 114 | Catalogue | `preview_table`             | `GET …/tables/{table_name}/preview` (`previewTable`, `limit` 1-100, via Trino sous les droits de l'appelant ; 400 `TABLE_WITHOUT_ENGINE`)                 |
| 115 | Catalogue | `get_table_statistics`      | `GET …/tables/{table_name}/statistics` (`findTableStatistics`, métadonnées Iceberg, sans scan)                                                            |
| 116 | Catalogue | `get_table_history`         | `GET …/tables/{table_name}/snapshots` (`findTableSnapshots`, `limit` 1-500)                                                                               |
| 117 | Catalogue | `list_glossary_terms`       | `GET /glossary/terms` (`findGlossaryTerms`)                                                                                                               |
| 118 | Catalogue | `get_glossary_term`         | `GET /glossary/terms/{term_id}` (`findGlossaryTermById`) · `GET …/assets` (`findGlossaryTermAssets`) · par nom ou synonyme : `GET /glossary/terms?search` |
| 119 | Catalogue | `set_table_owner`           | `GET` puis `PATCH …/tables/{table_name}` (`findTableById`, `updateTable`, JSON Patch `/owner`)                                                            |
| 120 | Catalogue | `set_table_tags`            | idem, JSON Patch `/tags` (`add` / `remove` sur l'existant, ou la liste entière)                                                                           |
| 121 | Catalogue | `set_column_classification` | `GET` puis `PATCH …/fields/{field_name}` (`findFieldById`, `updateField`, JSON Patch `/classification` ; `none` → `remove`)                               |
| 122 | Catalogue | `certify_table`             | `GET` puis `PATCH …/tables/{table_name}` (JSON Patch `/certification` : `status`, `note` ; `by` et `at` posés par le serveur)                             |
| 123 | Catalogue | `synchronize_catalog`       | `POST /layers/{layer_name}/synchronization` (`synchronizeLayer`, couche `iceberg` par défaut ; 400 `LAYER_NOT_SYNCHRONIZED` pour une autre)               |

Modifiés le même jour : `get_table` rend aussi les colonnes (type, type Trino, nullable, description,
classification, tags), `qualified_name`, `engine`, propriétaire, stewards, tags, certification, glossaire,
statut qualité (`metadata.quality_status`), statut (`dropped`) et `query` (requêtable ou pourquoi pas) ;
`search_catalog` prend les facettes du contrat (couche, format, tag, propriétaire, certification,
qualité, classification, colonne, `include_dropped`) et rend leurs compteurs sur demande.

**Désigner un niveau** : graal-api ne résout une couche, une base, une table ou une colonne que par son
`id` ou son `technical_name` (le nom affiché « Raw » répond 404). `list_catalog`, `get_table`, les
outils ci-dessus et `set_table_description` acceptent désormais aussi le **nom affiché** : sur un 404,
ils relisent les listes du niveau (`findLayers`, `findDatabases`, `findTables1`, `findFields`), prennent
le nom s'il est unique (sans casse) et rejouent UNE fois ; le résultat le dit (`resolved_from`). Le cas
courant (clé exacte) ne coûte aucun appel de plus. Un niveau introuvable rend un 404 dont le `hint`
nomme ce qui existe.

Les cinq écritures suivent `set_table_description` : lecture avant patch, refus « rien à changer »
sans écriture (`out_of_scope`), notification « Agent » (destinataires : `GRAAL_MCP_NOTIFY_TO`, aucune
écriture du catalogue ne touche un projet), et la politique de l'agent appliquée par graal-api (202 →
`pending_approval`, rejeu par `approval_id`, en-tête sur le seul `PATCH`/`POST`). Un emplacement de table
à identifiants (`s3://clé:secret@…`, secret contenant `/` compris) est masqué par `scrubUriCredentials`, comme
les paramètres d'une URL présignée (`X-Amz-Signature`, `sig`, `token`…) ; une propriété de table au nom
secret à la manière d'Iceberg (`s3.secret-access-key`, `adls.sas-token.*`) est masquée par `scrubCatalog`,
que le filet `redactSecrets` (noms en `_`) ne verrait pas. Une écriture résout ses clés AVANT d'écrire :
un rejeu validé (`approval_id`) ne se dépense jamais sur un 404.

**Pas vérifié contre le vrai backend** : au 2026-10-19 seul le contrat existe, les routes ne sont pas
servies par un graal-api déployé. Faux : `src/testing/fake-catalog.ts` ; tests :
`test/tools-catalog.test.ts`. La chaîne live est **préparée, jamais lancée** :
`GRAAL_MCP_LIVE_TABLE=<technical_name> pnpm -C web/apps/mcp test:live:catalogue` (`test/live-catalog.test.ts`).

### Écriture des workflows (ADR 0102, 2026-11-03)

Quatre outils de plus (1 lecture, 3 écritures, aucun destructif) le 2026-11-03, un cinquième (lecture) le 2026-11-04, dans `src/tools/workflows.ts` : un agent
écrit, valide et pilote un workflow complet. Le schéma d'entrée décrit les **14 types d'étape** du
discriminant `Task` du contrat (`start`, `end`, `job`, `script`, `workflow`, `time`, `condition`, `error`,
`http`, `agent`, `inference`, `catalog`, `wait`, `approval` — `test/tools-workflows.test.ts` compare la liste
au contrat), en objets stricts : un champ inconnu est refusé, pas retiré. Les gabarits `{{ … }}` et leurs
références (`steps.<n>.outputs|status|error`, `params`, `item`, `item_index`, `run.*`, `workflow.*`,
`attempt`) sont expliqués dans la description de `create_workflow`.

| #   | Outil                    | Classe                     | Opération(s) du contrat                                                                                                                                                                                                                                                                                                                                                                      |
| --- | ------------------------ | -------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 130 | `validate_workflow`      | lecture (`POST` sans état) | `POST /projects/{projectId}/workflows/validate` (`validateWorkflow`, `application/json`) : `valid`, `errors`, `levels`                                                                                                                                                                                                                                                                       |
| 131 | `create_workflow`        | écriture                   | `POST /projects/{projectId}/workflows` (`createWorkflowForProject`, média `workflow`) ; `GET /identities` si `identity_id` est omis, `GET /infrastructures` pour une planification sans cible                                                                                                                                                                                                |
| 132 | `update_workflow`        | écriture, idempotente      | `GET /projects/{projectId}/workflows` (le workflow en place, par nom) puis `PUT /projects/{projectId}/apply/workflows/{name}` (`applyWorkflowByName`, le **seul** `PUT` du serveur)                                                                                                                                                                                                          |
| 133 | `decide_workflow_step`   | écriture, notifiée         | `GET /workflows/{workflowId}/runs/{runId}` (garde de projet) puis `POST …/steps/{taskName}/decision` (`decideWorkflowRunStep`) ; 409 `workflow_step_not_waiting`                                                                                                                                                                                                                             |
| 134 | `get_workflow_revisions` | lecture (2026-11-04, §6)   | Sans `revision` : `GET /workflows/{workflowId}/revisions` (`findWorkflowRevisions`, `application/json`), les plus récentes d'abord, `limit` (défaut 20) ; avec : `GET …/revisions/{revision}` (`findWorkflowRevision`), la définition bornée (`max_definition_chars`, défaut 20000, `definition_truncated`) ; `GET /workflows/{workflowId}` avant la liste si l'agent est limité à un projet |

- **Avant le réseau** (`definitionProblems`) : noms d'étape uniques, dépendances connues, pas de cycle,
  « exactement un de » (`connection_id`/`url`, `duration_seconds`/`until`, `job_id`/`workflow_id`), champ requis
  par fournisseur ou action, `for_each` refusé sur `approval`, jalons, `condition` et `error`, en-têtes
  `Authorization`, `Cookie`, `Host`, `Proxy-*` et tout en-tête à identifiants, paramètre au nom de secret,
  entrées en double ou défaut hors `enum`, cron à 5 champs. `validate_workflow` rend alors `checked_by: "mcp"`
  sans appel ; le reste (gabarits, ancêtres cités, droits sur les références) est le verdict de graal-api.
- **`update_workflow` est un apply par nom, pas une édition** : `tasks` est toujours la liste entière. Un
  champ omis (`description`, `inputs`, `max_parallel_tasks`, `max_active_runs`, `schedule`) garde sa valeur
  (`kept_from_current`) ; alertes, SLA, étiquettes et identité sont toujours repris — sans quoi l'apply les
  effacerait, et retirer une planification reste un geste humain. Le corps est déterministe (rejeu ADR 0080).
- **`decide_workflow_step`** n'est pas destructif mais est notifié ; sa description dit de ne l'appeler que
  sur instruction explicite d'un humain. **Depuis le 2026-11-12 (G5')**, graal-api refuse la décision à tout
  jeton machine (ce serveur en mode Application, un agent, une identité de job), nommé dans `approvers` ou non
  (403) : seul un jeton d'utilisateur présenté décide. Et un `approvers` qui nomme une Application ou une
  identité est refusé à l'écriture, à la validation et au lancement (400 `WORKFLOW_INVALID`).
- **2026-11-04 (ADR 0102 §6)** : `get_workflow_revisions` (lecture ; restaurer = `update_workflow` avec la
  définition relue, qui devient une révision) et `forbid_self_approval` sur l'étape `approval` (le lanceur du
  run ne peut pas la décider, 403).
- Modifiés le même jour : `get_workflow_run_steps` rend `progress` et, pour la dernière tentative de chaque
  étape, ses `outputs` raccourcis de façon lisible (`max_output_chars`, défaut 1500 : chaînes coupées avec
  leur longueur, listes et objets résumés, `outputs_truncated`) ; `run_workflow` accepte `parameters`
  (liste `name=value` ou objet ; nom de secret refusé).
- **Rien n'a été éprouvé contre le vrai backend** : le moteur des nouveaux types d'étape est écrit en
  parallèle ; seul le faux (`src/testing/fake-workflows.ts`, décision dans `fake-orchestration.ts`) les sert.

### Import Oozie (ADR 0105, lot H5) : +1 écriture — 135 outils, 128 par défaut

| #   | Outil          | Classe   | Opération(s) du contrat                                                                                                                                                                                                                                                                                                                                                                                        |
| --- | -------------- | -------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 135 | `import_oozie` | écriture | `POST /projects/{projectId}/imports/oozie` (`importOozie`) ; `GET /identities` et `GET /infrastructures` pour compléter un import réel. Essai à blanc par défaut (`dry_run: true`, rien n'est écrit) ; avec `dry_run: false` et un `instance_type`, les jobs puis le workflow sont appliqués par nom (un ré-import les met à jour). Le rapport liste ce qui n'est pas traduit (`untranslated`), avec sa raison |

### Kerberos géré (ADR 0114, lot KG2e, 2026-11-09) : +2 lectures — 137 outils, 130 par défaut

| #   | Outil                    | Classe  | Opération(s) du contrat                                                                                                                                                                                               |
| --- | ------------------------ | ------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 136 | `kerberos_kdc_status`    | lecture | `GET /kerberos/kdc` (`getManagedKdc`, `application/json`, `/tenant/admin`) : `realm`, `state`, `sso_users` (absent = `false`), `infrastructure_id`, `host`, `port`, `created` — jamais l'identifiant de la clé racine |
| 137 | `kerberos_client_config` | lecture | `GET /kerberos/kdc/me/client-config` (`getKerberosClientConfig`, `application/json`) : `realm`, `principal`, `kdc`, `proxy_url`, `ca_pem` (ancre PUBLIQUE), `krb5_conf` — rien n'est créé                             |

- **Jamais d'émission pour un agent** (addendum du 2026-11-08) : aucun outil n'appelle `POST /kerberos/kdc/me/certificate`
  (`issueKerberosUserCertificate`), ni ne crée, modifie ou supprime le KDC ou un principal, ni ne télécharge une keytab
  (`test/contract.test.ts`). Le certificat PKINIT se demande depuis le poste (`graal kinit`, `web/apps/cli`).
- `kerberos_client_config` ne répond qu'à un HUMAIN du realm du locataire (jeton du connecteur claude.ai, client
  `graal-ui` par défaut, ou de la CLI) : en mode Application (`client_credentials`), graal-api rend 403, et le `hint`
  renvoie l'utilisateur à l'onglet « Kerberos » de son profil ou à `graal login` / `graal kinit`. 404 et 409
  (`KERBEROS_SSO_USERS_DISABLED`) ont leur `hint` (« Settings > Kerberos » de la console).
- Projection stricte (première barrière) : le faux rend AUSSI une clé privée, un certificat d'utilisateur et
  l'identifiant de la clé racine (`PLANTED_SECRETS.kerberos*`), qui ne sortent pas (`test/tools-more.test.ts`).
- Filet `redactSecrets` élargi le même jour (revue `security-reviewer`) : `keytab` et `root_secret_id` masqués par leur
  nom, et toute chaîne qui porte une clé privée PEM masquée par sa VALEUR, quel que soit son champ (un certificat ou
  une clé publique, comme `ca_pem`, ne l'est pas).
- **Non éprouvé contre le vrai backend** : seul le faux sert ces deux outils (2026-11-09).

### Magasins gérés (ADR 0120, lot 5, 2026-11-14) : +3 lectures, +4 écritures — 144 outils, 137 par défaut

| #   | Outil                    | Classe   | Opération(s) du contrat                                                                                                                                                                                                                                                                                                                                                                  |
| --- | ------------------------ | -------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 138 | `list_datastores`        | lecture  | `GET /datastores` (`findDataStores`, `application/json`) : moteur, famille, état, version, réplication, type d'instance, projet, `connection_id` — jamais un compte ni un secret ; filtré par `GRAAL_MCP_PROJECT_ID`                                                                                                                                                                     |
| 139 | `get_datastore`          | lecture  | `GET /datastores/{id}` (`findDataStoreById`) : en plus, `endpoints` (dans le cluster), options (édition, `replication_factor`) et le certificat PUBLIC à épingler ; `include_contents` : `GET …/inspect` (`inspectDataStore`)                                                                                                                                                            |
| 140 | `list_datastore_engines` | lecture  | `GET /datastore-engines` (`findDataStoreEngines`) : disponibilité et motif, politique EFFECTIVE du locataire (min, défaut, max, copies, éditions, portée), capacité du moteur (valeurs interdites, descente)                                                                                                                                                                             |
| 141 | `create_datastore`       | écriture | `GET /datastore-engines` (bornes vérifiées AVANT le réseau), puis `POST /datastores` (`createDataStore`, `application/json`, `owner` du jeton machine) ; notifié                                                                                                                                                                                                                         |
| 142 | `scale_datastore`        | écriture | `GET /datastores/{id}` (garde de projet), `GET /datastore-engines`, puis `PATCH /datastores/{id}` (`updateDataStore`, JSON Patch de `replication.*`) ; MONTÉE seulement : une descente (réplicas < réplicas courantes) est refusée par l’outil avant toute écriture, avec un message nommé — elle supprime des PVC, geste humain par la console ou l’API (revue du 2026-11-14) ; notifié |
| 143 | `start_datastore`        | écriture | `GET /datastores/{id}` puis `POST …/start` (`startDataStore`, 202) ; notifié                                                                                                                                                                                                                                                                                                             |
| 144 | `stop_datastore`         | écriture | `GET /datastores/{id}` puis `POST …/stop` (`stopDataStore`, 202) : zéro réplique, volumes GARDÉS, réversible par `start_datastore` — pas un destructif (`REVERSIBLE`, comme `stop_workspace`) ; notifié                                                                                                                                                                                  |

- **Gestes humains** (`test/contract.test.ts`) : supprimer un magasin (`deleteDataStore`, volumes compris) et régler la
  politique des moteurs (`setDataStoreEngineDefaultPolicy`, `setDataStoreEngineTenantPolicy`,
  `deleteDataStoreEngineTenantPolicy` : administrateur de la plateforme, attestation de licence Neo4j Enterprise) — dans la
  console seulement.
- Éprouvés contre le faux seulement (`src/testing/fake-datastores.ts`, `test/tools-datastores.test.ts`) : non vérifiés
  contre le vrai `graal-api`.

### Realms et identités Kerberos (ADR 0114, lot K2, PR 5, 2026-11-25) : +2 lectures — 146 outils, 139 par défaut

| #   | Outil                      | Classe  | Opération(s) du contrat                                                                                                                                                                                                                                                                                                    |
| --- | -------------------------- | ------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 145 | `list_kerberos_realms`     | lecture | `GET /kerberos/realms` (`findKerberosRealms`, `application/vnd.graal.systems.v1.kerberos-realm+json`, `/tenant/admin` ou `/project/edit` sur un projet) : `id`, `name`, `kdcs`, `enctypes` (absent = le défaut AES du contrat), `managed` (absent = `false`) — ni `domain_realm`, ni `capaths`, ni durées, ni propriétaire |
| 146 | `list_kerberos_identities` | lecture | `GET /projects/{projectId}/kerberos-identities` (`findKerberosIdentities`, `…kerberos-identity+json`, `/project/read`) : `id`, `name`, `principal`, `realm` (tiré du principal), `source`, `kvno`, `expires_at`, `state` (calculé : `valid`, `expiring_soon` < 14 j, `expired`, `no_expiry_declared`)                      |

- `create_connection` accepte `kerberos_identity_id` (hdfs, hive-metastore) ; il exclut `kerberos_principal`,
  `kerberos_kdcs` et `secret_id`, refusés AVANT le réseau. `kerberos_principal` et `kerberos_kdcs` sont décrits comme
  dépréciés (acceptés en écriture toute la v1, contrat de la PR 1) ; `kerberos_service_principal` ne l'est pas.
- **Aucune écriture de realm ni d'identité** : `createKerberosRealm`, `updateKerberosRealm`, `deleteKerberosRealm`,
  `createKerberosIdentity`, `updateKerberosIdentity`, `deleteKerberosIdentity` restent humains (`test/contract.test.ts`).
- **Jamais où vit la clé** : `secret_id`, `infrastructure_id`, `secret_name`, `secret_key` d'une identité ne sortent pas
  (le faux les plante, `PLANTED_SECRETS.kerberosIdentitySecretId`, `…ClusterSecretName`, `…ClusterSecretKey`). `id` sort :
  c'est la valeur de `kerberos_identity_id`.
- **501 tant que la PR backend 2 n'est pas fusionnée** : le 501 `feature_disabled` de graal-api (« La fonction
  « kerberos.realms » n'est pas activée… ») est rendu `kind: feature_disabled` avec un `hint` qui nomme la raison
  (`kerberos.realms`, `kerberos.identities`) et dit de ne pas réessayer ; un `create_connection` avec
  `kerberos_identity_id` refusé en 501 indique la voie dépréciée.
- Éprouvés contre le faux seulement (`test/tools-more.test.ts`) : non vérifiés contre le vrai `graal-api`.

### Opérations écartées, et pourquoi

| Écartées                                                                                                                                                                                            | Raison                                                                                                                                                                                                           |
| --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `operations-sans-routeur.txt` : **vide** depuis l'intégration du 2026-10-14 (L02 sert les sessions et le registre de modèles, L01 sert Stripe et retire `POST /unused`)                             | Aucun routeur : elles répondent **501** `feature_disabled`                                                                                                                                                       |
| `GET /secrets/{id}` (`findSecretById`), `GET /secrets/{id}?data` (`findSecretDataById`)                                                                                                             | Elles rendent la **valeur** d'un secret. `list_secrets` ne rend que des noms                                                                                                                                     |
| Payer une facture (`POST /transactions`), ajouter ou supprimer un moyen de paiement, changer le favori, générer une facture (`POST /invoices`), solder une transaction (`PATCH /transactions/{id}`) | Gestes d'argent : humains, dans la console (lot L01). Les six outils de facturation sont des LECTURES                                                                                                            |
| Création et suppression de secrets, identités, rôles, affectations, applications, utilisateurs, groupes, fournisseurs d'identité                                                                    | Administration des droits : un agent ne se donne pas de droits, et ces corps portent des valeurs secrètes                                                                                                        |
| Suppression de projets, jobs, workflows, buckets, tables, bases, couches, modèles, expériences, bibliothèques                                                                                       | Irréversible et sans filet. Les seules suppressions exposées sont un espace de travail (arrêt) et des fichiers, sur option                                                                                       |
| Tenants, style, facturation (factures, paiements, abonnements, prix, transactions, estimations), pare-feu, tickets, appareils                                                                       | Hors du pilotage data/IA, ou réservé à l'administration de la plateforme                                                                                                                                         |
| Création ou modification d'infrastructures, runtimes, bridges, streams, graphes, entrepôts ; modification et suppression d'un endpoint de serving (`create_endpoint` et `scale_endpoint` existent)  | Configuration de la plateforme ou objets hors du périmètre v1 : lecture seule quand elle sert l'agent, rien sinon                                                                                                |
| `PATCH /workspaces/{id}`                                                                                                                                                                            | Le backend ne démarre ni n'arrête un espace par `PATCH` (`WorkspaceManager.updateWorkspace` n'écrit que la ligne) : c'est `start_workspace` / `stop_workspace` (`POST …/start` et `…/stop`, dette 58 du backend) |
| `POST /workspaces/{id}/files`                                                                                                                                                                       | Déposer dans un espace de travail éphémère : `upload_bucket_file` dépose là où les données restent                                                                                                               |
| `POST /jobs/{id}/runs/{runId}/events`, `POST …/experiments/…/runs/{runId}/metrics` et `…/params`                                                                                                    | Écritures réservées aux runtimes eux-mêmes (le run journalise, pas l'agent)                                                                                                                                      |
| `POST /search/history`, `POST /history`, `POST /messages`, `POST /actions`                                                                                                                          | Historique d'interface, messagerie ou actions génériques sans contrat de corps utile à un agent                                                                                                                  |

### Règles de conception

1. **Rien de destructif par défaut.** Les 7 outils qui arrêtent ou suppriment (`cancel_run`,
   `cancel_workflow_run`, `delete_workspace`, `delete_bucket_file`, `delete_session`, `cancel_backfill`,
   `delete_trigger`) portent `destructive: true`,
   sont annoncés `destructiveHint: true` (et `idempotentHint: true`), et `src/server.ts` ne les
   enregistre que si `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`. Un test impose que `DELETE` ne soit appelé que
   par eux. Ils passent par la même chaîne que toute écriture : garde de projet, `owner`,
   notification. La suite live nettoie ses jobs par un `DELETE` **brut**, hors serveur MCP.
2. **Aucune valeur de secret ne sort.** Les sorties sont des projections (un secret perd `data`, un
   entrepôt ses identifiants, une infrastructure son kubeconfig, un utilisateur d'audit son mot de
   passe), et `src/api/redact.ts` repasse sur **toute** sortie, succès comme erreur : une valeur
   rangée sous `password`, `secret_key`, `access_key`, `kubeconfig`, `token`… devient `[redacted]`.
   **Deux exceptions, nommées** : `set_job_notifications` (2026-10-19, ADR 0081 amendée) rend **une
   fois** le secret de signature de chaque alerte webhook NOUVELLE d'un job (`new_webhooks[].secret`,
   enveloppé ; jamais celui d'un webhook gardé par son `id`, jamais dans la notification), pour la même
   raison que la première ; et (2026-10-10) `create_trigger` rend **une fois** le secret HMAC
   d'un webhook qu'il vient de créer — le backend ne le rend qu'à la création, le masquer le
   perdrait. Le secret sort enveloppé (`RevealedSecret`), honoré pour le seul outil déclaré
   `revealsSecret` (`test/contract.test.ts` : `create_trigger` et `set_job_notifications`, eux seuls) ; le `secret` du
   déclencheur tel que l'API le rend reste masqué, la notification ne le porte pas, et aucun autre
   outil (dont `list_triggers`) ne le laisse sortir, même planté par le faux. Avec lui : l'URL
   `<GRAAL_API_URL>/triggers/{id}/hooks` et la règle de signature (`X-Graal-Timestamp` en secondes,
   `X-Graal-Signature: sha256=<hex HMAC-SHA256(secret, timestamp + "." + corps)>`). Un secret perdu
   se tourne dans la console (`rotateTriggerSecret` n'est pas un outil).
3. **Chaque écriture pousse une notification** dans la console (`POST /notifications`,
   acteur `agent-mcp`), adressée au **propriétaire du projet touché** — c'est lui qui regarde la
   console. Une notification qui échoue ne fait **pas** échouer l'action : le résultat de l'outil
   porte alors `notified: false` et la raison.
4. **Le tenant n'est jamais un argument d'outil.** Il vient des identifiants de la session.
5. **Les erreurs du contrat remontent telles quelles.** Un `501 feature_disabled` est une réponse
   légitime (fonction coupée par le périmètre v1), pas une panne : l'outil rend
   `{"kind": "feature_disabled", "status": 501, …}` avec l'indice « ne pas réessayer » — y compris
   pour un téléchargement binaire, dont le corps d'erreur est relu. L'inverse : un **503
   `DATABASE_BUSY` / 504 `DATABASE_TIMEOUT`** (base momentanément occupée) rend
   `{"kind": "unavailable", "retry_after_seconds": N, …}` avec l'indice « réessayer dans N s, une
   fois ». Un **429** (débit limité) est rejoué **une fois** par le client après le `Retry-After`
   annoncé (1 s s'il est absent, 10 s au plus) ; un second refus, ou une attente plus longue, rend
   `{"kind": "rate_limited", "retry_after_seconds": N, …}`. Une requête SQL refusée (lecture seule, ou hors de
   l’entrepôt : `DATAWAREHOUSE_QUERY_INVALID`/`FORBIDDEN`) rend `query_refused`, un échec du moteur
   (`…_FAILED`/`…_TIMEOUT`) `query_failed`. **15** valeurs de `kind` au total
   (`src/api/errors.ts`).
6. **Les runtimes de `create_job` sont une liste fermée** (`JOB_TYPES`, `src/tools/write.ts`) : les quatre du
   périmètre v1 (`python`, `spark`, `bash`, `lowcode`), les types JVM, flux et Hadoop du lot L04, ceux du
   lot L05 (entraînement distribué, `knime`, `airflow`, `sql`), `ray` (LOCAL par défaut : un pod ; réparti avec `number_workers` >= 2 : tête + workers ; pas de GPU), `sas` (L12) et `hadoop-assess` (ADR 0105, H6 :
   `assess_sources`, rapport par `get_run_report`) `hdfs-copy` (H3 : `hdfs_copy`) `iceberg-migration` (H4 : `iceberg_migration`) `compare` (H8 : `compare`, verdict `equal` dans les résultats du run) et `kafka-mirror` (H10 : `kafka_mirror`), puis `dlt` (ADR 0110 : objet `dlt`, dépôt https sans mot de passe, exactement un de `module` / `file` ; un dépôt privé se crée depuis la console). Le reste est refusé avant
   tout appel réseau. `mode` sert au langage du low-code ET à la table d'un job `sql` (`create`/`replace`) :
   chaque valeur est contrôlée selon le type. `connection_id` (2026-10-19, ADR 0045 et 0071) : pour
   `apachesqoop` seulement, une connexion de données du projet qui fournit `--connect`, `--username` et le mot
   de passe ; refusée avec `--connect`/`--username` sur la ligne ou `password_env`, et sur tout autre type.
   Non éprouvé contre une vraie API (tests unitaires seulement).
7. **Rien n'est inventé pour faire passer une écriture.** Un type d'instance, une identité et une
   infrastructure sont choisis parmi ce que la plateforme connaît ; sinon l'outil rend
   `precondition_failed` et nomme le geste humain.
8. **Identifiants validés avant le réseau** : un identifiant n'admet que lettres, chiffres, `.`,
   `_`, `:` et `-` ; un chemin de bucket est absolu et sans `..` ; un nom de fichier n'est pas un
   chemin. Les descriptions d'outils et d'arguments sont en anglais, pour le modèle.
9. **`verify_lowcode`, `generate_lowcode_code`, `render_template`, `verify_dag` et `query_sql` sont des lectures**
   bien qu'elles appellent un `POST` (rendre un gabarit ne crée rien ; `render_template` ne crée pas de
   graphe : la console range le tracé de l'éditeur, pas le DAG, ADR 0033 §3) : le backend relaie le DAG au moteur low-code, sans état (ADR 0009), qui valide ou
   traduit sans rien enregistrer. L'archive rendue par la génération est dépaquetée (`src/api/zip.ts`)
   et ses fichiers rendus en texte.
10. **`schedule_job` et `schedule_workflow` n'écrivent rien quand la planification demandée est déjà celle de la cible** : ils rendent
    `out_of_scope` (« porte déjà exactement cette planification », indice « aucune écriture émise ») sans
    `PATCH` ni notification. Ce n’est pas une panne :
    rejouer la même planification n'a pas d'effet (dette 5 du `CLAUDE.md`, documentée le 2026-10-06).
11. **Une connexion de données ne reçoit jamais la valeur d'un secret** (lot L07) : `create_connection`
    ne prend que `secret_id` (un secret de la plateforme, lié au projet et à `host:port`), et les noms
    qu'un agent serait tenté d'employer (`password`, `secret`, `secret_value`, `token`, `api_key`,
    `private_key`, `credentials`, `value`) sont **déclarés pour être refusés** par le schéma — zod
    retirerait sinon la clé en silence. Une `base_url` qui porte `user:pass@` est refusée. En sortie,
    une connexion est réduite aux champs du schéma `DataConnection` ; une URI OpenLineage qui porterait
    des identifiants a sa partie secrète masquée (`scrubUriCredentials`, `src/tools/lineage.ts`).
12. **`preview_lowcode_step` est une écriture** : il lance un run éphémère (droit `/run/create`, quotas,
    secrets du projet), avec garde de projet et notification. Sans `infrastructure_id` ni
    `GRAAL_MCP_INFRASTRUCTURE_ID`, il n'appelle pas `GET /infrastructures` : le backend prend
    l'infrastructure du dernier run du job (400 `MISSING_PARAMETER` s'il n'y en a pas).
13. **Remplacer une planification cron garde ce que l'appelant ne redit pas** (défaut corrigé le
    2026-10-10) : `schedule` étant remplacé d'un bloc, changer l'heure effaçait le fuseau, le
    `catch_up` (none|last|all, validé avant le réseau) et le `device_id`, et ramenait l'infrastructure
    à la première exposée. Un champ omis garde désormais la valeur en place (`kept_from_current` le
    dit) ; l'infrastructure n'est résolue (configuration, puis `GET /infrastructures`) que si la
    planification en place n'en a pas.
14. **Orchestration en `application/json`** : backfills, tentatives d'étape et déclencheurs ne
    déclarent que ce média (le routeur n'a aucun prédicat) ; les outils le posent en `Accept` et
    `Content-Type` (`JSON_MEDIA`), le faux refuse tout autre (406/415). Le mutator ne lit pas le corps
    d'un `202` : `cancel_backfill` relit le backfill après le `DELETE`. Les bornes d'un backfill
    (`start` < `end`, `end` pas dans le futur, `max_parallel` 1-5) et les champs exigés par type de
    déclencheur sont refusés avant le réseau.

## Ressources : le catalogue pour une base de connaissances (ADR 0123)

En plus des outils, le serveur publie le catalogue en **ressources MCP** : chaque table
(`graal://catalog/<couche>/<base>/<table>`) et chaque terme du glossaire (`graal://glossary/<id>`), en Markdown
sous un en-tête Open Knowledge Format. Une base de connaissances qui lit les ressources d'un serveur MCP les copie et
les suit. La liste est complète ou elle échoue (au-delà de
5 000), `lastModified` vient du `updated` de graal-api, une ressource inconnue répond `-32002`, et aucun emplacement
ni propriété Iceberg ne sort.

Vérifié le 2026-11-19 : `test/resources.test.ts` (faux API) ; le serveur construit, servi en HTTP sur le faux
graal-api, lu de bout en bout par une base de connaissances externe qui tire les ressources MCP (3 tables, 2 termes, 5 lus). **Non vérifié** : contre
le vrai graal-api — le faux ne rend pas `updated` dans la liste des tables (chaque table y serait relue à chaque
synchronisation si le vrai ne le rend pas non plus).

## Authentification

Deux modes, un seul invariant : **un jeton d'agent ne peut pas sortir de son tenant**.

| Mode                  | Qui détient le secret | Comment le tenant est choisi                     | Quand                                               |
| --------------------- | --------------------- | ------------------------------------------------ | --------------------------------------------------- |
| **jeton présenté**    | l'appelant            | le **realm** porté par le jeton                  | c'est ce que propose l'écran « Connecter un agent » |
| **Application graal** | le serveur MCP        | en-tête `X-Graal-Tenant` (ou `GRAAL_MCP_TENANT`) | mode du plan (P9) ; **loopback uniquement**         |

Le second mode est pratique (aucun jeton à manipuler pendant la démo) mais **quiconque atteint le
port obtient les droits de l'agent**. `startHttp` refuse donc d'écouter hors loopback sans
`GRAAL_MCP_REQUIRE_BEARER=1`, qui coupe complètement ce mode.

### Connecteur claude.ai (OAuth), à côté du jeton d'agent (2026-10-27)

Deux entrées, un seul serveur, **le jeton d'agent de Claude Code n'a pas changé** :

| Client                              | URL                                    | Authentification                                                                    |
| ----------------------------------- | -------------------------------------- | ----------------------------------------------------------------------------------- |
| Claude Code, SDK, `curl`            | `https://mcp.<domaine>/mcp`            | `Authorization: Bearer <jeton>` (inchangé ; le tenant vient du realm du jeton)      |
| claude.ai (connecteur personnalisé) | `https://mcp.<domaine>/t/<tenant>/mcp` | OAuth 2.1 + PKCE S256, découverte automatique, **sans saisir d'identifiant client** |

Active si `GRAAL_MCP_PUBLIC_URL` est posée (chart : `mcp.oauth.enabled`) ; absente, aucune de ces routes n'existe (404).
Keycloak est le **seul** serveur d'autorisation, **avec son vrai `issuer`** (`https://identity.<domaine>/realms/<realm>`, celui qu'il
renvoie dans `iss`, RFC 9207 : claude.ai refuse la connexion si les deux diffèrent) ; il ne crée aucun client. Le serveur MCP ne fait que
publier la ressource (RFC 9728) et remplacer **une seule clé** des métadonnées de Keycloak, l'inscription (DCR de Keycloak, refusée à l'anonyme).

1. `POST /t/<tenant>/mcp` sans jeton, avec un jeton illisible, expiré ou d'un autre realm : **401** avec
   `WWW-Authenticate: Bearer [error="invalid_token", …,] resource_metadata="<…>/.well-known/oauth-protected-resource/t/<tenant>/mcp"`
   (RFC 9728 §5.1), avant toute lecture du corps. Un 401 de `/mcp` annonce seulement `Bearer realm="graal-mcp"`.
2. `GET /.well-known/oauth-protected-resource/t/<tenant>/mcp` : `resource`, `authorization_servers` = `[<keycloak public>/realms/<realm>]` (le vrai issuer).
3. `GET <keycloak public>/.well-known/oauth-authorization-server/realms/<realm>` (RFC 8414 §3 : le chemin de l'issuer s'insère après
   `.well-known/…`) : **sur l'hôte d'identité**, le VirtualServer de `deploy/keycloak` (`mcpUpstream`) route ce SEUL chemin vers ce serveur
   (`Host` forcé à l'hôte MCP). Réponse = le document que Keycloak publie (lu par `GRAAL_KEYCLOAK_INTERNAL_URL`, cache 60 s), `issuer`
   compris, avec pour seul changement `registration_endpoint` = `<public>/t/<tenant>/register`, et seulement pour un realm de tenant connu
   (liste statique, sinon graal-api) ; autre realm : document rendu tel quel. 404 si Keycloak ne connaît pas le realm, 503 s'il est injoignable.
   L'ancienne façade `/.well-known/oauth-authorization-server/t/<tenant>` (et `openid-configuration`) n'existe plus : 404.
4. `POST /t/<tenant>/register` (RFC 7591) **ne crée rien** : il rend le client public existant (`graal-ui`, sans secret) si
   **toutes** les `redirect_uris` sont dans la liste blanche (égalité exacte) : `https://claude.ai/api/mcp/auth_callback`,
   `https://claude.com/api/mcp/auth_callback`, le motif loopback `http://(localhost|127.0.0.1|[::1]):<port>/callback`, plus
   `GRAAL_MCP_OAUTH_REDIRECT_URIS`. Sinon **400 `invalid_redirect_uri`** (la valeur refusée n'est jamais répétée). Pas d'inscription ouverte.
5. Côté Keycloak, le client `graal-ui` de chaque realm doit accepter ces rappels : `keycloak.ui-extra-redirect-uris` du backend
   (à la création) et `KeycloakRealmSync` / `UiClientRedirects` (union additive sur les realms existants : jamais de retrait,
   `directAccessGrantsEnabled` et `webOrigins` intouchés).

Gardes : `Host` s'applique à toutes les routes. `Origin` reste contrôlé comme avant sur `/mcp` **et** `/t/<tenant>/mcp`
(allowlist inchangée, vide). Les `GET` de métadonnées sont publics (`Access-Control-Allow-Origin: *`) ; seul `POST /register`
admet un `Origin`, et **seulement** `https://claude.ai` / `https://claude.com` (sinon 403). Aucun jeton n'est journalisé ni cité.

Tenants de `/t/<tenant>/…` : le realm est **cherché** dans graal-api (`GET <GRAAL_API_URL>/tenants/<tenant>?attribute=realm`,
public, sans jeton) pour tout tenant que `GRAAL_MCP_TENANTS` ne nomme pas ; la liste reste une surcharge facultative, consultée
AVANT. Nom validé (`^[a-z0-9][a-z0-9-]{0,62}$`) avant tout appel ; cache de 5 min (positif) et 30 s (négatif) ; tenant inconnu
= 404 ; graal-api injoignable ou réponse inattendue = **503** (jamais un faux 404, rien n'est mis en cache). Sur
`/t/<tenant>/mcp`, un jeton d'agent en Bearer est accepté si son `iss` désigne ce realm, sinon **403** (jeton illisible ou
expiré : 401 + `WWW-Authenticate`). `/mcp` est inchangé : liste statique, realm déduit du jeton.

Limites connues : sur `/mcp` (Bearer de Claude Code) la liste `GRAAL_MCP_TENANTS` reste statique ; l'audience des jetons
`graal-ui` n'est pas liée au serveur MCP (`resource` n'est pas imposé par Keycloak), c'est graal-api qui valide signature et droits à chaque appel.

### Gardes du transport HTTP (revue du 2026-09-27, C2 (c))

Avant toute session, tout jeton et tout appel à l'API, `POST /mcp` passe trois gardes
(`src/transport/guard.ts`) ; chaque refus est journalisé sur stderr :

| Garde    | Règle                                                                                                          | Refus |
| -------- | -------------------------------------------------------------------------------------------------------------- | ----- |
| `Host`   | le **nom** (port ignoré) doit être dans `GRAAL_MCP_ALLOWED_HOSTS` — défaut : `localhost`, `127.0.0.1`, `[::1]` | 403   |
| `Origin` | s'il est présent, il doit être dans `GRAAL_MCP_ALLOWED_ORIGINS` — défaut : **aucune** ; `null` toujours refusé | 403   |
| taille   | corps ≤ `GRAAL_MCP_MAX_BODY_BYTES` (1 048 576), annoncé ou constaté en `chunked` ; `Connection: close`         | 413   |
| JSON     | corps illisible → erreur d'analyse JSON-RPC `-32700`                                                           | 400   |

C'est la protection contre le **DNS rebinding** : une page hostile qui fait résoudre
`attaquant.example` vers 127.0.0.1 atteint bien le port, mais son navigateur envoie
`Host: attaquant.example`. Mesuré avant le correctif : 200, `list_projects` exécuté avec le jeton
de l'agent. Les clients MCP (Claude Code, Claude Desktop, le SDK) n'envoient pas d'`Origin`.
`*` est refusé dans les deux listes. Écouter sur `0.0.0.0` ou `::` **sans**
`GRAAL_MCP_ALLOWED_HOSTS` fait échouer le démarrage : le nom public (`mcp.<domaine>`) se déclare.

`GET /healthz` échappe aux gardes (les sondes de Kubernetes visent l'IP du pod) et ne dit rien de
la configuration : `{"status":"ok","server":"graal","version":"0.1.0","tools":12}`, ni tenants ni
mode d'authentification.

Dans les deux cas, le jeton est refusé **avant tout appel à l'API** si son `iss` ne désigne pas le
realm du tenant (`<keycloak>/realms/<realm>`, cf. `dev/keycloak/README.md` §6). La signature n'est
pas vérifiée ici : c'est le travail de `graal-api`.

Ce que le mode change pour les **écritures** : un jeton machine écrit sous son `client_id`
(`owner`, exigé par `graal-api`) ; un jeton d'utilisateur présenté n'envoie pas de `owner`, le
backend prend l'utilisateur. Vérifié dans les deux modes le 2026-09-25 (`create_job` → 201).

L'« Application graal » est le schéma `Application` du contrat ; côté Keycloak, un client confidentiel du
realm du tenant, en `client_credentials`, dont le **`clientId` est l'`id` de l'Application**
(`KeycloakRemoteApplicationRegistryAdapter` : `setClientId(application.getId())`). `remote_application_id`
est l'identifiant INTERNE du client dans Keycloak, pas son `client_id`. `graal-seed` (realm `admin`,
tenant `graal-admin`) porte `platform-admin`, c'est-à-dire **tous** les droits (`backend/SECURITY.md` §1) :
parfait pour trouver les écarts de contrat, inutilisable pour prouver la gouvernance. Une Application
limitée à UN projet, sans `graal-seed`, est décrite ci-dessous.

### Un client MCP tiers limité à un projet (`client_credentials`, 2026-11-12)

Un client MCP qui n'est pas graal (un autre produit, un agent maison) opère UN projet sous une
**Application** du locataire, avec un rôle sur ce projet et une politique d'agent. Personne n'a besoin
de `platform-admin` : un utilisateur du locataire crée l'Application, puis qui porte `/project/grant` sur
le projet (son Project Owner, ou un Tenant Administrator) et `/agent/admin` sur le locataire (un Tenant
Administrator) la limite.

1. **Créer l'Application** — console, ou `POST /api/v1/applications` (média
   `application/vnd.graal.systems.v1.application+json`, corps `{"name": "…", "description": "…"}`). La
   réponse porte `id` (le `client_id` à utiliser) et `remote_application_secret`, le secret du client,
   **rendu à la création seulement** (`GET /applications` ne le relit pas). Le client Keycloak n'a que le
   compte de service : ni flux standard, ni implicite, ni mot de passe. L'Application **naît sans aucun
   droit** : elle n'hérite pas de son créateur.
2. **La limiter au projet** — `POST /api/v1/assignments` (média `application/vnd.graal.systems.v1.assignment+json`) :
   `{"role_id": "0000-0000-0000-0007", "principal_type": "client", "principal_id": "<id>", "resource_type": "project", "resource_id": "<projet>"}`
   (`…0007` Project Reader ; `…0005` Project Contributor pour écrire : jobs, runs, description du projet).
3. **Sa politique d'agent** — `POST /api/v1/agent-policies` :
   `{"principal_id": "<id>", "allowed_projects": ["<projet>"], "allowed_operations": ["find*", "createRunForJob"], "max_requests_per_hour": 120}`.
   Hors du projet, graal-api refuse **avant** le RBAC : 403 `AGENT_PROJECT_NOT_ALLOWED`. **Sans
   `approval_operations` (le défaut), aucune requête n'est mise en attente** : jamais de 202
   `approval_required`. Pour exiger une validation humaine sur une opération, la lister là ; le 202 se lit
   alors `pending_approval` côté serveur MCP (règle 10 de `CLAUDE.md`). Révoquer :
   `POST /api/v1/agent-policies/{policyId}/revocation` — 403 `AGENT_REVOKED` dès la requête suivante,
   quel que soit le jeton.
4. **Obtenir un jeton** auprès du Keycloak du locataire (le `realm` se lit sans jeton :
   `GET <api>/tenants/<tenant>?attribute=realm`) :

   ```bash
   curl -s "https://identity.<domaine>/realms/<realm>/protocol/openid-connect/token" \
     -d grant_type=client_credentials -d client_id="$GRAAL_APP_ID" -d client_secret="$GRAAL_APP_SECRET" \
     | jq -r .access_token
   ```

   Durée de vie : celle du realm (Keycloak : 5 min par défaut ; graal ne la change pas). Pas de jeton de
   rafraîchissement en `client_credentials` : redemander à l'expiration. Le secret vit dans le coffre du
   client MCP, jamais dans git ni dans une variable affichée.

5. **Appeler le serveur MCP en jeton présenté** — `POST https://mcp.<domaine>/mcp` avec
   `Authorization: Bearer <jeton>` : le tenant vient du realm du jeton, dont l'`iss` est vérifié avant tout
   appel ; graal-api vérifie la signature, le RBAC et la politique à chaque appel. Les écritures partent sous
   `owner` = `azp` = l'`id` de l'Application. Le mode « Application graal » de ce serveur (qui détient
   lui-même le secret) reste réservé au loopback : un client tiers présente SON jeton.

Ce que l'Application ne fait pas, quel que soit son rôle : se donner des droits (`POST /assignments`,
`POST /agent-policies`, `POST /applications` → 403), sortir de son locataire (`iss`), décider une
validation humaine. Preuve : `backend/app/src/test/java/graal/systems/app/context/ApplicationLimitedToAProjectContextTest.java`
(vrai contexte, PostgreSQL réel, jeton d'une Tenant Administrator, aucun `platform-admin` ; le harnais n'a
pas d'administration Keycloak : le client Keycloak est simulé et le jeton `client_credentials` est signé par
le JWKS du harnais). **Non vérifié** : l'émission réelle par Keycloak, dev, et le serveur MCP déployé.

## Démarrer

```bash
pnpm -C web install
pnpm -C web/apps/mcp build          # esbuild → dist/graal-mcp.mjs

# HTTP (démo, preflight) — port 7332, identifiants dans l'environnement du serveur, jamais dans git
GRAAL_API_URL=http://localhost:8080/api/v1 GRAAL_KEYCLOAK_URL=http://localhost:8089 \
GRAAL_MCP_TENANT=energie-demo GRAAL_MCP_REALM=energie-demo \
GRAAL_MCP_CLIENT_ID=agent-mcp GRAAL_MCP_CLIENT_SECRET=… GRAAL_MCP_PROJECT_ID=<id de previsions> \
  pnpm -C web/apps/mcp start:http
pnpm -C web/apps/mcp smoke          # « smoke MCP : ok — … », code 0

# stdio (dogfooding), mêmes variables
pnpm -C web/apps/mcp start

# la liste des outils et l'opération derrière chacun, sans rien démarrer
pnpm -C web/apps/mcp tools
```

Repli mesuré ce week-end, sans `energie-demo` : `GRAAL_MCP_TENANT=graal-admin GRAAL_MCP_REALM=admin
GRAAL_MCP_CLIENT_ID=graal-seed GRAAL_MCP_CLIENT_SECRET=$GRAAL_SEED_CLIENT_SECRET` (valeur dans `dev/.env`,
à lire dans l'environnement) et `GRAAL_MCP_PROJECT_ID` = un projet créé par un **utilisateur** (un
jeton machine ne peut pas en créer : `MISSING_OWNER`).

> **Pourquoi un bundler.** `@graal/api` est consommé en **source TypeScript** et ses imports
> relatifs sont sans extension (`./http-error`) : Node ne sait pas les résoudre. `pnpm build`
> passe par esbuild, qui inline `@graal/api` ; le SDK MCP et zod restent externes. `pnpm start`
> exécute le fichier construit, pas les sources.

### Ports

| Service                       | Port     |
| ----------------------------- | -------- |
| console                       | 5173     |
| site                          | 4321     |
| **serveur MCP (HTTP)**        | **7332** |
| **faux `graal-api` (essais)** | **7333** |

### Variables d'environnement

| Variable                        | Défaut                                          | Rôle                                                                                                                                                                                                                         |
| ------------------------------- | ----------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GRAAL_API_URL`                 | `http://localhost:8080/api/v1`                  | Base de `graal-api`, **préfixe `/api/v1` compris**                                                                                                                                                                           |
| `GRAAL_KEYCLOAK_URL`            | `http://localhost:8089`                         | Base de Keycloak (fixe l'`iss` attendu)                                                                                                                                                                                      |
| `GRAAL_MCP_TENANTS`             | —                                               | Tableau JSON de tenants (multi-tenant)                                                                                                                                                                                       |
| `GRAAL_MCP_TENANT`              | —                                               | Forme mono-tenant                                                                                                                                                                                                            |
| `GRAAL_MCP_REALM`               | = le tenant                                     | Realm Keycloak (`admin` pour `graal-admin`)                                                                                                                                                                                  |
| `GRAAL_MCP_CLIENT_ID`           | —                                               | l'`id` de l'Application (le `clientId` de son client Keycloak, pas `remote_application_id`) ; c'est aussi le `owner` des écritures                                                                                           |
| `GRAAL_MCP_CLIENT_SECRET`       | —                                               | `remote_application_secret` (inutile en mode jeton présenté)                                                                                                                                                                 |
| `GRAAL_MCP_PROJECT_ID`          | —                                               | Limite l'agent à un projet (garde-fou client) ; son propriétaire reçoit la notification d'un `upload_code`                                                                                                                   |
| `GRAAL_MCP_IDENTITY_ID`         | première de `GET /identities`                   | `identity_id` des jobs créés                                                                                                                                                                                                 |
| `GRAAL_MCP_INSTANCE_TYPE`       | plus petit de `GET /instance-types`             | `options.instance_type` des jobs créés                                                                                                                                                                                       |
| `GRAAL_MCP_INFRASTRUCTURE_ID`   | première de `GET /infrastructures`              | Infrastructure des runs (`run_job`, `rerun_run`, `run_workflow`), des planifications (`schedule_job`) et des espaces (`create_workspace`) ; sans elle, ces outils appellent `GET /infrastructures` et prennent la première   |
| `GRAAL_MCP_DEFAULT_TENANT`      | le seul tenant, s'il n'y en a qu'un             | Tenant d'une session qui n'en demande aucun (multi-tenant)                                                                                                                                                                   |
| `GRAAL_MCP_NOTIFY_TO`           | —                                               | Identifiants d'utilisateurs notifiés en plus du propriétaire (virgules)                                                                                                                                                      |
| `GRAAL_MCP_REQUIRE_BEARER`      | `0`                                             | `1` : exige le jeton de l'appelant                                                                                                                                                                                           |
| `GRAAL_MCP_HOST` / `_PORT`      | `127.0.0.1` / `7332`                            | Écoute HTTP                                                                                                                                                                                                                  |
| `GRAAL_MCP_ALLOWED_HOSTS`       | boucle locale (+ l'adresse d'écoute si précise) | Noms admis dans `Host` (virgules, port ignoré) ; **obligatoire** si l'écoute est `0.0.0.0`/`::` ; remplace les défauts                                                                                                       |
| `GRAAL_MCP_ALLOWED_ORIGINS`     | aucune                                          | Origines `https://…` admises dans `Origin` (virgules)                                                                                                                                                                        |
| `GRAAL_MCP_PUBLIC_URL`          | vide (OAuth coupé)                              | Origine publique `https://mcp.…` (hôte dans `ALLOWED_HOSTS`) : active le connecteur claude.ai (`/t/<tenant>/mcp`, métadonnées)                                                                                               |
| `GRAAL_MCP_OAUTH_CLIENT_ID`     | `graal-ui`                                      | Client public Keycloak rendu par `/register`                                                                                                                                                                                 |
| `GRAAL_MCP_OAUTH_REDIRECT_URIS` | aucune                                          | Rappels exacts en plus de ceux de claude.ai / claude.com (https ou boucle locale, sans joker)                                                                                                                                |
| `GRAAL_MCP_MAX_BODY_BYTES`      | `1048576`                                       | Taille maximale d'un corps de requête ; au-delà, 413                                                                                                                                                                         |
| `GRAAL_MCP_NOTIFY`              | `1`                                             | `0` : n'envoie plus de notification (ne pas faire en démo)                                                                                                                                                                   |
| `GRAAL_MCP_ALLOW_DESTRUCTIVE`   | `0`                                             | `1` : enregistre les 7 outils destructifs (arrêt de run ou de backfill, suppression d'espace de travail, de session, de déclencheur et de fichiers). Toute autre valeur que `0`/`1`/`true`/`false` fait échouer le démarrage |
| `GRAAL_MCP_METRICS_PORT`        | vide (aucun listener)                           | Port du listener Prometheus `GET /metrics`, séparé de `GRAAL_MCP_PORT` (refusé s'il lui est égal)                                                                                                                            |
| `GRAAL_MCP_TRACE_SAMPLE_RATIO`  | `0.1`                                           | Part des appels d'outils dont le `traceparent` propagé à graal-api est marqué échantillonné (0 à 1)                                                                                                                          |
| `GRAAL_AGENT_MODEL`             | modèle par défaut de la passerelle              | Alias de modèle des agents intégrés (`run_agent`, `pnpm agent`) quand l'appel n'en nomme pas                                                                                                                                 |
| `GRAAL_AGENT_LLM_URL`           | — (la passerelle graal)                         | **Banc d'essai** : un serveur compatible OpenAI sur la boucle locale (ex. `http://127.0.0.1:11435/v1`) ; refusée hors loopback ; contourne budget, masquage et journal                                                       |
| `GRAAL_AGENT_LLM_KEY`           | —                                               | Clé éventuelle de ce serveur local                                                                                                                                                                                           |

Voir [`.env.example`](.env.example). **Aucun secret dans git** : les valeurs réelles vivent dans
Infisical ou dans un `.env` local gitignoré.

## Relevé du 2026-11-05 : orchestration et ADR 0102 contre le vrai graal-api (k3d)

`dev/smoke/orchestration.sh mcp` (`test/live-orchestration.test.ts`, pile `orchestration.sh up`, k3s v1.31.14,
graal-api construit depuis `main`) : **17/17 outils verts, 13 tests**. Les 10 d'orchestration (`schedule_workflow`,
`schedule_job`, `get_workflow_run_steps`, backfills, déclencheurs) et, ajoutés ce jour, `validate_workflow` (niveaux ;
dépendance inconnue signalée), `create_workflow` (paramètre déclaré), `run_workflow` (`parameters`),
`decide_workflow_step` (sorties `rows`/`files`, `for_each` de 2 éléments sous verrou, approbation), `update_workflow`
(par nom, même workflow), `get_workflow_revisions` (la révision 1 garde l'ancienne condition) et `cancel_workflow_run`
(une approbation `forbid_self_approval` refusée en 403 au lanceur, puis le run annulé → `killed`).
**Défaut trouvé et corrigé** : `cancel_workflow_run` rendait 501 — `PATCH /workflows/{id}/runs/{id}` déclarait
`jobrun+json` en réponse, la route n'acceptait que `workflowrun+json`, la requête conforme tombait au repli du contrat.
La route accepte désormais les deux, et `OpenApiContractCoverageTest` envoie chaque type 2xx déclaré en `Accept`.

## Vérifier

```bash
pnpm -C web/apps/mcp typecheck
pnpm -C web/apps/mcp lint
pnpm -C web/apps/mcp test            # 756 tests (faux API, 2026-10-10) ; les suites live sont ignorées,
                                     # mais live-strict.test.ts LANCE live.test.ts contre le faux (voir plus bas)
pnpm -C web/apps/mcp build
pnpm -C web/apps/mcp exercise        # serveur construit + faux API, sur de vrais ports
                                     # (GRAAL_MCP_PORT / GRAAL_FAKE_API_PORT si 7332/7333 sont pris)

# contre le VRAI graal-api (stack dev/compose.yaml + API sur :8080) — le contrôle qui compte.
# ELLE ÉCRIT (un job créé, lancé, planifié, puis supprimé) : jamais sur une pile partagée sans accord.
GRAAL_MCP_CLIENT_SECRET=$GRAAL_SEED_CLIENT_SECRET GRAAL_MCP_LIVE_PROJECT_ID=<projet d'un utilisateur> \
GRAAL_MCP_LIVE_USER=platform-admin GRAAL_MCP_LIVE_PASSWORD=$PLATFORM_ADMIN_PASSWORD \
  pnpm -C web/apps/mcp test:live     # tableau outil par outil, « N/12 outils verts », dettes déclarées

# les outils de l'ADR 0080 contre le VRAI graal-api : n'écrit rien, mais consomme des jetons du projet
# (variables dans l'en-tête de test/live-ia.test.ts : GRAAL_MCP_LIVE_RAG_INDEX_ID, _MODEL, _ENDPOINT_ID, _TABLE)
GRAAL_MCP_CLIENT_SECRET=… GRAAL_MCP_LIVE_PROJECT_ID=<projet où l'Application a /llm/use> \
  pnpm -C web/apps/mcp test:live:ia

# le smoke du preflight (scénario §6, contrôle 6), serveur MCP déjà lancé
GRAAL_MCP_SMOKE_PROJECT=previsions pnpm -C web/apps/mcp smoke
```

`test:live` est **strict** depuis le 2026-09-27 : toute erreur d'outil non attendue le fait
échouer (501 compris), et chaque outil doit rendre un **résultat métier** — le projet est visible
par `list_projects`, le run va jusqu'au succès et son journal porte la sortie du script, la planification
**déclenche** un run (cron quotidien à H+90 à 150 s, UTC), `get_costs` est non nul, un bucket a du
contenu. Les seuls refus admis sont attendus et au code exact du contrat (identifiant inconnu →
404), à deux **dettes déclarées** près (2026-09-29) : `get_run` sur un job inconnu rend 400
`JOB_NOT_FOUND`, et un bucket inconnu 400 `UNAUTHORIZED` — acceptés à ce statut et ce `code` exacts
seulement, affichés au tableau de fin (« dettes déclarées ») et portés par deux `it.todo`. Il échoue
enfin si les 12 outils d'origine (`live-tools.ts`) n'ont pas chacun un test vert, ou si le nettoyage échoue.
`GRAAL_MCP_LIVE_PROJECT_ID` est obligatoire ; attentes réglables (`GRAAL_MCP_LIVE_RUN_TIMEOUT_S`,
`GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S`, `GRAAL_MCP_LIVE_POLL_MS`, voir l'en-tête du fichier).

Que cette suite échoue vraiment est prouvé par `test/live-strict.test.ts` : il la lance dans un
vitest enfant contre le faux API, sain (→ code 0, 12/12) puis rendu défaillant une panne à la fois
(`list_jobs` 501, bucket 400, coûts à 0 €, planification muette, run 500, upload 500, 400 au lieu
de 404 hors dette, dette d'un autre `code`) → code 1, sur le test de l'outil fautif ; et la dette
exacte passe son test en s'affichant au tableau.

Codes de sortie de `smoke` (pour `dev/seed/preflight.sh`) : 0 vert · 1 `list_projects` en erreur ·
2 serveur MCP injoignable · 3 session refusée (tenant inconnu, jeton exigé) · 4 projet attendu absent.

### Ce que le faux modélise, et que les mocks de la console ne modélisent pas

`src/testing/fake-api.ts` reprend les identifiants et la mécanique « à états » des mocks MSW de la
console (`web/apps/console/src/mocks/db.ts`) — un run créé progresse `queued → running → succeeded`
selon le temps écoulé, sans minuterie — et, depuis le 2026-09-25, **les refus mesurés du vrai
backend** (`instanceType is mandatory`, `MISSING_OWNER`, 500 sans `identity_id`, `vars` objet).
Il y ajoute trois leviers dont l'acte 7 dépend :

- `fake.disable(operationId)` → l'opération répond `501 feature_disabled` ;
- `fake.respond(operationId, réponse)` → l'opération rend exactement cette réponse (un 400, des
  coûts à 0 €…) — c'est ainsi que `live-strict.test.ts` rejoue les faux verts de la revue ;
- `fake.revoke()` → l'API répond `403` (acte 7b, « et si je retire son rôle… ») ;
- `fake.breakKeycloak()` → le point de jeton refuse ;
- `fake.setRunTimings()` / `fake.simulateScheduler()` → un run qui aboutit vite, une planification
  cron qui se déclenche à la lecture suivante des runs. Cela prouve que la suite SAIT constater un
  déclenchement, pas que le vrai ordonnanceur en produira un.

`startFakeApi()` compte ses requêtes (`requests()`) : les tests des gardes prouvent ainsi qu'une
requête refusée n'atteint jamais l'API.

## Image

Un seul fichier (`build:standalone` inline tout, licences des 11 paquets tiers comprises) sur
`gcr.io/distroless/nodejs24-debian13:nonroot` (Debian 12 jusqu'au 2026-10-15), épinglé par digest : pas de shell, ni apt ni npm,
`USER 65532:65532`, code appartenant à root en lecture seule. L'image fixe `GRAAL_MCP_HOST=0.0.0.0`
et `GRAAL_MCP_REQUIRE_BEARER=1` ; `GRAAL_MCP_ALLOWED_HOSTS` n'a pas de défaut, et sans lui le serveur
refuse de démarrer.

```bash
pnpm -C web/apps/mcp build:standalone
docker build -t graal-mcp:dev web/apps/mcp
docker run --rm --read-only --cap-drop ALL --security-opt no-new-privileges -p 127.0.0.1:17340:7332 \
  -e GRAAL_MCP_ALLOWED_HOSTS=localhost,127.0.0.1 \
  -e GRAAL_MCP_TENANTS='[{"tenant":"energie-demo","realm":"energie-demo","clientId":"agent-mcp"}]' \
  graal-mcp:dev
curl -s http://127.0.0.1:17340/healthz   # {"status":"ok","server":"graal","version":"0.1.0","tools":12}
```

Mesuré le 2026-09-27 (image locale, sans push) : processus en UID/GID 65532 (`docker top`), pas de
`/bin/sh`, `/healthz` 200 et santé Docker `healthy`, Host étranger 403, Origin étrangère 403,
corps de 1 Mio + 1 → 413, sans jeton → 401. Le déploiement (chart `mcp.<domaine>`, pipeline
d'image) reste à faire (C15).

## Connecter un agent

Le `.mcp.json` à la racine du dépôt référence le serveur en **HTTP loopback** : Claude ne voit
qu'une URL et le tenant demandé ; les identifiants restent dans l'environnement du processus
serveur, lancé à part.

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

Geste du lundi matin, dans l'ordre : lancer le serveur (`start:http`, variables ci-dessus) →
`pnpm -C web/apps/mcp smoke` vert → ouvrir Claude Code dans le dépôt, conversation neuve →
`/mcp` montre `graal` connecté, 137 outils (144 avec `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`) → autoriser `mcp__graal` (`/permissions`) → coller le
prompt de `docs/strategie/demo-acte-7-prompts.md`.

**claude.ai** : Paramètres › Connecteurs › Ajouter un connecteur personnalisé, URL
`https://mcp.<domaine>/t/<tenant>/mcp`, aucun identifiant client (le panneau « Connecter un agent » de la console donne l'adresse
du tenant courant, et `graal-ui` si claude.ai en réclame un). Voir « Connecteur claude.ai » plus haut.

En mode « jeton présenté » (l'agent apporte son jeton), ajouter `"Authorization": "Bearer ${GRAAL_MCP_BEARER}"`
dans `headers` : le tenant vient alors du realm du jeton.

## Ce qui n'est pas vérifié

- **Les 10 outils de la gouvernance du catalogue, et les quatre outils enrichis** (`get_table`,
  `search_catalog`, `list_catalog`, `set_table_description`, 2026-10-19) n'ont été joués que contre le faux
  (`src/testing/fake-catalog.ts`), écrit d'après le contrat 929e8437 : aucune de ces routes n'est servie par un
  graal-api déployé à cette date. Notamment non éprouvés : la forme réelle de `metadata.quality_status`, le
  `qualified_name` rendu pour un locataire dont le nom porte un tiret, et le statut 200 de `synchronizeLayer`
  pour une couche `iceberg` encore inexistante. Chaîne live prête : `test/live-catalog.test.ts`.
- **Les 11 outils du lot L07** (`list_connections`, `test_connection`, `inspect_connection`,
  `create_connection`, `search_catalog`, `list_lineage_datasets`, `get_lineage`, `get_run_lineage`,
  `get_run_quality`, `get_preview`, `preview_lowcode_step`, 2026-10-10) n'ont été joués que contre le faux
  (`src/testing/fake-data.ts`), écrit d'après le contrat et les gestionnaires du backend
  (`DataConnectionHandler`, `LineageHandler`, `LowCodePreviewManager`). **Écart relevé** : le mutator de
  `@graal/api` ne lit aucun corps de **202** (`readBody`), or `createLowCodePreview` en rend un ;
  `preview_lowcode_step` relit le flux lui-même (`acceptedBody`) — à retirer quand le mutator lira les
  202 (propriétaire : `packages/api`).
- **Les 9 outils de l'orchestration** : éprouvés contre le VRAI `graal-api` le 2026-10-10 à 23:01 UTC
  (`dev/smoke/orchestration.sh mcp`, image de la branche `complet/orchestration`, locataire `orch-demo`
  sur k3d, jeton présenté d'un utilisateur) : 10/10 verts — `schedule_workflow` pose puis remplace le
  `/schedule` d'un workflow (fuseau, infrastructure et `catch_up` gardés, relus par `GET /workflows/{id}`),
  `schedule_job` relu par `GET /jobs/{id}`, tentatives d'étape d'un run réel (b#1 échouée, b#2 réussie),
  backfill de workflow 2/2 puis backfill de job annulé, déclencheurs webhook et fin de run, appel signé
  au webhook → 202, même livraison → 200, mal signé → 401, après suppression → 401. **Non éprouvé** :
  le mode Application (jeton machine) sur ces outils, et l'URL publique du webhook vue de l'extérieur
  (rejeu du 2026-10-11 14:05 : l'API rend `hook_url` = `https://app.graal.localhost/api/v1/triggers/…/hooks`,
  l'hôte `app.` du chart, que `create_trigger` reprend ; l'appel signé du test vise l'API locale).

- **Les 12 outils de l'ADR 0080 et la gouvernance** (2026-10-10) ne sont prouvés que contre le faux
  (`src/testing/fake-ai.ts` : `tools-ia.test.ts`, `agents.test.ts`). `test/live-ia.test.ts` est
  écrite, **jamais exécutée** contre graal-api : c'est à rejouer sur k3d. La boucle complète
  202 → décision d'un humain ré-authentifié → rejeu `X-Graal-Approval` n'est pas automatisable côté
  MCP (elle demande la console) ; le faux calcule l'empreinte sur le corps JSON re-sérialisé, le vrai
  sur les octets reçus — identiques tant que l'outil construit le même objet, ce qui est le cas de
  toutes les écritures actuelles (pas d'horodatage ni d'aléa dans les corps), mais non mesuré en réel.
- **Les agents intégrés sur la vraie passerelle** : la boucle n'a tourné qu'avec le faux modèle
  scripté et, une fois, avec `qwen2.5:0.5b` en direct (voir l'essai ci-dessus), jamais à travers
  `POST /llm/v1/chat/completions` de graal-api (politique d'agent, budget, masquage).

- **Les 38 outils ajoutés par l'ADR 0022** (dont `list_audit_actions` et `get_experiment`, ajoutés au report du 2026-10-02) n'ont été joués que contre le faux `graal-api`
  (`test/tools-more.test.ts`, `scripts/exercise.ts`). Les formes viennent du contrat et des
  gestionnaires du backend (`WorkflowManager`, `WorkspaceManager`, `CodeHandler`…), pas d'un appel
  réel. En particulier : l'aiguillage `GET /buckets/{id}/data?download` selon l'`Accept`, la forme de
  `GET /jobs/{id}/runs/{runId}/files`, la forme des métriques d'une expérience (`getExperimentById`),
  l'en-tête `X-Cursor` de `GET /audit/actions` (le rôle `/audit/read` de l'agent est posé par le seed, étape « application »), et la
  réponse du moteur low-code derrière `POST /code?download`.
- **Les trois outils du 2026-10-10** (`get_costs_by_project`, `export_audit_actions`,
  `list_identity_providers`) et les filtres `actor` / `kind` de `list_audit_actions` n'ont été joués
  que contre le faux ; leurs formes viennent de `merged.yaml` et des gestionnaires du backend
  (`CostHandler.findCostsByProject`, `AuditActionHandler.exportAuditActions`,
  `IdentityProviderHandler`), pas d'un appel réel. Le montant de `ProjectCost` est lu en nombre ou en
  chaîne (un `BigDecimal` sérialisé en texte) : la forme réelle n'est pas mesurée. `list_identity_providers`
  ne recopie jamais `client_secret` (le backend le descelle à la lecture) et le filet masque une clé
  `bind_credential` de `metadata` ; sans `/tenant/admin` ni `/identity-provider/read`, le backend rend une
  liste **vide**, pas un 403.
- **`get_costs` et `list_usages` d'un projet** envoyaient `for=<id>`, que le backend refuse (400
  `WRONG_TYPE_PARAMETER` : `for` nomme la dimension) ; ils envoient `for=project&project=<id>` depuis
  le 2026-10-10. Prouvé contre le faux, qui refuse désormais l'ancienne forme comme le backend
  (`CostHandler.findCosts`, `UsageHandler.findUsages`) ; non rejoué sur une vraie pile.
- **La liste des opérations sans routeur** fait foi dans
  `backend/app/src/test/resources/contract/operations-sans-routeur.txt` (figée par
  `OpenApiContractCoverageTest`) ; `contract.test.ts` la lit d'abord, la copie de `test/fixtures/`
  (recopiée le 2026-10-02) ne sert qu'aux clones sparse. Elle ne voit pas les **ports sans
  adaptateur** (501 levé par le domaine, pas par le repli) : c'est ainsi que `get_metrics` est passé
  au travers sur la branche d'origine. Leur liste vit dans `backend/app/…/app/disabled/DisabledAdapters.java`.

- **La suite live stricte contre le vrai `graal-api`** : écrite et prouvée contre le faux
  (`live-strict.test.ts`), jamais rejouée sur une vraie pile (elle écrit). Attendu à la première
  exécution, d'après la revue : échecs sur `list_bucket_files` (400), `get_costs`
  (0 €), la planification (aucun run déclenché) et `get_run` d'un job inconnu (400 au lieu de 404).
- **L'admission PSA « restricted »** de l'image par un vrai cluster : seul l'équivalent Docker est
  mesuré (non-root numérique, `--read-only`, `--cap-drop ALL`, `no-new-privileges`).

- **`run_job` jusqu'au bout** : la création du run répond 500 tant qu'aucune infrastructure n'existe
  (chantier 12). Le suivi (`get_run`, `get_run_logs` avec `X-Cursor`) n'a donc jamais vu un vrai run.
- **`upload_code`** : 400 `TENANT_CONFIGURATION_ERROR` tant que le magasin de secrets des locataires
  n'est pas remplacé (chantier 11) — `POST /libraries` n'a jamais rendu de `BlobMetadata` réel.
- **La révocation (acte 7b)** : `graal-seed` porte `platform-admin`, que le RBAC ne peut pas
  retirer. À rejouer avec `agent-mcp` limité à `previsions` dès qu'il existe.
- **Le tenant `energie-demo`** : tout a été mesuré sur `graal-admin` (realm `admin`). Un realm tenant
  doit se comporter de même — c'est ce que le contrat dit, pas ce qui a été vu.
- **Le badge dans la console** : la notification arrive bien dans `GET /notifications` du
  propriétaire du projet (mesuré), mais le fil « Agents » qui l'affiche est au chantier 13. Le
  backend garde ces notifications **en mémoire** (`NotificationManager`, `static Map`) : un
  redémarrage de `graal-api` les efface.
- **Le contrat figé de `web/packages/api/contract/merged.yaml` diffère** de celui du backend.
  Les outils sont vérifiés contre celui du backend, qui fait foi.

## Profil lecture seule (`?profile=read`)

Ajouter `?profile=read` à l'URL MCP (`/mcp` ou `/t/<tenant>/mcp`) n'expose que les outils en lecture seule non destructifs ; il ne fait que restreindre. Valeur inconnue : 400. Usage : agents d'autres produits (Choregos, parcours « Talk to your data », voir `docs/strategie/parcours-talk-to-your-data.md`).
