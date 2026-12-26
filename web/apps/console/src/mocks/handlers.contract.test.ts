// SPDX-License-Identifier: Apache-2.0
import { getResponse, type RequestHandler } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { JOBS, RUN } from '@/features/design-lab/fixtures';
import act3 from '@/features/editor/fixtures/acte3.dag.json';
import { toCreatePayload, toEditPayload } from '@/features/data/catalog/catalog-forms';
import * as mlForms from '@/features/ml/ml-forms';
import { stageTransition } from '@/features/ml/models/model-stage';
import { jobDefaults, LOWCODE_DAG_KEY, toJobPayload } from '@/features/jobs/job-types';
import { addTask, taskKey, toWorkflowPayload } from '@/features/workflows/workflow-tasks';
import { toJsonPatch } from '@graal/api';
import { findOperation, missingRequiredQuery, requestSchema, responseSchema, validate } from '@/test/openapi';
import * as accessForms from '@/features/access/access-forms';
import { resetAccessDb } from './access-db';
import { resetAdminDb } from './admin-db';
import { resetAuditDb } from './audit-db';
import { resetBillingDb } from './billing-db';
import { billingCases, BILLING_CONTRACT_DEFECTS } from './handlers.contract.billing';
import { resetStyleDb, seedLogo, seedStyle } from './style-handlers';
import { resetSecretStoreDb } from './secret-store-handlers';
import { secretStoreCases } from './handlers.contract.secret-store';
import { resetKerberosDb } from './kerberos-handlers';
import { kerberosCases } from './handlers.contract.kerberos';
import { kerberosK2Cases } from './handlers.contract.kerberos-k2';
import { resetKerberosK2Db } from './kerberos-k2-handlers';
import { resetScimDb } from './scim-handlers';
import { scimCases } from './handlers.contract.scim';
import { resetPersonalTokensDb } from './personal-tokens-handlers';
import { personalTokenCases } from './handlers.contract.personal-tokens';
import { resetMfaDb } from './mfa-handlers';
import { l5Cases, L5_CONTRACT_DEFECTS } from './handlers.contract.l5';
import { l07Cases, L07_CONTRACT_DEFECTS } from './handlers.contract.l07';
import { catalogueCases } from './handlers.contract.catalog';
import { resetCatalogueDb } from './catalog-db';
import { socialCases, SOCIAL_CONTRACT_DEFECTS } from './handlers.contract.social';
import { orchestrationCases } from './handlers.contract.orchestration';
import { workflowsCases, WORKFLOWS_CONTRACT_DEFECTS } from './handlers.contract.workflows';
import { bindingsCases, BINDINGS_CONTRACT_DEFECTS } from './handlers.contract.bindings';
import { alertsCases } from './handlers.contract.alerts';
import { discrepanciesCases, DISCREPANCIES_CONTRACT_DEFECTS } from './handlers.contract.gaps';
import {
  managedWarehouseCases,
  MANAGED_WAREHOUSE_CONTRACT_DEFECTS,
} from './handlers.contract.managed-warehouses';
import { datastoreCases, DATASTORE_CONTRACT_DEFECTS } from './handlers.contract.data-stores';
import { resetDatastoreDb } from './datastore-handlers';
import { resetAlertsMock } from './alerts-handlers';
import { resetOrchestrationMock } from './orchestration-handlers';
import { aiCases } from './handlers.contract.ai';
import { resetAiDb } from './ai-db';
import { resetL07Db } from './l07-db';
import { resetSocialDb } from './social-db';
import { resetDataDb } from './data-db';
import { resetDb } from './db';
import { MOCK_EXPERIMENT_ID, MOCK_MODEL_ID, mlDb, resetMlDb } from './ml-db';
import { resetWorkloadsDb } from './workloads-db';
import { AGENT_ASSIGNMENT_ID, handlers, MOCK_PROJECT_ID } from './handlers';

/**
 * The MSW mocks must not make anything up: each response they return is validated against the
 * contract of the **backend** (`backend/protocol/src/main/resources/merged.yaml`), media type included.
 *
 * Three guards:
 *   1. each handler corresponds to an operation that exists in the contract;
 *   2. each handler is exercised by at least one case below (a handler added without a case makes
 *      the test fail — the mocks cannot grow without being validated);
 *   3. each case: expected status, media type declared for that status, body conforming to the schema,
 *      and REQUEST body conforming too (what the console sends).
 */
const API = '/api/v1';
const ORIGIN = 'http://localhost:3000';
const JOB = JOBS[0]!.id;
const OTHER_JOB = JOBS[1]!.id;
const WORKFLOW = 'wf_conso_daily';
const WORKFLOW_RUN = 'wfr_conso_42';
const BUCKET = 'bkt_energie_demo';
const WAREHOUSE = 'dwh_trino_conso';
const EXPERIMENTS = `/projects/prj_conso/experiments`;
const EXPERIMENT = `${EXPERIMENTS}/${MOCK_EXPERIMENT_ID}`;
const MODEL = `/models/${MOCK_MODEL_ID}`;
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
/** A TENANT color (data of `Style.metadata`), not an interface color: `#` + 6 digits. */
const tenantColor = (digits: string) => `#${digits}`;

type Case = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  /** Raw body (a PNG, an SVG): sent as is, without `JSON.stringify`. */
  raw?: string;
  contentType?: string;
  /** `Accept` of the request; by default that of the client (`application/*+json`). */
  accept?: string;
  /** Extra headers (`X-Cursor` of a timeline). */
  headers?: Record<string, string>;
  /**
   * Multipart body (`uploadFile`), one part per entry. Hand-encoded: under jsdom, the global
   * `FormData` (jsdom) and Node's `Request` (undici) do not understand each other.
   */
  parts?: { name: string; filename: string; type: string; content: string }[];
  tenant?: string;
  /** Mock state to set before the request (after the reset). */
  setup?: () => void;
  status: number;
};

const CASES: Case[] = [
  { name: 'lookup tenant', method: 'GET', path: '/tenants/energie-demo', status: 200 },
  { name: 'lookup unknown tenant', method: 'GET', path: '/tenants/unknown', status: 404 },
  { name: 'tenants', method: 'GET', path: '/tenants', status: 200 },
  { name: 'add-on modules', method: 'GET', path: '/modules', status: 200 },
  { name: 'me', method: 'GET', path: '/me', status: 200 },
  {
    name: 'permissions',
    method: 'GET',
    path: '/permissions',
    query: `resource_type=project&resource_id=${MOCK_PROJECT_ID}&principal_type=user&principal_id=usr_camille`,
    status: 200,
  },
  { name: "types d'instance", method: 'GET', path: '/instance-types', status: 200 },
  { name: 'infrastructures (one, global)', method: 'GET', path: '/infrastructures', status: 200 },
  {
    name: 'infrastructures (several)',
    method: 'GET',
    path: '/infrastructures',
    tenant: 'graal-admin',
    status: 200,
  },
  { name: 'graphs', method: 'GET', path: '/graphs', status: 200 },
  {
    name: 'create a graph',
    method: 'POST',
    path: '/graphs',
    body: { name: 'trial', type: 'lowcode', metadata: { flow: { nodes: [], edges: [] } } },
    contentType: vnd('graph'),
    status: 201,
  },
  { name: 'graph', method: 'GET', path: '/graphs/gph_conso', status: 200 },
  {
    name: 'edit a graph',
    method: 'PATCH',
    path: '/graphs/gph_conso',
    body: [{ op: 'replace', path: '/name', value: 'conso-regionale-v2' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a graph', method: 'DELETE', path: '/graphs/gph_meteo', status: 204 },
  { name: 'roles', method: 'GET', path: '/roles', status: 200 },
  { name: 'role', method: 'GET', path: '/roles/rol_project_owner', status: 200 },
  { name: 'role permissions', method: 'GET', path: '/roles/rol_project_owner/permissions', status: 200 },
  {
    name: 'create a role',
    method: 'POST',
    path: '/roles',
    body: { name: 'Data Steward', description: 'Catalogue.' },
    contentType: vnd('role'),
    status: 201,
  },
  { name: 'permission catalogue', method: 'GET', path: '/permissions/catalog', status: 200 },
  {
    name: 'the permissions of a built-in role are not replaced',
    method: 'PUT',
    path: '/roles/rol_job_reader/permissions',
    body: ['/project/read'],
    contentType: 'application/json',
    status: 400,
  },
  { name: 'delete a role', method: 'DELETE', path: '/roles/rol_job_reader', status: 202 },
  { name: 'assignments', method: 'GET', path: '/assignments', status: 200 },
  { name: 'assignment', method: 'GET', path: `/assignments/${AGENT_ASSIGNMENT_ID}`, status: 200 },
  {
    name: 'create an assignment',
    method: 'POST',
    path: '/assignments',
    body: {
      resource_type: 'project',
      resource_id: MOCK_PROJECT_ID,
      principal_type: 'user',
      principal_id: 'usr_yanis',
      role_id: 'rol_project_reader',
    },
    contentType: vnd('assignment'),
    status: 201,
  },
  { name: 'revoke', method: 'DELETE', path: `/assignments/${AGENT_ASSIGNMENT_ID}`, status: 202 },
  { name: 'audit', method: 'GET', path: '/auditlogs', status: 200 },
  { name: 'identities', method: 'GET', path: '/identities', status: 200 },
  { name: 'users', method: 'GET', path: '/users', status: 200 },
  { name: 'notifications', method: 'GET', path: '/notifications', status: 200 },
  {
    name: 'send a notification',
    method: 'POST',
    path: '/notifications',
    body: { icon: 'agent', to: 'usr_camille', subject: 'run', body: 'lancé', vars: { actor: 'agent-mcp' } },
    contentType: vnd('notification'),
    status: 201,
  },
  { name: 'workflow stats', method: 'GET', path: `/workflows/${WORKFLOW}/stats`, status: 200 },
  {
    name: 'Oozie import, dry run (ADR 0105, H5)',
    method: 'POST',
    path: '/projects/prj_conso/imports/oozie',
    body: { workflow_xml: '<workflow-app name="w"><start to="a"/></workflow-app>', dry_run: true },
    contentType: 'application/json',
    accept: vnd('oozieimport'),
    status: 200,
  },
  {
    name: 'Oozie import, applied',
    method: 'POST',
    path: '/projects/prj_conso/imports/oozie',
    body: {
      workflow_xml: '<workflow-app name="w"><start to="a"/></workflow-app>',
      instance_type: 'Standard_General_G4_v1',
      identity_id: 'idt_agent_mcp',
      dry_run: false,
    },
    contentType: 'application/json',
    accept: vnd('oozieimport'),
    status: 201,
  },
  {
    name: 'Oozie import, XML refused',
    method: 'POST',
    path: '/projects/prj_conso/imports/oozie',
    body: { workflow_xml: 'not xml', dry_run: true },
    contentType: 'application/json',
    status: 400,
  },
  {
    name: 'workflow run events',
    method: 'GET',
    path: `/workflows/${WORKFLOW}/runs/${WORKFLOW_RUN}/events`,
    status: 200,
  },
  {
    name: 'workflow run',
    method: 'GET',
    path: `/workflows/${WORKFLOW}/runs/${WORKFLOW_RUN}`,
    status: 200,
  },
  {
    name: 'stop a workflow run',
    method: 'PATCH',
    path: `/workflows/${WORKFLOW}/runs/wfr_conso_43`,
    body: [{ op: 'replace', path: '/status', value: 'killed' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'delete a workflow run',
    method: 'DELETE',
    path: `/workflows/${WORKFLOW}/runs/${WORKFLOW_RUN}`,
    status: 204,
  },
  { name: 'workflow runs', method: 'GET', path: `/workflows/${WORKFLOW}/runs`, status: 200 },
  {
    name: 'run a workflow',
    method: 'POST',
    path: `/workflows/${WORKFLOW}/runs`,
    body: { infrastructure_id: 'inf_graal_run' },
    contentType: vnd('workflowrun'),
    status: 201,
  },
  { name: 'workflow', method: 'GET', path: `/workflows/${WORKFLOW}`, status: 200 },
  {
    name: 'edit a workflow',
    method: 'PATCH',
    path: `/workflows/${WORKFLOW}`,
    body: [{ op: 'replace', path: '/description', value: 'Daily.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a workflow', method: 'DELETE', path: '/workflows/wf_conso_hebdo', status: 204 },
  { name: 'costs of a job', method: 'GET', path: '/costs', query: `for=job&job=${JOB}`, status: 200 },
  {
    name: 'create a project',
    method: 'POST',
    path: '/projects',
    body: { name: 'new-project', badge: 'primary' },
    contentType: vnd('project'),
    status: 201,
  },
  { name: 'project workflows', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}/workflows`, status: 200 },
  {
    name: 'create a workflow',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/workflows`,
    body: { name: 'trial', schedule: { type: 'once' } },
    contentType: vnd('workflow'),
    status: 201,
  },
  {
    // Body of the REAL `toWorkflowPayload`: a job, then a script that depends on it (act 4).
    name: 'create a two-step workflow',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/workflows`,
    body: toWorkflowPayload(
      (() => {
        const values = {
          name: 'conso-checked',
          scheduleType: 'cron',
          cronExpression: '0 6 * * *',
          ...addTask({}),
        };
        const withSecond = { ...values, ...addTask(values) };
        return {
          ...withSecond,
          [taskKey(1, 'Name')]: 'ingestion',
          [taskKey(1, 'Ref')]: JOB,
          [taskKey(2, 'Name')]: 'verification',
          [taskKey(2, 'Kind')]: 'script',
          [taskKey(2, 'Script')]: ['test -n "$(ls /workspace)"'],
        };
      })(),
    ),
    contentType: vnd('workflow'),
    status: 201,
  },
  { name: 'job stats', method: 'GET', path: `/jobs/${JOB}/stats`, status: 200 },
  {
    name: 'edit a job',
    method: 'PATCH',
    path: `/jobs/${JOB}`,
    body: [{ op: 'replace', path: '/timeout_seconds', value: 1800 }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'job', method: 'GET', path: `/jobs/${JOB}`, status: 200 },
  { name: 'projects', method: 'GET', path: '/projects', status: 200 },
  {
    name: 'projects of a new tenant',
    method: 'GET',
    path: '/projects',
    tenant: 'northern-council',
    status: 200,
  },
  { name: 'project', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}`, status: 200 },
  { name: 'unknown project', method: 'GET', path: '/projects/prj_unknown', status: 404 },
  { name: 'project jobs', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}/jobs`, status: 200 },
  // 2026-11-06 — "Used by" of secrets: all the tenant's jobs, `secrets` included.
  { name: 'tenant jobs', method: 'GET', path: '/jobs', query: 'page=0&size=200', status: 200 },
  {
    name: 'tenant jobs (empty)',
    method: 'GET',
    path: '/jobs',
    tenant: 'northern-council',
    status: 200,
  },
  // Body produced by the wizard's REAL `toJobPayload`: what the console will send.
  {
    name: 'create a python job (proven type)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('python'),
      name: 'trial-python',
      module: 'main',
      scheduleType: 'cron',
      cronExpression: '0 6 * * *',
      infrastructureId: 'inf_graal_run',
      libraries: ['libs/tools.whl'],
    }),
    contentType: vnd('job'),
    status: 201,
  },
  // Proven on the bench on 2026-11-05 (ADR 0105, dev/smoke/types-plateforme-banc.sh): the mock creates it.
  {
    name: 'create a kafka-mirror job (proven: 201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, { ...jobDefaults('kafka-mirror'), name: 'trial-kafka-mirror' }),
    contentType: vnd('job'),
    status: 201,
  },
  // ADR 0110: a dlt pipeline pulled from git, proven on dev on 2026-11-09 (run ef417a78).
  {
    name: 'create a dlt job (201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('dlt'),
      name: 'trial-dlt',
      repositoryUrl: 'https://git.example.com/data/pipelines.git',
      dltModule: 'pipelines.entra',
    }),
    contentType: vnd('job'),
    status: 201,
  },
  // Proven since 2026-11-04 (register §0): the graph DAG goes out in `options.definition`.
  {
    name: 'create a low-code job (201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('lowcode'),
      name: 'trial-lowcode',
      definition: 'gph_conso',
      [LOWCODE_DAG_KEY]: act3,
    }),
    contentType: vnd('job'),
    status: 201,
  },
  // Turnkey Sqoop (ADR 0071): `connection_id` in the contract; the definition passes, then the 501 of the type.
  {
    name: 'create a sqoop job on a project connection (201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('apachesqoop'),
      name: 'import-conso',
      connectionId: 'cnx_pg_conso',
      command: 'import --table conso --hive-import --hive-table demo.conso',
    }),
    contentType: vnd('job'),
    status: 201,
  },
  {
    name: 'create a sqoop job on a connection with --connect (400)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('apachesqoop'),
      name: 'import-conso',
      connectionId: 'cnx_pg_conso',
      command: 'import --connect jdbc:postgresql://pg/conso --table conso',
      passwordEnv: 'PG_PASSWORD',
    }),
    contentType: vnd('job'),
    status: 400,
  },
  { name: 'project stats', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}/stats`, status: 200 },
  {
    name: 'latest project runs',
    method: 'GET',
    path: `/projects/${MOCK_PROJECT_ID}/runs`,
    query: 'number=50',
    status: 200,
  },
  { name: 'job runs', method: 'GET', path: `/jobs/${JOB}/runs`, status: 200 },
  {
    name: 'run a job',
    method: 'POST',
    path: `/jobs/${OTHER_JOB}/runs`,
    body: { infrastructure_id: 'inf_graal_run' },
    contentType: vnd('jobrun'),
    status: 201,
  },
  { name: 'run log', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/logs`, status: 200 },
  {
    name: 'live run log (SSE)',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/logs/stream`,
    accept: 'text/event-stream',
    status: 200,
  },
  {
    name: 'full run log (text)',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/logs/download`,
    accept: 'text/plain',
    status: 200,
  },
  { name: 'run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}`, status: 200 },
  { name: 'run events', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/events`, status: 200 },
  { name: 'run measures', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/measures`, status: 200 },
  {
    name: 'measures of an unknown run',
    method: 'GET',
    path: `/jobs/${JOB}/runs/run_unknown/measures`,
    status: 404,
  },
  { name: 'measure names of the job', method: 'GET', path: `/jobs/${JOB}/measures`, status: 200 },
  {
    name: 'series of one job measure',
    method: 'GET',
    path: `/jobs/${JOB}/measures/dbt.rows_affected`,
    query: 'from=2026-09-01T00:00:00Z',
    status: 200,
  },
  { name: 'run report', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/report`, status: 200 },
  {
    name: 'report of an unknown run',
    method: 'GET',
    path: `/jobs/${OTHER_JOB}/runs/run_unknown/report`,
    status: 404,
  },
  {
    name: 'run metric',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/metrics`,
    query: 'metric=cpu&from=2026-09-24T09:00:00Z&to=2026-09-24T10:00:00Z',
    status: 200,
  },
  { name: 'run files', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/files`, status: 200 },
  {
    name: 'run file',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/files/${encodeURIComponent('curated/conso_temperature/year=2024/part-00000-8f2c.snappy.parquet')}`,
    status: 200,
  },
  {
    name: 'cancel a run',
    method: 'PATCH',
    path: `/jobs/${JOB}/runs/${RUN.id}`,
    body: [{ op: 'replace', path: '/status', value: 'killed' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },

  // --- lot L2: Data --------------------------------------------------------
  // Buckets and explorer (`findBuckets`, `getDataFiles`, `downloadFile`, `uploadFile`, `deleteFiles`).
  { name: 'buckets', method: 'GET', path: '/buckets', status: 200 },
  {
    name: 'buckets of a new tenant',
    method: 'GET',
    path: '/buckets',
    tenant: 'northern-council',
    status: 200,
  },
  { name: 'bucket', method: 'GET', path: `/buckets/${BUCKET}`, status: 200 },
  { name: 'managed bucket', method: 'GET', path: '/buckets/bkt_models', status: 200 },
  { name: 'unknown bucket', method: 'GET', path: '/buckets/bkt_unknown', status: 404 },
  {
    name: 'bucket folders',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: 'path=raw%2F',
    status: 200,
  },
  {
    name: 'bucket files',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `path=${encodeURIComponent('curated/conso_temperature/year=2024/')}`,
    status: 200,
  },
  {
    // `Accept: application/octet-stream`: otherwise the backend router LISTS instead of downloading.
    name: 'download a file',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `download&path=${encodeURIComponent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv')}`,
    accept: 'application/octet-stream',
    status: 200,
  },
  {
    // `Range` (2026-10-30): 206 + `Content-Range`, the first 512 KiB of a text preview.
    name: 'a range of a file',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `download&path=${encodeURIComponent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv')}`,
    accept: 'application/octet-stream',
    headers: { Range: 'bytes=0-524287' },
    status: 206,
  },
  {
    // A range outside the object: 416, `Content-Range: bytes */size`, without body.
    name: 'a range outside the file',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `download&path=${encodeURIComponent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv')}`,
    accept: 'application/octet-stream',
    headers: { Range: 'bytes=999999999-' },
    status: 416,
  },
  {
    name: 'upload a file',
    method: 'POST',
    path: `/buckets/${BUCKET}/data`,
    query: 'path=raw%2F',
    accept: '*/*',
    parts: [{ name: 'filename', filename: 'trial.csv', type: 'text/csv', content: 'a;b\n1;2\n' }],
    status: 201,
  },
  {
    name: 'delete a file',
    method: 'DELETE',
    path: `/buckets/${BUCKET}/data`,
    query: 'path=README.md',
    status: 202,
  },
  // Catalog: layers > databases > tables > fields, bodies produced by the REAL `toCreatePayload`.
  { name: 'layers', method: 'GET', path: '/layers', status: 200 },
  {
    name: 'layers of a new tenant',
    method: 'GET',
    path: '/layers',
    tenant: 'northern-council',
    status: 200,
  },
  {
    name: 'create a layer',
    method: 'POST',
    path: '/layers',
    body: toCreatePayload('layer', { technicalName: 'gold', name: 'Gold', description: 'Agrégats publiés.' }),
    contentType: vnd('layer'),
    status: 201,
  },
  { name: 'layer', method: 'GET', path: '/layers/raw', status: 200 },
  { name: 'unknown layer', method: 'GET', path: '/layers/unknown', status: 404 },
  {
    name: 'edit a layer',
    method: 'PATCH',
    path: '/layers/curated',
    body: [{ op: 'replace', path: '/description', value: 'Données préparées.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a layer', method: 'DELETE', path: '/layers/curated', status: 202 },
  { name: 'databases', method: 'GET', path: '/layers/raw/databases', status: 200 },
  {
    name: 'create a database',
    method: 'POST',
    path: '/layers/raw/databases',
    body: toCreatePayload('database', { technicalName: 'meteo', name: '', description: '' }),
    contentType: vnd('database'),
    status: 201,
  },
  { name: 'database', method: 'GET', path: '/layers/raw/databases/energie_demo', status: 200 },
  {
    name: 'edit a database',
    method: 'PATCH',
    path: '/layers/raw/databases/energie_demo',
    body: [{ op: 'replace', path: '/name', value: 'Énergie (démo)' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'delete a database',
    method: 'DELETE',
    path: '/layers/curated/databases/energie_demo',
    status: 202,
  },
  { name: 'tables', method: 'GET', path: '/layers/raw/databases/energie_demo/tables', status: 200 },
  {
    name: 'create a table',
    method: 'POST',
    path: '/layers/curated/databases/energie_demo/tables',
    body: toCreatePayload('table', {
      technicalName: 'conso_monthly',
      name: '',
      description: 'Vue monthly.',
      uri: 's3://energie-demo/curated/conso_monthly/',
      tableType: 'file',
      format: 'iceberg',
    }),
    contentType: vnd('table'),
    status: 201,
  },
  { name: 'table', method: 'GET', path: '/layers/raw/databases/energie_demo/tables/eco2mix', status: 200 },
  {
    // JSON Patch produced by the REAL definition form (complete object → `toJsonPatch`).
    name: 'edit a table',
    method: 'PATCH',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix',
    body: toJsonPatch(
      { technical_name: 'eco2mix', name: 'eco2mix', format: 'parquet' },
      toEditPayload(
        'table',
        { technical_name: 'eco2mix', name: 'eco2mix', format: 'parquet' },
        {
          name: 'éCO2mix',
          description: 'Moyenne quotidienne.',
          uri: '',
          tableType: '',
          format: 'iceberg',
        },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'delete a table',
    method: 'DELETE',
    path: '/layers/raw/databases/energie_demo/tables/temperature',
    status: 202,
  },
  {
    name: 'fields',
    method: 'GET',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields',
    status: 200,
  },
  {
    name: 'create a field',
    method: 'POST',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields',
    body: toCreatePayload('field', {
      technicalName: 'stockage_batterie',
      name: '',
      description: 'Stockage par batteries, MW.',
      fieldType: 'double',
      nullable: true,
    }),
    contentType: vnd('field'),
    status: 201,
  },
  {
    name: 'field',
    method: 'GET',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields/consommation',
    status: 200,
  },
  {
    name: 'edit a field',
    method: 'PATCH',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields/consommation',
    body: [{ op: 'replace', path: '/nullable', value: false }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'delete a field',
    method: 'DELETE',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields/pompage',
    status: 202,
  },
  // SQL warehouses (paginated `findDataWarehouses`, detail, tables, migrations, log).
  { name: 'warehouses', method: 'GET', path: '/datawarehouses', query: 'page=0&size=20', status: 200 },
  { name: 'what to type into a BI tool', method: 'GET', path: '/me/sql-endpoint', status: 200 },
  {
    name: 'warehouses of a new tenant',
    method: 'GET',
    path: '/datawarehouses',
    query: 'page=0&size=20',
    tenant: 'northern-council',
    status: 200,
  },
  { name: 'warehouse', method: 'GET', path: `/datawarehouses/${WAREHOUSE}`, status: 200 },
  { name: 'unknown warehouse', method: 'GET', path: '/datawarehouses/dwh_unknown', status: 404 },
  { name: 'warehouse tables', method: 'GET', path: `/datawarehouses/${WAREHOUSE}/tables`, status: 200 },
  {
    name: 'warehouse migrations',
    method: 'GET',
    path: `/datawarehouses/${WAREHOUSE}/changes`,
    query: 'page=0&size=20',
    status: 200,
  },
  { name: 'warehouse log', method: 'GET', path: `/datawarehouses/${WAREHOUSE}/logs`, status: 200 },
  // ML area (lot L3) — experiments under a project; bodies produced by the REAL forms.
  { name: 'experiments', method: 'GET', path: EXPERIMENTS, query: 'page=0&size=20', status: 200 },
  {
    name: 'create an experiment',
    method: 'POST',
    path: EXPERIMENTS,
    body: mlForms.toCreatePayload({ name: ' previsions-conso-hourly ', description: 'Pas horaire.' }),
    contentType: vnd('experiment'),
    status: 201,
  },
  { name: 'experiment', method: 'GET', path: EXPERIMENT, status: 200 },
  { name: 'unknown experiment', method: 'GET', path: `${EXPERIMENTS}/exp_unknown`, status: 404 },
  {
    name: 'edit an experiment',
    method: 'PATCH',
    path: EXPERIMENT,
    body: toJsonPatch(
      { name: 'previsions-conso', description: 'Régression.' },
      mlForms.toEditPayload(
        { name: 'previsions-conso', description: 'Régression.' },
        { name: 'previsions-conso', description: 'Régression, trois modèles.' },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'delete an experiment',
    method: 'DELETE',
    path: `${EXPERIMENTS}/exp_detection_anomalies`,
    status: 202,
  },
  { name: 'experiment metrics', method: 'GET', path: `${EXPERIMENT}/metrics`, status: 200 },
  {
    name: 'experiment runs',
    method: 'GET',
    path: `${EXPERIMENT}/runs`,
    query: 'page=0&size=100',
    status: 200,
  },
  { name: 'experiment run', method: 'GET', path: `${EXPERIMENT}/runs/run_gbr`, status: 200 },
  { name: 'unknown experiment run', method: 'GET', path: `${EXPERIMENT}/runs/run_unknown`, status: 404 },
  {
    name: 'delete an experiment run',
    method: 'DELETE',
    path: `${EXPERIMENT}/runs/run_reglin`,
    status: 202,
  },
  { name: 'run metrics', method: 'GET', path: `${EXPERIMENT}/runs/run_gbr/metrics`, status: 200 },
  { name: 'run parameters', method: 'GET', path: `${EXPERIMENT}/runs/run_gbr/params`, status: 200 },
  // Model registry, at tenant level.
  { name: 'models', method: 'GET', path: '/models', query: 'page=0&size=20', status: 200 },
  {
    name: 'models of a new tenant',
    method: 'GET',
    path: '/models',
    query: 'page=0&size=20',
    tenant: 'northern-council',
    status: 200,
  },
  {
    name: 'create a model',
    method: 'POST',
    path: '/models',
    body: mlForms.toCreatePayload({ name: 'winter-peak', description: '' }),
    contentType: vnd('model'),
    status: 201,
  },
  { name: 'model', method: 'GET', path: MODEL, status: 200 },
  { name: 'unknown model', method: 'GET', path: '/models/mdl_unknown', status: 404 },
  {
    name: 'edit a model',
    method: 'PATCH',
    path: MODEL,
    body: [{ op: 'replace', path: '/description', value: 'Prévisions J+1 et J+2.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a model', method: 'DELETE', path: '/models/mdl_anomalies', status: 202 },
  {
    name: 'model versions',
    method: 'GET',
    path: `${MODEL}/versions`,
    query: 'page=0&size=100',
    status: 200,
  },
  {
    name: 'create a version',
    method: 'POST',
    path: `${MODEL}/versions`,
    body: mlForms.toVersionPayload(
      mlForms.versionDefaults('3', 'mlflow_artifact:/prj_conso/exp_previsions_conso/run_rf/model/'),
      { runId: 'run_rf', experimentId: MOCK_EXPERIMENT_ID, projectId: 'prj_conso' },
    ),
    contentType: vnd('modelversion'),
    status: 201,
  },
  {
    name: 'version metadata',
    method: 'GET',
    path: `${MODEL}/versions/mv_conso_2/metadata`,
    status: 200,
  },
  {
    name: 'download a version',
    method: 'GET',
    path: `${MODEL}/versions/mv_conso_2`,
    accept: 'application/octet-stream',
    status: 200,
  },
  {
    // JSON Patch produced by the REAL stage change (`stageTransition`) on the mock seed.
    name: 'change the stage of a version',
    method: 'PATCH',
    path: `${MODEL}/versions/mv_conso_1`,
    body: stageTransition(
      mlDb.versions(mlDb.model(MOCK_MODEL_ID)!, 0, 100).content,
      'mv_conso_1',
      'Staging',
      true,
    )[0]?.operations,
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a version', method: 'DELETE', path: `${MODEL}/versions/mv_conso_1`, status: 202 },

  // --- lot L4: Access — bodies produced by the REAL forms (`access-forms.ts`) -----------------
  // Users.
  { name: 'user', method: 'GET', path: '/users/usr_yanis', status: 200 },
  { name: 'unknown user', method: 'GET', path: '/users/usr_unknown', status: 404 },
  {
    name: 'create a user',
    method: 'POST',
    path: '/users',
    body: accessForms.toMemberCreatePayload({
      username: 'lea.martin',
      firstname: 'Léa',
      lastname: 'Martin',
      email: 'lea.martin@energie-demo.fr',
      password: 'password-initial',
      confirm: 'password-initial',
      description: '',
    }),
    contentType: vnd('user'),
    status: 201,
  },
  {
    name: 'edit a user',
    method: 'PATCH',
    path: '/users/usr_yanis',
    body: toJsonPatch(
      { id: 'usr_yanis', firstname: 'Yanis', lastname: 'Benali', email: 'yanis.benali@energie-demo.fr' },
      accessForms.toMemberEditPayload(
        { id: 'usr_yanis', firstname: 'Yanis', lastname: 'Benali', email: 'yanis.benali@energie-demo.fr' },
        {
          firstname: 'Yanis',
          lastname: 'Benali',
          email: 'y.benali@energie-demo.fr',
          description: 'Analyste.',
        },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a user', method: 'DELETE', path: '/users/usr_claire', status: 202 },
  { name: 'logins of a user', method: 'GET', path: '/users/usr_camille/auditlogs', status: 200 },
  // Groups.
  { name: 'groups', method: 'GET', path: '/groups', status: 200 },
  { name: 'group', method: 'GET', path: '/groups/grp_data_team', status: 200 },
  { name: 'unknown group', method: 'GET', path: '/groups/grp_unknown', status: 404 },
  {
    name: 'create a group',
    method: 'POST',
    path: '/groups',
    body: accessForms.toGroupPayload({ name: 'analystes', description: 'Lecture seule.' }),
    contentType: vnd('group'),
    status: 201,
  },
  { name: 'delete a group', method: 'DELETE', path: '/groups/grp_dsi', status: 202 },
  {
    name: 'delete a SCIM group (409)',
    method: 'DELETE',
    path: '/groups/grp_entra_analystes',
    status: 409,
  },
  { name: 'SCIM group', method: 'GET', path: '/groups/grp_entra_analystes', status: 200 },
  { name: 'SCIM user', method: 'GET', path: '/users/usr_ines_moreau', status: 200 },
  // Agent tokens (identities): `type: internal` added by `createIdentity`, like the legacy.
  { name: 'identity', method: 'GET', path: '/identities/idn_agent_mcp', status: 200 },
  { name: 'unknown identity', method: 'GET', path: '/identities/idn_unknown', status: 404 },
  {
    name: 'create an agent token',
    method: 'POST',
    path: '/identities',
    body: {
      ...accessForms.toTokenPayload({ name: 'agent-previsions', description: 'Agent de l’acte 7.' }),
      type: 'internal',
    },
    contentType: vnd('identity'),
    status: 201,
  },
  {
    name: 'edit an agent token',
    method: 'PATCH',
    path: '/identities/idn_agent_mcp',
    body: [{ op: 'replace', path: '/description', value: 'Server MCP.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete an agent token', method: 'DELETE', path: '/identities/idn_agent_mcp', status: 202 },
  {
    // The assignment that bounds an agent token (`toTokenGrant`): `principal_type = client`.
    name: 'limit an agent token to a project',
    method: 'POST',
    path: '/assignments',
    body: accessForms.toTokenGrant(
      { kind: 'agent', projectId: MOCK_PROJECT_ID, roleId: 'rol_project_contributor' },
      'idn_agent_mcp',
    ),
    contentType: vnd('assignment'),
    status: 201,
  },
  {
    // The grant from the access of a secret (`toGrantPayload`).
    name: 'grant a role on a secret',
    method: 'POST',
    path: '/assignments',
    body: accessForms.toGrantPayload(
      { type: 'secret', id: 'sec_pg_conso' },
      {
        ...accessForms.grantDefaults('group'),
        principalGroup: 'grp_data_team',
        roleId: 'rol_project_reader',
      },
    ),
    contentType: vnd('assignment'),
    status: 201,
  },
  {
    name: 'assignments of a secret',
    method: 'GET',
    path: '/assignments',
    query: 'resource_type=secret&resource_id=sec_pg_conso',
    status: 200,
  },
  // Tokens API (Applications).
  { name: 'applications', method: 'GET', path: '/applications', status: 200 },
  { name: 'application', method: 'GET', path: '/applications/app_desk_camille', status: 200 },
  { name: 'unknown application', method: 'GET', path: '/applications/app_unknown', status: 404 },
  {
    name: 'create an API token',
    method: 'POST',
    path: '/applications',
    body: accessForms.toTokenPayload({ name: 'yanis-workstation', description: '' }),
    contentType: vnd('application'),
    status: 201,
  },
  { name: 'delete an API token', method: 'DELETE', path: '/applications/app_desk_camille', status: 202 },
  // Secrets.
  { name: 'secrets', method: 'GET', path: '/secrets', status: 200 },
  { name: 'secret', method: 'GET', path: '/secrets/sec_pg_conso', status: 200 },
  { name: 'unknown secret', method: 'GET', path: '/secrets/sec_unknown', status: 404 },
  {
    name: 'create a secret',
    method: 'POST',
    path: '/secrets',
    body: accessForms.toSecretCreatePayload({
      name: 'API_METEO_KEY',
      value: 'dummy-value',
      description: '',
    }),
    contentType: vnd('secret'),
    status: 201,
  },
  {
    name: 'rename a secret',
    method: 'PATCH',
    path: '/secrets/sec_pg_conso',
    body: toJsonPatch(
      { id: 'sec_pg_conso', name: 'PG_CONSO_PASSWORD' },
      accessForms.toSecretEditPayload(
        { id: 'sec_pg_conso', name: 'PG_CONSO_PASSWORD' },
        { name: 'PG_CONSO_READER_PASSWORD', description: '' },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'replace the value of a secret',
    method: 'PATCH',
    path: '/secrets/sec_export_s3',
    body: accessForms.toSecretRotatePatch({ value: 'new-dummy-value' }, undefined),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'delete a secret', method: 'DELETE', path: '/secrets/sec_export_s3', status: 202 },
  // Libraries.
  { name: 'libraries', method: 'GET', path: '/libraries', status: 200 },
  {
    name: 'upload a library',
    method: 'POST',
    path: '/libraries',
    parts: [
      { name: 'filename', filename: 'tools-0.4.0-py3-none-any.whl', type: 'application/zip', content: 'PK' },
    ],
    status: 201,
  },
  {
    name: 'download a library',
    method: 'GET',
    path: '/libraries/5b0c7d2e-conso-tools',
    accept: '*/*',
    status: 200,
  },
  { name: 'unknown library', method: 'GET', path: '/libraries/unknown', accept: '*/*', status: 404 },
  {
    // `Range: bytes=-N` (2026-10-30): 206, the last N bytes — the first read of the Parquet preview.
    name: 'a range of a library',
    method: 'GET',
    path: '/libraries/5b0c7d2e-conso-tools',
    accept: '*/*',
    headers: { Range: 'bytes=-4' },
    status: 206,
  },
  {
    name: 'delete a library',
    method: 'DELETE',
    path: '/libraries/9e41a3f8-requirements',
    status: 202,
  },
  // Identity providers.
  { name: 'identity providers', method: 'GET', path: '/identity-providers', status: 200 },
  { name: 'identity provider', method: 'GET', path: '/identity-providers/idp_entra', status: 200 },
  { name: 'unknown provider', method: 'GET', path: '/identity-providers/idp_unknown', status: 404 },
  {
    name: 'create an identity provider',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      name: 'Google — energie-demo',
      type: 'google',
      clientId: 'client-google',
      clientSecret: 'dummy-value-google',
      description: '',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  // F8.8: generic OIDC, SAML, LDAP directory; configuration in `metadata`, explicit refusals.
  {
    name: 'create a generic OIDC provider',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      ...accessForms.identityProviderDefaults(),
      name: 'ProConnect',
      type: 'oidc',
      clientId: 'client-proconnect',
      clientSecret: 'dummy-value-proconnect',
      discoveryUrl: 'https://auth.agentconnect.test/api/v2/.well-known/openid-configuration',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  {
    name: 'create a SAML provider',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      ...accessForms.identityProviderDefaults(),
      name: 'IdP SAML',
      type: 'saml',
      ssoUrl: 'https://idp.example.test/saml/sso',
      entityId: 'https://idp.example.test/saml',
      signingCertificate: 'MIIC-certificate-dummy',
      principalType: 'ATTRIBUTE',
      principalAttribute: 'uid',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  {
    name: 'create an LDAP federation',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      ...accessForms.identityProviderDefaults(),
      name: 'Annuaire LDAP',
      type: 'ldap',
      connectionUrl: 'ldaps://ldap.example.test:636',
      usersDn: 'ou=people,dc=example,dc=test',
      bindDn: 'cn=graal,dc=example,dc=test',
      bindCredential: 'dummy-value-binding',
      searchScope: 'one',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  {
    name: 'SAML provider, unknown metadata key',
    method: 'POST',
    path: '/identity-providers',
    body: { name: 'SAML', type: 'saml', metadata: { metadata_url: 'https://idp.test/m', sso: 'x' } },
    contentType: vnd('identity-provider'),
    status: 400,
  },
  {
    name: 'LDAP federation, bind refused by the directory',
    method: 'POST',
    path: '/identity-providers',
    body: {
      name: 'LDAP',
      type: 'ldap',
      client_id: 'cn=graal',
      client_secret: 'dummy-value-bad',
      metadata: { connection_url: 'ldap://ldap.unreachable.invalid', users_dn: 'dc=x' },
    },
    contentType: vnd('identity-provider'),
    status: 400,
  },
  {
    name: 'edit the configuration of a federation',
    method: 'PATCH',
    path: '/identity-providers/idp_directory_ad',
    body: [
      { op: 'replace', path: '/metadata/search_scope', value: 'one' },
      { op: 'add', path: '/client_secret', value: 'dummy-value-new-binding' },
    ],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'invalid federation configuration (unknown scope)',
    method: 'PATCH',
    path: '/identity-providers/idp_directory_ad',
    body: [{ op: 'replace', path: '/metadata/search_scope', value: 'base' }],
    contentType: 'application/json-patch+json',
    status: 400,
  },
  {
    name: 'edit an identity provider',
    method: 'PATCH',
    path: '/identity-providers/idp_entra',
    body: [{ op: 'replace', path: '/name', value: 'Entra ID' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'delete an identity provider',
    method: 'DELETE',
    path: '/identity-providers/idp_entra',
    status: 202,
  },
  // Lot L5 — administration and execution (`handlers.contract.l5.ts`).
  ...l5Cases(),
  // 2026-10-06: social panel (#52), attachable and startable workspaces (#55), templates (#54).
  ...socialCases(),
  // 2026-10-10: global search (ADR 0043).
  { name: 'global search', method: 'GET', path: '/search', query: 'q=conso', status: 200 },
  // 2026-10-10: CPU and memory usage (ADR 0053).
  {
    name: 'usage of a workspace',
    method: 'GET',
    path: '/workspaces/wks-jupyter-conso/metrics',
    query: 'metric=cpu&from=2026-10-10T09:00:00Z&to=2026-10-10T10:00:00Z',
    status: 200,
  },
  {
    name: 'usage of an endpoint',
    method: 'GET',
    path: `/projects/${MOCK_PROJECT_ID}/endpoints/ept_prevision_conso/metrics`,
    query: 'metric=memory',
    status: 200,
  },
  // --- sessions interactives (ADR 0042 §5) ---------------------------------------------------
  { name: 'SES list', method: 'GET', path: '/sessions', accept: 'application/json', status: 200 },
  {
    name: 'SES create',
    method: 'POST',
    path: '/sessions',
    query:
      'workspace_name=exploration&infrastructure_id=inf_graal_run&instance_type=Standard_General_G0_v1&project_id=prj_conso',
    accept: vnd('session'),
    status: 200,
  },
  {
    name: 'SES full read',
    method: 'GET',
    path: '/sessions/ses_exploration',
    accept: vnd('session'),
    status: 200,
  },
  {
    name: 'SES state',
    method: 'GET',
    path: '/sessions/ses_exploration',
    accept: 'application/json',
    status: 200,
  },
  { name: 'unknown SES', method: 'GET', path: '/sessions/ses_absent', accept: vnd('session'), status: 404 },
  {
    name: 'SES cell',
    method: 'POST',
    path: '/sessions/ses_exploration',
    body: { code: 'x = 6 * 7\nprint(x)', timeout_seconds: 30 },
    contentType: vnd('sessioncell'),
    accept: vnd('sessionresult'),
    status: 200,
  },
  {
    name: 'SES delete',
    method: 'DELETE',
    path: '/sessions/ses_exploration',
    accept: 'application/json',
    status: 200,
  },
  // Lot L01 — billing: payment methods, invoices, transactions (`handlers.contract.billing.ts`).
  ...billingCases(),
  ...orchestrationCases(),
  // Job alerts (2026-10-19): signed webhooks, ai type as 501, last deliveries.
  ...alertsCases(),
  // Lot L08 — LLM gateway, RAG, assistants, governed agents (`handlers.contract.ai.ts`).
  ...aiCases(),
  // ADR 0095 — the tenant's secret vault (`handlers.contract.secret-store.ts`).
  ...secretStoreCases(),
  // ADR 0114 (KG2e) — the tenant's managed Kerberos KDC (`handlers.contract.kerberos.ts`).
  ...kerberosCases(),
  // ADR 0114 (lot K2) — tenant realms, project identities, `kerberos_identity_id` of a connection.
  ...kerberosK2Cases(),
  ...scimCases(),
  ...personalTokenCases(),
  // Lot L07: connections, lineage, quality, catalog search, per-step preview.
  ...l07Cases(),
  // Firewall (2026-11-06): the outbound flows opened by the connections of all the projects read.
  {
    name: 'firewall: egress flows of the connections',
    method: 'GET',
    path: '/connections/egress-flows',
    status: 200,
  },
  ...catalogueCases(),
  // R2.4 — the action audit log: server-side filters and cursor pagination (`X-Cursor`).
  { name: 'audit log', method: 'GET', path: '/audit/actions', status: 200 },
  {
    name: 'filtered audit log (refused agents, next page)',
    method: 'GET',
    path: '/audit/actions',
    query: 'principal_type=CLIENT&result=DENIED&limit=2&cursor=aud_000',
    status: 200,
  },
  {
    name: 'audit log, unreadable cursor',
    method: 'GET',
    path: '/audit/actions',
    query: 'cursor=not-a-cursor',
    status: 400,
  },
  // P2 "client errors" — the report of an error seen by the console (first-party, 202 without body).
  {
    name: 'report a console error',
    method: 'POST',
    path: '/client-errors',
    body: {
      kind: 'query',
      message: 'HTTP 500 INTERNAL_ERROR',
      route: '/energie-demo/secrets',
      userAgent: 'Mozilla/5.0',
      traceId: '4bf92f3577b34da6a3ce929d0e0e4736',
      release: '0.1.0',
    },
    contentType: vnd('clienterror'),
    status: 202,
  },
  {
    // Conforms to the schema (a string), refused by the API as by the mock: an empty message.
    name: 'error report with an empty message',
    method: 'POST',
    path: '/client-errors',
    body: { kind: 'render', message: ' ' },
    contentType: vnd('clienterror'),
    status: 400,
  },
  // F9.11 — the white label: read by every member, edited as JSON Patch, explicit refusal.
  { name: 'tenant style', method: 'GET', path: '/style', status: 200 },
  {
    name: 'set the white label',
    method: 'PATCH',
    path: '/style',
    body: [
      {
        op: 'add',
        path: '/metadata',
        value: { brand_name: 'Énergie Démo', primary_color: tenantColor('0F766E'), login_theme: 'graal' },
      },
    ],
    contentType: 'application/json-patch+json;charset=UTF-8',
    status: 200,
  },
  // F8.8 — enforceable two-factor authentication, re-read in the realm.
  { name: 'two-factor policy', method: 'GET', path: '/mfa-policy', status: 200 },
  {
    name: 'require two-factor for administrators',
    method: 'PUT',
    path: '/mfa-policy',
    body: { policy: 'ADMINS', method: 'OTP' },
    contentType: 'application/vnd.graal.systems.v1.mfa-policy+json',
    status: 200,
  },
  {
    name: 'no two-factor policy',
    method: 'PUT',
    path: '/mfa-policy',
    body: {},
    contentType: 'application/vnd.graal.systems.v1.mfa-policy+json',
    status: 400,
  },
  {
    name: 'declared custom domain',
    method: 'PATCH',
    path: '/style',
    body: [{ op: 'add', path: '/metadata', value: { custom_domain: 'console.energie.example' } }],
    contentType: 'application/json-patch+json;charset=UTF-8',
    status: 200,
  },
  {
    name: 'custom domain → tenant (public)',
    method: 'GET',
    path: '/domains/console.energie.example',
    accept: 'application/json',
    setup: () => seedStyle('energie-demo', { metadata: { custom_domain: 'console.energie.example' } }),
    status: 200,
  },
  {
    name: 'custom domain → tenant, with the public brand',
    method: 'GET',
    path: '/domains/console.energie.example',
    accept: 'application/json',
    setup: () => {
      seedStyle('energie-demo', {
        metadata: {
          custom_domain: 'console.energie.example',
          brand_name: 'Énergie Démo',
          primary_color: `#${'0F766E'}`,
          logo_url: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
          internal_note: 'ne sort pas',
        },
      });
    },
    status: 200,
  },
  {
    name: 'uploaded logo',
    method: 'PUT',
    path: '/style/logo',
    contentType: 'image/svg+xml',
    raw: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"/>',
    status: 200,
  },
  {
    name: 'uploaded logo, type refused',
    method: 'PUT',
    path: '/style/logo',
    contentType: 'image/gif',
    raw: 'GIF89a',
    status: 415,
  },
  {
    name: 'uploaded logo, too large',
    method: 'PUT',
    path: '/style/logo',
    contentType: 'image/png',
    raw: 'x'.repeat(256 * 1024 + 1),
    status: 400,
  },
  {
    name: 'logo served publicly',
    method: 'GET',
    path: '/brand/energie-demo/logo',
    accept: 'image/*',
    setup: () => seedLogo('energie-demo', 'image/svg+xml', '<svg xmlns="http://www.w3.org/2000/svg"/>'),
    status: 200,
  },
  {
    name: 'missing logo',
    method: 'GET',
    path: '/brand/energie-demo/logo',
    accept: 'image/*',
    status: 404,
  },
  {
    name: 'removed logo',
    method: 'DELETE',
    path: '/style/logo',
    status: 200,
  },
  {
    name: 'unknown custom domain',
    method: 'GET',
    path: '/domains/unknown.example',
    accept: 'application/json',
    status: 404,
  },
  {
    name: 'white label, malformed color',
    method: 'PATCH',
    path: '/style',
    body: [{ op: 'add', path: '/metadata', value: { primary_color: 'teal' } }],
    contentType: 'application/json-patch+json;charset=UTF-8',
    status: 400,
  },
  // F8.10 — actor and kind of access, and the export (CSV, JSON) with the same filters.
  {
    name: 'audit log, agent reads',
    method: 'GET',
    path: '/audit/actions',
    query: 'actor=AGENT&kind=READ',
    status: 200,
  },
  {
    name: 'audit log, unknown actor',
    method: 'GET',
    path: '/audit/actions',
    query: 'actor=ROBOT',
    status: 400,
  },
  {
    name: 'audit log export as JSON',
    method: 'GET',
    path: '/audit/actions/export',
    query: 'format=json&actor=AGENT&kind=WRITE',
    accept: 'application/json',
    status: 200,
  },
  {
    name: 'audit log export as CSV',
    method: 'GET',
    path: '/audit/actions/export',
    query: 'format=csv&result=DENIED',
    accept: 'text/csv',
    status: 200,
  },
  {
    name: 'audit log export, unknown format',
    method: 'GET',
    path: '/audit/actions/export',
    query: 'format=xml',
    status: 400,
  },
];

/**
 * Deviations OF THE CONTRACT, not of the mocks: on these operations the mock follows the real backend (that is
 * what the console receives), and `merged.yaml` describes something else. Each cites the backend line that
 * proves it. The test requires the deviation to STILL be there: the day the contract is fixed (C7), it
 * breaks, and the exception must disappear with it.
 */
const CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'create a sqoop job on a connection with --connect (400)': {
    proof:
      'JobManager#checkOptions throws INVALID_DEFINITION (Error body, error media type) — merged.yaml ' +
      'declares the 400 of createJobForProject without content',
    symptom: 'not declared (no body)',
  },
  // ML area (lot L3): the mock follows the backend, the contract describes something else (C7 / C14).
  'experiment metrics': {
    proof:
      'RunMetric.java: `private Long timestamp` — Jackson emits milliseconds; merged.yaml declares ' +
      '`timestamp: {type: string, format: date-time}`',
    symptom: '$[0].timestamp: string expected, got number',
  },
  'run metrics': {
    proof:
      'RunMetric.java: `private Long timestamp` — Jackson emits milliseconds; merged.yaml declares ' +
      '`timestamp: {type: string, format: date-time}`',
    symptom: '$[0].timestamp: string expected, got number',
  },
  'run parameters': {
    proof:
      'RunParam.java: `private String value` (an MLflow hyperparameter is a string); merged.yaml ' +
      'declares `value: {type: number, format: double}`',
    symptom: '$[0].value: number expected, got string',
  },
  'version metadata': {
    proof:
      'BlobMetadata.java: `private Long size` — Jackson emits a number; common-v100.yaml declares ' +
      '`size: {type: string}`',
    symptom: '$.size: string expected, got number',
  },
  'run a workflow': {
    proof:
      'WorkflowHandler#createRunForWorkflow: 201, jobrun media type, WorkflowRun body — the contract declares ' +
      '200, workflowrun media type, Workflow schema',
    symptom: 'media type "application/vnd.graal.systems.v1.jobrun+json" not declared',
  },
  'bucket files': {
    proof:
      'BlobMetadata.java: `private Long size` — Jackson emits a number; common-v100.yaml declares ' +
      '`size: {type: string}`',
    symptom: 'metadata.size: string expected, got number',
  },
  // Access area (lot L4).
  libraries: {
    proof:
      'BlobMetadata.java: `private Long size` — Jackson emits a number; common-v100.yaml declares ' +
      '`size: {type: string}`',
    symptom: '$[0].size: string expected, got number',
  },
  'upload a library': {
    proof:
      'BlobMetadata.java: `private Long size` — Jackson emits a number; common-v100.yaml declares ' +
      '`size: {type: string}`',
    symptom: '$[0].size: string expected, got number',
  },
  'rename a secret': {
    proof:
      'SecretHandler#updateSecret: `.contentType(Constants.DATA_PROJECT)` — BACKEND defect (the contract ' +
      'declares secret+json, rightly); the console reads any JSON media type',
    symptom: 'media type "application/vnd.graal.systems.v1.project+json" not declared',
  },
  'replace the value of a secret': {
    proof:
      'SecretHandler#updateSecret: `.contentType(Constants.DATA_PROJECT)` — BACKEND defect (the contract ' +
      'declares secret+json, rightly); the console reads any JSON media type',
    symptom: 'media type "application/vnd.graal.systems.v1.project+json" not declared',
  },
  'stop a workflow run': {
    proof:
      'WorkflowHandler#updateRun: jobrun media type, WorkflowRun body — the contract declares the JobRun schema, ' +
      'which has no workflow_id',
    symptom: '$.workflow_id: property absent from the schema',
  },
  ...L5_CONTRACT_DEFECTS,
  ...SOCIAL_CONTRACT_DEFECTS,
  ...BILLING_CONTRACT_DEFECTS,
  ...L07_CONTRACT_DEFECTS,
  ...DISCREPANCIES_CONTRACT_DEFECTS,
  ...MANAGED_WAREHOUSE_CONTRACT_DEFECTS,
  ...DATASTORE_CONTRACT_DEFECTS,
  ...WORKFLOWS_CONTRACT_DEFECTS,
  ...BINDINGS_CONTRACT_DEFECTS,
};

/**
 * `POST /datawarehouses/{id}/queries` (ADR 0020 §5): in the contract since 2026-10-01
 * (`queryDataWarehouse`). Its cases are validated against the REAL schema, like the others; the
 * console draft and the list of pending additions disappeared with it.
 */
const QUERY_CASES: Case[] = [
  {
    name: 'query a warehouse',
    method: 'POST',
    path: `/datawarehouses/${WAREHOUSE}/queries`,
    body: { sql: 'SELECT region, avg(tmoy) FROM temperature_quotidienne GROUP BY region', limit: 3 },
    contentType: vnd('query'),
    status: 200,
  },
  {
    name: 'a write is refused (read only)',
    method: 'POST',
    path: `/datawarehouses/${WAREHOUSE}/queries`,
    body: { sql: 'DELETE FROM temperature_quotidienne', limit: 10 },
    contentType: vnd('query'),
    status: 400,
  },
  {
    name: 'query an unknown warehouse',
    method: 'POST',
    path: '/datawarehouses/dwh_unknown/queries',
    body: { sql: 'SELECT 1', limit: 1 },
    contentType: vnd('query'),
    status: 404,
  },
];
CASES.push(...QUERY_CASES);
// 2026-10-23: gaps with the Angular console (`handlers.contract.gaps.ts`).
CASES.push(...discrepanciesCases());
// 2026-10-28: managed warehouses, ADR 0100 (`handlers.contract.managed-warehouses.ts`).
CASES.push(...managedWarehouseCases());
// 2026-11-14: managed non-SQL stores, ADR 0120 (`handlers.contract.data-stores.ts`).
CASES.push(...datastoreCases());
// 2026-11-03 : workflows complete, ADR 0102 (`handlers.contract.workflows.ts`).
CASES.push(...workflowsCases());
// 2026-11-05: connections bound to a job, ADR 0109 (`handlers.contract.bindings.ts`).
CASES.push(...bindingsCases());

function toRequest(item: Case): Request {
  const headers = new Headers({
    'X-Tenant': item.tenant ?? 'energie-demo',
    Accept: item.accept ?? 'application/*+json',
  });
  if (item.contentType) headers.set('Content-Type', item.contentType);
  for (const [name, value] of Object.entries(item.headers ?? {})) headers.set(name, value);
  const url = `${ORIGIN}${API}${item.path}${item.query ? `?${item.query}` : ''}`;
  if (item.parts) {
    const boundary = 'graal-contract-test';
    headers.set('Content-Type', `multipart/form-data; boundary=${boundary}`);
    const body =
      item.parts
        .map(
          (part) =>
            `--${boundary}\r\nContent-Disposition: form-data; name="${part.name}"; filename="${part.filename}"\r\n` +
            `Content-Type: ${part.type}\r\n\r\n${part.content}\r\n`,
        )
        .join('') + `--${boundary}--\r\n`;
    return new Request(url, { method: item.method, headers, body });
  }
  return new Request(url, {
    method: item.method,
    headers,
    ...(item.raw !== undefined
      ? { body: item.raw }
      : item.body === undefined
        ? {}
        : { body: JSON.stringify(item.body) }),
  });
}

/** Does `/jobs/job_8f2c/runs` match the handler pattern `/jobs/:jobId/runs`? */
const matchesTemplate = (concrete: string, template: string) => {
  const a = concrete.split('/').filter(Boolean);
  const b = template.split('/').filter(Boolean);
  return a.length === b.length && b.every((part, index) => part.startsWith(':') || part === a[index]);
};

const handlerPaths = (list: RequestHandler[]) =>
  list.map((handler) => {
    const info = handler.info as { method?: unknown; path?: unknown };
    const path = String(info.path ?? '').replace(/^https?:\/\/[^/]+/u, '');
    return { method: String(info.method ?? ''), path: path.startsWith(API) ? path.slice(API.length) : path };
  });

describe('MSW mocks ↔ backend contract', () => {
  beforeEach(() => {
    resetDb();
    resetDataDb();
    resetMlDb();
    resetAccessDb();
    resetAdminDb();
    resetWorkloadsDb();
    resetAuditDb();
    resetSocialDb();
    resetBillingDb();
    resetStyleDb();
    resetSecretStoreDb();
    resetKerberosDb();
    resetKerberosK2Db();
    sessionStorage.removeItem('graal.mock.kerberos-k2');
    resetScimDb();
    resetPersonalTokensDb();
    resetMfaDb();
    resetOrchestrationMock();
    resetAlertsMock();
    resetAiDb();
    resetL07Db();
    resetCatalogueDb();
    resetDatastoreDb();
  });

  // 60 s: SYNCHRONOUS sweep of all the handlers against the contract. In a loaded CI, 5 s no longer held
  // (graal-mcp pipeline of 2026-10-19). A real orphan still makes it red.
  it('every handler corresponds to a contract operation', () => {
    const orphans = handlerPaths(handlers())
      .filter(({ method, path }) => !findOperation(method, path, path === '/code' ? 'download' : ''))
      .map(({ method, path }) => `${method} ${path}`);
    expect(orphans).toEqual([]);
  }, 60_000);

  it('every handler is exercised by at least one case', () => {
    const missing = handlerPaths(handlers())
      .filter(
        ({ method, path }) =>
          !CASES.some((item) => item.method === method && matchesTemplate(item.path, path)) &&
          // `POST /code` returns a zip archive: its body is not a JSON of the contract.
          !(method === 'POST' && path === '/code'),
      )
      .map(({ method, path }) => `${method} ${path}`);
    expect(missing).toEqual([]);
  });

  it.each(CASES.map((item) => [item.name, item] as const))('%s', async (_name, item) => {
    const operation = findOperation(item.method, item.path, item.query);
    expect(operation, `${item.method} ${item.path} absent from the contract`).toBeDefined();
    // The request itself complies with the contract: required query parameters present…
    expect(missingRequiredQuery(operation!.operation, item.query ?? '')).toEqual([]);

    if (item.parts) {
      // The parts sent are those the contract declares (`uploadFile`: `filename`; lot L08,
      // `uploadRagFile`: `file`) — nothing else.
      const schema = requestSchema(operation!.operation, 'multipart/form-data');
      const declared = Object.keys(schema?.properties ?? {});
      expect(declared.length).toBeGreaterThan(0);
      expect(
        [...new Set(item.parts.map((part) => part.name))].filter((name) => !declared.includes(name)),
      ).toEqual([]);
    }
    if (item.body !== undefined && item.contentType) {
      const schema = requestSchema(operation!.operation, item.contentType);
      expect(schema, `request body ${item.contentType} not declared`).toBeDefined();
      expect(validate(item.body, schema!, '$request').join('\n')).toBe('');
    }

    item.setup?.();
    const response = await getResponse(handlers(), toRequest(item));
    expect(response, 'no handler answers').toBeDefined();
    expect(response!.status).toBe(item.status);
    if (response!.status === 202 || response!.status === 204) return;

    const text = await response!.text();
    // A creation without body (`POST /notifications` → empty 201): nothing more to validate.
    if (text === '') return;
    const mediaType = response!.headers.get('Content-Type') ?? '';
    const expected = responseSchema(operation!.operation, response!.status, mediaType);
    // A binary body (`getFile`, `application/octet-stream`): only the media type is checked.
    const json = /\bjson\b/u.test(mediaType);
    const problems = expected.problem
      ? [expected.problem]
      : expected.schema && json
        ? validate(JSON.parse(text) as unknown, expected.schema)
        : [];

    const defect = CONTRACT_DEFECTS[item.name];
    if (defect) {
      expect(
        problems.join('\n'),
        `contract deviation fixed? remove the exception (${defect.proof})`,
      ).toContain(defect.symptom);
      return;
    }
    expect(problems.join('\n')).toBe('');
  });
});
