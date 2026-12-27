// SPDX-License-Identifier: Apache-2.0
/**
 * State of the MSW mocks. "Stateful" in the proper sense: launching a job creates a run, and this run
 * progresses (queued → running → succeeded) according to the time elapsed since its creation —
 * no timer, hence replayable identically in a test.
 *
 * The data comes from the SAME fixtures as the design lab (`features/design-lab/fixtures.ts`),
 * so that the screenshots and the application show the same `energie-demo` tenant.
 * All the shapes emitted here are those of `packages/api/contract/merged.yaml`:
 * if the contract moves, these mocks become wrong, and that is intended — they must not make things up.
 */
import {
  AGENT_EVENTS,
  AGENTS,
  FLOW_EDGES,
  FLOW_NODES,
  generateLogs,
  JOB_TOTAL,
  JOBS,
  NOTIFICATIONS,
  NOW,
  PROJECT,
  RUN,
  TENANTS,
} from '@/features/design-lab/fixtures';
import act3Dag from '@/features/editor/fixtures/acte3.dag.json';
import type { Job as UiJob } from '@/features/jobs/types';
import { parseDataSize } from '@/lib/instance-type-format';

// --- contract shapes ------------------------------------------------------

export type ContractTenant = { id: string; name: string; realm: string; type?: string };
export type ContractProject = {
  id: string;
  name: string;
  description?: string;
  owner?: string;
  created?: string;
  updated?: string;
  /** Visual marker of the project in the navigation (`badge` field of the `Project` schema). */
  badge?: string;
  labels?: Record<string, string>;
};
export type ContractJob = {
  id: string;
  name: string;
  description?: string;
  timeout_seconds?: number;
  max_retries?: number;
  project_id: string;
  identity_id?: string;
  owner?: string;
  created?: string;
  updated?: string;
  /** `Options` and its `*Options`: the type-specific fields follow the `type` discriminator. */
  options?: { type: string; instance_type?: string; docker_image?: string; [key: string]: unknown };
  schedule?:
    | { type: 'cron'; cron_expression: string; timezone?: string; infrastructure_id?: string }
    | { type: 'once' };
  parameters?: string[];
  secrets?: string[];
  libraries?: { type: string; key?: string }[];
  labels?: Record<string, string>;
};
export type ContractRun = {
  id: string;
  job_id: string;
  project_id: string;
  infrastructure_id?: string;
  device_id?: string;
  name?: string;
  status: string;
  initiator?: string;
  owner?: string;
  created: string;
  updated: string;
  parameters?: string[];
  metadata?: Record<string, unknown>;
};
export type ContractLogEntry = { at: string; message: string; source: string; level: string };
export type ContractUser = {
  id: string;
  /** The Keycloak `sub`: a user's Kerberos principal is frozen on it (`kerberos-handlers.ts`). */
  remote_user_id?: string;
  username: string;
  firstname: string;
  lastname: string;
  email: string;
  description?: string;
  origin?: string;
  created?: string;
  updated?: string;
  /** ADR 0121: `external_id`, `scim_user_name`, `scim_active`… of an account provisioned by SCIM. */
  metadata?: Record<string, unknown>;
  locked?: boolean;
};
export type ContractWorkflow = {
  id: string;
  name: string;
  description?: string;
  project_id: string;
  created: string;
  updated: string;
  schedule?:
    | { type: 'once' }
    | { type: 'cron'; cron_expression: string; timezone?: string; infrastructure_id?: string };
  /**
   * `Task` (contract union, discriminator `type`): kept OPEN, the mock returns the steps as
   * received — including the ADR 0102 types (`http`, `agent`, `inference`, `catalog`, `wait`,
   * `approval`) and `position` (graph editor).
   */
  tasks?: ({ name: string; type: string; depends?: string[] } & Record<string, unknown>)[];
  labels?: Record<string, string>;
  /** Declared parameters (ADR 0102): checked at launch by `createWorkflowRun`. */
  inputs?: {
    name: string;
    type?: string;
    default?: string;
    required?: boolean;
    enum?: string[];
    description?: string;
  }[];
  max_parallel_tasks?: number;
  max_active_runs?: number;
  notifications?: Record<string, unknown[]>;
  sla?: Record<string, number>;
};
export type ContractWorkflowRun = {
  id: string;
  workflow_id: string;
  project_id: string;
  infrastructure_id?: string;
  name?: string;
  status: string;
  owner?: string;
  created: string;
  updated: string;
  metadata?: Record<string, unknown>;
  parameters?: string[];
};
/** Contract `Event`: `metadata.step` distinguishes a step event from a run event. */
export type ContractEvent = {
  id: string;
  object_type: string;
  object_id: string;
  type: string;
  message?: string;
  at: string;
  metadata?: Record<string, unknown>;
};
export type ContractInstanceType = {
  id: string;
  family: string;
  cpus: number;
  memory: string;
  generation?: number;
  storage?: string;
  gpus?: number;
  gpu_memory?: string;
};
export type ContractGraph = {
  id: string;
  name: string;
  type?: string;
  owner?: string;
  description?: string;
  version?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  /** The contract has NO field for nodes: the legacy stores the flow here (`metadata.flow`). */
  metadata?: Record<string, unknown>;
};
export type ContractPage<T> = {
  content: T[];
  number: number;
  size: number;
  total: number;
  pages: number;
  first: boolean;
  last: boolean;
};

export function page<T>(items: T[], pageNumber: number, size: number): ContractPage<T> {
  const start = pageNumber * size;
  const content = items.slice(start, start + size);
  const pages = Math.max(1, Math.ceil(items.length / size));
  return {
    content,
    number: pageNumber,
    size,
    total: items.length,
    pages,
    first: pageNumber === 0,
    last: pageNumber >= pages - 1,
  };
}

// --- graine -----------------------------------------------------------------

export const MOCK_PROJECT_ID = 'prj_conso';
const ownerName = (job: UiJob) => (job.owner.kind === 'agent' ? job.owner.name : job.owner.name);

/**
 * BOUND connections (ADR 0109) of two jobs of the "conso-hebdomadaire" workflow (`wf_conso_hebdo`): the
 * consolidation READS the consumption database and the ODRÉ API, the export WRITES into the bucket and into the
 * managed database of the reference data (dlt-style prefix, `DESTINATION__POSTGRES`). No job of the graph
 * smoke-test workflows (`wf_conso_complete`, `wf_conso_daily`) carries any: their cards stay without chips.
 * Screen: `e2e/bound-connections.spec.ts`.
 */
export const MOCK_BOUND_JOB_IDS = { source: 'job_4b91', destination: 'job_9c13' } as const;
const SEED_BINDINGS: Record<string, { connection_bindings: Record<string, string>[] }> = {
  [MOCK_BOUND_JOB_IDS.source]: {
    connection_bindings: [
      { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'SOURCE_PG' },
      { connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' },
    ],
  },
  [MOCK_BOUND_JOB_IDS.destination]: {
    connection_bindings: [
      { connection_id: 'cnx_s3_energie', role: 'destination', prefix: 'LAKE' },
      { connection_id: 'cnx_pg_referentiel', role: 'destination', prefix: 'DESTINATION__POSTGRES' },
    ],
  },
};

/**
 * Secrets HANDED to the consolidation (`Job.secrets`, ids from `access-db.ts`): the read password
 * of the consumption database. Used for "Used by" of secrets (`e2e/secrets-attachment.spec.ts`).
 */
export const MOCK_JOB_SECRETS: Record<string, readonly string[]> = {
  [MOCK_BOUND_JOB_IDS.source]: ['sec_pg_conso'],
};

const seedJobs: ContractJob[] = JOBS.map((job) => ({
  id: job.id,
  name: job.name,
  // Filled in in the seed: the definition screen then edits real values, and the
  // emitted JSON Patch is a `replace` (an `add` would signal a field absent from the job).
  description: `${job.type} job of the project.`,
  timeout_seconds: 3600,
  max_retries: 1,
  project_id: MOCK_PROJECT_ID,
  // A job created by the agent runs under its machine account (`AGENT_IDENTITY_ID`, declared below:
  // the value is copied so as not to read the constant before its initialization).
  ...(job.owner.kind === 'agent' ? { identity_id: 'idn_agent_mcp' } : {}),
  owner: ownerName(job),
  created: new Date(NOW.getTime() - 90 * 86_400_000).toISOString(),
  updated: job.lastRunAt,
  // Lot L07: a low-code job carries its DAG (`LowCodeOptions.definition`) — the per-step preview
  // lists its tasks, and `POST /jobs/{id}/previews` refuses a job without a definition (`PREVIEW_INVALID`).
  options:
    job.type === 'lowcode'
      ? { type: job.type, instance_type: 'standard-4', mode: 'pandas', definition: act3Dag }
      : { type: job.type, instance_type: 'standard-4', ...SEED_BINDINGS[job.id] },
  ...(job.schedule ? { schedule: { type: 'cron' as const, cron_expression: job.schedule } } : {}),
  ...(MOCK_JOB_SECRETS[job.id] ? { secrets: [...MOCK_JOB_SECRETS[job.id]!] } : {}),
  labels: {
    'graal.systems/type': job.type,
    ...(job.owner.kind === 'agent' ? { 'graal.systems/created-by': 'agent' } : {}),
  },
}));

const seedRuns: ContractRun[] = JOBS.map((job) => ({
  id: `run_${job.id.slice(4)}_${job.lastRunNumber}`,
  job_id: job.id,
  project_id: MOCK_PROJECT_ID,
  name: `#${job.lastRunNumber}`,
  status: job.status,
  initiator: ownerName(job),
  owner: ownerName(job),
  created: job.lastRunAt,
  updated: job.lastRunAt,
  metadata: {
    number: job.lastRunNumber,
    duration_seconds: job.durationSec,
    image: job.type === 'spark' ? 'graal-runtime/spark-py:3.5' : 'graal-runtime/python:3.12',
    resources: '4 vCPU · 8 GiB',
    instance_type: 'standard-4',
    attempt: '1 / 3',
    triggered_by: ownerName(job),
    triggered_by_kind: job.owner.kind,
  },
}));

/**
 * A `sas` job that runs a PROJECT (.zip archive from Libraries, main program) and publishes
 * its reports to the project bucket (`output`); its last run declares its outputs in
 * `metadata.results.outputs` (shape of `GRAAL_RUN_RESULTS`), which the run sheet lists under
 * "Produced files". The objects exist in the mock bucket (`data-db.ts`, `reports/`).
 */
export const MOCK_SAS_JOB_ID = 'job_sas1';
export const MOCK_SAS_RUN_ID = 'run_sas1_3';
const sasJob: ContractJob = {
  id: MOCK_SAS_JOB_ID,
  name: 'energy-report-sas',
  description: 'SAS project: regional consumption report, published on energie-demo.',
  timeout_seconds: 3600,
  max_retries: 0,
  project_id: MOCK_PROJECT_ID,
  owner: 'Camille Martin',
  created: new Date(NOW.getTime() - 20 * 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 86_400_000).toISOString(),
  options: {
    type: 'sas',
    instance_type: 'standard-4',
    lines: ['%let annee = 2025;'],
    program: 'programs/report.sas',
    archive: { type: 'file', key: 'lib_project_sas' },
    output: 's3://energie-demo/reports',
  } as ContractJob['options'],
  labels: { 'graal.systems/type': 'sas' },
};
/**
 * A `docker` job and a `dbt` job whose type-SPECIFIC options are filled in (feedback from Vincent
 * of 2026-11-04 on production: neither the image of a Docker job nor the configuration of a dbt job
 * could be seen). Shapes of `DockerOptions` (image, command, `init_steps`, sealed `credentials`) and of
 * `DbtOptions` (project shipped in the image: `docker_image` + `project_dir`), plus `env` and `parameters`.
 * No run: the sheet reads without launching.
 */
export const MOCK_DOCKER_JOB_ID = 'job_dock1';
export const MOCK_DBT_JOB_ID = 'job_dbt1';
const optionJob = (
  id: string,
  name: string,
  description: string,
  options: Record<string, unknown>,
  parameters: string[],
): ContractJob => ({
  id,
  name,
  description,
  timeout_seconds: 1800,
  max_retries: 1,
  project_id: MOCK_PROJECT_ID,
  owner: 'Camille Martin',
  created: new Date(NOW.getTime() - 12 * 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 2 * 86_400_000).toISOString(),
  options: options as ContractJob['options'],
  parameters,
  labels: { 'graal.systems/type': String(options['type']) },
});
const dockerJob = optionJob(
  MOCK_DOCKER_JOB_ID,
  'controle-policies',
  'Retention policy check, project image.',
  {
    type: 'docker',
    image: 'harbor.example.com/energie/policies:2.3.1',
    command: 'python -m policies.control',
    instance_type: 'standard-4',
    env: { LOG_LEVEL: 'info', REGION: 'fr-ouest' },
    init_steps: [
      {
        name: 'migrations',
        image: 'harbor.example.com/energie/migrations:1.0.0',
        command: 'alembic upgrade head',
      },
    ],
    credentials: 'enc:v1:mock-registry',
  },
  ['--date', '2026-11-03', '--dry-run'],
);
const dbtJob = optionJob(
  MOCK_DBT_JOB_ID,
  'transformation-dbt',
  'dbt models of the project, shipped in the image.',
  {
    type: 'dbt',
    command: 'dbt build --select marts',
    adapter: 'trino',
    target: 'prod',
    profile: '/opt/dbt/profiles',
    docker_image: 'harbor.example.com/energie/dbt-energie:1.8.4',
    project_dir: '/opt/dbt/energie',
    instance_type: 'standard-4',
    env: { DBT_THREADS: '4' },
  },
  [],
);

/**
 * A `dlt` job (ADR 0110) like those of the client360 project in production (feedback from Vincent of
 * 2026-11-06): git repository, module, pipeline, "Network connections" (`options.connections`: the ODRÉ API
 * and the project bucket) and a binding to the managed database of the reference data
 * (`DESTINATION__POSTGRES`, which also opens its network egress), without
 * `docker_image` (graal's dlt image). Its two runs have NO `metadata.number`, as in production: one
 * succeeded, NAMED, which declares `dlt.rows_loaded` per table and `dlt.phase_seconds` per phase; the other
 * failed, without a name, report or dlt measure. Screen: `e2e/job-run-feedback.spec.ts`.
 */
export const MOCK_DLT_JOB_ID = 'job_dlt1';
export const MOCK_DLT_RUN_IDS = {
  succeeded: '7f3c2a91-4d5e-4b8a-9c21-0e6f5a3b8d47',
  failed: 'c41e9b07-2a6d-4f13-8e5b-91d7a0c3f562',
} as const;
const dltJob = optionJob(
  MOCK_DLT_JOB_ID,
  'c360-extract-contracts',
  'dlt pipeline: contracts and amendments to the reference data.',
  {
    type: 'dlt',
    repository: { type: 'git', url: 'https://git.example.com/client360/extract.git', revision: 'main' },
    project_dir: 'extract',
    python_path: 'extract/src',
    module: 'pipelines.contracts',
    pipeline_name: 'contracts',
    connections: ['cnx_api_odre', 'cnx_s3_energie'],
    connection_bindings: [
      { connection_id: 'cnx_pg_referentiel', role: 'destination', prefix: 'DESTINATION__POSTGRES' },
      { connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' },
    ],
    instance_type: 'standard-4',
  },
  [],
);
const dltRun = (id: string, status: string, hoursAgo: number, name?: string): ContractRun => ({
  id,
  job_id: MOCK_DLT_JOB_ID,
  project_id: MOCK_PROJECT_ID,
  ...(name ? { name } : {}),
  status,
  initiator: 'Camille Martin',
  owner: 'Camille Martin',
  created: new Date(NOW.getTime() - hoursAgo * 3_600_000).toISOString(),
  updated: new Date(NOW.getTime() - hoursAgo * 3_600_000 + 95_000).toISOString(),
  metadata: {
    duration_seconds: status === 'failed' ? 12 : 95,
    image: 'graal-runtime/dlt:1.0.0',
    resources: '4 vCPU · 8 GiB',
    instance_type: 'standard-4',
    attempt: '1 / 2',
    triggered_by: 'Camille Martin',
    triggered_by_kind: 'user',
  },
});
const dltRuns: ContractRun[] = [
  dltRun(MOCK_DLT_RUN_IDS.succeeded, 'succeeded', 3, 'c360-extract-contracts-x7k2p'),
  dltRun(MOCK_DLT_RUN_IDS.failed, 'failed', 26),
];

/**
 * The `c360-refresh` workflow (project `prj_reseau`), as in production (screenshot by Vincent of
 * 2026-11-08, `dev/smoke/client360/dev.py`): eight dlt extractions IN PARALLEL, each wired to ITS source — Boond
 * (shared by `boondmanager` and `contracts`, `api-boond` lock), Pennylane, Google Analytics (OAuth JWT), Entra
 * (OAuth client_credentials, `login.microsoftonline.com`), Webflow, LinkedIn, IRIS (database) — and ALL writing
 * into `c360-base-dlt`; then a condition, the dbt transformation that reads `c360-base`, and the policy
 * check. Screen: `e2e/workflow-graph-connections.spec.ts`.
 */
export const MOCK_C360_WORKFLOW_ID = 'wf_c360_rafraichissement';
const C360_PROJECT_ID = 'prj_reseau';
type C360Binding = { connection_id: string; role: string; prefix: string };
const C360_BASE_DLT: C360Binding = {
  connection_id: 'cnx_c360_base_dlt',
  role: 'destination',
  prefix: 'DESTINATION__POSTGRES',
};
const c360Source = (connection: string, prefix: string): C360Binding => ({
  connection_id: `cnx_c360_${connection}`,
  role: 'source',
  prefix,
});
const C360_EXTRACTS: [string, C360Binding[], string?][] = [
  ['boondmanager', [c360Source('boond', 'BOOND'), C360_BASE_DLT], 'api-boond'],
  ['pennylane', [c360Source('pennylane', 'PENNYLANE_FRANCE'), C360_BASE_DLT]],
  ['ga', [c360Source('ga', 'GA'), C360_BASE_DLT]],
  ['entra', [c360Source('entra', 'ENTRA'), C360_BASE_DLT]],
  ['webflow', [c360Source('webflow', 'WEBFLOW'), C360_BASE_DLT]],
  ['linkedin', [c360Source('linkedin', 'LINKEDIN'), C360_BASE_DLT]],
  ['iris', [c360Source('iris', 'IRIS'), C360_BASE_DLT]],
  ['contracts', [c360Source('boond', 'BOOND'), C360_BASE_DLT], 'api-boond'],
];
const c360Job = (name: string, options: Record<string, unknown>): ContractJob => ({
  ...optionJob(`job_c360_${name}`, `c360-${name}`, `Client360 : ${name}.`, options, []),
  project_id: C360_PROJECT_ID,
});
const c360Jobs: ContractJob[] = [
  ...C360_EXTRACTS.map(([name, bindings]) =>
    c360Job(`extract-${name}`, {
      type: 'dlt',
      repository: { type: 'git', url: 'https://git.example.com/client360/extract.git', revision: 'main' },
      module: `pipelines.${name}`,
      pipeline_name: name,
      connection_bindings: bindings,
      instance_type: 'standard-4',
    }),
  ),
  c360Job('transform', {
    type: 'dbt',
    command: 'dbt build',
    docker_image: 'harbor.example.com/client360/dbt:1.8.4',
    project_dir: '/opt/dbt/c360',
    connection_bindings: [{ connection_id: 'cnx_c360_base', role: 'source', prefix: 'DBT' }],
  }),
  c360Job('policies', { type: 'docker', image: 'harbor.example.com/client360/policies:1.0.0' }),
];
/** Positions arranged like those of production (one column per level, 120 px per row). */
const c360Workflow: ContractWorkflow = {
  id: MOCK_C360_WORKFLOW_ID,
  name: 'c360-refresh',
  description: 'Daily refresh of Client360: extractions, transformation, policies.',
  project_id: C360_PROJECT_ID,
  created: new Date(NOW.getTime() - 10 * 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 86_400_000).toISOString(),
  schedule: { type: 'cron', cron_expression: '17 2 * * *', timezone: 'Europe/Paris' },
  tasks: [
    ...C360_EXTRACTS.map(([name, , lock], index) => ({
      name: `extract-${name}`,
      type: 'job',
      ref: `job_c360_extract-${name}`,
      ...(lock ? { lock } : {}),
      position: { x: 40, y: 40 + index * 120 },
    })),
    {
      name: 'critical-sources',
      type: 'condition',
      expression: 'steps["extract-boondmanager"].status == "succeeded"',
      depends: C360_EXTRACTS.map(([name]) => `extract-${name}`),
      trigger_rule: 'all_done',
      position: { x: 340, y: 40 },
    },
    {
      name: 'transform',
      type: 'job',
      ref: 'job_c360_transform',
      depends: ['critical-sources'],
      position: { x: 640, y: 40 },
    },
    {
      name: 'policies',
      type: 'job',
      ref: 'job_c360_policies',
      depends: ['transform'],
      position: { x: 940, y: 40 },
    },
  ],
};
/** What the succeeded dlt run declares (`GRAAL_RUN_METRICS` line of the dlt runtime): per table and per phase. */
const DLT_MEASURES: [string, number, string, Record<string, string>][] = [
  ['dlt.rows_loaded', 18_432, 'rows', { pipeline: 'contracts', table: 'contracts' }],
  ['dlt.rows_loaded', 6_120, 'rows', { pipeline: 'contracts', table: 'avenants' }],
  ['dlt.rows_loaded', 2_304, 'rows', { pipeline: 'contracts', table: 'clients' }],
  ['dlt.rows_loaded', 1, 'rows', { pipeline: 'contracts', table: '_dlt_loads' }],
  ['dlt.phase_seconds', 41.2, 'seconds', { phase: 'extract' }],
  ['dlt.phase_seconds', 8.7, 'seconds', { phase: 'normalize' }],
  ['dlt.phase_seconds', 15.3, 'seconds', { phase: 'load' }],
  ['dlt.load_packages', 1, 'count', {}],
];

const SAS_PUBLISHED = `s3://energie-demo/reports/energy-report-sas/${MOCK_SAS_RUN_ID}`;
const sasRun: ContractRun = {
  id: MOCK_SAS_RUN_ID,
  job_id: MOCK_SAS_JOB_ID,
  project_id: MOCK_PROJECT_ID,
  name: '#3',
  status: 'succeeded',
  initiator: 'Camille Martin',
  owner: 'Camille Martin',
  created: new Date(NOW.getTime() - 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 86_400_000).toISOString(),
  metadata: {
    number: 3,
    duration_seconds: 48,
    image: 'graal-runtime/sas:1.0.0',
    resources: '4 vCPU · 8 GiB',
    instance_type: 'standard-4',
    attempt: '1 / 1',
    triggered_by: 'Camille Martin',
    triggered_by_kind: 'user',
    results: {
      engine: 'graal-sas 1.0.0',
      exit_code: 0,
      errors: 0,
      warnings: 0,
      steps: 7,
      outputs: [
        { kind: 'HTML', name: 'report.html', bytes: 48_211, uri: `${SAS_PUBLISHED}/report.html` },
        { kind: 'EXCEL', name: 'summary.xlsx', bytes: 9_734, uri: `${SAS_PUBLISHED}/summary.xlsx` },
        { kind: 'CSV', name: 'regions.csv', bytes: 1_206, uri: `${SAS_PUBLISHED}/regions.csv` },
        { kind: 'LISTING', name: 'listing.txt', uri: `${SAS_PUBLISHED}/listing.txt` },
      ],
    },
  },
};

/**
 * Runs of the `detection-anomalies` job executed on the Nantes edge site (ADR 0085, agent mode): one
 * delivered and finished, the other expired for lack of a link (`RUN_EXPIRED`). Their delivery
 * (`JobRun.delivery`, `RunDelivery`) is returned by `GET /jobs/{id}/runs/{id}` (`db.runDelivery`). Older than
 * the seed's last run (#205): the job list and their statuses do not move.
 */
const EDGE_JOB = JOBS.find((job) => job.id === 'job_c3b5') ?? JOBS[0]!;
const EDGE_DEVICE_ID = 'dev_substation_nantes';
const edgeAt = (secondsAgo: number) => new Date(NOW.getTime() - secondsAgo * 1000).toISOString();
const edgeRun = (number: number, status: string, secondsAgo: number, durationSec: number): ContractRun => ({
  id: `run_${EDGE_JOB.id.slice(4)}_${number}`,
  job_id: EDGE_JOB.id,
  project_id: MOCK_PROJECT_ID,
  device_id: EDGE_DEVICE_ID,
  name: `#${number}`,
  status,
  initiator: ownerName(EDGE_JOB),
  owner: ownerName(EDGE_JOB),
  created: edgeAt(secondsAgo),
  updated: edgeAt(secondsAgo - durationSec),
  metadata: {
    number,
    duration_seconds: durationSec,
    image: 'graal-runtime/python:3.12',
    resources: '0,5 vCPU · 512 MiB',
    attempt: '1 / 1',
    triggered_by: ownerName(EDGE_JOB),
    triggered_by_kind: EDGE_JOB.owner.kind,
  },
});
export const EDGE_RUN_DELIVERED = edgeRun(204, 'succeeded', 3_600, 95);
export const EDGE_RUN_EXPIRED = edgeRun(203, 'failed', 26 * 3_600, 0);
const EDGE_DELIVERIES: Record<string, { state: string; at: string; reason?: string }> = {
  [EDGE_RUN_DELIVERED.id]: { state: 'accepted', at: edgeAt(3_600 - 4) },
  [EDGE_RUN_EXPIRED.id]: { state: 'expired', at: edgeAt(2 * 3_600), reason: 'RUN_EXPIRED' },
};

// The design lab run (#1284) is the one the screenshots show: it is kept identical.
const featured: ContractRun = {
  id: RUN.id,
  job_id: JOBS[0]!.id,
  project_id: MOCK_PROJECT_ID,
  name: `#${RUN.number}`,
  status: RUN.status,
  initiator: 'Claude Code',
  owner: 'Claude Code',
  created: RUN.startedAt,
  updated: RUN.startedAt,
  metadata: {
    number: RUN.number,
    duration_seconds: RUN.elapsedSec,
    image: RUN.image,
    resources: RUN.resources,
    instance_type: RUN.instanceType,
    attempt: RUN.attempt,
    triggered_by: 'Claude Code',
    triggered_by_kind: 'agent',
  },
};

/**
 * Three more projects than the single historical `prj_conso`: without them, the project list has
 * only one row and proves neither sorting, nor search, nor pagination.
 */
const OTHER_PROJECTS: ContractProject[] = [
  {
    id: 'prj_meteo',
    name: 'meteo-references',
    description: 'Temperatures and seasonal normals, shared reference data.',
    owner: 'Awa Diop',
    created: new Date(NOW.getTime() - 150 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 12 * 86_400_000).toISOString(),
    badge: 'info',
    labels: { domain: 'meteo' },
  },
  {
    id: 'prj_reseau',
    name: 'reseau-incidents',
    description: 'Grid incidents and outages by region.',
    owner: 'Camille Martin',
    created: new Date(NOW.getTime() - 95 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 3 * 86_400_000).toISOString(),
    badge: 'warning',
    labels: { domain: 'reseau', criticite: 'average' },
  },
  {
    id: 'prj_bac_a_sable',
    name: 'bac-a-sable',
    description: 'Trials and demos, no production data.',
    owner: 'Léo Nguyen',
    created: new Date(NOW.getTime() - 20 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 1 * 86_400_000).toISOString(),
    badge: 'neutral',
  },
];

/** Workflows of the main project; the other projects stay empty (empty state demonstrated). */
const seedWorkflows: ContractWorkflow[] = [
  {
    id: 'wf_conso_daily',
    name: 'conso-daily',
    description: 'éco2mix ingestion, then regional aggregation.',
    project_id: MOCK_PROJECT_ID,
    created: new Date(NOW.getTime() - 60 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 2 * 86_400_000).toISOString(),
    schedule: {
      type: 'cron',
      cron_expression: '0 6 * * *',
      timezone: 'Europe/Paris',
      infrastructure_id: 'inf_graal_run',
    },
    tasks: [
      { name: 'start', type: 'start' },
      // `ref`: the step leads to its job (rule 21, 2026-11-05).
      { name: 'ingest', type: 'job', ref: 'job_1a7e', depends: ['start'] },
      { name: 'agregation', type: 'job', ref: 'job_8f2c', depends: ['ingest'] },
      { name: 'end', type: 'end', depends: ['agregation'] },
    ],
  },
  {
    id: 'wf_conso_catchup',
    name: 'conso-catchup',
    description: 'Replays a missing day on demand.',
    project_id: MOCK_PROJECT_ID,
    created: new Date(NOW.getTime() - 40 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 9 * 86_400_000).toISOString(),
    schedule: { type: 'once' },
    tasks: [
      { name: 'start', type: 'start' },
      { name: 'rejeu', type: 'job', depends: ['start'] },
    ],
  },
  {
    id: 'wf_conso_hebdo',
    name: 'conso-hebdomadaire',
    description: 'Weekly consolidation and catalog export.',
    project_id: MOCK_PROJECT_ID,
    created: new Date(NOW.getTime() - 30 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 5 * 86_400_000).toISOString(),
    schedule: {
      type: 'cron',
      cron_expression: '0 5 * * 1',
      timezone: 'Europe/Paris',
      infrastructure_id: 'inf_graal_run',
    },
    tasks: [
      { name: 'start', type: 'start' },
      // ADR 0109: two jobs that BIND connections (`SEED_BINDINGS`), as chips on their cards.
      { name: 'consolidation', type: 'job', ref: 'job_4b91', depends: ['start'] },
      { name: 'export', type: 'job', ref: 'job_9c13', depends: ['consolidation'] },
    ],
  },
];

/**
 * A "complete" workflow (ADR 0102): declared parameters, HTTP call, fan-out over the returned list, AI
 * agent and quality check in parallel (fan-out), approval awaiting them (fan-in), sensor, lock.
 * It is the workflow of the smoke tests of the graph editor and run page (`e2e/workflows-graph.spec.ts`).
 */
export const MOCK_COMPLETE_WORKFLOW_ID = 'wf_conso_complete';
export const MOCK_COMPLETE_RUN_ID = 'wfr_complete_3';
const completeWorkflow: ContractWorkflow = {
  id: MOCK_COMPLETE_WORKFLOW_ID,
  name: 'conso-complete',
  description: 'Lists the regions, extracts each one, summarizes and checks, then publishes after approval.',
  project_id: MOCK_PROJECT_ID,
  created: new Date(NOW.getTime() - 3 * 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 86_400_000).toISOString(),
  schedule: { type: 'once' },
  max_parallel_tasks: 6,
  inputs: [
    { name: 'mois', type: 'date', required: true, description: 'Month processed.' },
    { name: 'mode', type: 'string', enum: ['complete', 'incremental'], default: 'incremental' },
    { name: 'threshold_lines', type: 'number', default: '1000' },
    { name: 'publish', type: 'boolean', default: 'true' },
  ],
  tasks: [
    {
      name: 'list-regions',
      type: 'http',
      description: 'The regions published by the ODRÉ API.',
      connection_id: 'cnx_api_odre',
      method: 'GET',
      path: '/api/explore/v2.1/catalog/datasets/eco2mix-regional-cons-def/facets',
      query: { facet: 'libelle_region' },
      expected_status: [200],
      retries: 2,
      position: { x: 40, y: 140 },
    },
    {
      name: 'wait-meteo',
      type: 'wait',
      sensor: 'object',
      bucket_id: 'bkt_energie_demo',
      prefix: 'meteo/{{ params.mois }}/',
      min_count: 1,
      poke_interval_seconds: 60,
      timeout_seconds: 21_600,
      position: { x: 40, y: 320 },
    },
    {
      name: 'extract',
      type: 'job',
      ref: 'job_8f2c',
      depends: ['list-regions'],
      for_each: '{{ steps["list-regions"].outputs.body.regions }}',
      max_parallel: 2,
      parameters: ['region={{ item }}', 'mois={{ params.mois }}'],
      lock: 'eco2mix-state',
      retries: 1,
      // Options visible in the summary (2026-11-05): maximum duration, success condition on the results.
      timeout_seconds: 300,
      success_condition: 'outputs.rows > 0',
      position: { x: 340, y: 140 },
    },
    {
      name: 'ai-summary',
      type: 'agent',
      provider: 'llm',
      prompt: 'Summarize the extracted consumption in five lines: {{ steps.extract.outputs.items | json }}',
      output_format: 'text',
      depends: ['extract'],
      trigger_rule: 'all_done',
      position: { x: 640, y: 60 },
    },
    {
      name: 'controle-quality',
      type: 'catalog',
      provider: 'openmetadata',
      connection_id: 'cnx_api_odre',
      action: 'check_quality',
      entity: 'warehouse.conso.public.eco2mix_regional',
      max_failures: 0,
      depends: ['extract'],
      position: { x: 640, y: 220 },
    },
    {
      name: 'validation',
      type: 'approval',
      message: 'Publish the consumption of {{ params.mois }}?',
      on_timeout: 'fail',
      timeout_seconds: 86_400,
      depends: ['ai-summary', 'controle-quality'],
      position: { x: 940, y: 140 },
    },
    {
      name: 'publish',
      type: 'job',
      ref: 'job_1a7e',
      depends: ['validation', 'wait-meteo'],
      trigger_rule: 'all_success',
      timeout_seconds: 5_400,
      retries: 2,
      retry_delay_seconds: 60,
      position: { x: 1240, y: 220 },
    },
  ],
};

/**
 * History of definitions (ADR 0102 §6): each creation and each modification that changes the
 * definition writes a revision. `conso-complete` has three — a chain of three steps, then the summary and
 * approval, then the current definition — so that the History tab shows a useful restore.
 */
export type MockWorkflowRevision = {
  workflow_id: string;
  revision: number;
  created: string;
  author: string;
  definition: ContractWorkflow;
};

function seedRevisions(workflows: ContractWorkflow[]): MockWorkflowRevision[] {
  const daysAgo = (days: number, hours = 0) =>
    new Date(NOW.getTime() - days * 86_400_000 - hours * 3_600_000).toISOString();
  const pick = (names: string[]) =>
    (completeWorkflow.tasks ?? [])
      .filter((task) => names.includes(task.name))
      .map((task) => ({
        ...task,
        ...(task.depends ? { depends: task.depends.filter((name) => names.includes(name)) } : {}),
      }));
  const complete = (tasks: NonNullable<ContractWorkflow['tasks']>, at: string): ContractWorkflow => ({
    ...structuredClone(completeWorkflow),
    tasks,
    updated: at,
  });
  const first = complete(pick(['list-regions', 'extract', 'publish']), daysAgo(3));
  first.inputs = [{ name: 'mois', type: 'date', required: true }];
  delete first.max_parallel_tasks;
  return [
    ...workflows
      .filter((workflow) => workflow.id !== MOCK_COMPLETE_WORKFLOW_ID)
      .map((workflow) => ({
        workflow_id: workflow.id,
        revision: 1,
        created: workflow.updated,
        author: 'usr_yanis',
        definition: structuredClone(workflow),
      })),
    {
      workflow_id: MOCK_COMPLETE_WORKFLOW_ID,
      revision: 1,
      created: daysAgo(3),
      author: 'usr_yanis',
      definition: first,
    },
    {
      workflow_id: MOCK_COMPLETE_WORKFLOW_ID,
      revision: 2,
      created: daysAgo(2, 4),
      author: CURRENT_USER.id ?? 'usr_camille',
      definition: complete(
        pick(['list-regions', 'extract', 'ai-summary', 'validation', 'publish']).map((task) =>
          task.name === 'validation' ? { ...task, depends: ['ai-summary'] } : task,
        ),
        daysAgo(2, 4),
      ),
    },
    {
      workflow_id: MOCK_COMPLETE_WORKFLOW_ID,
      revision: 3,
      created: completeWorkflow.updated,
      author: CURRENT_USER.id ?? 'usr_camille',
      definition: structuredClone(completeWorkflow),
    },
  ];
}

/** Contract `Infrastructure`, in the shape the mock returns. */
export type ContractInfrastructure = {
  id: string;
  name: string;
  type: string;
  description?: string;
  location?: string;
  country?: string;
  locked: boolean;
  allowed_instance_types?: string[];
  /**
   * `KubernetesTarget` as the server RETURNS it: never a `kubeconfig` (it is written, it is not
   * read back — 89a4417c).
   */
  target?: { type: string; subtype?: string; mode?: string; namespace?: string; context?: string };
  /**
   * Set by the server, read-only (contract 078272fc): `true` when the platform writes the target,
   * `false` as soon as a tenant admin writes kubeconfig, namespace, context or mode.
   */
  trusted?: boolean;
  created: string;
  updated: string;
};

/**
 * Infrastructures per tenant. Workstream 12 delivered ONE global one (empty `tenant_id`), visible to
 * all: that is the nominal case, where the console takes it without asking anything. `graal-admin` carries
 * a second one, so that the choice dialog exists in mock too (Playwright smoke test).
 */
const GLOBAL_INFRASTRUCTURE: ContractInfrastructure = {
  id: 'inf_graal_run',
  name: 'graal-run',
  type: 'kubernetes',
  description: 'Namespace graal-run of the execution cluster.',
  location: 'fr-par',
  country: 'FR',
  locked: false,
  trusted: true,
  // The target as the server returns it: Kubernetes, in-cluster, namespace of the runs (none of its own).
  target: { type: 'kubernetes', mode: 'in-cluster' },
  allowed_instance_types: ['Standard_Development_D2_v1', 'Standard_General_D4_v1', 'Standard_Memory_E8_v1'],
  created: new Date(NOW.getTime() - 3 * 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 3 * 86_400_000).toISOString(),
};
const INFRASTRUCTURES_BY_TENANT: Record<string, ContractInfrastructure[]> = {
  'graal-admin': [
    GLOBAL_INFRASTRUCTURE,
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_graal_run_gpu',
      name: 'graal-run-gpu',
      description: 'GPU nodes reserved for training.',
      allowed_instance_types: ['Standard_General_D4_v1', 'Standard_GPU_N8_v1'],
    },
    /*
     * ADR 0100 (managed warehouses): three infrastructures PRIVATE to the tenant (`type: private`, written by
     * `POST /infrastructures?private_tenant_id=`). The first hosts a managed database; the second targets the
     * runs' namespace, which only the server can refuse (400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED); the
     * third is a cluster written by the tenant admin (`trusted: false`), which the console rules out.
     */
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_private_warehouses',
      name: 'private-warehouses',
      type: 'private',
      description: 'Namespace graal-warehouses, reserved for the organization’s managed databases.',
      target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'graal-warehouses' },
      allowed_instance_types: ['Standard_Development_D2_v1', 'Standard_General_D4_v1'],
    },
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_private_execution',
      name: 'prive-execution',
      type: 'private',
      description: 'Private infrastructure mistakenly placed on the runs namespace.',
      target: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-run' },
      allowed_instance_types: ['Standard_General_D4_v1'],
    },
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_cluster_client',
      name: 'cluster-client',
      type: 'private',
      description: 'Organization cluster, written by its administrator.',
      // An EKS cluster (`KubernetesTarget.subtype`): the list shows the provider's logo (legacy `infra-icon`).
      target: { type: 'kubernetes', subtype: 'eks', mode: 'kubeconfig', namespace: 'data' },
      trusted: false,
    },
  ],
};

/**
 * ADR 0114: the private infrastructure of `energie-demo` that carries its managed KDC (`graal.mock.kerberos`
 * scenarios).
 */
export const KERBEROS_INFRASTRUCTURE: ContractInfrastructure = {
  ...GLOBAL_INFRASTRUCTURE,
  id: 'inf_kerberos_energie',
  name: 'kerberos-energie',
  type: 'private',
  description: 'Namespace graal-kerberos, reserved for the organization’s managed KDC.',
  target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'graal-kerberos' },
  allowed_instance_types: ['Standard_Development_D2_v1'],
};

/**
 * ADR 0114, lot K3: the clusters of the CUSTOMER of `energie-demo` (scenario `graal.mock.kerberos-k2 = demo`),
 * written by the tenant administrator, hence NOT trusted. `cluster-client` carries the Secret of a
 * `cluster-secret` identity; `cluster-read` (namespace ending in `-read`): the user does not have
 * `/infrastructure/edit` (403, mock convention); `prive-runs` targets the namespace of the platform runs,
 * which only the server can refuse (explicit 400).
 */
export const CLIENT_CLUSTER_INFRASTRUCTURES: ContractInfrastructure[] = [
  {
    ...GLOBAL_INFRASTRUCTURE,
    id: 'inf_cluster_client_energie',
    name: 'cluster-client',
    type: 'private',
    description: 'Data team cluster, written by the organization administrator.',
    target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'team-client' },
    trusted: false,
  },
  {
    ...GLOBAL_INFRASTRUCTURE,
    id: 'inf_cluster_read_energie',
    name: 'cluster-read',
    type: 'private',
    description: 'Cluster of another team: read-only for Camille.',
    target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'team-read' },
    trusted: false,
  },
  {
    ...GLOBAL_INFRASTRUCTURE,
    id: 'inf_private_runs_energie',
    name: 'prive-runs',
    type: 'private',
    description: 'Private infrastructure mistakenly placed on the runs namespace.',
    target: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-run' },
  },
];

/** Tenants without any project (console empty state). */
export const EMPTY_TENANTS = ['northern-council'];

export const CURRENT_USER: ContractUser = {
  id: 'usr_camille',
  remote_user_id: '3f6c1d2a-8b4e-4c7a-9e1f-0a5b6c7d8e01',
  username: 'camille.martin',
  firstname: 'Camille',
  lastname: 'Martin',
  email: 'camille.martin@energie-demo.fr',
};

/**
 * Catalog of instance types (contract `InstanceType`, all fields filled in since lot L5,
 * which shows them). The GPU type is allowed only by the `graal-run-gpu` infrastructure of the
 * `graal-admin` tenant: the "Instance types" screen shows which infrastructures accept each one.
 */
export const INSTANCE_TYPES: ContractInstanceType[] = [
  {
    id: 'Standard_Development_D2_v1',
    family: 'development',
    generation: 1,
    cpus: 2,
    memory: '4Gi',
    storage: '20Gi',
    gpus: 0,
  },
  {
    id: 'Standard_General_D4_v1',
    family: 'general',
    generation: 1,
    cpus: 4,
    memory: '8Gi',
    storage: '50Gi',
    gpus: 0,
  },
  {
    id: 'Standard_Memory_E8_v1',
    family: 'memory',
    generation: 1,
    cpus: 8,
    memory: '32Gi',
    storage: '100Gi',
    gpus: 0,
  },
  {
    id: 'Standard_GPU_N8_v1',
    family: 'gpu',
    generation: 1,
    cpus: 8,
    memory: '64Gi',
    storage: '200Gi',
    gpus: 1,
    gpu_memory: '24Gi',
  },
];

/**
 * An instance type as graal-api SERIALIZES it: `memory`, `storage` and `gpu_memory` are `DataSize`s
 * that `DataSizeSerializer` writes through `DataSize#toString()`, in bytes ("4294967296B"), whatever the form
 * of the seed ("4GB", "4Gi"). The mock returned the seed: the console showed "4Gi" in the mockup and
 * "4294967296B" in production (2026-10-30). The fixtures keep their readable form, the response takes the
 * server's.
 */
export function servedInstanceType<T extends { memory?: string; storage?: string; gpu_memory?: string }>(
  type: T,
): T {
  const served = { ...type };
  for (const key of ['memory', 'storage', 'gpu_memory'] as const) {
    const bytes = parseDataSize(type[key]);
    if (bytes !== undefined) served[key] = `${Math.round(bytes)}B`;
  }
  return served;
}

/**
 * Graphs of the low-code editor. The flow (nodes + edges) lives in `metadata.flow`: the contract's
 * `Graph` schema has no field for that, and this is already the legacy convention
 * (`draw/draw.service.ts`, patch on `/metadata/flow`). The mocks do not invent it.
 */
/**
 * `structure` of the read: without it, the low-code engine refuses the aggregation (400,
 * `SchemaVisitor`) and `toDag` stops at `missingStructure`. The design lab mockups do not
 * show it; the graph served by the mocks, which is exported and from which a job is created, carries it.
 */
const CONSUMPTION_STRUCTURE = 'region:str, date:str, annee:int32, consommation_mw:double, temperature:double';

const consumption = {
  nodes: FLOW_NODES.map((node) => ({
    id: node.id,
    type: node.data.nodeType,
    kind: node.data.kind,
    position: node.position,
    params: {
      ...Object.fromEntries(node.data.params.map((param) => [param.key, param.value])),
      ...(node.data.nodeType === 'readS3' ? { structure: CONSUMPTION_STRUCTURE } : {}),
    },
  })),
  edges: FLOW_EDGES.map((edge) => ({ id: edge.id, source: edge.source, target: edge.target })),
};

const weather = {
  nodes: [
    {
      id: 'read',
      type: 'readSql',
      kind: 'source',
      position: { x: 0, y: 40 },
      params: { path: 'meteo.normales_saisonnieres' },
    },
    {
      id: 'ecrire',
      type: 'writeTable',
      kind: 'sink',
      position: { x: 340, y: 40 },
      params: { path: 'curated.meteo_jointe', mode: 'overwrite' },
    },
  ],
  edges: [{ id: 'm1', source: 'read', target: 'ecrire' }],
};

const SEED_GRAPHS: ContractGraph[] = [
  {
    id: 'gph_conso',
    name: 'conso-regionale',
    description: 'éco2mix × temperatures join, regional aggregation.',
    version: '0.1',
    type: 'lowcode',
    owner: 'Camille Martin',
    created: new Date(NOW.getTime() - 20 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 2 * 86_400_000).toISOString(),
    metadata: { flow: consumption, preview: '', compatible_framework: { pyspark: true, pandas: true } },
  },
  {
    id: 'gph_meteo',
    name: 'join-meteo',
    description: 'Weather reference data copied to the catalog.',
    version: '0.1',
    type: 'lowcode',
    owner: 'Awa Diop',
    created: new Date(NOW.getTime() - 14 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 6 * 86_400_000).toISOString(),
    metadata: { flow: weather, preview: '', compatible_framework: { pyspark: true, pandas: true } },
  },
];

/**
 * Seed workflow runs: one succeeded, one failed (stopped at the aggregation), one running.
 * Three states, because the `workflow-run-detail.md` brief asks for a screenshot with several
 * events of different steps.
 */
const WORKFLOW_RUN_SEED: {
  id: string;
  workflow: string;
  number: number;
  status: string;
  ageDays: number;
  duration: number | null;
  failedAt?: string;
  project?: string;
}[] = [
  {
    id: 'wfr_conso_42',
    workflow: 'wf_conso_daily',
    number: 42,
    status: 'succeeded',
    ageDays: 1,
    duration: 412,
  },
  {
    id: 'wfr_conso_41',
    workflow: 'wf_conso_daily',
    number: 41,
    status: 'failed',
    ageDays: 2,
    duration: 118,
    failedAt: 'agregation',
  },
  // 30 min before NOW: earlier than the screenshot, so `advanceWorkflowRun` leaves it "running".
  {
    id: 'wfr_conso_43',
    workflow: 'wf_conso_daily',
    number: 43,
    status: 'running',
    ageDays: 0.02,
    duration: 1_680,
  },
  {
    id: 'wfr_complete_3',
    workflow: 'wf_conso_complete',
    number: 3,
    status: 'running',
    ageDays: 0.03,
    duration: 2_400,
  },
  // The last run of `c360-refresh`: each step has its badge (nodes with footers, the tallest).
  {
    id: 'wfr_c360_6',
    workflow: MOCK_C360_WORKFLOW_ID,
    number: 6,
    status: 'failed',
    ageDays: 0.7,
    duration: 1_260,
    failedAt: 'policies',
    project: 'prj_reseau',
  },
  {
    id: 'wfr_hebdo_7',
    workflow: 'wf_conso_hebdo',
    number: 7,
    status: 'succeeded',
    ageDays: 4,
    duration: 902,
  },
];

/**
 * Permissions returned by `GET /permissions`. Deliberately **incomplete on jobs**:
 * `/job/grant` is missing, so the "Manage roles" button of a job detail stays disabled.
 * That is the visible proof, on a screenshot, that the `Can` pattern does its job.
 */
const PERMISSIONS: Record<string, string[]> = {
  // Camille holds Tenant Administrator in the seed: they can create roles AND grant
  // or revoke assignments (`/tenant/grant`, `/project/grant`). `/job/grant` stays
  // deliberately ABSENT further down: it is the proof, on a screenshot, that `Can` greys an action.
  tenant: [
    '/project/create',
    '/project/read',
    '/workflow/create',
    '/workflow/read',
    '/role/create',
    '/role/delete',
    '/tenant/grant',
    // Lot L2 (Data): writing the glossary (`/catalog/edit` on the tenant). ADR 0096: creating a
    // data resource = `/<r>/create` on the tenant — layer (`/catalog/create`), bucket
    // (`/bucket/create`, plus `/bucket/edit`), warehouse, stream (further down).
    '/catalog/edit',
    '/catalog/create',
    '/bucket/create',
    '/datawarehouse/create',
    // ADR 0120: a managed store (graph, vectors, search) is created like a warehouse.
    '/datastore/create',
    // Lot L4 (Access): chains of `CommonActions` (`IDENTITY_CREATE`, `SECRET_CREATE`…). The backend
    // checks only part of them (secrets, identity providers); the console guards all of them.
    '/identity/create',
    '/secret/create',
    '/user/create',
    '/group/create',
    '/identity-provider/create',
    // Lot L5 (administration and execution). `/tenant/admin` = `CommonActions.TENANT_ADMIN`, which
    // `InfrastructureManager#createInfrastructure` requires; the console guards with it the administration
    // actions that the backend does not guard (firewall, enrollment) or reserves to the platform
    // admin (runtimes).
    '/tenant/admin',
    '/workspace/create',
    '/stream/create',
    '/bridge/create',
    // Gallery of low-code templates and actions (#54): `CommonActions.LOWCODE_READ` / `LOWCODE_EXECUTE`,
    // on the tenant.
    '/lowcode/read',
    '/lowcode/execute',
    // Lot L08 (ADR 0080): LLM gateway, RAG, governed agents and approvals, on the tenant.
    '/llm/admin',
    '/rag/admin',
    '/agent/read',
    '/agent/admin',
    '/approval/read',
    '/approval/decide',
  ],
  // `/role/*`: pattern as the backend returns it (`/*`, `/job/*`) — the `Can` pattern understands them.
  role: ['/role/*'],
  project: [
    '/project/read',
    // 2026-10-23: project settings (`ProjectManager`: `/project/edit` for the PATCH, further down;
    // `/project/delete` for deletion).
    '/project/delete',
    '/job/read',
    '/job/edit',
    '/workflow/read',
    '/workflow/edit',
    '/workflow/delete',
    '/project/grant',
    // Lot L3 (ML): chains of `CommonActions` (`EXPERIMENT_CREATE`, `EXPERIMENT_READ`).
    '/experiment/create',
    '/experiment/read',
    // Lot L02 (ADR 0042 §1): the model registry is guarded by the experiment permissions OF THE PROJECT.
    '/experiment/edit',
    '/experiment/delete',
    // Lot L5: `EndpointManager#createEndpoint` checks `ENDPOINT_CREATE` on the project.
    '/endpoint/create',
    // Lot L06 (orchestration): `CommonActions.RUN_CREATE` guards backfills and triggers
    // (`BackfillManager`, `TriggerManager`), on the project or on the target.
    '/run/create',
    // Lot L08: the gateway (read, use, administer the keys), the RAG, the project approvals.
    '/llm/read',
    '/llm/use',
    '/llm/admin',
    '/rag/read',
    '/rag/write',
    '/rag/admin',
    '/agent/read',
    '/approval/read',
    '/approval/decide',
    // Lot L07: writing, testing and inspecting a data connection (`DataConnectionManager#edit`).
    '/project/edit',
  ],
  // `/run/cancel` on the job: "Cancel" of the run detail is clickable.
  job: ['/job/read', '/job/edit', '/run/cancel', '/run/create'],
  workflow: ['/workflow/read', '/workflow/edit', '/run/create'],
  // Legacy chains (`init-data-permission.csv`, `CommonActions`): `/catalog/delete` guards the
  // deletion of a catalog entry, like `catalog-details.component.html`.
  catalog: ['/catalog/read', '/catalog/edit', '/catalog/delete', '/catalog/grant'],
  bucket: ['/bucket/read', '/bucket/edit', '/bucket/delete'],
  // `/datawarehouse/delete` present since 2026-10-23: deletion goes through an explicit
  // confirmation (`DeleteAction`), like that of a bucket or a project.
  datawarehouse: ['/datawarehouse/read', '/datawarehouse/edit', '/datawarehouse/delete'],
  // ADR 0120: a managed store — read, modify (scale, start/stop), delete.
  datastore: ['/datastore/read', '/datastore/edit', '/datastore/delete'],
  // `/experiment/grant` deliberately absent, like `/job/grant`: the screenshot shows `Can` greying.
  experiment: ['/experiment/read', '/experiment/edit', '/experiment/delete'],
  // Lot L4 (Access). `/secret/grant` present: the Access tab of a secret grants and revokes.
  identity: ['/identity/read', '/identity/edit', '/identity/delete'],
  application: ['/application/read', '/application/delete'],
  secret: ['/secret/read', '/secret/edit', '/secret/delete', '/secret/grant'],
  user: ['/user/read', '/user/edit', '/user/delete'],
  group: ['/group/read', '/group/edit', '/group/delete'],
  // `IdentityProviderManager` guards deletion by `/identity-provider/edit` (not `/delete`).
  'identity-provider': ['/identity-provider/read', '/identity-provider/edit'],
  // Lot L5: chains of `CommonActions` (`WORKSPACE_*`, `ENDPOINT_*`, `STREAM_*`, `BRIDGE_*`,
  // `DEVICE_*`, `INFRASTRUCTURE_*`).
  workspace: ['/workspace/read', '/workspace/edit', '/workspace/delete', '/workspace/grant'],
  endpoint: ['/endpoint/read', '/endpoint/edit', '/endpoint/delete'],
  stream: ['/stream/read', '/stream/edit', '/stream/delete'],
  bridge: ['/bridge/read', '/bridge/edit', '/bridge/delete'],
  device: ['/device/read', '/device/edit', '/device/delete'],
  infrastructure: ['/infrastructure/read', '/infrastructure/edit', '/infrastructure/delete'],
};

export const permissionsFor = (resourceType: string): string[] => PERMISSIONS[resourceType] ?? [];

// --- governance (act 7b): roles, identities, assignments, audit, notifications ----------------
// Shapes MEASURED on graal-api on 2026-09-25 (not those of the contract when they differ):
// `GET /assignments` returns composite rows `{assignment, role, principal}`, `GET /auditlogs`
// sign-ins `{type:'login', ip, location, user, created}`, `GET /notifications` the internal
// shape `{icon, to, subject, body, vars}`.

export type ContractRole = {
  id: string;
  name: string;
  type: string;
  description?: string;
  created: string;
  updated: string;
  metadata?: null;
};
export type ContractIdentity = {
  id: string;
  type: string;
  name: string;
  description?: string;
  locked: boolean;
  created: string;
  updated: string;
  /**
   * Client secret, OPENED: `IdentityManager#findIdentities` opens the sealed value and
   * `Views.Internal` lets it through for an administrator (Camille is one). The console redacts it
   * (`src/api/redact.ts`); the mock returns it so that this redaction is exercised.
   */
  secret?: string;
};
/** Contract `Group`. */
export type ContractGroup = {
  id: string;
  name: string;
  description?: string;
  created: string;
  updated: string;
  /** ADR 0121: `origin: 'scim'` and `external_id` of a group managed by the directory (read-only outside SCIM). */
  metadata?: Record<string, unknown>;
  locked?: boolean;
};
/**
 * `Application`: personal API token. The backend now returns `remote_application_secret` only at
 * creation (SEC-10, 2026-10-06; before, in clear text at each read). The mock STILL returns it on read,
 * on purpose: that is what proves the console redacts it (`access-api.test.ts`).
 */
export type ContractApplication = {
  id: string;
  name: string;
  description?: string;
  user_id: string;
  remote_application_id: string;
  remote_application_secret: string;
  created: string;
  updated: string;
};
export type ContractRoleAssignment = {
  id: string;
  resource_id: string;
  resource_type: string;
  principal_type: string;
  principal_id: string;
  role_id: string;
  created: string;
  updated: string;
  metadata?: null;
  expires_at?: string;
  expired?: boolean;
};
export type ContractAssignmentRow = {
  assignment: ContractRoleAssignment;
  role: ContractRole | undefined;
  principal: ContractUser | ContractIdentity | ContractGroup | ContractApplication | undefined;
};
export type ContractAuditLog = {
  type: string;
  ip: string;
  location?: { country: string; city: string };
  user: ContractUser;
  created: string;
};
export type ContractNotification = {
  id: number;
  /** Absent from the seed: it belongs to the organization that reads it. */
  tenant_id?: string;
  /** Who sent it through the API, set by the server. Absent: the platform wrote it. */
  sender?: { type: string; id: string; name: string };
  icon: string;
  to: string;
  subject: string;
  body: string;
  vars: Record<string, unknown>;
  created?: string;
  link?: string;
};

const daysAgo = (n: number) => new Date(NOW.getTime() - n * 86_400_000).toISOString();
const minutesAgo = (n: number) => new Date(NOW.getTime() - n * 60_000).toISOString();

const SEED_ROLES: ContractRole[] = [
  {
    id: 'rol_tenant_admin',
    name: 'Tenant Administrator',
    type: 'internal',
    description: 'All permissions on the organization.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_project_owner',
    name: 'Project Owner',
    type: 'internal',
    description: 'All permissions on a project, its jobs and its workflows.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_project_contributor',
    name: 'Project Contributor',
    type: 'internal',
    description: 'Create, edit and launch jobs and workflows — without deleting them.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_project_reader',
    name: 'Project Reader',
    type: 'internal',
    description: 'Read-only on a project.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_job_reader',
    name: 'Job Reader',
    type: 'internal',
    description: 'Read-only on a job.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  // The seeded catalog roles, with the ids of the backend.
  {
    id: '0000-0000-0000-0047',
    name: 'Catalog Owner',
    type: 'internal',
    description: 'All permissions on a catalog, a database or a table.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: '0000-0000-0000-0048',
    name: 'Catalog Contributor',
    type: 'internal',
    description: 'Read and edit data in the catalog.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: '0000-0000-0000-0049',
    name: 'Catalog Reader',
    type: 'internal',
    description: 'Read data in the catalog.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
];

/** A few entries of `GET /permissions/catalog`: enough to tick and to group. */
const PERMISSION_CATALOGUE = [
  '/project/create',
  '/project/read',
  '/job/read',
  '/job/edit',
  '/secret/create',
  '/secret/read',
  '/group/read',
];

/** Patterns as `GET /roles/{id}/permissions` returns them: `/*` grants everything, `/job/*` all actions on jobs. */
const ROLE_PERMISSIONS: Record<string, string[]> = {
  rol_tenant_admin: ['/*'],
  rol_project_owner: ['/project/*', '/job/*', '/workflow/*'],
  rol_project_contributor: [
    '/project/read',
    '/job/read',
    '/job/edit',
    '/run/create',
    '/workflow/read',
    '/workflow/edit',
  ],
  rol_project_reader: ['/project/read', '/job/read', '/workflow/read'],
  rol_job_reader: ['/job/read'],
  '0000-0000-0000-0047': ['/catalog/*'],
  '0000-0000-0000-0048': ['/catalog/read', '/catalog/edit'],
  '0000-0000-0000-0049': ['/catalog/read'],
};

export const OTHER_USERS: ContractUser[] = [
  {
    id: 'usr_yanis',
    remote_user_id: '3f6c1d2a-8b4e-4c7a-9e1f-0a5b6c7d8e02',
    username: 'yanis.benali',
    firstname: 'Yanis',
    lastname: 'Benali',
    email: 'yanis.benali@energie-demo.fr',
  },
];

/**
 * Users of the tenant (lot L4: `/users` now has a screen). Camille is locked — the
 * first administrator cannot be deleted (`UserManager#deleteUserById` → `USER_LOCKED`). Claire
 * arrives through the organization's identity provider (`origin`).
 */
const SEED_USERS: ContractUser[] = [
  { ...CURRENT_USER, origin: 'keycloak', created: daysAgo(400), updated: daysAgo(3), locked: true },
  { ...OTHER_USERS[0]!, origin: 'keycloak', created: daysAgo(90), updated: daysAgo(30), locked: false },
  {
    id: 'usr_claire',
    remote_user_id: '3f6c1d2a-8b4e-4c7a-9e1f-0a5b6c7d8e03',
    username: 'claire.dupont',
    firstname: 'Claire',
    lastname: 'Dupont',
    email: 'claire.dupont@energie-demo.fr',
    description: 'Data scientist, consumption forecasting.',
    origin: 'microsoft',
    created: daysAgo(12),
    updated: daysAgo(12),
    locked: false,
  },
  {
    // ADR 0121: set by Entra (SCIM) BEFORE their first sign-in — `externalId` = their Entra objectId.
    id: 'usr_ines_moreau',
    username: 'ines.moreau',
    firstname: 'Inès',
    lastname: 'Moreau',
    email: 'ines.moreau@energie-demo.fr',
    origin: 'scim',
    metadata: {
      external_id: '9b2e4f60-3c1d-4a8e-b7f5-2d6c8e0a1f34',
      scim_user_name: 'ines.moreau@energie-demo.fr',
      scim_active: true,
      scim_display_name: 'Inès Moreau',
    },
    created: daysAgo(2),
    updated: daysAgo(2),
    locked: false,
  },
];

/** Group of the demo seed (`dev/seed/graal_seed/steps.py`, `GROUP_NAME = "data-team"`). */
const SEED_GROUPS: ContractGroup[] = [
  {
    id: 'grp_data_team',
    name: 'data-team',
    description: 'Engineers and data scientists of the energy projects.',
    created: daysAgo(30),
    updated: daysAgo(30),
    locked: false,
  },
  {
    id: 'grp_dsi',
    name: 'dsi-exploitation',
    description: 'Platform operations on the IT department side.',
    created: daysAgo(60),
    updated: daysAgo(60),
    locked: false,
  },
  {
    // ADR 0121: Entra group, set by SCIM — read-only outside the directory (409 `GROUP_MANAGED_BY_SCIM`).
    id: 'grp_entra_analystes',
    name: 'Energy Analysts',
    created: daysAgo(2),
    updated: daysAgo(2),
    metadata: { origin: 'scim', external_id: '4d7a1c2e-8f3b-4e6d-9a0c-5b1e7f2d3c48' },
    locked: false,
  },
];

/** Fake values, without entropy: they only serve to prove that the console redacts them. */
const DEMO_SECRET = (name: string) => `dummy-value-${name}`;

const SEED_APPLICATIONS: ContractApplication[] = [
  {
    id: 'app_desk_camille',
    name: 'camille-workstation',
    description: 'Camille’s local scripts and notebooks.',
    user_id: CURRENT_USER.id,
    remote_application_id: 'kc-client-camille-workstation',
    remote_application_secret: DEMO_SECRET('camille-workstation'),
    created: daysAgo(20),
    updated: daysAgo(20),
  },
];

/** The service account of the MCP server: it is the one that act 7b revokes live. */
export const AGENT_IDENTITY_ID = 'idn_agent_mcp';
const SEED_IDENTITIES: ContractIdentity[] = [
  {
    id: AGENT_IDENTITY_ID,
    type: 'internal',
    name: 'agent-mcp',
    description:
      'Service account of the MCP server (Claude) — limited to project conso-energie, without delete tools.',
    locked: false,
    created: daysAgo(3),
    updated: daysAgo(3),
    secret: DEMO_SECRET('agent-mcp'),
  },
];

export const AGENT_ASSIGNMENT_ID = 'asg_agent_mcp';
const SEED_ASSIGNMENTS: ContractRoleAssignment[] = [
  {
    id: 'asg_camille_admin',
    resource_type: 'tenant',
    resource_id: 'energie-demo',
    principal_type: 'user',
    principal_id: CURRENT_USER.id,
    role_id: 'rol_tenant_admin',
    created: daysAgo(200),
    updated: daysAgo(200),
  },
  {
    id: 'asg_camille_owner',
    resource_type: 'project',
    resource_id: MOCK_PROJECT_ID,
    principal_type: 'user',
    principal_id: CURRENT_USER.id,
    role_id: 'rol_project_owner',
    created: daysAgo(200),
    updated: daysAgo(200),
  },
  {
    id: AGENT_ASSIGNMENT_ID,
    resource_type: 'project',
    resource_id: MOCK_PROJECT_ID,
    principal_type: 'identity',
    principal_id: AGENT_IDENTITY_ID,
    role_id: 'rol_project_contributor',
    created: daysAgo(3),
    updated: daysAgo(3),
  },
  {
    id: 'asg_yanis_reader',
    resource_type: 'project',
    resource_id: MOCK_PROJECT_ID,
    principal_type: 'user',
    principal_id: 'usr_yanis',
    role_id: 'rol_project_reader',
    created: daysAgo(30),
    updated: daysAgo(30),
  },
  // Rights on the `iceberg` catalog, its database and one table (ids of `data-db.ts`).
  {
    id: 'asg_iceberg_owner',
    resource_type: 'catalog',
    resource_id: '3c8d1f70-2a6b-4e9c-b1d4-6f0a7e2c9b80',
    principal_type: 'user',
    principal_id: CURRENT_USER.id,
    role_id: '0000-0000-0000-0047',
    created: daysAgo(20),
    updated: daysAgo(20),
  },
  {
    id: 'asg_namespace_contributor',
    resource_type: 'catalog',
    resource_id: '9e1d4b7a-3c2f-4e8a-b6d1-000000000008',
    principal_type: 'group',
    principal_id: 'grp_data_team',
    role_id: '0000-0000-0000-0048',
    created: daysAgo(12),
    updated: daysAgo(12),
  },
  {
    id: 'asg_conso_claire',
    resource_type: 'catalog',
    resource_id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000101',
    principal_type: 'user',
    principal_id: 'usr_claire',
    role_id: '0000-0000-0000-0049',
    created: daysAgo(4),
    updated: daysAgo(4),
  },
  {
    id: 'asg_conso_camille',
    resource_type: 'catalog',
    resource_id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000101',
    principal_type: 'user',
    principal_id: CURRENT_USER.id,
    role_id: '0000-0000-0000-0049',
    created: daysAgo(2),
    updated: daysAgo(2),
  },
];

/** The backend logs the sign-in of a machine identity like a `User` (username = identity name). */
const AGENT_AS_USER: ContractUser = {
  id: AGENT_IDENTITY_ID,
  username: 'agent-mcp',
  firstname: 'agent-mcp',
  lastname: '',
  email: '',
};
const SEED_AUDIT: ContractAuditLog[] = [
  // No `location` for a machine identity: the `Location` schema is not nullable.
  { type: 'login', ip: '10.12.0.41', user: AGENT_AS_USER, created: minutesAgo(3) },
  {
    type: 'login',
    ip: '10.12.0.8',
    location: { country: 'FR', city: 'Nantes' },
    user: CURRENT_USER,
    created: minutesAgo(42),
  },
  {
    type: 'login_error',
    ip: '10.12.0.23',
    location: { country: 'FR', city: 'Rennes' },
    user: OTHER_USERS[0]!,
    created: minutesAgo(95),
  },
  {
    type: 'login',
    ip: '10.12.0.23',
    location: { country: 'FR', city: 'Rennes' },
    user: OTHER_USERS[0]!,
    created: minutesAgo(94),
  },
  { type: 'login', ip: '10.12.0.41', user: AGENT_AS_USER, created: daysAgo(1) },
  {
    type: 'login',
    ip: '10.12.0.8',
    location: { country: 'FR', city: 'Nantes' },
    user: CURRENT_USER,
    created: daysAgo(1),
  },
  {
    type: 'logout',
    ip: '10.12.0.8',
    location: { country: 'FR', city: 'Nantes' },
    user: CURRENT_USER,
    created: daysAgo(2),
  },
  {
    type: 'login',
    ip: '10.12.0.8',
    location: { country: 'FR', city: 'Nantes' },
    user: CURRENT_USER,
    created: daysAgo(2),
  },
];

/** Same notifications as the design lab, in the shape the backend actually emits: oldest first. */
const SEED_NOTIFICATIONS: ContractNotification[] = [...NOTIFICATIONS]
  .reverse()
  .map((notification, index) => ({
    id: index + 1,
    icon: notification.kind === 'failure' ? 'failed' : notification.kind,
    to: CURRENT_USER.id,
    subject: notification.title,
    body: notification.detail,
    created: notification.at,
    ...(notification.kind === 'agent'
      ? { sender: { type: 'client', id: 'agent-mcp', name: 'agent-mcp' } }
      : {}),
    ...(notification.id === 'n1' ? { link: '/projects/prj_conso/jobs/job_8f2c/runs/run_01J8Z6K4Q2' } : {}),
    vars: {
      at: notification.at,
      ...(notification.kind === 'agent' ? { actor: 'agent-mcp', actor_kind: 'agent', tool: 'run_job' } : {}),
    },
  }));

type State = {
  tenants: ContractTenant[];
  projects: ContractProject[];
  jobs: ContractJob[];
  runs: ContractRun[];
  workflows: ContractWorkflow[];
  workflowRuns: ContractWorkflowRun[];
  workflowRevisions: MockWorkflowRevision[];
  graphs: ContractGraph[];
  /** Number of the next run created by `POST /jobs/{id}/runs`. */
  nextRunNumber: number;
  nextWorkflowRunNumber: number;
  roles: ContractRole[];
  rolePermissions: Record<string, string[]>;
  identities: ContractIdentity[];
  users: ContractUser[];
  groups: ContractGroup[];
  applications: ContractApplication[];
  assignments: ContractRoleAssignment[];
  auditLogs: ContractAuditLog[];
  notifications: ContractNotification[];
};

function freshState(): State {
  return {
    tenants: TENANTS.map((tenant) => ({ id: tenant.id, name: tenant.name, realm: tenant.realm })),
    projects: [
      {
        id: MOCK_PROJECT_ID,
        name: PROJECT,
        description: 'Regional electricity consumption — éco2mix, temperatures, forecasts.',
        owner: 'Camille Martin',
        created: new Date(NOW.getTime() - 200 * 86_400_000).toISOString(),
        updated: RUN.startedAt,
        badge: 'primary',
        labels: { domain: 'energie', criticite: 'high' },
      },
      ...OTHER_PROJECTS.map((project) => ({ ...project })),
    ],
    jobs: [...seedJobs, sasJob, dockerJob, dbtJob, dltJob, ...c360Jobs],
    runs: [
      featured,
      ...seedRuns.filter((run) => run.job_id !== featured.job_id),
      sasRun,
      ...dltRuns.map((run) => ({ ...run })),
      { ...EDGE_RUN_DELIVERED },
      { ...EDGE_RUN_EXPIRED },
    ],
    workflows: [...seedWorkflows, completeWorkflow, c360Workflow].map((workflow) => ({ ...workflow })),
    workflowRevisions: seedRevisions(seedWorkflows),
    workflowRuns: WORKFLOW_RUN_SEED.map((seed) => ({
      id: seed.id,
      workflow_id: seed.workflow,
      project_id: seed.project ?? MOCK_PROJECT_ID,
      name: `#${seed.number}`,
      status: seed.status,
      owner: 'Camille Martin',
      created: new Date(NOW.getTime() - seed.ageDays * 86_400_000).toISOString(),
      updated: new Date(NOW.getTime() - seed.ageDays * 86_400_000).toISOString(),
      metadata: {
        number: seed.number,
        duration_seconds: seed.duration,
        triggered_by: 'Camille Martin',
        triggered_by_kind: 'user',
        ...(seed.failedAt ? { failed_step: seed.failedAt } : {}),
      },
    })),
    graphs: SEED_GRAPHS.map((graph) => ({ ...graph })),
    nextRunNumber: RUN.number + 1,
    nextWorkflowRunNumber: 44,
    roles: SEED_ROLES.map((role) => ({ ...role })),
    rolePermissions: { ...ROLE_PERMISSIONS },
    identities: SEED_IDENTITIES.map((identity) => ({ ...identity })),
    users: SEED_USERS.map((user) => ({ ...user })),
    groups: SEED_GROUPS.map((group) => ({ ...group })),
    applications: SEED_APPLICATIONS.map((application) => ({ ...application })),
    assignments: SEED_ASSIGNMENTS.map((assignment) => ({ ...assignment })),
    auditLogs: SEED_AUDIT.map((entry) => ({ ...entry })),
    notifications: SEED_NOTIFICATIONS.map((notification) => ({ ...notification })),
  };
}

type PatchOperation = { op: string; path: string; value?: unknown };

/** Readable id derived from a name (`data-team` → `data_team`). */
const slug = (value: string) =>
  value
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '_')
    .replace(/^_+|_+$/gu, '');

/** JSON Patch on an element of a state list; `updated` advances. */
function patchIn<T extends { id: string; updated?: string }>(
  items: T[],
  id: string,
  operations: PatchOperation[],
): T | undefined {
  const item = items.find((candidate) => candidate.id === id);
  if (!item) return undefined;
  for (const operation of operations) applyPatch(item as Record<string, unknown>, operation);
  item.updated = new Date().toISOString();
  return item;
}

function removeFrom<T extends { id: string }>(items: T[], id: string, replace: (next: T[]) => void): boolean {
  const next = items.filter((item) => item.id !== id);
  if (next.length === items.length) return false;
  replace(next);
  // An orphan assignment makes no sense: the deleted principal loses its roles.
  state.assignments = state.assignments.filter((assignment) => assignment.principal_id !== id);
  return true;
}

let state = freshState();
/** Runs canceled by `PATCH …/runs/{runId}` (`replace /status killed`): they end `cancelled`. */
let killed = new Set<string>();
/**
 * Suffix of the ids created by the console (tokens, assignments): a counter, not the clock.
 * Two runs of the smoke tests give the same ids, hence the same screenshots (an `idn_…`
 * shows on the token creation screen). Reset with the state.
 */
let sequence = 0;
const nextSuffix = () => (++sequence).toString(36);

export function resetDb(): void {
  state = freshState();
  killed = new Set<string>();
  sequence = 0;
}

export const db = {
  // --- governance ---------------------------------------------------------
  roles: () => state.roles,
  role: (roleId: string) => state.roles.find((role) => role.id === roleId),
  rolePermissions: (roleId: string) => state.rolePermissions[roleId] ?? [],
  permissionCatalogue: () => PERMISSION_CATALOGUE,
  setRolePermissions: (roleId: string, permissions: string[]) => {
    state.rolePermissions[roleId] = permissions;
    return permissions;
  },
  createRole: (input: {
    name: string;
    description?: string;
    type?: string;
    permissions?: string[];
  }): ContractRole => {
    const slug = input.name
      .trim()
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '_');
    const role: ContractRole = {
      id: `rol_${slug}`,
      name: input.name.trim(),
      type: input.type ?? 'custom',
      ...(input.description ? { description: input.description } : {}),
      created: new Date().toISOString(),
      updated: new Date().toISOString(),
    };
    state.roles.push(role);
    state.rolePermissions[role.id] = input.permissions ?? [];
    return role;
  },
  deleteRole: (roleId: string): boolean => {
    const before = state.roles.length;
    state.roles = state.roles.filter((role) => role.id !== roleId);
    // The backend also deletes the role's assignments: an orphan assignment makes no sense.
    state.assignments = state.assignments.filter((assignment) => assignment.role_id !== roleId);
    return state.roles.length < before;
  },
  identities: () => state.identities,
  identity: (id: string) => state.identities.find((identity) => identity.id === id),
  /** `POST /identities`: the backend forces `type: internal` and returns the secret in clear text, once. */
  createIdentity: (input: { name: string; description?: string }): ContractIdentity => {
    const now = new Date().toISOString();
    const identity: ContractIdentity = {
      id: `idn_${slug(input.name)}_${nextSuffix()}`,
      type: 'internal',
      name: input.name,
      ...(input.description ? { description: input.description } : {}),
      locked: false,
      created: now,
      updated: now,
      secret: DEMO_SECRET(slug(input.name)),
    };
    state.identities.push(identity);
    return identity;
  },
  patchIdentity: (id: string, operations: PatchOperation[]) => patchIn(state.identities, id, operations),
  deleteIdentity: (id: string) => removeFrom(state.identities, id, (next) => (state.identities = next)),

  users: (): ContractUser[] => state.users,
  user: (id: string) => state.users.find((user) => user.id === id),
  createUser: (input: Omit<ContractUser, 'id'>): ContractUser => {
    const now = new Date().toISOString();
    const user: ContractUser = {
      ...input,
      id: `usr_${slug(input.username)}`,
      origin: 'keycloak',
      created: now,
      updated: now,
      locked: false,
    };
    state.users.push(user);
    return user;
  },
  patchUser: (id: string, operations: PatchOperation[]) => patchIn(state.users, id, operations),
  deleteUser: (id: string) => removeFrom(state.users, id, (next) => (state.users = next)),
  /** `GET /users/{id}/auditlogs`: that user's sign-ins. */
  auditLogsOf: (userId: string) => state.auditLogs.filter((entry) => entry.user.id === userId),

  groups: () => state.groups,
  group: (id: string) => state.groups.find((group) => group.id === id),
  createGroup: (input: { name: string; description?: string }): ContractGroup => {
    const now = new Date().toISOString();
    const group: ContractGroup = {
      id: `grp_${slug(input.name)}`,
      name: input.name,
      ...(input.description ? { description: input.description } : {}),
      created: now,
      updated: now,
      locked: false,
    };
    state.groups.push(group);
    return group;
  },
  deleteGroup: (id: string) => removeFrom(state.groups, id, (next) => (state.groups = next)),

  /** `GET /applications`: those of the current user (`findApplicationsByUser`). */
  applications: () => state.applications.filter((application) => application.user_id === CURRENT_USER.id),
  application: (id: string) => state.applications.find((application) => application.id === id),
  createApplication: (input: { name: string; description?: string }): ContractApplication => {
    const now = new Date().toISOString();
    const application: ContractApplication = {
      id: `app_${slug(input.name)}_${nextSuffix()}`,
      name: input.name,
      ...(input.description ? { description: input.description } : {}),
      user_id: CURRENT_USER.id,
      remote_application_id: `kc-client-${slug(input.name)}`,
      remote_application_secret: DEMO_SECRET(slug(input.name)),
      created: now,
      updated: now,
    };
    state.applications.push(application);
    return application;
  },
  deleteApplication: (id: string) =>
    removeFrom(state.applications, id, (next) => (state.applications = next)),

  /**
   * Principal of an assignment row, like `RoleManager#principalOf`: `client` = an identity,
   * otherwise an Application (RBAC evaluates a `client_credentials` token under that type).
   */
  principal: (
    type: string,
    id: string,
  ): ContractUser | ContractIdentity | ContractGroup | ContractApplication | undefined => {
    if (type === 'identity') return state.identities.find((identity) => identity.id === id);
    if (type === 'group') return state.groups.find((group) => group.id === id);
    if (type === 'client')
      return (
        state.identities.find((identity) => identity.id === id) ??
        state.applications.find((application) => application.id === id)
      );
    return state.users.find((user) => user.id === id);
  },
  assignment: (assignmentId: string) =>
    state.assignments.find((assignment) => assignment.id === assignmentId),
  /** Composite rows, exactly what `GET /assignments` serves (roleprincipalassignment media type). */
  assignments: (filter?: { resourceType: string; resourceId: string }): ContractAssignmentRow[] =>
    state.assignments
      .filter(
        (assignment) =>
          !filter ||
          (assignment.resource_type === filter.resourceType && assignment.resource_id === filter.resourceId),
      )
      .map((assignment) => ({
        assignment,
        role: db.role(assignment.role_id),
        principal: db.principal(assignment.principal_type, assignment.principal_id),
      })),
  createAssignment: (
    input: Omit<ContractRoleAssignment, 'id' | 'created' | 'updated' | 'expired'>,
  ): ContractRoleAssignment => {
    // Granting again what exists keeps one assignment and replaces its end date (ADR 0134).
    const same = state.assignments.find(
      (existing) =>
        existing.role_id === input.role_id &&
        existing.principal_id === input.principal_id &&
        existing.principal_type === input.principal_type &&
        existing.resource_id === input.resource_id &&
        existing.resource_type === input.resource_type,
    );
    if (same) {
      if (input.expires_at) same.expires_at = input.expires_at;
      else delete same.expires_at;
      return same as ContractRoleAssignment;
    }
    const assignment: ContractRoleAssignment = {
      ...input,
      id: `asg_${state.assignments.length + 1}_${nextSuffix()}`,
      created: new Date().toISOString(),
      updated: new Date().toISOString(),
    };
    state.assignments.push(assignment);
    return assignment;
  },
  deleteAssignment: (assignmentId: string): boolean => {
    const before = state.assignments.length;
    state.assignments = state.assignments.filter((assignment) => assignment.id !== assignmentId);
    return state.assignments.length < before;
  },
  auditLogs: () => state.auditLogs,
  notifications: () => state.notifications,
  /** `POST /notifications`: the backend keeps the last 100 per recipient. */
  addNotification: (notification: Omit<ContractNotification, 'id'>) => {
    const id = (state.notifications.at(-1)?.id ?? 0) + 1;
    state.notifications = [...state.notifications, { ...notification, id }].slice(-100);
  },

  /** `GET /infrastructures` — view of the tenant of the `X-Tenant` header. */
  infrastructures: (tenant: string | null): ContractInfrastructure[] => {
    const own = INFRASTRUCTURES_BY_TENANT[tenant ?? ''] ?? [GLOBAL_INFRASTRUCTURE];
    // `graal.mock.infrastructures = 'several'`: a second target, so that none is chosen automatically.
    const several =
      typeof sessionStorage !== 'undefined' &&
      sessionStorage.getItem('graal.mock.infrastructures') === 'several';
    if (several && own.length === 1)
      return [...own, { ...GLOBAL_INFRASTRUCTURE, id: 'inf_graal_run_2', name: 'graal-run-2' }];
    // ADR 0114 (KG2e): a Kerberos scenario (`graal.mock.kerberos` set) gives `energie-demo` the PRIVATE, trusted
    // infrastructure where its managed KDC lives (`kerberos-handlers.ts`). Without it, nothing changes for the
    // other screens.
    const kerberos =
      typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.kerberos') !== null;
    // ADR 0114 (K3): the `demo` seed of identities adds the CUSTOMER clusters where the Secret of a
    // `cluster-secret` identity lives (`kerberos-k2-handlers.ts`, `CLIENT_CLUSTER_INFRASTRUCTURES`).
    const k2 =
      typeof sessionStorage !== 'undefined' &&
      ['demo', 'identities-forbidden'].includes(sessionStorage.getItem('graal.mock.kerberos-k2') ?? '');
    if (tenant !== 'energie-demo') return own;
    return [
      ...own,
      ...(kerberos ? [KERBEROS_INFRASTRUCTURE] : []),
      ...(k2 ? CLIENT_CLUSTER_INFRASTRUCTURES : []),
    ];
  },
  tenants: () => state.tenants,
  tenant: (id: string) => state.tenants.find((tenant) => tenant.id === id),
  /**
   * Projects seen by a tenant. `northern-council` is a **new tenant**: no project — this is
   * the empty state that the 27/09 review found as an endless skeleton (CW-13).
   */
  projects: (tenant?: string | null) => (tenant && EMPTY_TENANTS.includes(tenant) ? [] : state.projects),
  project: (id: string) => state.projects.find((project) => project.id === id),
  jobs: (projectId: string) => state.jobs.filter((job) => job.project_id === projectId),
  /** `GET /jobs`: all the jobs of the tenant (2026-11-06, "Used by" of secrets). */
  tenantJobs: (tenant?: string | null) => (tenant && EMPTY_TENANTS.includes(tenant) ? [] : state.jobs),
  job: (id: string) => state.jobs.find((job) => job.id === id),
  runs: (jobId: string) =>
    state.runs
      .filter((run) => run.job_id === jobId)
      .map(advance)
      .sort((a, b) => b.created.localeCompare(a.created)),
  run: (runId: string) => {
    const run = state.runs.find((item) => item.id === runId);
    return run ? advance(run) : undefined;
  },
  /**
   * ADR 0111: measures of a run (`GET …/runs/{id}/measures`), deterministic: the platform measures
   * (`run.*`) and those a dbt job declares. A queued run has none (200, empty list).
   */
  runMeasures: (runId: string): { run_id: string; measures: Record<string, unknown>[] } => {
    const run = db.run(runId);
    if (!run || run.status === 'queued') return { run_id: runId, measures: [] };
    const n = Number(run.metadata?.['number'] ?? 1);
    const at = run.updated;
    if (run.job_id === MOCK_DLT_JOB_ID) {
      const platform = [
        {
          name: 'run.duration_seconds',
          value: Number(run.metadata?.['duration_seconds'] ?? 0),
          unit: 'seconds',
          dimensions: {},
          at,
        },
        { name: 'run.queue_seconds', value: 3, unit: 'seconds', dimensions: {}, at },
      ];
      // The failed run declared nothing: only the platform measures.
      if (run.status !== 'succeeded') return { run_id: runId, measures: platform };
      return {
        run_id: runId,
        measures: [
          ...DLT_MEASURES.map(([name, value, unit, dimensions]) => ({ name, value, unit, dimensions, at })),
          ...platform,
        ],
      };
    }
    return {
      run_id: runId,
      measures: [
        { name: 'dbt.elapsed_seconds', value: 41.5 + n, unit: 'seconds', dimensions: { command: 'run' }, at },
        {
          name: 'dbt.nodes',
          value: 12,
          unit: 'count',
          dimensions: { command: 'run', status: 'success' },
          at,
        },
        {
          name: 'dbt.nodes',
          value: n % 3,
          unit: 'count',
          dimensions: { command: 'run', status: 'error' },
          at,
        },
        {
          name: 'dbt.rows_affected',
          value: 40000 + n * 137,
          unit: 'rows',
          dimensions: { command: 'run' },
          at,
        },
        { name: 'run.cpu_core_hours', value: 0.08 + n / 100, unit: 'core_hours', dimensions: {}, at },
        { name: 'run.duration_seconds', value: 60 + n * 3, unit: 'seconds', dimensions: {}, at },
        { name: 'run.queue_seconds', value: 2, unit: 'seconds', dimensions: {}, at },
      ],
    };
  },
  /** ADR 0111: `GET /jobs/{id}/measures` — the known names of the job (those of the runs that have measures). */
  jobMeasureNames: (jobId: string) => {
    const runs = db.runs(jobId).filter((run) => run.status !== 'queued');
    if (runs.length === 0) return { names: [] };
    const lastAt = runs[0]!.updated;
    if (jobId === MOCK_DLT_JOB_ID) {
      // Server order (alphabetical): `run.*` does NOT arrive last, the screen does the sorting.
      const names = new Map(
        runs.flatMap((run) =>
          (db.runMeasures(run.id).measures as { name: string; unit: string }[]).map(
            (measure) => [measure.name, measure.unit] as const,
          ),
        ),
      );
      return {
        names: [...names.entries()]
          .sort(([a], [b]) => a.localeCompare(b))
          .map(([name, unit]) => ({
            name,
            unit,
            last_at: lastAt,
            runs: runs.filter((run) =>
              (db.runMeasures(run.id).measures as { name: string }[]).some(
                (measure) => measure.name === name,
              ),
            ).length,
          })),
      };
    }
    const known: [string, string][] = [
      ['dbt.elapsed_seconds', 'seconds'],
      ['dbt.nodes', 'count'],
      ['dbt.rows_affected', 'rows'],
      ['run.cpu_core_hours', 'core_hours'],
      ['run.duration_seconds', 'seconds'],
      ['run.queue_seconds', 'seconds'],
    ];
    return { names: known.map(([name, unit]) => ({ name, unit, last_at: lastAt, runs: runs.length })) };
  },
  /** ADR 0111: `GET /jobs/{id}/measures/{name}` — one point per run, from the oldest to the most recent. */
  // `from` is accepted and ignored: the seed dates are frozen, a 30-day filter would empty the curve.
  jobMeasureSeries: (jobId: string, name: string, _from: string | null) => {
    const names = db.jobMeasureNames(jobId).names;
    const unit = names.find((item) => item.name === name)?.unit ?? '';
    const points = db
      .runs(jobId)
      .filter((run) => run.status !== 'queued')
      // A run that did not declare this measure has no point (graal-api: `group by run_id` of the rows).
      .flatMap((run) => {
        const rows = (db.runMeasures(run.id).measures as { name: string; value: number }[]).filter(
          (measure) => measure.name === name,
        );
        if (rows.length === 0) return [];
        const value = rows.reduce((sum, measure) => sum + measure.value, 0);
        return [{ run_id: run.id, at: run.updated, value }];
      })
      .sort((a, b) => a.at.localeCompare(b.at));
    return { name, unit, points };
  },
  /** Delivery of a run on a device in agent mode (ADR 0085, `JobRun.delivery`). */
  runDelivery: (runId: string) => EDGE_DELIVERIES[runId],
  latestRuns: (projectId: string) =>
    state.runs
      .filter((run) => run.project_id === projectId)
      .map(advance)
      .sort((a, b) => b.created.localeCompare(a.created)),
  /**
   * `PATCH /jobs/{jobId}/runs/{runId}`. Like `JobManager#internalUpdateRun`: a `killed` does
   * NOT change the returned status right away (the backend cleans up the run and lets the event
   * observer conclude); the next read shows it `cancelled`.
   */
  patchRun: (runId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const run = state.runs.find((item) => item.id === runId);
    if (!run) return undefined;
    const current = advance(run);
    for (const operation of operations) {
      if (operation.path === '/status' && operation.value === 'killed') killed.add(runId);
      else applyPatch(run as Record<string, unknown>, operation);
    }
    run.updated = new Date().toISOString();
    return { ...current, updated: run.updated };
  },
  /** `GET /jobs/{jobId}/runs/{runId}/events` — the legacy types, dated over the life of the run. */
  runEvents: (runId: string): ContractEvent[] => {
    const run = db.run(runId);
    if (!run) return [];
    const start = Date.parse(run.created);
    const duration = Number(run.metadata?.['duration_seconds'] ?? 0) * 1000;
    const events: ContractEvent[] = [];
    const push = (type: string, at: number, message: string) =>
      events.push({
        id: `evt_${runId}_${events.length}`,
        object_type: 'job_run',
        object_id: runId,
        type,
        message,
        at: new Date(at).toISOString(),
      });
    if (run.status === 'queued') return events;
    push('prestart', start + 1_000, 'Pod scheduled on graal-run.');
    push('started', start + 4_000, 'Container started.');
    if (run.status === 'succeeded') {
      push('prestop', start + duration - 2_000, 'Stopping the container.');
      push('complete', start + duration, 'Run finished (code 0).');
    } else if (run.status === 'failed') {
      push('failed', start + duration, 'Run failed (code 1).');
    } else if (run.status === 'cancelled') {
      push('prestop', start + duration, 'Cancellation requested.');
      push('failed', start + duration + 1_000, 'Run stopped.');
    }
    return events;
  },
  /**
   * `GET /jobs/{jobId}/runs/{runId}/metrics?metric=…` — a deterministic series per metric, over
   * the duration of the run (one point every 15 s, 40 at most). No timer, replayable.
   */
  runMetrics: (runId: string, metric: string): { at: string; value: number }[] => {
    const run = db.run(runId);
    if (!run || run.status === 'queued') return [];
    const start = Date.parse(run.created);
    const seconds = Math.max(60, Number(run.metadata?.['duration_seconds'] ?? 60));
    const count = Math.min(40, Math.floor(seconds / 15) + 1);
    const seed = [...metric].reduce((sum, char) => sum + char.charCodeAt(0), 0);
    const scale: Record<string, number> = {
      cpu: 3.2,
      memory: 5_400,
      'fs.reads': 180,
      'fs.writes': 240,
      'net.rx': 820,
      'net.tx': 310,
    };
    return Array.from({ length: count }, (_, index) => ({
      at: new Date(start + index * ((seconds * 1000) / Math.max(1, count - 1))).toISOString(),
      value:
        Math.round(
          (scale[metric] ?? 1) *
            (0.55 + 0.35 * Math.sin((index + seed) / 3) + 0.1 * Math.cos(index / 2)) *
            100,
        ) / 100,
    }));
  },
  /**
   * `GET /jobs/{jobId}/runs/{runId}/files` — the demonstration run (#1284) wrote its Parquet
   * partitioned by year, like the real run of act 4 (6 files under `curated/…/year=*`).
   */
  runFiles: (runId: string): string[] =>
    runId === RUN.id
      ? [2020, 2021, 2022, 2023, 2024, 2025].map(
          (year) => `curated/conso_temperature/year=${year}/part-00000-8f2c.snappy.parquet`,
        )
      : [],
  /**
   * `GET /jobs/{jobId}/runs/{runId}/report` (lot L4) — the demonstration run (#1284) declares a
   * report in the platform format (here produced by an extraction script, not by dbt: the
   * format depends on no tool); the other runs have none (200, empty lists).
   */
  runReport: (runId: string) =>
    runId === RUN.id
      ? {
          run_id: runId,
          available: true,
          producer: 'extract-conso',
          invocations: [{ command: 'extract', exit_code: 1, elapsed: 312.4, truncated: false }],
          steps: [
            {
              id: 'source:counters',
              name: 'counters',
              kind: 'table',
              invocation: 'extract',
              status: 'loaded',
              outcome: 'success',
              duration_seconds: 184.2,
              rows_affected: 48210,
              depends_on: [],
            },
            {
              id: 'source:meteo',
              name: 'meteo',
              kind: 'table',
              invocation: 'extract',
              status: 'http_503',
              outcome: 'failure',
              duration_seconds: 12.7,
              message: 'HTTP 503 after 3 attempts',
              depends_on: [],
            },
            {
              id: 'check:counters_duplicates',
              name: 'counters_duplicates',
              kind: 'test',
              invocation: 'extract',
              status: 'warn',
              outcome: 'warning',
              duration_seconds: 1.1,
              failures: 4,
              message: '4 duplicates on (counter, heure)',
              depends_on: ['source:counters'],
            },
          ],
        }
      : { run_id: runId, available: false, invocations: [], steps: [] },
  /** POST /jobs/{jobId}/runs — the only mutation of the mocks. */
  createRun: (
    jobId: string,
    initiator: string,
    input: { infrastructure_id: string; parameters?: string[] },
  ): ContractRun | undefined => {
    const job = state.jobs.find((item) => item.id === jobId);
    if (!job) return undefined;
    const now = new Date().toISOString();
    const run: ContractRun = {
      id: `run_${Math.random().toString(36).slice(2, 10)}`,
      job_id: jobId,
      project_id: job.project_id,
      infrastructure_id: input.infrastructure_id,
      ...(input.parameters ? { parameters: input.parameters } : {}),
      name: `#${state.nextRunNumber}`,
      status: 'queued',
      initiator,
      owner: initiator,
      created: now,
      updated: now,
      metadata: {
        number: state.nextRunNumber,
        duration_seconds: null,
        image: job.options?.type === 'spark' ? 'graal-runtime/spark-py:3.5' : 'graal-runtime/python:3.12',
        resources: '4 vCPU · 8 GiB',
        instance_type: job.options?.instance_type ?? 'standard-4',
        attempt: '1 / 3',
        triggered_by: initiator,
        triggered_by_kind: 'user',
      },
    };
    state.nextRunNumber += 1;
    state.runs.unshift(run);
    return run;
  },
  workflows: (projectId: string) =>
    state.workflows
      .filter((workflow) => workflow.project_id === projectId)
      .sort((a, b) => a.name.localeCompare(b.name)),
  workflow: (id: string) => state.workflows.find((workflow) => workflow.id === id),
  createWorkflow: (projectId: string, input: Partial<ContractWorkflow>): ContractWorkflow => {
    const now = new Date().toISOString();
    const workflow: ContractWorkflow = {
      id: `wf_${Math.random().toString(36).slice(2, 10)}`,
      name: input.name ?? 'workflow',
      project_id: projectId,
      created: now,
      updated: now,
      // The wizard's tasks ("Tasks" step): the mock keeps them as received.
      tasks: input.tasks ?? [],
      ...(input.description ? { description: input.description } : {}),
      ...(input.schedule ? { schedule: input.schedule } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
      ...(input.inputs ? { inputs: input.inputs } : {}),
      ...(input.max_parallel_tasks ? { max_parallel_tasks: input.max_parallel_tasks } : {}),
      ...(input.max_active_runs ? { max_active_runs: input.max_active_runs } : {}),
      ...(input.notifications ? { notifications: input.notifications } : {}),
      ...(input.sla ? { sla: input.sla } : {}),
    };
    state.workflows.push(workflow);
    db.addWorkflowRevision(workflow);
    return workflow;
  },
  createProject: (input: Partial<ContractProject>): ContractProject => {
    const now = new Date().toISOString();
    const project: ContractProject = {
      id: `prj_${(input.name ?? 'project').replace(/[^a-z0-9]+/gu, '_')}`,
      name: input.name ?? 'project',
      owner: `${CURRENT_USER.firstname} ${CURRENT_USER.lastname}`,
      created: now,
      updated: now,
      ...(input.description ? { description: input.description } : {}),
      ...(input.badge ? { badge: input.badge } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
    };
    state.projects.push(project);
    return project;
  },
  /**
   * `PATCH /projects/{id}`: reduced JSON Patch; `id`, `owner` and `created` do not move (the backend
   * puts them back, `JsonUtils.DESIGNATION`). A cleared name is refused as by the database (NOT NULL column).
   */
  patchProject: (projectId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const index = state.projects.findIndex((item) => item.id === projectId);
    const project = state.projects[index];
    if (!project) return undefined;
    const next = structuredClone(project) as Record<string, unknown>;
    for (const operation of operations) {
      if (['/id', '/owner', '/created'].includes(operation.path)) continue;
      applyPatch(next, operation);
    }
    const saved: ContractProject = { ...(next as ContractProject), updated: new Date().toISOString() };
    state.projects[index] = saved;
    return saved;
  },
  /** `DELETE /projects/{id}`: the project, its jobs, their runs and its workflows go with it. */
  deleteProject: (projectId: string): boolean => {
    const before = state.projects.length;
    state.projects = state.projects.filter((item) => item.id !== projectId);
    const jobs = new Set(state.jobs.filter((job) => job.project_id === projectId).map((job) => job.id));
    state.jobs = state.jobs.filter((job) => job.project_id !== projectId);
    state.runs = state.runs.filter((run) => !jobs.has(run.job_id));
    state.workflows = state.workflows.filter((workflow) => workflow.project_id !== projectId);
    return state.projects.length < before;
  },
  /**
   * `POST /projects/{id}/jobs`: the job as received, plus what the backend sets (id,
   * owner, dates). The body has already been validated against `Job` by `handlers.contract.test.ts`.
   */
  createJob: (projectId: string, input: Omit<ContractJob, 'id' | 'project_id'>): ContractJob => {
    const now = new Date().toISOString();
    const job: ContractJob = {
      ...input,
      id: `job_${Math.random().toString(36).slice(2, 10)}`,
      project_id: projectId,
      owner: `${CURRENT_USER.firstname} ${CURRENT_USER.lastname}`,
      created: now,
      updated: now,
    };
    state.jobs.push(job);
    return job;
  },
  /** `PATCH /jobs/{id}`: applies a reduced RFC 6902 JSON Patch (`replace`, `add`, `remove`). */
  patchJob: (jobId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const job = state.jobs.find((item) => item.id === jobId);
    if (!job) return undefined;
    for (const operation of operations) applyPatch(job as Record<string, unknown>, operation);
    job.updated = new Date().toISOString();
    return job;
  },
  /** `PATCH /workflows/{id}`: same reduced JSON Patch as `patchJob`. */
  patchWorkflow: (workflowId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const workflow = state.workflows.find((item) => item.id === workflowId);
    if (!workflow) return undefined;
    const { updated: _before, ...before } = workflow;
    for (const operation of operations) applyPatch(workflow as Record<string, unknown>, operation);
    const { updated: _after, ...after } = workflow;
    workflow.updated = new Date().toISOString();
    // A modification that changes the definition writes a revision (ADR 0102 §6).
    if (JSON.stringify(before) !== JSON.stringify(after)) db.addWorkflowRevision(workflow);
    return workflow;
  },
  addWorkflowRevision: (workflow: ContractWorkflow) => {
    const previous = state.workflowRevisions.filter((item) => item.workflow_id === workflow.id);
    state.workflowRevisions.push({
      workflow_id: workflow.id,
      revision: previous.reduce((max, item) => Math.max(max, item.revision), 0) + 1,
      created: workflow.updated,
      author: CURRENT_USER.id ?? 'usr_camille',
      definition: structuredClone(workflow),
    });
  },
  /** `GET /workflows/{id}/revisions`: the most recent first, without the definition. */
  workflowRevisions: (workflowId: string) =>
    state.workflowRevisions
      .filter((item) => item.workflow_id === workflowId)
      .sort((a, b) => b.revision - a.revision)
      .map(({ definition, ...item }) => ({
        ...item,
        name: definition.name,
        tasks_count: definition.tasks?.length ?? 0,
      })),
  workflowRevision: (workflowId: string, revision: number) => {
    const found = state.workflowRevisions.find(
      (item) => item.workflow_id === workflowId && item.revision === revision,
    );
    return found
      ? {
          ...found,
          name: found.definition.name,
          tasks_count: found.definition.tasks?.length ?? 0,
          definition: structuredClone(found.definition),
        }
      : undefined;
  },
  deleteWorkflow: (workflowId: string): boolean => {
    const before = state.workflows.length;
    state.workflows = state.workflows.filter((item) => item.id !== workflowId);
    state.workflowRuns = state.workflowRuns.filter((run) => run.workflow_id !== workflowId);
    state.workflowRevisions = state.workflowRevisions.filter((item) => item.workflow_id !== workflowId);
    return state.workflows.length < before;
  },
  workflowRuns: (workflowId: string) =>
    state.workflowRuns
      .filter((run) => run.workflow_id === workflowId)
      .map(advanceWorkflowRun)
      .sort((a, b) => b.created.localeCompare(a.created)),
  workflowRun: (runId: string) => {
    const run = state.workflowRuns.find((item) => item.id === runId);
    return run ? advanceWorkflowRun(run) : undefined;
  },
  createWorkflowRun: (
    workflowId: string,
    initiator: string,
    infrastructureId: string,
    parameters: string[] = [],
  ): ContractWorkflowRun | undefined => {
    const workflow = state.workflows.find((item) => item.id === workflowId);
    if (!workflow) return undefined;
    const now = new Date().toISOString();
    const run: ContractWorkflowRun = {
      id: `wfr_${Math.random().toString(36).slice(2, 10)}`,
      workflow_id: workflowId,
      project_id: workflow.project_id,
      infrastructure_id: infrastructureId,
      name: `#${state.nextWorkflowRunNumber}`,
      status: 'queued',
      owner: initiator,
      created: now,
      updated: now,
      ...(parameters.length > 0 ? { parameters } : {}),
      metadata: {
        number: state.nextWorkflowRunNumber,
        duration_seconds: null,
        triggered_by: initiator,
        triggered_by_kind: 'user',
      },
    };
    state.nextWorkflowRunNumber += 1;
    state.workflowRuns.unshift(run);
    return run;
  },
  patchWorkflowRun: (runId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const run = state.workflowRuns.find((item) => item.id === runId);
    if (!run) return undefined;
    for (const operation of operations) applyPatch(run as Record<string, unknown>, operation);
    run.updated = new Date().toISOString();
    return run;
  },
  deleteWorkflowRun: (runId: string): boolean => {
    const before = state.workflowRuns.length;
    state.workflowRuns = state.workflowRuns.filter((item) => item.id !== runId);
    return state.workflowRuns.length < before;
  },
  /**
   * `GET /workflows/{id}/runs/{runId}/events` — reconstructed from the workflow tasks and
   * the run state, with the five legacy types (`prestart`, `started`, `prestop`, `complete`,
   * `failed`) and `metadata.step` for those that concern a step.
   */
  workflowRunEvents: (workflowId: string, runId: string): ContractEvent[] => {
    const workflow = state.workflows.find((item) => item.id === workflowId);
    const run = db.workflowRun(runId);
    if (!workflow || !run) return [];
    const start = Date.parse(run.created);
    // The "complete" run (ADR 0102) describes its steps through its ATTEMPTS (`orchestration-handlers.ts`):
    // only its run events are emitted, so that the two sources do not contradict each other.
    const steps =
      runId === MOCK_COMPLETE_RUN_ID
        ? []
        : (workflow.tasks ?? []).filter((task) => task.type !== 'start' && task.type !== 'end');
    const failedStep = run.metadata?.['failed_step'];
    const events: ContractEvent[] = [];
    let at = start;
    const push = (type: string, step?: string) => {
      at += 30_000;
      events.push({
        id: `evt_${runId}_${events.length}`,
        object_type: 'workflow_run',
        object_id: runId,
        type,
        message: step ? `${type} ${step}` : type,
        at: new Date(at).toISOString(),
        ...(step ? { metadata: { step } } : {}),
      });
    };

    push('prestart');
    push('started');
    for (const step of steps) {
      push('prestart', step.name);
      push('started', step.name);
      if (failedStep === step.name) {
        push('failed', step.name);
        break;
      }
      if (run.status === 'running' && steps.indexOf(step) > 0) break;
      push('prestop', step.name);
      push('complete', step.name);
    }
    if (run.status === 'failed') push('failed');
    else if (run.status === 'succeeded') {
      push('prestop');
      push('complete');
    }
    return events;
  },
  graphs: () => state.graphs,
  graph: (graphId: string) => state.graphs.find((graph) => graph.id === graphId),
  createGraph: (input: Partial<ContractGraph>): ContractGraph => {
    const now = new Date().toISOString();
    const graph: ContractGraph = {
      id: `gph_${Math.random().toString(36).slice(2, 10)}`,
      name: input.name ?? 'graph',
      type: input.type ?? 'lowcode',
      owner: `${CURRENT_USER.firstname} ${CURRENT_USER.lastname}`,
      version: input.version ?? '0.1',
      created: now,
      updated: now,
      ...(input.description ? { description: input.description } : {}),
      ...(input.metadata ? { metadata: input.metadata } : {}),
    };
    state.graphs.push(graph);
    return graph;
  },
  patchGraph: (graphId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const graph = state.graphs.find((item) => item.id === graphId);
    if (!graph) return undefined;
    for (const operation of operations) applyPatch(graph as Record<string, unknown>, operation);
    graph.updated = new Date().toISOString();
    return graph;
  },
  deleteGraph: (graphId: string): boolean => {
    const before = state.graphs.length;
    state.graphs = state.graphs.filter((item) => item.id !== graphId);
    return state.graphs.length < before;
  },
  agents: () => AGENTS,
  agentEvents: () => AGENT_EVENTS,
  jobTotal: () => JOB_TOTAL,
};

/** Same cycle as `advance`, on a workflow run created during the session. */
function advanceWorkflowRun(run: ContractWorkflowRun): ContractWorkflowRun {
  if (run.status !== 'queued' && run.status !== 'running') return run;
  if (Date.parse(run.created) < NOW.getTime()) return run;
  const elapsed = Date.now() - Date.parse(run.created);
  const status = elapsed < QUEUED_MS ? 'queued' : elapsed < QUEUED_MS + RUNNING_MS ? 'running' : 'succeeded';
  const duration = Math.max(0, Math.round((Math.min(elapsed, QUEUED_MS + RUNNING_MS) - QUEUED_MS) / 1000));
  return {
    ...run,
    status,
    updated: new Date().toISOString(),
    metadata: { ...run.metadata, duration_seconds: duration },
  };
}

/**
 * Application of a JSON Patch operation to the mocked object. Deliberately minimal: what
 * `toJsonPatch` emits (`add`, `replace`, `remove` on object paths), nothing more — a mock that
 * accepted more would let through a patch that the backend would refuse.
 */
export function applyPatch(
  target: Record<string, unknown>,
  operation: { op: string; path: string; value?: unknown },
) {
  const segments = operation.path
    .split('/')
    .filter(Boolean)
    .map((part) => part.replace(/~1/gu, '/').replace(/~0/gu, '~'));
  const last = segments.pop();
  if (!last) return;
  let cursor: Record<string, unknown> = target;
  for (const segment of segments) {
    const next = cursor[segment];
    if (typeof next !== 'object' || next === null) cursor[segment] = {};
    cursor = cursor[segment] as Record<string, unknown>;
  }
  if (operation.op === 'remove') delete cursor[last];
  else cursor[last] = operation.value;
}

/** Life cycle of a run created during the session: 3 s queued, 12 s running, then succeeded. */
const QUEUED_MS = 3_000;
const RUNNING_MS = 12_000;

function advance(run: ContractRun): ContractRun {
  if (killed.has(run.id)) return { ...run, status: 'cancelled' };
  if (run.status !== 'queued' && run.status !== 'running') return run;
  const startedFromSeed = Date.parse(run.created) < NOW.getTime();
  if (startedFromSeed) return run; // the seed runs keep their screenshot status
  const elapsed = Date.now() - Date.parse(run.created);
  const status = elapsed < QUEUED_MS ? 'queued' : elapsed < QUEUED_MS + RUNNING_MS ? 'running' : 'succeeded';
  const duration = Math.max(0, Math.round((Math.min(elapsed, QUEUED_MS + RUNNING_MS) - QUEUED_MS) / 1000));
  return {
    ...run,
    status,
    updated: new Date().toISOString(),
    metadata: { ...run.metadata, duration_seconds: duration },
  };
}

// --- logs -------------------------------------------------------------------

let logCache: ContractLogEntry[] | undefined;

export function logsFor(runId: string, cursor: number): { entries: ContractLogEntry[]; cursor: number } {
  logCache ??= generateLogs().map((line, index) => ({
    at: new Date(NOW.getTime() - (2_048 - index) * 120).toISOString(),
    message: line.text,
    source: 'driver',
    level: /ERROR/.test(line.text) ? 'ERROR' : /WARN/.test(line.text) ? 'WARN' : 'INFO',
  }));
  const run = db.run(runId);
  // A run expired before its delivery to the edge site never ran: no log at all.
  if (db.runDelivery(runId)?.state === 'expired') return { entries: [], cursor };
  // A queued run has written nothing yet; a running run has only the start of a log.
  const available =
    run?.status === 'queued'
      ? 0
      : run?.status === 'running'
        ? Math.floor(logCache.length / 3)
        : logCache.length;
  const entries = logCache.slice(cursor, available);
  return { entries, cursor: Math.max(cursor, available) };
}
