// SPDX-License-Identifier: Apache-2.0
/**
 * État des mocks MSW. « À états » au sens propre : lancer un job crée un run, et ce run
 * progresse (queued → running → succeeded) en fonction du temps écoulé depuis sa création —
 * pas de minuterie, donc rejouable à l'identique dans un test.
 *
 * Les données viennent des MÊMES fixtures que le design lab (`features/design-lab/fixtures.ts`),
 * pour que les captures et l'application montrent le même tenant `energie-demo`.
 * Toutes les formes émises ici sont celles de `packages/api/contract/merged.yaml` :
 * si le contrat bouge, ces mocks deviennent faux et c'est voulu — ils ne doivent pas inventer.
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
import acte3Dag from '@/features/editor/fixtures/acte3.dag.json';
import type { Job as UiJob } from '@/features/jobs/types';
import { parseDataSize } from '@/lib/instance-type-format';

// --- formes du contrat ------------------------------------------------------

export type ContractTenant = { id: string; name: string; realm: string; type?: string };
export type ContractProject = {
  id: string;
  name: string;
  description?: string;
  owner?: string;
  created?: string;
  updated?: string;
  /** Repère visuel du projet dans la navigation (champ `badge` du schéma `Project`). */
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
  /** `Options` et ses `*Options` : les champs propres au type suivent le discriminant `type`. */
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
  /** Le `sub` Keycloak : un principal Kerberos d'utilisateur y est figé (`kerberos-handlers.ts`). */
  remote_user_id?: string;
  username: string;
  firstname: string;
  lastname: string;
  email: string;
  description?: string;
  origin?: string;
  created?: string;
  updated?: string;
  /** ADR 0121 : `external_id`, `scim_user_name`, `scim_active`… d'un compte provisionné par SCIM. */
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
   * `Task` (union du contrat, discriminant `type`) : gardée OUVERTE, le mock rend les étapes telles que
   * reçues — y compris les types de l'ADR 0102 (`http`, `agent`, `inference`, `catalog`, `wait`,
   * `approval`) et `position` (éditeur de graphe).
   */
  tasks?: ({ name: string; type: string; depends?: string[] } & Record<string, unknown>)[];
  labels?: Record<string, string>;
  /** Paramètres déclarés (ADR 0102) : vérifiés au lancement par `createWorkflowRun`. */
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
/** `Event` du contrat : `metadata.step` distingue l'événement d'une étape de celui du run. */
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
  /** Le contrat n'a AUCUN champ pour les nœuds : le legacy range le flux ici (`metadata.flow`). */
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
 * Connexions LIÉES (ADR 0109) de deux jobs du workflow « conso-hebdomadaire » (`wf_conso_hebdo`) : la
 * consolidation LIT la base de consommation et l'API ODRÉ, l'export ÉCRIT dans le bucket et dans la base
 * gérée du référentiel (préfixe à la dlt, `DESTINATION__POSTGRES`). Aucun job des workflows des smokes du
 * graphe (`wf_conso_complet`, `wf_conso_daily`) n'en porte : leurs cartes restent sans pastille. Écran : `e2e/connexions-liees.spec.ts`.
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
 * Secrets REMIS par la consolidation (`Job.secrets`, des identifiants de `access-db.ts`) : le mot de passe
 * de lecture de la base de consommation. Sert à « Utilisé par » des secrets (`e2e/secrets-rattachement.spec.ts`).
 */
export const MOCK_JOB_SECRETS: Record<string, readonly string[]> = {
  [MOCK_BOUND_JOB_IDS.source]: ['sec_pg_conso'],
};

const seedJobs: ContractJob[] = JOBS.map((job) => ({
  id: job.id,
  name: job.name,
  // Renseignés dans la graine : l'écran de définition édite alors de vraies valeurs, et le
  // JSON Patch émis est un `replace` (un `add` signalerait un champ absent du job).
  description: `Traitement ${job.type} du projet.`,
  timeout_seconds: 3600,
  max_retries: 1,
  project_id: MOCK_PROJECT_ID,
  // Un job créé par l'agent s'exécute sous son compte machine (`AGENT_IDENTITY_ID`, déclaré plus bas :
  // la valeur est recopiée pour ne pas lire la constante avant son initialisation).
  ...(job.owner.kind === 'agent' ? { identity_id: 'idn_agent_mcp' } : {}),
  owner: ownerName(job),
  created: new Date(NOW.getTime() - 90 * 86_400_000).toISOString(),
  updated: job.lastRunAt,
  // Lot L07 : un job low-code porte son DAG (`LowCodeOptions.definition`) — l'aperçu par étape en
  // liste les tâches, et `POST /jobs/{id}/previews` refuse un job sans définition (`PREVIEW_INVALID`).
  options:
    job.type === 'lowcode'
      ? { type: job.type, instance_type: 'standard-4', mode: 'pandas', definition: acte3Dag }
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
    resources: '4 vCPU · 8 Gio',
    instance_type: 'standard-4',
    attempt: '1 / 3',
    triggered_by: ownerName(job),
    triggered_by_kind: job.owner.kind,
  },
}));

/**
 * Un job `sas` qui exécute un PROJET (archive .zip de Bibliothèques, programme principal) et publie
 * ses rapports sur le bucket du projet (`output`) ; son dernier run déclare ses sorties dans
 * `metadata.results.outputs` (forme de `GRAAL_RUN_RESULTS`), que la fiche du run liste dans
 * « Fichiers produits ». Les objets existent dans le bucket du mock (`data-db.ts`, `rapports/`).
 */
export const MOCK_SAS_JOB_ID = 'job_sas1';
export const MOCK_SAS_RUN_ID = 'run_sas1_3';
const sasJob: ContractJob = {
  id: MOCK_SAS_JOB_ID,
  name: 'rapport-energie-sas',
  description: 'Projet SAS : rapport régional de consommation, publié sur energie-demo.',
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
    program: 'programmes/rapport.sas',
    archive: { type: 'file', key: 'lib_projet_sas' },
    output: 's3://energie-demo/rapports',
  } as ContractJob['options'],
  labels: { 'graal.systems/type': 'sas' },
};
/**
 * Un job `docker` et un job `dbt` dont les options PROPRES au type sont renseignées (retour de Vincent
 * du 2026-11-04 sur la prod : ni l'image d'un job Docker, ni la configuration d'un job dbt ne se
 * voyaient). Formes de `DockerOptions` (image, commande, `init_steps`, `credentials` scellé) et de
 * `DbtOptions` (projet livré dans l'image : `docker_image` + `project_dir`), plus `env` et `parameters`.
 * Aucun run : la fiche se lit sans lancer.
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
  'controle-politiques',
  'Contrôle des politiques de conservation, image du projet.',
  {
    type: 'docker',
    image: 'harbor.exemple.fr/energie/politiques:2.3.1',
    command: 'python -m politiques.controle',
    instance_type: 'standard-4',
    env: { LOG_LEVEL: 'info', REGION: 'fr-ouest' },
    init_steps: [
      {
        name: 'migrations',
        image: 'harbor.exemple.fr/energie/migrations:1.0.0',
        command: 'alembic upgrade head',
      },
    ],
    credentials: 'enc:v1:mock-registre',
  },
  ['--date', '2026-11-03', '--dry-run'],
);
const dbtJob = optionJob(
  MOCK_DBT_JOB_ID,
  'transformation-dbt',
  'Modèles dbt du projet, livrés dans l’image.',
  {
    type: 'dbt',
    command: 'dbt build --select marts',
    adapter: 'trino',
    target: 'prod',
    profile: '/opt/dbt/profiles',
    docker_image: 'harbor.exemple.fr/energie/dbt-energie:1.8.4',
    project_dir: '/opt/dbt/energie',
    instance_type: 'standard-4',
    env: { DBT_THREADS: '4' },
  },
  [],
);

/**
 * Un job `dlt` (ADR 0110) comme ceux du projet client360 en prod (retours de Vincent du 2026-11-06) : dépôt
 * git, module, pipeline, « Connexions réseau » (`options.connections` : l'API ODRÉ et le bucket du projet) et une
 * liaison vers la base gérée du référentiel (`DESTINATION__POSTGRES`, qui ouvre aussi sa sortie réseau), sans
 * `docker_image` (l'image dlt de graal). Ses deux runs n'ont PAS de `metadata.number`, comme en prod : l'un
 * réussi, NOMMÉ, qui déclare `dlt.rows_loaded` par table et `dlt.phase_seconds` par phase ; l'autre en échec,
 * sans nom ni rapport ni mesure dlt. Écran : `e2e/job-run-retours.spec.ts`.
 */
export const MOCK_DLT_JOB_ID = 'job_dlt1';
export const MOCK_DLT_RUN_IDS = {
  succeeded: '7f3c2a91-4d5e-4b8a-9c21-0e6f5a3b8d47',
  failed: 'c41e9b07-2a6d-4f13-8e5b-91d7a0c3f562',
} as const;
const dltJob = optionJob(
  MOCK_DLT_JOB_ID,
  'c360-extract-contrats',
  'Pipeline dlt : contrats et avenants vers le référentiel.',
  {
    type: 'dlt',
    repository: { type: 'git', url: 'https://git.exemple.fr/client360/extract.git', revision: 'main' },
    project_dir: 'extract',
    python_path: 'extract/src',
    module: 'pipelines.contrats',
    pipeline_name: 'contrats',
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
    resources: '4 vCPU · 8 Gio',
    instance_type: 'standard-4',
    attempt: '1 / 2',
    triggered_by: 'Camille Martin',
    triggered_by_kind: 'user',
  },
});
const dltRuns: ContractRun[] = [
  dltRun(MOCK_DLT_RUN_IDS.succeeded, 'succeeded', 3, 'c360-extract-contrats-x7k2p'),
  dltRun(MOCK_DLT_RUN_IDS.failed, 'failed', 26),
];

/**
 * Le workflow `c360-rafraichissement` (projet `prj_reseau`), comme en prod (capture de Vincent du 2026-11-08,
 * `dev/smoke/client360/dev.py`) : huit extractions dlt EN PARALLÈLE, chacune branchée sur SA source — Boond
 * (partagée par `boondmanager` et `contrats`, verrou `api-boond`), Pennylane, Google Analytics (OAuth JWT), Entra
 * (OAuth client_credentials, `login.microsoftonline.com`), Webflow, LinkedIn, IRIS (base) — et écrivant TOUTES
 * dans `c360-base-dlt` ; puis une condition, la transformation dbt qui lit `c360-base`, et le contrôle des
 * politiques. Écran : `e2e/workflow-graphe-connexions.spec.ts`.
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
  ['contrats', [c360Source('boond', 'BOOND'), C360_BASE_DLT], 'api-boond'],
];
const c360Job = (name: string, options: Record<string, unknown>): ContractJob => ({
  ...optionJob(`job_c360_${name}`, `c360-${name}`, `Client360 : ${name}.`, options, []),
  project_id: C360_PROJECT_ID,
});
const c360Jobs: ContractJob[] = [
  ...C360_EXTRACTS.map(([name, bindings]) =>
    c360Job(`extract-${name}`, {
      type: 'dlt',
      repository: { type: 'git', url: 'https://git.exemple.fr/client360/extract.git', revision: 'main' },
      module: `pipelines.${name}`,
      pipeline_name: name,
      connection_bindings: bindings,
      instance_type: 'standard-4',
    }),
  ),
  c360Job('transform', {
    type: 'dbt',
    command: 'dbt build',
    docker_image: 'harbor.exemple.fr/client360/dbt:1.8.4',
    project_dir: '/opt/dbt/c360',
    connection_bindings: [{ connection_id: 'cnx_c360_base', role: 'source', prefix: 'DBT' }],
  }),
  c360Job('policies', { type: 'docker', image: 'harbor.exemple.fr/client360/policies:1.0.0' }),
];
/** Positions rangées comme celles de la prod (une colonne par niveau, 120 px par ligne). */
const c360Workflow: ContractWorkflow = {
  id: MOCK_C360_WORKFLOW_ID,
  name: 'c360-rafraichissement',
  description: 'Rafraîchissement quotidien d’Client360 : extractions, transformation, politiques.',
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
      name: 'sources-critiques',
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
      depends: ['sources-critiques'],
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
/** Ce que déclare le run dlt réussi (ligne `GRAAL_RUN_METRICS` du runtime dlt) : par table et par phase. */
const DLT_MEASURES: [string, number, string, Record<string, string>][] = [
  ['dlt.rows_loaded', 18_432, 'rows', { pipeline: 'contrats', table: 'contrats' }],
  ['dlt.rows_loaded', 6_120, 'rows', { pipeline: 'contrats', table: 'avenants' }],
  ['dlt.rows_loaded', 2_304, 'rows', { pipeline: 'contrats', table: 'clients' }],
  ['dlt.rows_loaded', 1, 'rows', { pipeline: 'contrats', table: '_dlt_loads' }],
  ['dlt.phase_seconds', 41.2, 'seconds', { phase: 'extract' }],
  ['dlt.phase_seconds', 8.7, 'seconds', { phase: 'normalize' }],
  ['dlt.phase_seconds', 15.3, 'seconds', { phase: 'load' }],
  ['dlt.load_packages', 1, 'count', {}],
];

const SAS_PUBLISHED = `s3://energie-demo/rapports/rapport-energie-sas/${MOCK_SAS_RUN_ID}`;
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
    resources: '4 vCPU · 8 Gio',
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
        { kind: 'HTML', name: 'rapport.html', bytes: 48_211, uri: `${SAS_PUBLISHED}/rapport.html` },
        { kind: 'EXCEL', name: 'synthese.xlsx', bytes: 9_734, uri: `${SAS_PUBLISHED}/synthese.xlsx` },
        { kind: 'CSV', name: 'regions.csv', bytes: 1_206, uri: `${SAS_PUBLISHED}/regions.csv` },
        { kind: 'LISTING', name: 'listing.txt', uri: `${SAS_PUBLISHED}/listing.txt` },
      ],
    },
  },
};

/**
 * Runs du job `detection-anomalies` exécutés sur le site edge de Nantes (ADR 0085, mode agent) : l'un
 * livré et terminé, l'autre expiré faute de lien (`RUN_EXPIRED`). Leur livraison (`JobRun.delivery`,
 * `RunDelivery`) est rendue par `GET /jobs/{id}/runs/{id}` (`db.runDelivery`). Plus anciens que le
 * dernier run de la graine (#205) : la liste des jobs et leurs statuts ne bougent pas.
 */
const EDGE_JOB = JOBS.find((job) => job.id === 'job_c3b5') ?? JOBS[0]!;
const EDGE_DEVICE_ID = 'dev_poste_source_nantes';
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
    resources: '0,5 vCPU · 512 Mio',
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

// Le run du design lab (#1284) est celui que montrent les captures : on le garde à l'identique.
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
 * Trois projets de plus que le seul `prj_conso` historique : sans eux, la liste des projets n'a
 * qu'une ligne et ne prouve ni le tri, ni la recherche, ni la pagination.
 */
const OTHER_PROJECTS: ContractProject[] = [
  {
    id: 'prj_meteo',
    name: 'meteo-references',
    description: 'Températures et normales saisonnières, référentiel partagé.',
    owner: 'Awa Diop',
    created: new Date(NOW.getTime() - 150 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 12 * 86_400_000).toISOString(),
    badge: 'info',
    labels: { domaine: 'meteo' },
  },
  {
    id: 'prj_reseau',
    name: 'reseau-incidents',
    description: 'Incidents réseau et indisponibilités par région.',
    owner: 'Camille Martin',
    created: new Date(NOW.getTime() - 95 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 3 * 86_400_000).toISOString(),
    badge: 'warning',
    labels: { domaine: 'reseau', criticite: 'moyenne' },
  },
  {
    id: 'prj_bac_a_sable',
    name: 'bac-a-sable',
    description: 'Essais et démonstrations, sans données de production.',
    owner: 'Léo Nguyen',
    created: new Date(NOW.getTime() - 20 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 1 * 86_400_000).toISOString(),
    badge: 'neutral',
  },
];

/** Workflows du projet principal ; les autres projets restent vides (état vide démontré). */
const seedWorkflows: ContractWorkflow[] = [
  {
    id: 'wf_conso_daily',
    name: 'conso-quotidien',
    description: 'Ingestion éco2mix puis agrégation régionale.',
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
      // `ref` : l'étape mène à son job (règle 21, 2026-11-05).
      { name: 'ingest', type: 'job', ref: 'job_1a7e', depends: ['start'] },
      { name: 'agregation', type: 'job', ref: 'job_8f2c', depends: ['ingest'] },
      { name: 'end', type: 'end', depends: ['agregation'] },
    ],
  },
  {
    id: 'wf_conso_rattrapage',
    name: 'conso-rattrapage',
    description: 'Rejoue une journée manquante à la demande.',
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
    description: 'Consolidation hebdomadaire et export catalogue.',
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
      // ADR 0109 : deux jobs qui LIENT des connexions (`SEED_BINDINGS`), en pastilles sur leurs cartes.
      { name: 'consolidation', type: 'job', ref: 'job_4b91', depends: ['start'] },
      { name: 'export', type: 'job', ref: 'job_9c13', depends: ['consolidation'] },
    ],
  },
];

/**
 * Un workflow « complet » (ADR 0102) : paramètres déclarés, appel HTTP, éventail sur la liste rendue, agent
 * IA et contrôle qualité en parallèle (fan-out), approbation qui les attend (fan-in), capteur, verrou.
 * C'est le workflow des smokes de l'éditeur de graphe et de la page de run (`e2e/workflows-graphe.spec.ts`).
 */
export const MOCK_COMPLETE_WORKFLOW_ID = 'wf_conso_complet';
export const MOCK_COMPLETE_RUN_ID = 'wfr_complet_3';
const completeWorkflow: ContractWorkflow = {
  id: MOCK_COMPLETE_WORKFLOW_ID,
  name: 'conso-complet',
  description: 'Liste les régions, extrait chacune, résume et contrôle, puis publie après approbation.',
  project_id: MOCK_PROJECT_ID,
  created: new Date(NOW.getTime() - 3 * 86_400_000).toISOString(),
  updated: new Date(NOW.getTime() - 86_400_000).toISOString(),
  schedule: { type: 'once' },
  max_parallel_tasks: 6,
  inputs: [
    { name: 'mois', type: 'date', required: true, description: 'Mois traité.' },
    { name: 'mode', type: 'string', enum: ['complet', 'incremental'], default: 'incremental' },
    { name: 'seuil_lignes', type: 'number', default: '1000' },
    { name: 'publier', type: 'boolean', default: 'true' },
  ],
  tasks: [
    {
      name: 'lister-regions',
      type: 'http',
      description: 'Les régions publiées par l’API ODRÉ.',
      connection_id: 'cnx_api_odre',
      method: 'GET',
      path: '/api/explore/v2.1/catalog/datasets/eco2mix-regional-cons-def/facets',
      query: { facet: 'libelle_region' },
      expected_status: [200],
      retries: 2,
      position: { x: 40, y: 140 },
    },
    {
      name: 'attendre-meteo',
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
      name: 'extraire',
      type: 'job',
      ref: 'job_8f2c',
      depends: ['lister-regions'],
      for_each: '{{ steps["lister-regions"].outputs.body.regions }}',
      max_parallel: 2,
      parameters: ['region={{ item }}', 'mois={{ params.mois }}'],
      lock: 'eco2mix-state',
      retries: 1,
      // Options visibles au résumé (2026-11-05) : durée maximale, condition de succès sur les résultats.
      timeout_seconds: 300,
      success_condition: 'outputs.rows > 0',
      position: { x: 340, y: 140 },
    },
    {
      name: 'resume-ia',
      type: 'agent',
      provider: 'llm',
      prompt: 'Résume en cinq lignes la consommation extraite : {{ steps.extraire.outputs.items | json }}',
      output_format: 'text',
      depends: ['extraire'],
      trigger_rule: 'all_done',
      position: { x: 640, y: 60 },
    },
    {
      name: 'controle-qualite',
      type: 'catalog',
      provider: 'openmetadata',
      connection_id: 'cnx_api_odre',
      action: 'check_quality',
      entity: 'warehouse.conso.public.eco2mix_regional',
      max_failures: 0,
      depends: ['extraire'],
      position: { x: 640, y: 220 },
    },
    {
      name: 'validation',
      type: 'approval',
      message: 'Publier la consommation de {{ params.mois }} ?',
      on_timeout: 'fail',
      timeout_seconds: 86_400,
      depends: ['resume-ia', 'controle-qualite'],
      position: { x: 940, y: 140 },
    },
    {
      name: 'publier',
      type: 'job',
      ref: 'job_1a7e',
      depends: ['validation', 'attendre-meteo'],
      trigger_rule: 'all_success',
      timeout_seconds: 5_400,
      retries: 2,
      retry_delay_seconds: 60,
      position: { x: 1240, y: 220 },
    },
  ],
};

/**
 * Historique des définitions (ADR 0102 §6) : chaque création et chaque modification qui change la
 * définition écrit une révision. `conso-complet` en a trois — une chaîne de trois étapes, puis le résumé et
 * l'approbation, puis la définition actuelle — pour que l'onglet Historique montre une restauration utile.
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
  const first = complete(pick(['lister-regions', 'extraire', 'publier']), daysAgo(3));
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
        pick(['lister-regions', 'extraire', 'resume-ia', 'validation', 'publier']).map((task) =>
          task.name === 'validation' ? { ...task, depends: ['resume-ia'] } : task,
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

/** `Infrastructure` du contrat, dans la forme que le mock rend. */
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
   * `KubernetesTarget` tel que le serveur le REND : jamais de `kubeconfig` (il s'écrit, il ne se
   * relit pas — 89a4417c).
   */
  target?: { type: string; subtype?: string; mode?: string; namespace?: string; context?: string };
  /**
   * Posé par le serveur, lecture seule (contrat 078272fc) : `true` quand la plateforme écrit la cible,
   * `false` dès qu'un admin de locataire écrit kubeconfig, namespace, contexte ou mode.
   */
  trusted?: boolean;
  created: string;
  updated: string;
};

/**
 * Infrastructures par tenant. Le chantier 12 en a livré UNE globale (`tenant_id` vide), visible de
 * tous : c'est le cas nominal, où la console la prend sans rien demander. `graal-admin` en porte
 * une seconde, pour que le dialogue de choix existe aussi en mock (smoke Playwright).
 */
const GLOBAL_INFRASTRUCTURE: ContractInfrastructure = {
  id: 'inf_graal_run',
  name: 'graal-run',
  type: 'kubernetes',
  description: 'Namespace graal-run du cluster d’exécution.',
  location: 'fr-par',
  country: 'FR',
  locked: false,
  trusted: true,
  // La cible telle que le serveur la rend : Kubernetes, dans le cluster, namespace des runs (aucun propre).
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
      description: 'Nœuds GPU réservés à l’entraînement.',
      allowed_instance_types: ['Standard_General_D4_v1', 'Standard_GPU_N8_v1'],
    },
    /*
     * ADR 0100 (entrepôts gérés) : trois infrastructures PRIVÉES au locataire (`type: private`, écrites par
     * `POST /infrastructures?private_tenant_id=`). La première accueille une base gérée ; la deuxième vise le
     * namespace des runs, que seul le serveur sait refuser (400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED) ; la
     * troisième est un cluster écrit par l'admin du locataire (`trusted: false`), que la console écarte.
     */
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_entrepots_prives',
      name: 'entrepots-prives',
      type: 'private',
      description: 'Namespace graal-entrepots, réservé aux bases gérées de l’organisation.',
      target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'graal-entrepots' },
      allowed_instance_types: ['Standard_Development_D2_v1', 'Standard_General_D4_v1'],
    },
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_prive_execution',
      name: 'prive-execution',
      type: 'private',
      description: 'Infrastructure privée posée par erreur sur le namespace des runs.',
      target: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-run' },
      allowed_instance_types: ['Standard_General_D4_v1'],
    },
    {
      ...GLOBAL_INFRASTRUCTURE,
      id: 'inf_cluster_client',
      name: 'cluster-client',
      type: 'private',
      description: 'Cluster de l’organisation, écrit par son administrateur.',
      // Un cluster EKS (`KubernetesTarget.subtype`) : la liste montre le logo du fournisseur (`infra-icon` du legacy).
      target: { type: 'kubernetes', subtype: 'eks', mode: 'kubeconfig', namespace: 'donnees' },
      trusted: false,
    },
  ],
};

/** ADR 0114 : l'infrastructure privée d'`energie-demo` qui porte son KDC géré (scénarios `graal.mock.kerberos`). */
export const KERBEROS_INFRASTRUCTURE: ContractInfrastructure = {
  ...GLOBAL_INFRASTRUCTURE,
  id: 'inf_kerberos_energie',
  name: 'kerberos-energie',
  type: 'private',
  description: 'Namespace graal-kerberos, réservé au KDC géré de l’organisation.',
  target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'graal-kerberos' },
  allowed_instance_types: ['Standard_Development_D2_v1'],
};

/**
 * ADR 0114, lot K3 : les clusters du CLIENT d'`energie-demo` (scénario `graal.mock.kerberos-k2 = demo`), écrits par
 * l'administrateur du locataire, donc NON fiables. `cluster-client` porte le Secret d'une identité `cluster-secret` ;
 * `cluster-lecture` (namespace en `-lecture`) : l'utilisateur n'a pas `/infrastructure/edit` (403, convention du mock) ;
 * `prive-runs` vise le namespace des runs de la plateforme, que seul le serveur sait refuser (400 nommé).
 */
export const CLIENT_CLUSTER_INFRASTRUCTURES: ContractInfrastructure[] = [
  {
    ...GLOBAL_INFRASTRUCTURE,
    id: 'inf_cluster_client_energie',
    name: 'cluster-client',
    type: 'private',
    description: 'Cluster de l’équipe données, écrit par l’administrateur de l’organisation.',
    target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'equipe-client' },
    trusted: false,
  },
  {
    ...GLOBAL_INFRASTRUCTURE,
    id: 'inf_cluster_lecture_energie',
    name: 'cluster-lecture',
    type: 'private',
    description: 'Cluster d’une autre équipe : lecture seule pour Camille.',
    target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'equipe-lecture' },
    trusted: false,
  },
  {
    ...GLOBAL_INFRASTRUCTURE,
    id: 'inf_prive_runs_energie',
    name: 'prive-runs',
    type: 'private',
    description: 'Infrastructure privée posée par erreur sur le namespace des runs.',
    target: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-run' },
  },
];

/** Tenants sans aucun projet (état vide de la console). */
export const EMPTY_TENANTS = ['collectivite-nord'];

export const CURRENT_USER: ContractUser = {
  id: 'usr_camille',
  remote_user_id: '3f6c1d2a-8b4e-4c7a-9e1f-0a5b6c7d8e01',
  username: 'camille.martin',
  firstname: 'Camille',
  lastname: 'Martin',
  email: 'camille.martin@energie-demo.fr',
};

/**
 * Catalogue des types d'instance (`InstanceType` du contrat, tous champs renseignés depuis le lot L5,
 * qui les affiche). Le type GPU n'est autorisé que par l'infrastructure `graal-run-gpu` du tenant
 * `graal-admin` : l'écran « Types d'instance » montre quelles infrastructures acceptent chacun.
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
 * Un type d'instance tel que graal-api le SÉRIALISE : `memory`, `storage` et `gpu_memory` sont des `DataSize`
 * que `DataSizeSerializer` écrit par `DataSize#toString()`, en octets (« 4294967296B »), quelle que soit la forme
 * de la graine (« 4GB », « 4Gi »). Le mock rendait la graine : la console affichait « 4Gi » en maquette et
 * « 4294967296B » en prod (2026-10-30). Les fixtures gardent leur forme lisible, la réponse prend celle du serveur.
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
 * Graphes de l'éditeur bas-code. Le flux (nœuds + arêtes) vit dans `metadata.flow` : le schéma
 * `Graph` du contrat n'a pas de champ pour ça, et c'est déjà la convention du legacy
 * (`draw/draw.service.ts`, patch sur `/metadata/flow`). Les mocks ne l'inventent pas.
 */
/**
 * `structure` de la lecture : sans elle, le moteur low-code refuse l'agrégation (400,
 * `SchemaVisitor`) et `toDag` s'arrête sur `missingStructure`. Les maquettes du design lab ne la
 * montrent pas ; le graphe servi par les mocks, qu'on exporte et dont on crée un job, la porte.
 */
const CONSO_STRUCTURE = 'region:str, date:str, annee:int32, consommation_mw:double, temperature:double';

const conso = {
  nodes: FLOW_NODES.map((node) => ({
    id: node.id,
    type: node.data.nodeType,
    kind: node.data.kind,
    position: node.position,
    params: {
      ...Object.fromEntries(node.data.params.map((param) => [param.key, param.value])),
      ...(node.data.nodeType === 'readS3' ? { structure: CONSO_STRUCTURE } : {}),
    },
  })),
  edges: FLOW_EDGES.map((edge) => ({ id: edge.id, source: edge.source, target: edge.target })),
};

const meteo = {
  nodes: [
    {
      id: 'lire',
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
  edges: [{ id: 'm1', source: 'lire', target: 'ecrire' }],
};

const SEED_GRAPHS: ContractGraph[] = [
  {
    id: 'gph_conso',
    name: 'conso-regionale',
    description: 'Jointure éco2mix × températures, agrégation régionale.',
    version: '0.1',
    type: 'lowcode',
    owner: 'Camille Martin',
    created: new Date(NOW.getTime() - 20 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 2 * 86_400_000).toISOString(),
    metadata: { flow: conso, preview: '', compatible_framework: { pyspark: true, pandas: true } },
  },
  {
    id: 'gph_meteo',
    name: 'jointure-meteo',
    description: 'Référentiel météo recopié vers le catalogue.',
    version: '0.1',
    type: 'lowcode',
    owner: 'Awa Diop',
    created: new Date(NOW.getTime() - 14 * 86_400_000).toISOString(),
    updated: new Date(NOW.getTime() - 6 * 86_400_000).toISOString(),
    metadata: { flow: meteo, preview: '', compatible_framework: { pyspark: true, pandas: true } },
  },
];

/**
 * Runs de workflow de la graine : un réussi, un en échec (arrêté à l'agrégation), un en cours.
 * Trois états, parce que le brief `workflow-run-detail.md` demande une capture avec plusieurs
 * événements d'étapes différentes.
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
  // 30 min avant NOW : antérieur à la capture, donc `advanceWorkflowRun` le laisse « en cours ».
  {
    id: 'wfr_conso_43',
    workflow: 'wf_conso_daily',
    number: 43,
    status: 'running',
    ageDays: 0.02,
    duration: 1_680,
  },
  {
    id: 'wfr_complet_3',
    workflow: 'wf_conso_complet',
    number: 3,
    status: 'running',
    ageDays: 0.03,
    duration: 2_400,
  },
  // Le dernier run d'`c360-rafraichissement` : chaque étape a sa pastille (nœuds à pied, les plus hauts).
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
 * Permissions rendues par `GET /permissions`. Volontairement **incomplètes sur les jobs** :
 * `/job/grant` manque, donc le bouton « Gérer les rôles » du détail d'un job reste désactivé.
 * C'est la preuve visible, en capture, que le pattern `Can` fait son travail.
 */
const PERMISSIONS: Record<string, string[]> = {
  // Camille porte Tenant Administrator dans la graine : elle peut créer des rôles ET octroyer
  // ou révoquer des affectations (`/tenant/grant`, `/project/grant`). `/job/grant` reste
  // délibérément ABSENT plus bas : c'est la preuve, en capture, que `Can` grise une action.
  tenant: [
    '/project/create',
    '/project/read',
    '/workflow/create',
    '/workflow/read',
    '/role/create',
    '/role/read',
    '/role/delete',
    '/tenant/grant',
    // Lot L2 (Données) : écrire le glossaire (`/catalog/edit` sur le locataire). ADR 0096 : créer une
    // ressource de données = `/<r>/create` sur le locataire — couche (`/catalog/create`), bucket
    // (`/bucket/create`, plus `/bucket/edit`), entrepôt, flux (plus bas).
    '/catalog/edit',
    '/catalog/create',
    '/bucket/create',
    '/datawarehouse/create',
    // ADR 0120 : un magasin géré (graphe, vecteurs, recherche) se crée comme un entrepôt.
    '/datastore/create',
    // Lot L3 (ML) : le registre de modèles est au niveau du tenant.
    '/model/create',
    // Lot L4 (Accès) : chaînes de `CommonActions` (`IDENTITY_CREATE`, `SECRET_CREATE`…). Le backend
    // n'en vérifie qu'une partie (secrets, fournisseurs d'identité) ; la console les garde toutes.
    '/identity/create',
    '/secret/create',
    '/user/create',
    '/group/create',
    '/identity-provider/create',
    // Lot L5 (administration et exécution). `/tenant/admin` = `CommonActions.TENANT_ADMIN`, que
    // `InfrastructureManager#createInfrastructure` exige ; la console garde avec lui les gestes
    // d'administration que le backend ne garde pas (pare-feu, enrôlement) ou réserve à l'admin
    // plateforme (runtimes).
    '/tenant/admin',
    '/workspace/create',
    '/stream/create',
    '/bridge/create',
    // Galerie de gabarits et actions low-code (#54) : `CommonActions.LOWCODE_READ` / `LOWCODE_EXECUTE`,
    // sur le locataire.
    '/lowcode/read',
    '/lowcode/execute',
    // Lot L08 (ADR 0080) : passerelle LLM, RAG, agents gouvernés et validations, sur le locataire.
    '/llm/admin',
    '/rag/admin',
    '/agent/read',
    '/agent/admin',
    '/approval/read',
    '/approval/decide',
  ],
  // `/role/*` : motif tel que le backend en rend (`/*`, `/job/*`) — le pattern `Can` les comprend.
  role: ['/role/*'],
  assignment: ['/assignment/delete'],
  project: [
    '/project/read',
    '/project/update',
    // 2026-10-23 : réglages du projet (`ProjectManager` : `/project/edit` pour le PATCH, plus bas ;
    // `/project/delete` pour la suppression).
    '/project/delete',
    '/job/create',
    '/workflow/create',
    '/workflow/read',
    '/project/grant',
    // Lot L3 (ML) : chaînes de `CommonActions` (`EXPERIMENT_CREATE`, `EXPERIMENT_READ`).
    '/experiment/create',
    '/experiment/read',
    // Lot L02 (ADR 0042 §1) : le registre de modèles est gardé par les droits des expériences DU PROJET.
    '/experiment/edit',
    '/experiment/delete',
    // Lot L5 : `EndpointManager#createEndpoint` vérifie `ENDPOINT_CREATE` sur le projet.
    '/endpoint/create',
    // Lot L06 (orchestration) : `CommonActions.RUN_CREATE` garde backfills et déclencheurs
    // (`BackfillManager`, `TriggerManager`), sur le projet ou sur la cible.
    '/run/create',
    // Lot L08 : la passerelle (lire, utiliser, administrer les clés), le RAG, les validations du projet.
    '/llm/read',
    '/llm/use',
    '/llm/admin',
    '/rag/read',
    '/rag/write',
    '/rag/admin',
    '/agent/read',
    '/approval/read',
    '/approval/decide',
    // Lot L07 : écrire, tester et inspecter une connexion de données (`DataConnectionManager#edit`).
    '/project/edit',
  ],
  // `/run/cancel` (chaîne du legacy, sur le job) : « Annuler » du détail de run est cliquable.
  job: ['/job/read', '/job/run', '/job/update', '/run/cancel', '/run/create'],
  workflow: ['/workflow/read', '/workflow/run', '/workflow/update', '/run/create'],
  // Chaînes du legacy (`init-data-permission.csv`, `CommonActions`) : `/catalog/delete` garde la
  // suppression d'une entrée du catalogue, comme `catalog-details.component.html`.
  catalog: ['/catalog/read', '/catalog/edit', '/catalog/delete'],
  bucket: ['/bucket/read', '/bucket/edit', '/bucket/delete'],
  // `/datawarehouse/delete` présent depuis le 2026-10-23 : la suppression passe par une confirmation
  // explicite (`DeleteAction`), comme celle d'un bucket ou d'un projet.
  datawarehouse: ['/datawarehouse/read', '/datawarehouse/edit', '/datawarehouse/delete'],
  // ADR 0120 : un magasin géré — lire, modifier (échelle, start/stop), supprimer.
  datastore: ['/datastore/read', '/datastore/edit', '/datastore/delete'],
  // `/experiment/grant` délibérément absent, comme `/job/grant` : la capture montre `Can` qui grise.
  experiment: ['/experiment/read', '/experiment/edit', '/experiment/delete'],
  // Le backend n'applique AUCUN RBAC aux modèles (revue DM-08) : chaînes à seeder par C14, sur le
  // modèle de `/experiment/*`. Tant qu'elles n'existent pas, `Can` grise ces gestes en live.
  model: ['/model/read', '/model/edit', '/model/delete'],
  // Lot L4 (Accès). `/secret/grant` présent : l'onglet Accès d'un secret accorde et révoque.
  identity: ['/identity/read', '/identity/edit', '/identity/delete'],
  application: ['/application/read', '/application/delete'],
  secret: ['/secret/read', '/secret/edit', '/secret/delete', '/secret/grant'],
  user: ['/user/read', '/user/edit', '/user/delete'],
  group: ['/group/read', '/group/edit', '/group/delete'],
  // `IdentityProviderManager` garde la suppression par `/identity-provider/edit` (pas `/delete`).
  'identity-provider': ['/identity-provider/read', '/identity-provider/edit'],
  // Lot L5 : chaînes de `CommonActions` (`WORKSPACE_*`, `ENDPOINT_*`, `STREAM_*`, `BRIDGE_*`,
  // `DEVICE_*`, `INFRASTRUCTURE_*`).
  workspace: ['/workspace/read', '/workspace/edit', '/workspace/delete', '/workspace/grant'],
  endpoint: ['/endpoint/read', '/endpoint/edit', '/endpoint/delete'],
  stream: ['/stream/read', '/stream/edit', '/stream/delete'],
  bridge: ['/bridge/read', '/bridge/edit', '/bridge/delete'],
  device: ['/device/read', '/device/edit', '/device/delete'],
  infrastructure: ['/infrastructure/read', '/infrastructure/edit', '/infrastructure/delete'],
};

export const permissionsFor = (resourceType: string): string[] => PERMISSIONS[resourceType] ?? [];

// --- gouvernance (acte 7b) : rôles, identités, affectations, audit, notifications -----------
// Formes MESURÉES sur graal-api le 2026-09-25 (pas celles du contrat quand elles diffèrent) :
// `GET /assignments` rend des lignes composites `{assignment, role, principal}`, `GET /auditlogs`
// des connexions `{type:'login', ip, location, user, created}`, `GET /notifications` la forme
// interne `{icon, to, subject, body, vars}`.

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
   * Secret client, OUVERT : `IdentityManager#findIdentities` ouvre la valeur scellée et
   * `Views.Internal` la laisse passer pour un administrateur (Camille l'est). La console la caviarde
   * (`src/api/redact.ts`) ; le mock la rend pour que ce caviardage soit éprouvé.
   */
  secret?: string;
};
/** `Group` du contrat. */
export type ContractGroup = {
  id: string;
  name: string;
  description?: string;
  created: string;
  updated: string;
  /** ADR 0121 : `origin: 'scim'` et `external_id` d'un groupe géré par l'annuaire (lecture seule hors SCIM). */
  metadata?: Record<string, unknown>;
  locked?: boolean;
};
/**
 * `Application` : jeton API personnel. Le backend ne rend plus `remote_application_secret` qu'à la
 * création (SEC-10, 2026-10-06 ; avant, en clair à chaque lecture). Le mock le rend ENCORE en lecture,
 * exprès : c'est ce qui prouve que la console le caviarde (`access-api.test.ts`).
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
  icon: string;
  to: string;
  subject: string;
  body: string;
  vars: Record<string, unknown>;
};

const daysAgo = (n: number) => new Date(NOW.getTime() - n * 86_400_000).toISOString();
const minutesAgo = (n: number) => new Date(NOW.getTime() - n * 60_000).toISOString();

const SEED_ROLES: ContractRole[] = [
  {
    id: 'rol_tenant_admin',
    name: 'Tenant Administrator',
    type: 'internal',
    description: 'Tous les droits sur l’organisation.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_project_owner',
    name: 'Project Owner',
    type: 'internal',
    description: 'Tous les droits sur un projet, ses jobs et ses workflows.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_project_contributor',
    name: 'Project Contributor',
    type: 'internal',
    description: 'Créer, modifier et lancer des jobs et des workflows — sans les supprimer.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_project_reader',
    name: 'Project Reader',
    type: 'internal',
    description: 'Lecture seule sur un projet.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
  {
    id: 'rol_job_reader',
    name: 'Job Reader',
    type: 'internal',
    description: 'Lecture seule sur un job.',
    created: daysAgo(400),
    updated: daysAgo(400),
  },
];

/** Motifs tels que les rend `GET /roles/{id}/permissions` : `/*` accorde tout, `/job/*` toutes les actions sur les jobs. */
const ROLE_PERMISSIONS: Record<string, string[]> = {
  rol_tenant_admin: ['/*'],
  rol_project_owner: ['/project/*', '/job/*', '/workflow/*'],
  rol_project_contributor: [
    '/project/read',
    '/job/read',
    '/job/create',
    '/job/run',
    '/job/update',
    '/workflow/read',
    '/workflow/create',
    '/workflow/run',
  ],
  rol_project_reader: ['/project/read', '/job/read', '/workflow/read'],
  rol_job_reader: ['/job/read'],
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
 * Utilisateurs du tenant (lot L4 : `/users` a maintenant un écran). Camille est verrouillée — le
 * premier administrateur ne se supprime pas (`UserManager#deleteUserById` → `USER_LOCKED`). Claire
 * arrive par le fournisseur d'identité de l'organisation (`origin`).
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
    description: 'Data scientist, prévisions de consommation.',
    origin: 'microsoft',
    created: daysAgo(12),
    updated: daysAgo(12),
    locked: false,
  },
  {
    // ADR 0121 : posée par Entra (SCIM) AVANT sa première connexion — `externalId` = son objectId Entra.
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

/** Groupe de la graine de démo (`dev/seed/graal_seed/etapes.py`, `NOM_GROUPE = "data-team"`). */
const SEED_GROUPS: ContractGroup[] = [
  {
    id: 'grp_data_team',
    name: 'data-team',
    description: 'Ingénieurs et data scientists des projets énergie.',
    created: daysAgo(30),
    updated: daysAgo(30),
    locked: false,
  },
  {
    id: 'grp_dsi',
    name: 'dsi-exploitation',
    description: 'Exploitation de la plateforme côté DSI.',
    created: daysAgo(60),
    updated: daysAgo(60),
    locked: false,
  },
  {
    // ADR 0121 : groupe d'Entra, posé par SCIM — en lecture seule hors de l'annuaire (409 `GROUP_MANAGED_BY_SCIM`).
    id: 'grp_entra_analystes',
    name: 'Analystes Énergie',
    created: daysAgo(2),
    updated: daysAgo(2),
    metadata: { origin: 'scim', external_id: '4d7a1c2e-8f3b-4e6d-9a0c-5b1e7f2d3c48' },
    locked: false,
  },
];

/** Valeurs factices, sans entropie : elles ne servent qu'à prouver que la console les caviarde. */
const DEMO_SECRET = (name: string) => `valeur-factice-${name}`;

const SEED_APPLICATIONS: ContractApplication[] = [
  {
    id: 'app_poste_camille',
    name: 'poste-camille',
    description: 'Scripts locaux et notebooks de Camille.',
    user_id: CURRENT_USER.id,
    remote_application_id: 'kc-client-poste-camille',
    remote_application_secret: DEMO_SECRET('poste-camille'),
    created: daysAgo(20),
    updated: daysAgo(20),
  },
];

/** Le compte de service du serveur MCP : c'est LUI que l'acte 7b révoque en direct. */
export const AGENT_IDENTITY_ID = 'idn_agent_mcp';
const SEED_IDENTITIES: ContractIdentity[] = [
  {
    id: AGENT_IDENTITY_ID,
    type: 'internal',
    name: 'agent-mcp',
    description:
      'Compte de service du serveur MCP (Claude) — limité au projet conso-energie, sans outil de suppression.',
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
];

/** Le backend journalise la connexion d'une identité machine comme un `User` (username = nom de l'identité). */
const AGENT_AS_USER: ContractUser = {
  id: AGENT_IDENTITY_ID,
  username: 'agent-mcp',
  firstname: 'agent-mcp',
  lastname: '',
  email: '',
};
const SEED_AUDIT: ContractAuditLog[] = [
  // Pas de `location` pour une identité machine : le schéma `Location` n'est pas nullable.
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

/** Mêmes notifications que le design lab, dans la forme que le backend émet réellement. */
const SEED_NOTIFICATIONS: ContractNotification[] = NOTIFICATIONS.map((notification) => ({
  icon: notification.kind,
  to: CURRENT_USER.id,
  subject: notification.title,
  body: notification.detail,
  vars: {
    kind: notification.kind,
    at: notification.at,
    ...(notification.kind === 'agent' ? { actor: 'agent-mcp', tool: 'run_job' } : {}),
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
  /** Numéro du prochain run créé par `POST /jobs/{id}/runs`. */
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
        description: 'Consommation électrique régionale — éco2mix, températures, prévisions.',
        owner: 'Camille Martin',
        created: new Date(NOW.getTime() - 200 * 86_400_000).toISOString(),
        updated: RUN.startedAt,
        badge: 'primary',
        labels: { domaine: 'energie', criticite: 'haute' },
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

/** Identifiant lisible dérivé d'un nom (`data-team` → `data_team`). */
const slug = (value: string) =>
  value
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '_')
    .replace(/^_+|_+$/gu, '');

/** JSON Patch sur un élément d'une liste d'état ; `updated` avance. */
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
  // Une affectation orpheline n'a aucun sens : le principal supprimé perd ses rôles.
  state.assignments = state.assignments.filter((assignment) => assignment.principal_id !== id);
  return true;
}

let state = freshState();
/** Runs annulés par `PATCH …/runs/{runId}` (`replace /status killed`) : ils finissent `cancelled`. */
let killed = new Set<string>();
/**
 * Suffixe des identifiants créés par la console (jetons, affectations) : un compteur, pas l'horloge.
 * Deux exécutions des smokes rendent les mêmes identifiants, donc les mêmes captures (un `idn_…`
 * s'affiche sur l'écran de création d'un jeton). Remis à zéro avec l'état.
 */
let sequence = 0;
const nextSuffix = () => (++sequence).toString(36);

export function resetDb(): void {
  state = freshState();
  killed = new Set<string>();
  sequence = 0;
}

export const db = {
  // --- gouvernance ---------------------------------------------------------
  roles: () => state.roles,
  role: (roleId: string) => state.roles.find((role) => role.id === roleId),
  rolePermissions: (roleId: string) => state.rolePermissions[roleId] ?? [],
  createRole: (input: { name: string; description?: string; type?: string }): ContractRole => {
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
    state.rolePermissions[role.id] = [];
    return role;
  },
  deleteRole: (roleId: string): boolean => {
    const before = state.roles.length;
    state.roles = state.roles.filter((role) => role.id !== roleId);
    // Le backend supprime aussi les affectations du rôle : une affectation orpheline n'a aucun sens.
    state.assignments = state.assignments.filter((assignment) => assignment.role_id !== roleId);
    return state.roles.length < before;
  },
  identities: () => state.identities,
  identity: (id: string) => state.identities.find((identity) => identity.id === id),
  /** `POST /identities` : le backend force `type: internal` et rend le secret en clair, une fois. */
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
  /** `GET /users/{id}/auditlogs` : les connexions de cet utilisateur. */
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

  /** `GET /applications` : celles de l'utilisateur courant (`findApplicationsByUser`). */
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
   * Principal d'une ligne d'affectation, comme `RoleManager#principalOf` : `client` = une identité,
   * sinon une Application (le RBAC évalue un jeton `client_credentials` sous ce type).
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
  /** Lignes composites, exactement ce que sert `GET /assignments` (média type roleprincipalassignment). */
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
    input: Omit<ContractRoleAssignment, 'id' | 'created' | 'updated'>,
  ): ContractRoleAssignment => {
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
  /** `POST /notifications` : le backend garde les 10 dernières par destinataire, en mémoire. */
  addNotification: (notification: ContractNotification) => {
    state.notifications.unshift(notification);
    state.notifications = state.notifications.slice(0, 10);
  },

  /** `GET /infrastructures` — vue du tenant de l'en-tête `X-Tenant`. */
  infrastructures: (tenant: string | null): ContractInfrastructure[] => {
    const own = INFRASTRUCTURES_BY_TENANT[tenant ?? ''] ?? [GLOBAL_INFRASTRUCTURE];
    // `graal.mock.infrastructures = 'several'` : une seconde cible, pour qu'aucune ne soit choisie d'office.
    const several =
      typeof sessionStorage !== 'undefined' &&
      sessionStorage.getItem('graal.mock.infrastructures') === 'several';
    if (several && own.length === 1)
      return [...own, { ...GLOBAL_INFRASTRUCTURE, id: 'inf_graal_run_2', name: 'graal-run-2' }];
    // ADR 0114 (KG2e) : un scénario Kerberos (`graal.mock.kerberos` posé) donne à `energie-demo` l'infrastructure
    // PRIVÉE et fiable où vit son KDC géré (`kerberos-handlers.ts`). Sans lui, rien ne change pour les autres écrans.
    const kerberos =
      typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.kerberos') !== null;
    // ADR 0114 (K3) : la graine `demo` des identités ajoute les clusters du CLIENT où vit le Secret d'une identité
    // `cluster-secret` (`kerberos-k2-handlers.ts`, `CLIENT_CLUSTER_INFRASTRUCTURES`).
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
   * Projets vus par un tenant. `collectivite-nord` est un **tenant neuf** : aucun projet — c'est
   * l'état vide que la revue du 27/09 a trouvé en squelette sans fin (CW-13).
   */
  projects: (tenant?: string | null) => (tenant && EMPTY_TENANTS.includes(tenant) ? [] : state.projects),
  project: (id: string) => state.projects.find((project) => project.id === id),
  jobs: (projectId: string) => state.jobs.filter((job) => job.project_id === projectId),
  /** `GET /jobs` : tous les jobs du locataire (2026-11-06, « Utilisé par » des secrets). */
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
   * ADR 0111 : mesures d'un run (`GET …/runs/{id}/measures`), déterministes : les mesures de la plateforme
   * (`run.*`) et celles qu'un job dbt déclare. Un run en file n'en a pas (200, liste vide).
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
      // Le run en échec n'a rien déclaré : seules les mesures de la plateforme.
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
  /** ADR 0111 : `GET /jobs/{id}/measures` — les noms connus du job (ceux des runs qui ont des mesures). */
  jobMeasureNames: (jobId: string) => {
    const runs = db.runs(jobId).filter((run) => run.status !== 'queued');
    if (runs.length === 0) return { names: [] };
    const lastAt = runs[0]!.updated;
    if (jobId === MOCK_DLT_JOB_ID) {
      // Ordre du serveur (alphabétique) : `run.*` n'arrive PAS en dernier, c'est l'écran qui trie.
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
  /** ADR 0111 : `GET /jobs/{id}/measures/{name}` — un point par run, du plus ancien au plus récent. */
  // `from` est accepté et ignoré : les dates du seed sont figées, un filtre de 30 jours viderait la courbe.
  jobMeasureSeries: (jobId: string, name: string, _from: string | null) => {
    const names = db.jobMeasureNames(jobId).names;
    const unit = names.find((item) => item.name === name)?.unit ?? '';
    const points = db
      .runs(jobId)
      .filter((run) => run.status !== 'queued')
      // Un run qui n'a pas déclaré cette mesure n'a pas de point (graal-api : `group by run_id` des lignes).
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
  /** Livraison d'un run sur un device en mode agent (ADR 0085, `JobRun.delivery`). */
  runDelivery: (runId: string) => EDGE_DELIVERIES[runId],
  latestRuns: (projectId: string) =>
    state.runs
      .filter((run) => run.project_id === projectId)
      .map(advance)
      .sort((a, b) => b.created.localeCompare(a.created)),
  /**
   * `PATCH /jobs/{jobId}/runs/{runId}`. Comme `JobManager#internalUpdateRun` : un `killed` ne
   * change PAS le statut rendu tout de suite (le backend nettoie le run et laisse l'observateur
   * d'événements conclure) ; la lecture suivante le montre `cancelled`.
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
  /** `GET /jobs/{jobId}/runs/{runId}/events` — les types du legacy, datés sur la vie du run. */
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
    push('prestart', start + 1_000, 'Pod planifié sur graal-run.');
    push('started', start + 4_000, 'Conteneur démarré.');
    if (run.status === 'succeeded') {
      push('prestop', start + duration - 2_000, 'Arrêt du conteneur.');
      push('complete', start + duration, 'Run terminé (code 0).');
    } else if (run.status === 'failed') {
      push('failed', start + duration, 'Run en échec (code 1).');
    } else if (run.status === 'cancelled') {
      push('prestop', start + duration, 'Annulation demandée.');
      push('failed', start + duration + 1_000, 'Run arrêté.');
    }
    return events;
  },
  /**
   * `GET /jobs/{jobId}/runs/{runId}/metrics?metric=…` — une série déterministe par métrique, sur
   * la durée du run (un point toutes les 15 s, 40 au plus). Aucune minuterie, rejouable.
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
   * `GET /jobs/{jobId}/runs/{runId}/files` — le run de démonstration (#1284) a écrit son Parquet
   * partitionné par année, comme le run réel de l'acte 4 (6 fichiers sous `curated/…/year=*`).
   */
  runFiles: (runId: string): string[] =>
    runId === RUN.id
      ? [2020, 2021, 2022, 2023, 2024, 2025].map(
          (year) => `curated/conso_temperature/year=${year}/part-00000-8f2c.snappy.parquet`,
        )
      : [],
  /**
   * `GET /jobs/{jobId}/runs/{runId}/report` (lot L4) — le run de démonstration (#1284) déclare un
   * rapport au format de la plateforme (ici produit par un script d'extraction, pas par dbt : le
   * format ne dépend d'aucun outil) ; les autres runs n'en ont pas (200, listes vides).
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
              id: 'source:compteurs',
              name: 'compteurs',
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
              message: 'HTTP 503 après 3 tentatives',
              depends_on: [],
            },
            {
              id: 'check:compteurs_doublons',
              name: 'compteurs_doublons',
              kind: 'test',
              invocation: 'extract',
              status: 'warn',
              outcome: 'warning',
              duration_seconds: 1.1,
              failures: 4,
              message: '4 doublons sur (compteur, heure)',
              depends_on: ['source:compteurs'],
            },
          ],
        }
      : { run_id: runId, available: false, invocations: [], steps: [] },
  /** POST /jobs/{jobId}/runs — la seule mutation des mocks. */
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
        resources: '4 vCPU · 8 Gio',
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
      // Les tâches de l'assistant (étape « Tâches ») : le mock les garde telles que reçues.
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
      id: `prj_${(input.name ?? 'projet').replace(/[^a-z0-9]+/gu, '_')}`,
      name: input.name ?? 'projet',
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
   * `PATCH /projects/{id}` : JSON Patch réduit ; `id`, `owner` et `created` ne bougent pas (le backend
   * les remet, `JsonUtils.DESIGNATION`). Un nom vidé est refusé comme par la base (colonne NOT NULL).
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
  /** `DELETE /projects/{id}` : le projet, ses jobs, leurs runs et ses workflows partent avec lui. */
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
   * `POST /projects/{id}/jobs` : le job tel que reçu, plus ce que le backend pose (identifiant,
   * propriétaire, dates). Le corps a déjà été validé contre `Job` par `handlers.contract.test.ts`.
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
  /** `PATCH /jobs/{id}` : applique un JSON Patch RFC 6902 réduit (`replace`, `add`, `remove`). */
  patchJob: (jobId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const job = state.jobs.find((item) => item.id === jobId);
    if (!job) return undefined;
    for (const operation of operations) applyPatch(job as Record<string, unknown>, operation);
    job.updated = new Date().toISOString();
    return job;
  },
  /** `PATCH /workflows/{id}` : même JSON Patch réduit que `patchJob`. */
  patchWorkflow: (workflowId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const workflow = state.workflows.find((item) => item.id === workflowId);
    if (!workflow) return undefined;
    const { updated: _before, ...before } = workflow;
    for (const operation of operations) applyPatch(workflow as Record<string, unknown>, operation);
    const { updated: _after, ...after } = workflow;
    workflow.updated = new Date().toISOString();
    // Une modification qui change la définition écrit une révision (ADR 0102 §6).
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
  /** `GET /workflows/{id}/revisions` : les plus récentes d'abord, sans la définition. */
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
   * `GET /workflows/{id}/runs/{runId}/events` — reconstitué depuis les tâches du workflow et
   * l'état du run, avec les cinq types du legacy (`prestart`, `started`, `prestop`, `complete`,
   * `failed`) et `metadata.step` pour ceux qui portent sur une étape.
   */
  workflowRunEvents: (workflowId: string, runId: string): ContractEvent[] => {
    const workflow = state.workflows.find((item) => item.id === workflowId);
    const run = db.workflowRun(runId);
    if (!workflow || !run) return [];
    const start = Date.parse(run.created);
    // Le run « complet » (ADR 0102) décrit ses étapes par ses TENTATIVES (`orchestration-handlers.ts`) :
    // seuls ses événements de run sont émis, pour que les deux sources ne se contredisent pas.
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
      name: input.name ?? 'graphe',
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

/** Même cycle que `advance`, sur un run de workflow créé pendant la session. */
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
 * Application d'une opération JSON Patch sur l'objet mocké. Volontairement minimal : ce qu'émet
 * `toJsonPatch` (`add`, `replace`, `remove` sur des chemins d'objet), rien de plus — un mock qui
 * en accepterait davantage laisserait passer un patch que le backend refuserait.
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

/** Cycle de vie d'un run créé pendant la session : 3 s en file, 12 s d'exécution, puis réussi. */
const QUEUED_MS = 3_000;
const RUNNING_MS = 12_000;

function advance(run: ContractRun): ContractRun {
  if (killed.has(run.id)) return { ...run, status: 'cancelled' };
  if (run.status !== 'queued' && run.status !== 'running') return run;
  const startedFromSeed = Date.parse(run.created) < NOW.getTime();
  if (startedFromSeed) return run; // les runs de la graine gardent leur statut de capture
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
  // Un run expiré avant sa livraison au site edge n'a jamais tourné : aucun journal.
  if (db.runDelivery(runId)?.state === 'expired') return { entries: [], cursor };
  // Un run en file n'a encore rien écrit ; un run en cours n'a qu'un début de journal.
  const available =
    run?.status === 'queued'
      ? 0
      : run?.status === 'running'
        ? Math.floor(logCache.length / 3)
        : logCache.length;
  const entries = logCache.slice(cursor, available);
  return { entries, cursor: Math.max(cursor, available) };
}
