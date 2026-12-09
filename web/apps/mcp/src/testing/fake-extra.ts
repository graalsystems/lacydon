// SPDX-License-Identifier: Apache-2.0
import { deflateRawSync } from 'node:zlib';
import {
  bearerUser,
  BUCKETS,
  costScope,
  error,
  page,
  type FakeRequest,
  type FakeResponse,
} from './fake-api.ts';
import { CATALOG_PLANTED, CATALOG_ROUTES, resetCatalog } from './fake-catalog.ts';
import { DATA_PLANTED, DATA_ROUTES, resetData } from './fake-data.ts';
import { DEVICE_PLANTED, DEVICE_ROUTES } from './fake-devices.ts';
import { DATASTORE_PLANTED, DATASTORE_ROUTES, resetDatastores } from './fake-datastores.ts';
import { fakeWorkflows, WORKFLOW_ROUTES } from './fake-workflows.ts';

/**
 * Routes du faux `graal-api` ajoutées avec les outils de l'ADR 0022 : workflows, statistiques,
 * métriques, événements et fichiers de run, arrêt d'un run, fichiers de bucket (lecture, dépôt,
 * suppression), métadonnées de table, entrepôts de données, moteur low-code, espaces de travail,
 * expériences et modèles ML, secrets, runtimes, quotas, usages, audit. Celles du lot L07
 * (connexions de données, lignage, qualité, aperçu) vivent dans `fake-data.ts`.
 *
 * Mêmes appuis que `fake-api.ts` : les formes et media types du contrat (`merged.yaml`), et les
 * refus que le vrai backend oppose (400 `MISSING_OWNER` d'un jeton machine, 400
 * `MISSING_PARAMETER` d'un run de workflow sans infrastructure, `number` obligatoire sur
 * `GET /runs`…). Chaque route se coupe par `fake.disable(<operationId>)`.
 *
 * Plusieurs réponses portent **volontairement** des valeurs sensibles (valeur d'un secret, mot de
 * passe d'un entrepôt, kubeconfig, mot de passe d'un utilisateur d'audit) : c'est ce qui prouve,
 * dans `test/tools-more.test.ts`, qu'aucune ne sort d'un outil.
 */

/** Lignes du journal des actions (R2.4), le plus récent d'abord, comme `GET /audit/actions`. */
const AUDIT_ACTIONS = [
  {
    id: 'aud_0003',
    tenant_id: 'energie-demo',
    created: '2026-09-30T09:12:00Z',
    principal_type: 'CLIENT',
    principal_id: 'agent-mcp',
    principal_name: 'agent-mcp',
    azp: 'agent-mcp',
    project_id: 'prj_meteo',
    resource_type: 'job',
    action: '/job/create',
    operation_id: 'createJobForProject',
    method: 'POST',
    path: '/api/v1/projects/prj_meteo/jobs',
    result: 'DENIED',
    http_status: 403,
    request_id: 'req_3',
    ip: '10.0.0.10',
    actor: 'AGENT',
    kind: 'WRITE',
  },
  {
    id: 'aud_0002',
    tenant_id: 'energie-demo',
    created: '2026-09-30T09:10:00Z',
    principal_type: 'CLIENT',
    principal_id: 'agent-mcp',
    principal_name: 'agent-mcp',
    azp: 'agent-mcp',
    project_id: 'prj_conso',
    resource_type: 'job',
    resource_id: 'job_1a7e',
    action: '/job/run',
    operation_id: 'startJobRun',
    method: 'POST',
    path: '/api/v1/jobs/job_1a7e/runs',
    result: 'ALLOWED',
    http_status: 201,
    request_id: 'req_2',
    ip: '10.0.0.10',
    actor: 'AGENT',
    kind: 'WRITE',
  },
  {
    id: 'aud_0001',
    tenant_id: 'energie-demo',
    created: '2026-09-30T08:00:00Z',
    principal_type: 'USER',
    principal_id: 'usr_camille',
    principal_name: 'camille',
    azp: 'graal-ui',
    project_id: 'prj_conso',
    resource_type: 'project',
    resource_id: 'prj_conso',
    action: '/project/update',
    operation_id: 'patchProject',
    method: 'PATCH',
    path: '/api/v1/projects/prj_conso',
    result: 'ALLOWED',
    http_status: 200,
    request_id: 'req_1',
    ip: '10.0.0.8',
    actor: 'HUMAN',
    kind: 'WRITE',
  },
  {
    // Une lecture authentifiée, journalisée depuis F8.10 (2026-10-10).
    id: 'aud_0000',
    tenant_id: 'energie-demo',
    created: '2026-09-30T07:55:00Z',
    principal_type: 'USER',
    principal_id: 'usr_camille',
    principal_name: 'camille',
    azp: 'graal-ui',
    project_id: 'prj_conso',
    resource_type: 'project',
    resource_id: 'prj_conso',
    action: '/project/read',
    operation_id: 'findProjectById',
    method: 'GET',
    path: '/api/v1/projects/prj_conso',
    result: 'ALLOWED',
    http_status: 200,
    request_id: 'req_0',
    ip: '10.0.0.8',
    actor: 'HUMAN',
    kind: 'READ',
  },
];

/** Les valeurs admises par filtre du journal des actions (`AuditActionHandler.oneOf`). */
const AUDIT_ENUMS: Record<string, readonly string[]> = {
  principal_type: ['USER', 'CLIENT', 'DEVICE'],
  result: ['ALLOWED', 'DENIED'],
  actor: ['HUMAN', 'AGENT', 'DEVICE'],
  kind: ['READ', 'WRITE'],
};

/**
 * Les filtres communs à `GET /audit/actions` et à son export, appliqués comme le backend : une
 * valeur hors énumération est un 400 `WRONG_TYPE_PARAMETER`, pas un filtre vide.
 */
function auditLines(query: URLSearchParams): typeof AUDIT_ACTIONS | FakeResponse {
  for (const [name, allowed] of Object.entries(AUDIT_ENUMS)) {
    const value = query.get(name);
    if (value !== null && !allowed.includes(value)) {
      return error(
        400,
        'WRONG_TYPE_PARAMETER',
        `Parameter ${name} is expected to be one of ${allowed.join(', ')}, got value: ${value}`,
      );
    }
  }
  const equals = (name: string, actual: string | undefined) => !query.get(name) || actual === query.get(name);
  const from = query.get('from');
  const to = query.get('to');
  return AUDIT_ACTIONS.filter(
    (line) =>
      equals('project_id', line.project_id) &&
      equals('principal_type', line.principal_type) &&
      equals('principal_id', line.principal_id) &&
      equals('action', line.action) &&
      equals('result', line.result) &&
      equals('actor', line.actor) &&
      equals('kind', line.kind) &&
      (!from || line.created >= from) &&
      (!to || line.created < to),
  );
}

/** Coût de chaque projet (F8.12), le plus cher d'abord ; la ligne sans projet n'a pas de `project_id`. */
const PROJECT_COSTS = [
  {
    project_id: 'prj_conso',
    amount: 412.2,
    currency: 'EUR',
    by_type: { INSTANCE: 400.2, EGRESS: 12 },
    unpriced: [],
  },
  {
    project_id: 'prj_meteo',
    amount: 96.5,
    currency: 'EUR',
    by_type: { INSTANCE: 96.5 },
    unpriced: ['INSTANCE/gpu-a100'],
  },
  { amount: 3, currency: 'EUR', by_type: { INSTANCE: 3 }, unpriced: [] },
];

type RunRecord = {
  id: string;
  job_id: string;
  project_id: string;
  status: string;
  created: string;
  updated: string;
  name?: string;
  infrastructure_id?: string;
  parameters?: string[];
};

export type ExtraContext = {
  fault: (operationId: string) => FakeResponse | undefined;
  projects: Array<Record<string, unknown>>;
  jobs: Array<{ id: string; name: string; project_id: string; schedule?: Record<string, unknown> }>;
  runs: RunRecord[];
  advance: (run: RunRecord) => RunRecord;
  notifications: Array<Record<string, unknown>>;
  instanceTypes: Array<{ id: string }>;
  infrastructures: Array<Record<string, unknown>>;
  libraries: Array<Record<string, unknown>>;
  files: Record<string, Array<Record<string, unknown>>>;
  contents: Map<string, Uint8Array>;
  now: Date;
};

const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const ok = (resource: string, body: unknown, status = 200): FakeResponse => ({
  status,
  headers: MEDIA(resource),
  body,
});
const json = (body: unknown): FakeResponse => ({
  status: 200,
  headers: { 'Content-Type': 'application/json' },
  body,
});
const empty = (status: number): FakeResponse => ({ status, headers: {}, body: undefined });

/** Séries d'usage (ADR 0053) : quatre relevés de 30 s ; `metric` hors cpu/memory → 400, comme graal-api. */
export function usageSeries(request: FakeRequest): FakeResponse {
  const metric = request.query.get('metric') ?? '';
  if (metric !== 'cpu' && metric !== 'memory') {
    return {
      status: 400,
      headers: MEDIA('error'),
      body: {
        code: 'WRONG_TYPE_PARAMETER',
        message: 'Parameter metric is expected to be one of cpu, memory',
      },
    };
  }
  const base = Date.parse('2026-10-10T09:00:00Z');
  const values = metric === 'cpu' ? [0.5, 1, 1.5, 1] : [256, 512, 768, 512];
  return json(values.map((value, index) => ({ at: new Date(base + index * 30_000).toISOString(), value })));
}

/** Valeurs sensibles plantées dans les réponses : aucune ne doit sortir d'un outil. */
export const PLANTED_SECRETS = {
  secretValue: 'valeur-secrete-de-test-ne-doit-pas-sortir',
  warehousePassword: 'mot-de-passe-entrepot-ne-doit-pas-sortir',
  optionsPassword: 'mot-de-passe-options-ne-doit-pas-sortir',
  auditPassword: 'hash-de-mot-de-passe-ne-doit-pas-sortir',
  identityProviderSecret: 'secret-client-oidc-ne-doit-pas-sortir',
  bindCredential: 'mot-de-passe-de-liaison-ldap-ne-doit-pas-sortir',
  // ADR 0095 : identifiant de connexion au coffre externe du locataire.
  secretStoreCredential: 'secret-client-du-coffre-externe-ne-doit-pas-sortir',
  // ADR 0114 (KG2e) : ce que graal-api ne rend pas aujourd'hui, mais qu'aucun outil Kerberos ne doit laisser sortir.
  kerberosRootSecret: 'identifiant-de-la-cle-racine-du-kdc-ne-doit-pas-sortir',
  // Une forme PEM de clé privée, montée à l'exécution : le hook anti-secrets du dépôt refuserait l'en-tête écrit d'un bloc.
  kerberosPrivateKey: [
    '-----BEGIN',
    'EC PRIVATE KEY-----',
    'cle-privee-pkinit-ne-doit-pas-sortir',
    '-----END',
    'EC PRIVATE KEY-----',
  ].join(' '),
  kerberosCertificate: 'certificat-utilisateur-ne-doit-pas-sortir',
  // ADR 0114 (lot K2) : où vit la clé d'une identité — jamais rendu par list_kerberos_identities.
  kerberosIdentitySecretId: 'sec-keytab-identite-ne-doit-pas-sortir',
  kerberosClusterSecretName: 'secret-du-cluster-client-ne-doit-pas-sortir',
  kerberosClusterSecretKey: 'cle-du-secret-du-cluster-ne-doit-pas-sortir',
  // Lot L07 : connexions de données et lignage (`fake-data.ts`).
  ...DATA_PLANTED,
  // ADR 0085 (lot E5) : devices edge (`fake-devices.ts`).
  ...DEVICE_PLANTED,
  // ADR 0120 : un magasin géré (mot de passe rangé dans ses étiquettes).
  datastorePassword: DATASTORE_PLANTED.password,
  // Couche de gouvernance du catalogue (`fake-catalog.ts`).
  ...CATALOG_PLANTED,
} as const;

/**
 * Fournisseurs d'identité (F8.8) : le backend descelle `client_secret` à la lecture (ADR 0015) — le
 * faux le rend donc, comme le pire cas. La clé `bind_credential` de `metadata` n'est pas du contrat
 * (une clé inconnue y est refusée en 400) : elle est plantée pour éprouver le filet.
 */
const IDENTITY_PROVIDERS = [
  {
    id: 'idp_entra',
    tenant_id: 'energie-demo',
    type: 'oidc',
    name: 'entra-id',
    description: 'Annuaire du groupe',
    client_id: 'graal-energie-demo',
    client_secret: PLANTED_SECRETS.identityProviderSecret,
    created: '2026-10-10T08:00:00Z',
    updated: '2026-10-10T08:00:00Z',
    metadata: {
      discovery_url: 'https://login.example.test/energie/v2.0/.well-known/openid-configuration',
      default_scope: 'openid profile email',
    },
  },
  {
    id: 'idp_ad',
    tenant_id: 'energie-demo',
    type: 'active-directory',
    name: 'ad-siege',
    client_id: 'CN=graal-bind,OU=Services,DC=energie,DC=test',
    client_secret: PLANTED_SECRETS.bindCredential,
    created: '2026-10-10T08:05:00Z',
    updated: '2026-10-10T08:05:00Z',
    metadata: {
      connection_url: 'ldaps://ad.energie.test:636',
      users_dn: 'OU=Users,DC=energie,DC=test',
      bind_credential: PLANTED_SECRETS.bindCredential,
    },
  },
];

/** Les champs lus par les routes ; le reste du corps écrit (ADR 0102 : inputs, plafonds…) est gardé tel quel. */
type Workflow = Record<string, unknown> & {
  id: string;
  name: string;
  project_id: string;
  tasks: unknown[];
  schedule?: unknown;
};
type WorkflowRun = {
  id: string;
  workflow_id: string;
  project_id: string;
  name: string;
  status: string;
  infrastructure_id?: string;
  parameters?: string[];
  created: string;
  updated: string;
};
type Workspace = Record<string, unknown> & { id: string; name: string; type: string };
/** Un endpoint de serving (F7.4, ADR 0063) : une version du registre, servie à `replicas`. */
type Endpoint = Record<string, unknown> & { id: string; name: string; project_id: string; replicas: number };

type ExtraState = {
  workflows: Workflow[];
  workflowRuns: WorkflowRun[];
  workspaces: Workspace[];
  endpoints: Endpoint[];
  /** Corps reçus par `POST …/proxy/infer`, dans l'ordre. */
  inferences: unknown[];
  lastCodeRequest: { action: string; destination: string | null; dag: unknown } | undefined;
  /** `POST /workspaces/{id}/start|stop` reçus, dans l'ordre (2026-10-06). */
  workspaceActions: Array<{ workspace_id: string; action: 'start' | 'stop' }>;
  /** Corps reçus par `POST /tasks/actions` (`applyTask`). */
  taskActions: unknown[];
  /** Corps reçus par `POST /datawarehouses/{id}/queries` (`queryDataWarehouse`). */
  queries: Array<{ sql?: string; limit?: number; page?: number }>;
  activities: Activity[];
  comments: Map<string, Array<Record<string, unknown>>>;
  /** Abonnements, clé `<type>:<id>` (un par ressource : l'appelant du faux est unique). */
  follows: Set<string>;
  /** Sessions interactives (ADR 0042 §5) et cellules reçues. */
  sessions: Array<Record<string, unknown> & { id: string }>;
  cells: Array<{ session_id: string; code: string }>;
  /** Registre de modèles (ADR 0042 §1) : modèles créés et versions, clé `<projet>.<nom>`. */
  models: Map<string, Array<Record<string, unknown>>>;
};

/** Une activité de timeline, forme `Activity` du contrat (`data` porte cible, verbe, acteur). */
type Activity = { id: string; time: string; project_id: string; data: Record<string, unknown> };

/**
 * La galerie de gabarits du faux : la forme rendue par `LowCodeHandler` (graal-api, #54). Deux versions
 * pour éprouver « la dernière par défaut ».
 */
const TEMPLATE_PARAMETERS = [
  { name: 'bucket', type: 'string', description: 'Bucket', example: 'energie-demo' },
  { name: 'input_path', type: 'string', description: 'Input prefix', example: 'raw/eco2mix/' },
  { name: 'column', type: 'string', description: 'Column', example: 'code_insee_region' },
  { name: 'value', type: 'string', description: 'Value', example: '11' },
];
const TEMPLATE_VERSIONS: Record<string, string[]> = { 'filtrer-parquet-s3': ['1.0.0', '1.1.0'] };

function seedExtra(now: Date = new Date('2026-09-24T14:32:00+02:00')): ExtraState {
  const iso = (offsetMs: number) => new Date(now.getTime() - offsetMs).toISOString();
  return {
    workflows: [
      {
        id: 'wf_daily',
        name: 'conso-daily-pipeline',
        project_id: 'prj_conso',
        tasks: [
          { type: 'start', name: 'start' },
          { type: 'job', name: 'ingest', depends: ['start'] },
          { type: 'job', name: 'aggregate', depends: ['ingest'] },
        ],
        schedule: { type: 'cron', cron_expression: '0 5 * * *' },
      },
    ],
    workflowRuns: [
      {
        id: 'wfr_0002',
        workflow_id: 'wf_daily',
        project_id: 'prj_conso',
        name: 'conso-daily-pipeline 2026-09-24',
        status: 'running',
        infrastructure_id: 'inf_k3d',
        created: iso(120_000),
        updated: iso(1_000),
      },
      {
        id: 'wfr_0001',
        workflow_id: 'wf_daily',
        project_id: 'prj_conso',
        name: 'conso-daily-pipeline 2026-09-23',
        status: 'succeeded',
        infrastructure_id: 'inf_k3d',
        created: iso(86_400_000),
        updated: iso(86_000_000),
      },
    ],
    workspaces: [
      {
        id: 'wks_jupyter',
        name: 'exploration',
        type: 'jupyter',
        version: '3.1.1-release-1',
        status: 'running',
        public_url: 'https://wks-jupyter.energie-demo.test',
        instance_type: 'standard-2',
        infrastructure_id: 'inf_k3d',
        owner: 'usr_camille',
        project_id: 'prj_conso',
        created: iso(3_600_000),
        updated: iso(60_000),
      },
    ],
    endpoints: [
      {
        id: 'ept_prevision',
        name: 'prevision',
        project_id: 'prj_conso',
        type: 'mlflow',
        model_id: 'prj_conso.prevision',
        model_version: '3',
        replicas: 1,
        status: 'running',
        public_url: '/api/v1/projects/prj_conso/endpoints/ept_prevision/proxy/infer',
        instance_type: 'standard-2',
        infrastructure_id: 'inf_k3d',
        owner: 'usr_camille',
        created: iso(7_200_000),
        updated: iso(60_000),
      },
    ],
    inferences: [],
    lastCodeRequest: undefined,
    workspaceActions: [],
    taskActions: [],
    queries: [],
    activities: [
      {
        id: 'act_0003',
        time: iso(60_000),
        project_id: 'prj_conso',
        data: { verb: 'create', target: { type: 'run', id: 'run_8f2c_1284' }, actor: { id: 'usr_camille' } },
      },
      {
        id: 'act_0002',
        time: iso(3_600_000),
        project_id: 'prj_conso',
        data: { verb: 'update', target: { type: 'job', id: 'job_8f2c' }, actor: { id: 'usr_camille' } },
      },
      {
        id: 'act_0001',
        time: iso(86_400_000),
        project_id: 'prj_conso',
        data: { verb: 'create', target: { type: 'project', id: 'prj_conso' }, actor: { id: 'usr_camille' } },
      },
      {
        id: 'act_meteo',
        time: iso(120_000),
        project_id: 'prj_meteo',
        data: { verb: 'create', target: { type: 'job', id: 'job_meteo' }, actor: { id: 'usr_lea' } },
      },
    ],
    comments: new Map(),
    follows: new Set(),
    sessions: [
      {
        id: 'ses_analyse',
        name: 'analyse',
        workspace_id: 'wks_kernel',
        project_id: 'prj_conso',
        kernel: 'python3',
        owner: 'u_alice',
        status: 'running',
      },
    ],
    cells: [],
    models: new Map([
      [
        'prj_conso.prevision',
        [
          {
            id: '1',
            model_id: 'prj_conso.prevision',
            project_id: 'prj_conso',
            source: 'runs:/r0/model',
            stage: 'None',
            status: 'READY',
          },
        ],
      ],
    ]),
  };
}

let extra = seedExtra();

export function resetExtra(): void {
  extra = seedExtra();
  fakeWorkflows.reset();
  resetData();
  resetCatalog();
  resetDatastores();
}

/** Accès des tests à l'état des routes ajoutées. */
export const fakeExtra = {
  workflows: () => extra.workflows,
  workflowRuns: () => extra.workflowRuns,
  workspaces: () => extra.workspaces,
  endpoints: () => extra.endpoints,
  inferences: () => extra.inferences,
  lastCodeRequest: () => extra.lastCodeRequest,
  workspaceActions: () => extra.workspaceActions,
  taskActions: () => extra.taskActions,
  queries: () => extra.queries,
  comments: (activityId: string) => extra.comments.get(activityId) ?? [],
  follows: () => extra.follows,
  sessions: () => extra.sessions,
  cells: () => extra.cells,
  models: () => extra.models,
};

// --- archive ZIP (méthode deflate, comme `zipfile` de Python) ---------------------------------

const CRC_TABLE = Array.from({ length: 256 }, (_, n) => {
  let c = n;
  for (let k = 0; k < 8; k += 1) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  return c >>> 0;
});

function crc32(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (const byte of bytes) crc = CRC_TABLE[(crc ^ byte) & 0xff]! ^ (crc >>> 8);
  return (crc ^ 0xffffffff) >>> 0;
}

export function writeZip(files: Array<{ name: string; content: string }>): Uint8Array {
  const locals: Buffer[] = [];
  const centrals: Buffer[] = [];
  let offset = 0;
  for (const file of files) {
    const name = Buffer.from(file.name, 'utf8');
    const data = Buffer.from(file.content, 'utf8');
    const compressed = deflateRawSync(data);
    const crc = crc32(data);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(8, 8);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(compressed.length, 18);
    local.writeUInt32LE(data.length, 22);
    local.writeUInt16LE(name.length, 26);
    locals.push(local, name, compressed);
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(8, 10);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(compressed.length, 20);
    central.writeUInt32LE(data.length, 24);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt32LE(offset, 42);
    centrals.push(central, name);
    offset += local.length + name.length + compressed.length;
  }
  const centralSize = centrals.reduce((sum, part) => sum + part.length, 0);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(files.length, 8);
  end.writeUInt16LE(files.length, 10);
  end.writeUInt32LE(centralSize, 12);
  end.writeUInt32LE(offset, 16);
  return new Uint8Array(Buffer.concat([...locals, ...centrals, end]));
}

// --- routes ----------------------------------------------------------------------------------

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

const STATS = { total: 2, completed: 1, failed: 0, unknown: 0, running: 1 };

function events(objectId: string, context: ExtraContext) {
  return [
    {
      id: `evt_${objectId}_1`,
      object_id: objectId,
      type: 'SCHEDULED',
      message: 'Run planifié',
      at: context.now.toISOString(),
    },
    {
      id: `evt_${objectId}_2`,
      object_id: objectId,
      type: 'STARTED',
      message: 'Pod démarré',
      at: context.now.toISOString(),
    },
  ];
}

/** Arrêt d'un run : le backend nettoie et laisse le statut (`JobManager.updateRun`) ; le faux le pose à `killed` pour la lecture suivante. */
function killPatch(body: unknown): boolean | FakeResponse {
  if (!Array.isArray(body)) return error(400, 'bad_request', 'Le corps doit être un tableau JSON Patch.');
  const operation = body[0] as { op?: string; path?: string; value?: unknown } | undefined;
  if (body.length !== 1 || operation?.op !== 'replace' || operation.path !== '/status') {
    return error(400, 'bad_request', 'Seul `replace /status` est servi par le faux.');
  }
  return operation.value === 'killed';
}

function multipartParts(body: unknown): Array<{ filename: string; size: number; bytes?: Uint8Array }> {
  return Array.isArray(body) ? (body as Array<{ filename: string; size: number; bytes?: Uint8Array }>) : [];
}

function bucketKnown(bucketId: string): boolean {
  return BUCKETS.some((bucket) => bucket.id === bucketId);
}

function parentOf(path: string): string {
  const parent = path.replace(/\/[^/]*$/, '');
  return parent === '' ? '/' : parent;
}

/** `POST /workspaces/{id}/start|stop` : 202 sans corps, 404 inconnu, comme `WorkspaceHandler.accepted`. */
function workspaceToggle(action: 'start' | 'stop', operationId: string): Route[] {
  return [
    {
      method: 'POST',
      pattern: new RegExp(`^/workspaces/([^/]+)/${action}$`),
      operationId,
      handle: (_request, [workspaceId]) => {
        const workspace = extra.workspaces.find((item) => item.id === workspaceId);
        if (!workspace) return error(404, 'WORKSPACE_NOT_FOUND', `Workspace ${workspaceId} doesn't exist`);
        workspace['status'] = action === 'start' ? 'pending' : 'stopped';
        extra.workspaceActions.push({ workspace_id: workspaceId!, action });
        return empty(202);
      },
    },
  ];
}

const ROUTES: Route[] = [
  // --- projets, jobs et runs -------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/stats$/,
    operationId: 'getStatsByProjectId',
    handle: (_request, [projectId], context) =>
      context.projects.some((project) => project['id'] === projectId)
        ? ok('stats', STATS)
        : error(404, 'PROJECT_NOT_FOUND', `Projet ${projectId} inconnu.`),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/metrics$/,
    operationId: 'getMetricsForProject',
    handle: (request) => usageSeries(request),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/stats$/,
    operationId: 'getStatsByJobId',
    handle: (_request, [jobId], context) =>
      context.jobs.some((job) => job.id === jobId)
        ? ok('stats', STATS)
        : error(404, 'JOB_NOT_FOUND', `Job ${jobId} inconnu.`),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/metrics$/,
    operationId: 'getMetricsForJob',
    handle: (request) => usageSeries(request),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/metrics$/,
    operationId: 'getMetricsForRun',
    handle: (request) => usageSeries(request),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/events$/,
    operationId: 'findEventsByJobIdAndRunId',
    handle: (_request, [, runId], context) =>
      context.runs.some((run) => run.id === runId)
        ? ok('event', events(runId!, context))
        : error(404, 'RUN_NOT_FOUND', `Run ${runId} inconnu.`),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/files$/,
    operationId: 'getRunFiles',
    handle: (_request, [, runId], context) =>
      context.runs.some((run) => run.id === runId)
        ? json(['report.csv', 'model.bin'])
        : error(404, 'RUN_NOT_FOUND', `Run ${runId} inconnu.`),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/files\/([^/]+)$/,
    operationId: 'getFile',
    handle: (_request, [, runId, filename]) => {
      if (filename === 'report.csv') {
        return {
          status: 200,
          headers: { 'Content-Type': 'application/octet-stream' },
          body: new TextEncoder().encode(`region;mw\n11;8123\n# run ${runId}\n`),
        };
      }
      if (filename === 'model.bin') {
        return {
          status: 200,
          headers: { 'Content-Type': 'application/octet-stream' },
          body: new Uint8Array([0, 1, 2, 255]),
        };
      }
      return error(404, 'FILE_NOT_FOUND', `Fichier ${filename} inconnu.`);
    },
  },
  {
    method: 'PATCH',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)$/,
    operationId: 'updateRun',
    handle: (request, [jobId, runId], context) => {
      const found = context.runs.find((run) => run.id === runId && run.job_id === jobId);
      if (!found) return error(404, 'RUN_NOT_FOUND', `Run ${runId} inconnu.`);
      const kill = killPatch(request.body);
      if (typeof kill !== 'boolean') return kill;
      const current = context.advance(found);
      if (kill) Object.assign(found, current, { status: 'killed', updated: new Date().toISOString() });
      // Le vrai backend rend le run avec son statut d'AVANT (« Don't touch the status »).
      return ok('jobrun', current);
    },
  },
  {
    method: 'GET',
    pattern: /^\/runs$/,
    operationId: 'findLatestRuns',
    handle: (request, _params, context) => latestRuns(request, context, undefined),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/runs$/,
    operationId: 'findLatestRunsByProjectId',
    handle: (request, [projectId], context) => latestRuns(request, context, projectId),
  },

  // --- workflows -----------------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/workflows$/,
    operationId: 'findWorkflows',
    handle: (request) => ok('workflow', pageOf(request, extra.workflows)),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/workflows$/,
    operationId: 'findWorkflowsByProjectId',
    handle: (request, [projectId]) =>
      ok(
        'workflow',
        pageOf(
          request,
          extra.workflows.filter((workflow) => workflow.project_id === projectId),
        ),
      ),
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)$/,
    operationId: 'findWorkflowById',
    handle: (_request, [workflowId]) => {
      const workflow = extra.workflows.find((item) => item.id === workflowId);
      return workflow
        ? ok('workflow', workflow)
        : error(404, 'WORKFLOW_NOT_FOUND', `Workflow ${workflowId} inconnu.`);
    },
  },
  {
    // `schedule_workflow` (2026-10-10) : JSON Patch sur le workflow ENTIER, comme `updateJob`.
    method: 'PATCH',
    pattern: /^\/workflows\/([^/]+)$/,
    operationId: 'updateWorkflow',
    handle: (request, [workflowId]) => {
      const workflow = extra.workflows.find((item) => item.id === workflowId);
      if (!workflow) return error(404, 'WORKFLOW_NOT_FOUND', `Workflow ${workflowId} inconnu.`);
      if (!Array.isArray(request.body)) {
        return error(400, 'bad_request', 'Le corps doit être un tableau JSON Patch.');
      }
      for (const operation of request.body as Array<{ op: string; path: string; value?: unknown }>) {
        if (operation.path !== '/schedule' || (operation.op !== 'add' && operation.op !== 'replace')) {
          return error(
            400,
            'bad_request',
            `Opération de patch non servie par le faux : ${operation.op} ${operation.path}`,
          );
        }
        // RFC 6902 : `replace` d'un membre absent est une erreur.
        if (operation.op === 'replace' && workflow.schedule === undefined) {
          return error(400, 'bad_request', '`replace /schedule` sur un workflow sans planification.');
        }
        workflow.schedule = operation.value;
      }
      return ok('workflow', workflow);
    },
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/stats$/,
    operationId: 'getStatsByWorkflowId',
    handle: () => ok('stats', STATS),
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/runs$/,
    operationId: 'findRunsByWorkflowId',
    handle: (_request, [workflowId]) =>
      ok(
        'workflowrun',
        extra.workflowRuns.filter((run) => run.workflow_id === workflowId),
      ),
  },
  {
    method: 'POST',
    pattern: /^\/workflows\/([^/]+)\/runs$/,
    operationId: 'createRunForWorkflow',
    handle: (request, [workflowId]) => {
      const workflow = extra.workflows.find((item) => item.id === workflowId);
      if (!workflow) return error(404, 'WORKFLOW_NOT_FOUND', `Workflow ${workflowId} inconnu.`);
      const input = (request.body ?? {}) as Partial<WorkflowRun>;
      // `WorkflowManager.createRun` : 400 qui NOMME le champ, puis le projet lu DANS le run.
      if (!input.infrastructure_id)
        return error(400, 'MISSING_PARAMETER', 'Parameter infrastructure_id is mandatory');
      if (!input.project_id) return error(500, 'UNKNOWN', 'Unknown error');
      const now = new Date().toISOString();
      const run: WorkflowRun = {
        id: `wfr_${Math.random().toString(36).slice(2, 8)}`,
        workflow_id: workflowId!,
        project_id: input.project_id,
        name: input.name ?? `${workflow.name} ${now}`,
        status: 'unknown',
        infrastructure_id: input.infrastructure_id,
        ...(input.parameters ? { parameters: input.parameters } : {}),
        created: now,
        updated: now,
      };
      extra.workflowRuns.unshift(run);
      return ok('workflowrun', run);
    },
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/runs\/([^/]+)$/,
    operationId: 'findRunByWorkflowIdAndRunId',
    handle: (_request, [workflowId, runId]) => {
      const run = extra.workflowRuns.find((item) => item.id === runId && item.workflow_id === workflowId);
      return run ? ok('workflowrun', run) : error(404, 'RUN_NOT_FOUND', `Run ${runId} inconnu.`);
    },
  },
  {
    method: 'PATCH',
    pattern: /^\/workflows\/([^/]+)\/runs\/([^/]+)$/,
    operationId: 'updateRunByWorkflowIdAndRunId',
    handle: (request, [workflowId, runId]) => {
      const run = extra.workflowRuns.find((item) => item.id === runId && item.workflow_id === workflowId);
      if (!run) return error(404, 'RUN_NOT_FOUND', `Run ${runId} inconnu.`);
      const kill = killPatch(request.body);
      if (typeof kill !== 'boolean') return kill;
      const before = { ...run };
      if (kill) Object.assign(run, { status: 'killed', updated: new Date().toISOString() });
      return ok('jobrun', before);
    },
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/runs\/([^/]+)\/events$/,
    operationId: 'findEventsByWorkflowIdAndRunId',
    handle: (_request, [, runId], context) => ok('event', events(runId!, context)),
  },

  // --- buckets -------------------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/buckets\/([^/]+)\/data$/,
    operationId: 'downloadFile',
    handle: (request, [bucketId], context) => {
      if (!bucketKnown(bucketId!)) return error(404, 'BUCKET_NOT_FOUND', `Bucket ${bucketId} inconnu.`);
      const path = request.query.get('path');
      if (!path) return error(400, 'MISSING_PARAMETER', 'Parameter path is mandatory');
      const bytes = context.contents.get(path);
      if (!bytes) return error(404, 'FILE_NOT_FOUND', `Fichier ${path} inconnu.`);
      return { status: 200, headers: { 'Content-Type': 'application/octet-stream' }, body: bytes };
    },
  },
  {
    method: 'POST',
    pattern: /^\/buckets\/([^/]+)\/data$/,
    operationId: 'uploadFile',
    handle: (request, [bucketId], context) => {
      if (!bucketKnown(bucketId!)) return error(404, 'BUCKET_NOT_FOUND', `Bucket ${bucketId} inconnu.`);
      // Prédicat du backend : `accept(multipart/form-data)` sur l'Accept — `*/*` passe, le JSON non.
      const accept = request.headers['accept'] ?? '';
      if (!accept.includes('*/*') && !accept.includes('multipart/form-data')) {
        return error(404, 'not_found', 'Aucune route (Accept non multipart).');
      }
      const directory = request.query.get('path') ?? '/';
      const parts = multipartParts(request.body);
      if (parts.length === 0) return error(400, 'bad_request', 'Aucun fichier reçu.');
      for (const part of parts) {
        const path = `${directory.replace(/\/$/, '')}/${part.filename}`;
        context.contents.set(path, part.bytes ?? new Uint8Array(part.size));
        const listing = (context.files[directory] ??= []);
        const index = listing.findIndex((entry) => entry['path'] === path);
        const entry = { directory: false, path, name: part.filename, metadata: { size: String(part.size) } };
        if (index >= 0) listing[index] = entry;
        else listing.push(entry);
      }
      return empty(201);
    },
  },
  {
    method: 'DELETE',
    pattern: /^\/buckets\/([^/]+)\/data$/,
    operationId: 'deleteFiles',
    handle: (request, [bucketId], context) => {
      if (!bucketKnown(bucketId!)) return error(404, 'BUCKET_NOT_FOUND', `Bucket ${bucketId} inconnu.`);
      const paths = request.query.getAll('path');
      if (paths.length === 0) return error(400, 'MISSING_PARAMETER', 'Parameter path is mandatory');
      for (const path of paths) {
        context.contents.delete(path);
        const listing = context.files[parentOf(path)];
        if (listing) context.files[parentOf(path)] = listing.filter((entry) => entry['path'] !== path);
      }
      return empty(202);
    },
  },

  // --- entrepôts de données ------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/datawarehouses$/,
    operationId: 'findDataWarehouses',
    handle: (request) => ok('datawarehouse', pageOf(request, [WAREHOUSE])),
  },
  {
    method: 'GET',
    pattern: /^\/datawarehouses\/([^/]+)$/,
    operationId: 'findDataWarehouseById',
    handle: (_request, [warehouseId]) =>
      warehouseId === WAREHOUSE.id
        ? ok('datawarehouse', WAREHOUSE)
        : error(404, 'DATAWAREHOUSE_NOT_FOUND', `Entrepôt ${warehouseId} inconnu.`),
  },
  {
    method: 'GET',
    pattern: /^\/datawarehouses\/([^/]+)\/tables$/,
    operationId: 'findTables',
    handle: () => ok('table', [{ name: 'conso_regionale' }, { name: 'temperature' }]),
  },
  {
    // `queryDataWarehouse` (ADR 0020 §5) : mêmes refus que graal-api — lecture seule, rien hors du
    // schéma du locataire (`t_autre` figure un autre locataire), erreur du moteur nommée.
    method: 'POST',
    pattern: /^\/datawarehouses\/([^/]+)\/queries$/,
    operationId: 'queryDataWarehouse',
    handle: (request, [warehouseId]) => {
      if (warehouseId !== WAREHOUSE.id) {
        return error(404, 'DATAWAREHOUSE_NOT_FOUND', `Entrepôt ${warehouseId} inconnu.`);
      }
      const query = (request.body ?? {}) as { sql?: string; limit?: number; page?: number };
      extra.queries.push(query);
      const sql = query.sql ?? '';
      // Comme `ReadOnlySqlClassifier` : les commentaires ne comptent pas.
      const body = sql.replace(/--[^\n]*\n?/gu, ' ').replace(/\/\*[\s\S]*?\*\//gu, ' ');
      if (!/^\s*(SELECT|WITH|SHOW|DESCRIBE|EXPLAIN|VALUES)\b/iu.test(body)) {
        return error(400, 'DATAWAREHOUSE_QUERY_INVALID', 'Query refused: only one read statement is allowed');
      }
      if (/\bt_autre\b/u.test(sql)) {
        return error(
          400,
          'DATAWAREHOUSE_QUERY_FORBIDDEN',
          'Query refused: it reads outside the datawarehouse',
        );
      }
      if (/colonne_inconnue/u.test(sql)) {
        return error(
          400,
          'DATAWAREHOUSE_QUERY_FAILED',
          "Query failed: Column 'colonne_inconnue' cannot be resolved",
        );
      }
      const limit = Math.min(query.limit ?? 100, 1000);
      const page = query.page ?? 0;
      const all = Array.from({ length: 120 }, (_, index) => [
        String(index + 1).padStart(2, '0'),
        index === 0 ? 'x'.repeat(5_000) : `région ${index + 1}`,
        1000 + index,
      ]);
      const rows = all.slice(page * limit, page * limit + limit);
      return ok('query', {
        columns: [
          { name: 'code_insee_region', type: 'varchar' },
          { name: 'libelle', type: 'varchar' },
          { name: 'consommation', type: 'double' },
        ],
        rows,
        truncated: (page + 1) * limit < all.length,
        page,
        size: rows.length,
        elapsed_ms: 42,
      });
    },
  },

  // --- moteur low-code (proxifié par graal-api) ------------------------------------------------
  {
    method: 'POST',
    pattern: /^\/code$/,
    operationId: 'verifyCode',
    handle: (request) => codeRoute(request),
  },

  // --- endpoints de serving (F7.4, ADR 0063) -------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/endpoints$/,
    operationId: 'findEndpointsByProjectId',
    handle: (request, [projectId]) =>
      ok(
        'endpoint',
        pageOf(
          request,
          extra.endpoints.filter((endpoint) => endpoint.project_id === projectId),
        ),
      ),
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/endpoints$/,
    operationId: 'createEndpointForProject',
    handle: (request, [projectId], context) => {
      const input = (request.body ?? {}) as Record<string, unknown>;
      for (const field of ['name', 'type', 'model_id', 'model_version', 'infrastructure_id', 'instance_type'])
        if (!input[field]) return error(400, 'MISSING_PARAMETER', `Missing parameter ${field}`);
      if (!String(input['model_id']).startsWith(`${projectId}.`))
        return error(
          400,
          'ENDPOINT_INVALID',
          'Endpoint invalid: the model must belong to the project of the endpoint',
        );
      const user = bearerUser(request.headers);
      if (!user && !input['owner']) return error(400, 'MISSING_OWNER', 'No owner defined for resource');
      if (!context.instanceTypes.some((type) => type.id === input['instance_type']))
        return error(400, 'INSTANCE_TYPE_INVALID', `instance type ${String(input['instance_type'])} unknown`);
      const now = new Date().toISOString();
      const id = `ept_${Math.random().toString(36).slice(2, 8)}`;
      const endpoint: Endpoint = {
        ...input,
        id,
        name: String(input['name']),
        project_id: String(projectId),
        replicas: typeof input['replicas'] === 'number' ? input['replicas'] : 1,
        owner: user ?? input['owner'],
        status: 'starting',
        public_url: `/api/v1/projects/${String(projectId)}/endpoints/${id}/proxy/infer`,
        created: now,
        updated: now,
      };
      extra.endpoints.push(endpoint);
      return ok('endpoint', endpoint);
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/endpoints\/([^/]+)$/,
    operationId: 'findEndpointByIdAndProjectId',
    handle: (_request, [projectId, endpointId]) => {
      const endpoint = extra.endpoints.find(
        (item) => item.id === endpointId && item.project_id === projectId,
      );
      return endpoint
        ? ok('endpoint', endpoint)
        : error(404, 'ENDPOINT_NOT_FOUND', `Endpoint ${endpointId} doesn't exist`);
    },
  },
  {
    method: 'PATCH',
    pattern: /^\/projects\/([^/]+)\/endpoints\/([^/]+)$/,
    operationId: 'updateEndpointByIdAndProjectId',
    handle: (request, [projectId, endpointId]) => {
      const endpoint = extra.endpoints.find(
        (item) => item.id === endpointId && item.project_id === projectId,
      );
      if (!endpoint) return error(404, 'ENDPOINT_NOT_FOUND', `Endpoint ${endpointId} doesn't exist`);
      for (const operation of (request.body ?? []) as Array<{ op: string; path: string; value: unknown }>) {
        if (operation.path === '/replicas') {
          const replicas = operation.value;
          if (typeof replicas !== 'number' || replicas < 0 || replicas > 10)
            return error(400, 'WRONG_TYPE_PARAMETER', 'replicas: an integer from 0 to 10');
          endpoint.replicas = replicas;
          endpoint['status'] = replicas === 0 ? 'stopped' : 'starting';
        } else if (['/model_id', '/model_version', '/type'].includes(operation.path)) {
          return error(
            400,
            'ENDPOINT_INVALID',
            `${operation.path.slice(1)} cannot be changed; create a new endpoint`,
          );
        }
      }
      return ok('endpoint', endpoint);
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/endpoints\/([^/]+)\/proxy\/metadata$/,
    operationId: 'callProxyMetadata',
    handle: (_request, [projectId, endpointId]) =>
      extra.endpoints.some((item) => item.id === endpointId && item.project_id === projectId)
        ? json({
            name: 'model',
            platform: 'mlflow',
            inputs: [{ name: 'x', datatype: 'FP64', shape: [-1, 1] }],
          })
        : error(404, 'ENDPOINT_NOT_FOUND', `Endpoint ${endpointId} doesn't exist`),
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/endpoints\/([^/]+)\/proxy\/infer$/,
    operationId: 'callProxyInfer',
    handle: (request, [projectId, endpointId]) => {
      const endpoint = extra.endpoints.find(
        (item) => item.id === endpointId && item.project_id === projectId,
      );
      if (!endpoint) return error(404, 'ENDPOINT_NOT_FOUND', `Endpoint ${endpointId} doesn't exist`);
      if (endpoint.replicas === 0) return error(503, 'SERVICE_UNAVAILABLE', `endpoint ${endpointId}`);
      extra.inferences.push(request.body);
      const split = (request.body as { dataframe_split?: { data?: number[][] } } | undefined)
        ?.dataframe_split;
      if (!split?.data?.length)
        return error(400, 'ENDPOINT_INFERENCE_INVALID', 'The model refused the request: no rows');
      // Le modèle de la graine : y = 3x + 2.
      return json({ predictions: split.data.map((row) => 3 * Number(row[0]) + 2) });
    },
  },

  // --- espaces de travail --------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/workspaces$/,
    operationId: 'findWorkspaces',
    handle: (request) => ok('workspace', pageOf(request, extra.workspaces)),
  },
  {
    method: 'POST',
    pattern: /^\/workspaces$/,
    operationId: 'createWorkspace',
    handle: (request, _params, context) => {
      const input = (request.body ?? {}) as Workspace;
      const types = [
        'vscode',
        'jupyter',
        'superset',
        'metabase',
        'zeppelin',
        'grafana',
        'sas-studio',
        'livecoding',
      ];
      if (!types.includes(input.type))
        return error(400, 'WORKSPACE_INVALID', `unsupported type ${input.type}`);
      const user = bearerUser(request.headers);
      if (!user && !input['owner']) return error(400, 'MISSING_OWNER', 'No owner defined for resource');
      if (extra.workspaces.length >= 3) return error(400, 'QUOTA_EXCEEDED', 'Quota workspaces exceeded');
      if (!context.instanceTypes.some((type) => type.id === input['instance_type'])) {
        return error(400, 'INSTANCE_TYPE_INVALID', `instance type ${String(input['instance_type'])} unknown`);
      }
      const now = new Date().toISOString();
      const workspace: Workspace = {
        ...input,
        id: `wks_${Math.random().toString(36).slice(2, 8)}`,
        owner: user ?? input['owner'],
        version: '3.1.1-release-1',
        status: 'pending',
        created: now,
        updated: now,
      };
      extra.workspaces.push(workspace);
      return ok('workspace', workspace);
    },
  },
  {
    method: 'GET',
    pattern: /^\/workspaces\/([^/]+)$/,
    operationId: 'findWorkspaceById',
    handle: (_request, [workspaceId]) => {
      const workspace = extra.workspaces.find((item) => item.id === workspaceId);
      return workspace
        ? ok('workspace', workspace)
        : error(404, 'WORKSPACE_NOT_FOUND', `Espace ${workspaceId} inconnu.`);
    },
  },
  {
    method: 'DELETE',
    pattern: /^\/workspaces\/([^/]+)$/,
    operationId: 'deleteWorkspaceById',
    handle: (_request, [workspaceId]) => {
      if (!extra.workspaces.some((item) => item.id === workspaceId)) {
        return error(404, 'WORKSPACE_NOT_FOUND', `Espace ${workspaceId} inconnu.`);
      }
      extra.workspaces = extra.workspaces.filter((item) => item.id !== workspaceId);
      return empty(204);
    },
  },
  {
    method: 'GET',
    pattern: /^\/workspaces\/([^/]+)\/logs$/,
    operationId: 'getLogsForWorkspace',
    handle: (_request, _params, context) =>
      ok(
        'log',
        Array.from({ length: 150 }, (_, index) => ({
          at: new Date(context.now.getTime() - (150 - index) * 1_000).toISOString(),
          message: `jupyter ligne ${index + 1}`,
          source: 'workspace',
          level: 'INFO',
        })),
      ),
  },

  ...workspaceToggle('start', 'startWorkspace'),
  ...workspaceToggle('stop', 'stopWorkspace'),

  // --- galerie de gabarits et actions low-code (graal-api #54) ------------------------------
  {
    method: 'GET',
    pattern: /^\/templates$/,
    operationId: 'findTemplates',
    handle: () =>
      json(
        Object.entries(TEMPLATE_VERSIONS).map(([name, versions]) => ({
          name,
          latest_version: versions.at(-1),
          description: 'Read a Parquet dataset, keep the rows where a column equals a value, write it back.',
        })),
      ),
  },
  {
    method: 'GET',
    pattern: /^\/templates\/([^/]+)\/versions$/,
    operationId: 'findTemplateVersions',
    handle: (_request, [name]) =>
      TEMPLATE_VERSIONS[name!]
        ? json(TEMPLATE_VERSIONS[name!])
        : error(404, 'TEMPLATE_NOT_FOUND', `Template ${name} (version *) doesn't exist`),
  },
  {
    method: 'GET',
    pattern: /^\/templates\/([^/]+)\/versions\/([^/]+)$/,
    operationId: 'findTemplateMetadata',
    handle: (_request, [name, version]) =>
      TEMPLATE_VERSIONS[name!]?.includes(version!)
        ? json({ name, version, description: 'Filter a Parquet dataset.', parameters: TEMPLATE_PARAMETERS })
        : error(404, 'TEMPLATE_NOT_FOUND', `Template ${name} (version ${version}) doesn't exist`),
  },
  {
    method: 'POST',
    pattern: /^\/renders\/([^/]+)\/versions\/([^/]+)$/,
    operationId: 'GenerateTemplate',
    handle: (request, [name, version]) => {
      if (!TEMPLATE_VERSIONS[name!]?.includes(version!)) {
        return error(404, 'TEMPLATE_NOT_FOUND', `Template ${name} (version ${version}) doesn't exist`);
      }
      const values = (request.body ?? {}) as Record<string, unknown>;
      const missing = TEMPLATE_PARAMETERS.map((p) => p.name).filter((key) => typeof values[key] !== 'string');
      const unknown = Object.keys(values).filter((key) => !TEMPLATE_PARAMETERS.some((p) => p.name === key));
      if (missing.length > 0 || unknown.length > 0) {
        return error(
          400,
          'TEMPLATE_INVALID_VALUES',
          `Invalid values for template ${name}/${version}: missing ${missing.join(', ')}; unknown ${unknown.join(', ')}`,
        );
      }
      return {
        status: 201,
        headers: { 'Content-Type': 'application/json' },
        body: {
          id: name,
          tasks: [
            {
              id: 'lecture',
              type: 'read',
              dependency: [],
              params: {
                connector: { type: 's3', options: { bucket: values['bucket'] } },
                path: values['input_path'],
              },
            },
            {
              id: 'filtre',
              type: 'filter',
              dependency: ['lecture'],
              params: { type: 'equal', left: values['column'], right: values['value'] },
            },
          ],
        },
      };
    },
  },
  {
    method: 'POST',
    pattern: /^\/tasks\/actions$/,
    operationId: 'applyTask',
    handle: (request) => {
      extra.taskActions.push(request.body);
      const action = (request.body ?? {}) as {
        type?: string;
        dag?: { tasks?: Array<{ id?: string; type?: string }> };
      };
      if (action.type !== 'verify' && action.type !== 'code') {
        return error(
          400,
          'WRONG_TYPE_PARAMETER',
          `Parameter type is expected to be code, verify, got value: ${action.type}`,
        );
      }
      const tasks = action.dag?.tasks ?? [];
      if (tasks.length === 0 || tasks.some((task) => task.type === 'inconnu')) {
        return error(
          400,
          'INVALID_DEFINITION',
          "Input tag 'inconnu' found using 'type' does not match any of the expected tags",
        );
      }
      return json([
        Object.fromEntries(tasks.map((task) => [task.id, [{ name: 'c', type: 'str' }]])),
        ['pandas', 'pyspark'],
      ]);
    },
  },

  // --- volet social (graal-api #52) -----------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/activities$/,
    operationId: 'get_activities_from_timeline',
    handle: (request) => {
      const resourceId = request.query.get('resource_id');
      const resourceType = request.query.get('resource_type');
      if (!resourceId || !resourceType)
        return error(400, 'MISSING_PARAMETER', 'Parameter resource_id is mandatory');
      const size = Number(request.query.get('batch_size') ?? 10);
      const all = extra.activities.filter(
        (activity) => resourceType === 'project' && activity.project_id === resourceId,
      );
      const start = Number(request.headers['x-cursor'] ?? 0);
      const slice = all.slice(start, start + size);
      const next = start + size < all.length ? String(start + size) : undefined;
      return {
        status: 200,
        headers: { 'Content-Type': 'application/json', ...(next ? { 'X-Cursor': next } : {}) },
        body: slice.map(({ id, time, data }) => ({ id, time, data, reaction_count: [] })),
      };
    },
  },
  {
    method: 'POST',
    pattern: /^\/activities\/([^/]+)\/comments$/,
    operationId: 'create_comment_for_activity',
    handle: (request, [activityId]) => {
      if (!extra.activities.some((activity) => activity.id === activityId)) {
        return error(404, 'ACTIVITY_NOT_FOUND', `Activity ${activityId} doesn't exist`);
      }
      const text = (request.body as { comment?: unknown } | undefined)?.comment;
      if (typeof text !== 'string' || !text)
        return error(400, 'MISSING_PARAMETER', 'Parameter comment is mandatory');
      const list = extra.comments.get(activityId!) ?? [];
      list.push({
        id: `com_${list.length + 1}`,
        comment: text,
        user: { id: bearerUser(request.headers) ?? 'agent-mcp' },
      });
      extra.comments.set(activityId!, list);
      return json(list);
    },
  },
  {
    method: 'POST',
    pattern:
      /^\/(projects|jobs|workflows|experiments|endpoints|catalogs|databases|tables|users)\/([^/]+)\/followers$/,
    operationId: 'create_project_follower',
    handle: (_request, [segment, resourceId], context) => {
      const type = segment!.replace(/s$/, '');
      if (type === 'project' && !context.projects.some((project) => project['id'] === resourceId)) {
        return error(404, 'PROJECT_NOT_FOUND', `Project ${resourceId} doesn't exist`);
      }
      const key = `${type}:${resourceId}`;
      const created = !extra.follows.has(key);
      extra.follows.add(key);
      return {
        status: created ? 201 : 200,
        headers: { 'Content-Type': 'application/json' },
        body: {
          id: `fol_${type}_${resourceId}`,
          tenant_id: 'energie-demo',
          resource: { type, id: resourceId },
        },
      };
    },
  },

  // --- Métriques de run/job/projet ---------------------------------------------------------
  // ADR 0053 : servies (relevés metrics.k8s.io) ; voir `usageSeries`, et les routes espace et
  // endpoint de `fake-api.ts`.

  // --- ML ------------------------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments$/,
    operationId: 'findExperiments',
    handle: (request, [projectId]) => {
      const name = request.query.get('name');
      const all = EXPERIMENTS.filter(
        (experiment) => experiment.project_id === projectId && (!name || experiment.name.includes(name)),
      );
      return ok('experiment', pageOf(request, all));
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments\/([^/]+)$/,
    operationId: 'findExperimentById',
    handle: (_request, [projectId, experimentId]) => {
      const experiment = EXPERIMENTS.find(
        (item) => item.id === experimentId && item.project_id === projectId,
      );
      return experiment
        ? ok('experiment', experiment)
        : error(404, 'EXPERIMENT_NOT_FOUND', `Expérience ${experimentId} inconnue.`);
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments\/([^/]+)\/metrics$/,
    operationId: 'getExperimentById',
    handle: (_request, [, experimentId]) =>
      EXPERIMENTS.some((item) => item.id === experimentId)
        ? ok('runmetric', [
            { key: 'rmse', value: 412.3, step: 0, timestamp: '2026-09-20T10:00:00Z', run_id: 'exr_xgb' },
            { key: 'rmse', value: 455.1, step: 0, timestamp: '2026-09-21T10:00:00Z', run_id: 'exr_lin' },
          ])
        : error(404, 'EXPERIMENT_NOT_FOUND', `Expérience ${experimentId} inconnue.`),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments\/([^/]+)\/runs$/,
    operationId: 'findRunsForExperiment',
    handle: (request, [, experimentId]) =>
      ok(
        'experimentrun',
        pageOf(
          request,
          EXPERIMENT_RUNS.filter((run) => run.experiment_id === experimentId),
        ),
      ),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments\/([^/]+)\/runs\/([^/]+)$/,
    operationId: 'findExperimentRunById',
    handle: (_request, [, , runId]) => {
      const run = EXPERIMENT_RUNS.find((item) => item.id === runId);
      return run ? ok('experimentrun', run) : error(404, 'RUN_NOT_FOUND', `Run ${runId} inconnu.`);
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments\/([^/]+)\/runs\/([^/]+)\/metrics$/,
    operationId: 'getExperimentRunMetrics',
    handle: () =>
      ok('runmetric', [
        { key: 'rmse', value: 412.3, step: 0, timestamp: '2026-09-20T10:00:00Z' },
        { key: 'mae', value: 301.8, step: 0, timestamp: '2026-09-20T10:00:00Z' },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/experiments\/([^/]+)\/runs\/([^/]+)\/params$/,
    operationId: 'getExperimentRunParams',
    handle: () =>
      ok('runparam', [
        { key: 'max_depth', value: 6 },
        { key: 'n_estimators', value: 400 },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/models$/,
    operationId: 'findModels',
    handle: (request) =>
      ok('model', pageOf(request, [{ id: 'mdl_prev', name: 'prevision-conso', description: 'XGBoost J+1' }])),
  },
  {
    method: 'GET',
    pattern: /^\/models\/([^/]+)\/versions$/,
    operationId: 'findVersionsForModel',
    handle: (request, [modelId]) =>
      modelId === 'mdl_prev'
        ? ok(
            'modelversion',
            pageOf(request, [
              { id: 'v1', name: '1' },
              { id: 'v2', name: '2' },
            ]),
          )
        : error(404, 'MODEL_NOT_FOUND', `Modèle ${modelId} inconnu.`),
  },

  // --- registre de modèles : écritures (ADR 0042 §1) ----------------------------------------------
  {
    method: 'GET',
    pattern: /^\/models\/([^/]+)$/,
    operationId: 'findModelById',
    handle: (_request, [modelId]) =>
      extra.models.has(modelId ?? '')
        ? ok('model', {
            id: modelId,
            name: (modelId ?? '').split('.').slice(1).join('.'),
            project_id: (modelId ?? '').split('.')[0],
          })
        : error(404, 'MODEL_NOT_FOUND', `Modèle ${modelId} inconnu.`),
  },
  {
    method: 'POST',
    pattern: /^\/models$/,
    operationId: 'createModel',
    handle: (request) => {
      const input = (request.body ?? {}) as { name?: string; project_id?: string };
      if (!input.project_id) return error(400, 'MISSING_PARAMETER', 'project_id');
      const id = `${input.project_id}.${input.name ?? ''}`;
      extra.models.set(id, extra.models.get(id) ?? []);
      return ok('model', { id, name: input.name, project_id: input.project_id });
    },
  },
  {
    method: 'POST',
    pattern: /^\/models\/([^/]+)\/versions$/,
    operationId: 'createModelVersion',
    handle: (request, [modelId]) => {
      const versions = extra.models.get(modelId ?? '');
      if (!versions) return error(404, 'MODEL_NOT_FOUND', `Modèle ${modelId} inconnu.`);
      const input = (request.body ?? {}) as { source?: string; run_id?: string };
      if (!input.source?.startsWith('runs:/')) return error(400, 'MODEL_INVALID', 'source');
      const version = {
        id: String(versions.length + 1),
        model_id: modelId,
        project_id: (modelId ?? '').split('.')[0],
        source: input.source,
        run_id: input.run_id,
        stage: 'None',
        status: 'READY',
      };
      versions.push(version);
      return ok('modelversion', version);
    },
  },
  {
    method: 'PATCH',
    pattern: /^\/models\/([^/]+)\/versions\/([^/]+)$/,
    operationId: 'updateModelVersion',
    handle: (request, [modelId, versionId]) => {
      const version = extra.models.get(modelId ?? '')?.find((item) => item['id'] === versionId);
      if (!version) return error(404, 'MODEL_VERSION_NOT_FOUND', `Version ${versionId} inconnue.`);
      for (const op of (request.body ?? []) as Array<{ path: string; value: unknown }>) {
        version[op.path.slice(1)] = op.value;
      }
      return ok('modelversion', version);
    },
  },

  // --- sessions interactives (ADR 0042 §5) ---------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/sessions$/,
    operationId: 'GetSessions',
    handle: () => json(extra.sessions),
  },
  {
    method: 'POST',
    pattern: /^\/sessions$/,
    operationId: 'CreateSession',
    handle: (request) => {
      const name = request.query.get('workspace_name');
      if (!name || !request.query.get('infrastructure_id'))
        return error(400, 'SESSION_INVALID', 'workspace_name is required');
      const session = {
        id: `ses_${Math.random().toString(36).slice(2, 8)}`,
        name,
        workspace_id: `wks_${Math.random().toString(36).slice(2, 8)}`,
        project_id: request.query.get('project_id') ?? undefined,
        kernel: request.query.get('kernel') ?? 'python3',
        status: 'starting',
      };
      extra.sessions.push(session);
      return ok('session', session);
    },
  },
  {
    method: 'GET',
    pattern: /^\/sessions\/([^/]+)$/,
    operationId: 'CreateNotebook',
    handle: (request, [sessionId]) => {
      const session = extra.sessions.find((item) => item.id === sessionId);
      if (!session) return error(404, 'SESSION_NOT_FOUND', `Session ${sessionId} inconnue.`);
      return (request.headers['accept'] ?? '').includes('session+json')
        ? ok('session', session)
        : json(session['status']);
    },
  },
  {
    method: 'POST',
    pattern: /^\/sessions\/([^/]+)$/,
    operationId: 'RunSession',
    handle: (request, [sessionId]) => {
      if (!extra.sessions.some((item) => item.id === sessionId))
        return error(404, 'SESSION_NOT_FOUND', `Session ${sessionId} inconnue.`);
      const code = String((request.body as { code?: string } | undefined)?.code ?? '');
      extra.cells.push({ session_id: sessionId ?? '', code });
      return ok('sessionresult', {
        status: 'ok',
        execution_count: extra.cells.length,
        duration_ms: 4,
        outputs: [{ output_type: 'stream', name: 'stdout', text: `reçu ${code.length} caractères\n` }],
      });
    },
  },
  {
    method: 'DELETE',
    pattern: /^\/sessions\/([^/]+)$/,
    operationId: 'DeleteSession',
    handle: (_request, [sessionId]) => {
      if (!extra.sessions.some((item) => item.id === sessionId))
        return error(404, 'SESSION_NOT_FOUND', `Session ${sessionId} inconnue.`);
      extra.sessions = extra.sessions.filter((item) => item.id !== sessionId);
      return json(`Session ${sessionId} has been deleted.`);
    },
  },

  // --- bibliothèques, secrets, référentiels ----------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/libraries$/,
    operationId: 'findLibraries',
    handle: (request, _params, context) => {
      const wanted = request.query.getAll('id');
      const all = [LIBRARY, ...context.libraries];
      return ok(
        'blobmetadata',
        wanted.length ? all.filter((library) => wanted.includes(String(library['key']))) : all,
      );
    },
  },
  {
    method: 'GET',
    pattern: /^\/secrets$/,
    operationId: 'findSecrets',
    handle: () =>
      ok('secret', [
        {
          id: 'sec_s3',
          name: 's3-conso',
          description: 'Accès au bucket brut',
          data: PLANTED_SECRETS.secretValue,
        },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/runtimes$/,
    operationId: 'findRuntimes',
    handle: () =>
      ok('runtime', [
        {
          id: 'rt_python',
          name: 'Python 3.12',
          technical_name: 'python',
          status: 'ready',
          enabled: true,
          dockerfile: 'FROM python:3.12-slim',
        },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/runtimes\/([^/]+)\/versions$/,
    operationId: 'findVersionsForRuntime',
    handle: () => ok('runtimeversion', [{ id: 'rtv_1', name: '3.12.7', technical_name: '3.12.7-r1' }]),
  },
  {
    method: 'GET',
    pattern: /^\/quotas$/,
    operationId: 'findQuotas',
    handle: () =>
      ok('quota', [
        { key: 'workspaces.max', name: 'Espaces de travail', limit: 3, current: 1, level: 'tenant' },
        { key: 'cpus.max', name: 'CPU', limit: 64, current: 12, level: 'tenant' },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/usages$/,
    operationId: 'findUsages',
    handle: (request) => {
      // Mêmes règles que `UsageHandler.findUsages` : `for=project&project=<id>`, jamais `for=<id>`.
      const scope = costScope(request.query, ['tenant', 'project', 'job', 'jobrun']);
      if ('status' in scope) return scope;
      if (scope.dimension === 'project') {
        return ok(
          'usage',
          scope.id === 'prj_conso'
            ? [
                {
                  product_type: 'INSTANCE',
                  quantity: 12.5,
                  product_reference: 'standard-2',
                  created: '2026-09-20T00:00:00Z',
                },
              ]
            : [],
        );
      }
      return ok('usage', [
        {
          product_type: 'INSTANCE',
          quantity: 12.5,
          product_reference: 'standard-2',
          created: '2026-09-20T00:00:00Z',
        },
        {
          product_type: 'INSTANCE',
          quantity: 3,
          product_reference: 'standard-4',
          created: '2026-09-21T00:00:00Z',
        },
        { product_type: 'EGRESS', quantity: 1.2, product_reference: 'gb', created: '2026-09-21T00:00:00Z' },
      ]);
    },
  },
  {
    method: 'GET',
    pattern: /^\/costs\/projects$/,
    operationId: 'getCostsByProject',
    handle: () => ok('costs', PROJECT_COSTS),
  },
  {
    method: 'GET',
    pattern: /^\/mfa-policy$/,
    operationId: 'getMfaPolicy',
    handle: () => ok('mfa-policy', { policy: 'ADMINS', method: 'OTP', administrators: 2 }),
  },
  // ADR 0095 : le coffre des secrets du locataire. Le faux rend AUSSI un champ `credentials` (que graal-api ne rend
  // jamais) : l'outil doit le laisser tomber — la projection est la garde, pas la bonne foi de l'API.
  {
    method: 'GET',
    pattern: /^\/secret-store$/,
    operationId: 'getSecretStore',
    handle: () =>
      json({
        provider: 'azure-key-vault',
        writes: 'external',
        parameters: {
          auth: 'client-secret',
          vault_url: 'https://graal-energie.vault.azure.net',
          tenant_id: 'tid',
        },
        credentials_set: ['client_secret'],
        credentials: { client_secret: PLANTED_SECRETS.secretStoreCredential },
        values: { database: 1, external: 4 },
        providers: ['azure-key-vault', 'hashicorp-vault', 'aws-secrets-manager'],
        ambient_identity: false,
        updated: '2026-10-27T08:00:00Z',
      }),
  },
  // ADR 0114 (KG2e) : le KDC Kerberos géré, en `application/json`. Le faux rend AUSSI ce que graal-api ne rend pas
  // (l'identifiant de la clé racine, une clé privée, un certificat d'utilisateur) : la projection est la garde.
  {
    method: 'GET',
    pattern: /^\/kerberos\/kdc$/,
    operationId: 'getManagedKdc',
    handle: () =>
      json({
        id: 'kdc_energie',
        realm: 'ENERGIE-DEMO.GRAAL',
        infrastructure_id: 'inf_kerberos',
        state: 'running',
        host: 'graal-kdc.graal-kerberos.svc.cluster.local',
        port: 88,
        sso_users: true,
        created: '2026-11-08T08:00:00Z',
        root_secret_id: PLANTED_SECRETS.kerberosRootSecret,
      }),
  },
  {
    method: 'GET',
    pattern: /^\/kerberos\/kdc\/me\/client-config$/,
    operationId: 'getKerberosClientConfig',
    handle: () =>
      json({
        realm: 'ENERGIE-DEMO.GRAAL',
        kdc: 'graal-kdc.graal-kerberos.svc.cluster.local:88',
        ca_pem: 'ancre-publique-pkinit-du-realm',
        krb5_conf:
          '[libdefaults]\n    default_realm = ENERGIE-DEMO.GRAAL\n[realms]\n    ENERGIE-DEMO.GRAAL = {\n        kdc = graal-kdc.graal-kerberos.svc.cluster.local:88\n        pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@\n    }\n',
        principal: 'camille.martin@ENERGIE-DEMO.GRAAL',
        private_key_pem: PLANTED_SECRETS.kerberosPrivateKey,
        // Sous un nom qui n'est PAS une clé de secret : seul le filet par valeur l'attrape si la projection l'oubliait.
        workstation_key: PLANTED_SECRETS.kerberosPrivateKey,
        certificate_pem: PLANTED_SECRETS.kerberosCertificate,
      }),
  },
  // ADR 0114 (lot K2) : realms du locataire et identités d'un projet. Le vrai graal-api répond 501 tant que la PR
  // backend 2 n'est pas fusionnée (`fake.respond` le rejoue) ; le faux sert la forme du contrat, ET où vit la clé d'une
  // identité (secret, Secret du cluster), que la projection doit retirer.
  {
    method: 'GET',
    pattern: /^\/kerberos\/realms$/,
    operationId: 'findKerberosRealms',
    handle: () =>
      ok('kerberos-realm', [
        {
          id: 'krb_ad',
          name: 'AD.ACME.FR',
          kdcs: ['dc1.ad.acme.fr', 'dc2.ad.acme.fr:88'],
          enctypes: ['aes256-cts-hmac-sha1-96'],
          domain_realm: ['.ad.acme.fr'],
          capaths: { 'ENERGIE-DEMO.GRAAL': '.' },
          ticket_lifetime: 36000,
          description: 'Active Directory du client',
          owner: 'camille',
          created: '2026-11-25T08:00:00Z',
          updated: '2026-11-25T08:00:00Z',
        },
        // `enctypes` absent : le défaut du contrat (AES seul) ; `managed` absent : déclaré.
        { id: 'krb_mit', name: 'MIT.ACME.FR', kdcs: ['kdc.mit.acme.fr'] },
        {
          id: 'kdc_energie',
          name: 'ENERGIE-DEMO.GRAAL',
          kdcs: ['graal-kdc.graal-kerberos.svc.cluster.local:88'],
          enctypes: ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'],
          managed: true,
        },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/kerberos-identities$/,
    operationId: 'findKerberosIdentities',
    handle: (_request, [projectId], context) => {
      if (!context.projects.some((project) => project['id'] === projectId))
        return error(404, 'PROJECT_NOT_FOUND', `Project ${projectId} doesn't exist`);
      const day = 24 * 60 * 60 * 1000;
      const at = (offset: number) => new Date(Date.now() + offset).toISOString();
      return ok('kerberos-identity', [
        {
          id: 'kid_svc',
          project_id: projectId,
          name: 'svc-graal',
          principal: 'svc-graal@AD.ACME.FR',
          realm_id: 'krb_ad',
          source: 'keytab',
          secret_id: PLANTED_SECRETS.kerberosIdentitySecretId,
          kvno: 3,
          enctypes_observed: ['aes256-cts-hmac-sha1-96'],
          expires_at: at(200 * day),
          owner: 'camille',
        },
        {
          id: 'kid_pwd',
          project_id: projectId,
          name: 'svc-password',
          principal: 'svc-etl@AD.ACME.FR',
          realm_id: 'krb_ad',
          source: 'password',
          secret_id: PLANTED_SECRETS.kerberosIdentitySecretId,
          expires_at: at(5 * day),
        },
        {
          id: 'kid_cluster',
          project_id: projectId,
          name: 'hdfs-client',
          principal: 'hdfs/edge.acme.fr@MIT.ACME.FR',
          realm_id: 'krb_mit',
          source: 'cluster-secret',
          infrastructure_id: 'inf_client',
          secret_name: PLANTED_SECRETS.kerberosClusterSecretName,
          secret_key: PLANTED_SECRETS.kerberosClusterSecretKey,
          content: 'keytab',
          kvno: 1,
          expires_at: at(-day),
        },
        {
          id: 'kid_managed',
          project_id: projectId,
          name: 'run',
          principal: `run/${projectId}@ENERGIE-DEMO.GRAAL`,
          source: 'managed',
        },
      ]);
    },
  },
  {
    method: 'POST',
    pattern: /^\/secret-store\/check$/,
    operationId: 'checkSecretStore',
    handle: () => json({ ok: true, provider: 'azure-key-vault', duration_ms: 84 }),
  },
  {
    method: 'GET',
    pattern: /^\/identity-providers$/,
    operationId: 'findIdentityProviders',
    handle: () => ok('identity-provider', IDENTITY_PROVIDERS),
  },
  {
    method: 'GET',
    pattern: /^\/audit\/actions$/,
    operationId: 'findAuditActions',
    handle: (request) => {
      // Le plus récent d'abord ; pagination par curseur (en-tête X-Cursor, absent en dernière page).
      const all = auditLines(request.query);
      if (!Array.isArray(all)) return all;
      const start = Number(request.query.get('cursor') ?? '0');
      const limit = Number(request.query.get('limit') ?? '50');
      const pageLines = all.slice(start, start + limit);
      const next = start + limit < all.length ? String(start + limit) : undefined;
      return {
        status: 200,
        headers: { ...MEDIA('auditaction'), ...(next ? { 'X-Cursor': next } : {}) },
        body: pageLines,
      };
    },
  },
  {
    method: 'GET',
    pattern: /^\/audit\/actions\/export$/,
    operationId: 'exportAuditActions',
    handle: (request) => {
      // F8.10 : tout ce qui passe les filtres, sans curseur ni limite, en pièce jointe.
      const all = auditLines(request.query);
      if (!Array.isArray(all)) return all;
      const format = request.query.get('format');
      if (format !== null && format !== 'csv' && format !== 'json') {
        return error(
          400,
          'WRONG_TYPE_PARAMETER',
          `Parameter format is expected to be one of csv, json, got value: ${format}`,
        );
      }
      const csv = format === 'csv' || (format === null && /text\/csv/.test(request.headers['accept'] ?? ''));
      const file = `audit-energie-demo-2026-10-10.${csv ? 'csv' : 'json'}`;
      return {
        status: 200,
        headers: {
          'Content-Type': csv ? 'text/csv;charset=UTF-8' : 'application/json',
          'Content-Disposition': `attachment; filename="${file}"`,
          'Cache-Control': 'no-store',
        },
        // Le CSV part en octets : le faux sérialiserait une chaîne en JSON.
        body: csv
          ? new TextEncoder().encode(
              [
                'id,created,action,result',
                ...all.map((l) => `${l.id},${l.created},${l.action},${l.result}`),
              ].join('\n'),
            )
          : all,
      };
    },
  },
  {
    method: 'GET',
    pattern: /^\/auditlogs$/,
    operationId: 'getAuditLogs',
    handle: () =>
      ok('auditlog', [
        {
          type: 'LOGIN',
          ip: '10.0.0.8',
          created: '2026-09-23T08:00:00Z',
          user: {
            id: 'usr_camille',
            username: 'camille',
            email: 'camille@example.test',
            password: PLANTED_SECRETS.auditPassword,
          },
        },
        {
          type: 'LOGIN',
          ip: '10.0.0.9',
          created: '2026-09-24T08:00:00Z',
          user: { id: 'usr_camille', username: 'camille', password: PLANTED_SECRETS.auditPassword },
        },
      ]),
  },
  {
    method: 'GET',
    pattern: /^\/notifications$/,
    operationId: 'findNotifications',
    handle: (request, _params, context) => {
      // Un jeton machine y est refusé : 400 UNAUTHORIZED mesuré le 2026-09-25, 403 depuis la
      // dette 13 du backend (2026-10-02 : authentifié, sans le droit).
      const user = bearerUser(request.headers);
      if (!user) return error(403, 'UNAUTHORIZED', 'Not authorized, user required');
      return ok(
        'notification',
        context.notifications.filter((notification) => notification['to'] === user),
      );
    },
  },
  // --- facturation (lot L01) ------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/invoices$/,
    operationId: 'findInvoices',
    handle: (request) => {
      const status = request.query.get('status');
      return ok(
        'invoice',
        pageOf(
          request,
          INVOICES.filter((invoice) => !status || invoice.status === status),
        ),
      );
    },
  },
  {
    // `GET /invoices/{id}` et `GET /invoices/{id}?download` : le routeur choisit sur `download`.
    method: 'GET',
    pattern: /^\/invoices\/([^/]+)$/,
    operationId: 'findInvoiceById',
    handle: (request, [invoiceId]) => {
      const invoice = INVOICES.find((candidate) => candidate.id === invoiceId);
      if (!invoice) return error(404, 'INVOICE_NOT_FOUND', `Invoice ${invoiceId} not found`);
      if (request.query.has('download'))
        return {
          status: 200,
          headers: { 'Content-Type': 'application/octet-stream' },
          body: new TextEncoder().encode(INVOICE_PDF),
        };
      return ok('invoice', invoice);
    },
  },
  {
    method: 'GET',
    pattern: /^\/transactions$/,
    operationId: 'findTransactions',
    handle: (request) => {
      const status = request.query.get('status');
      return ok(
        'transaction',
        pageOf(
          request,
          TRANSACTIONS.filter((transaction) => !status || transaction.status === status),
        ),
      );
    },
  },
  {
    method: 'GET',
    pattern: /^\/transactions\/([^/]+)$/,
    operationId: 'findTransactionById',
    handle: (_request, [transactionId]) => {
      const transaction = TRANSACTIONS.find((candidate) => candidate.id === transactionId);
      return transaction
        ? ok('transaction', transaction)
        : error(404, 'TRANSACTION_NOT_FOUND', `Transaction ${transactionId} not found`);
    },
  },
  {
    method: 'GET',
    pattern: /^\/paymentmethods$/,
    operationId: 'findPaymentMethods',
    handle: () => ok('paymentmethod', PAYMENT_METHODS),
  },
  {
    method: 'GET',
    pattern: /^\/stripe\/public-key$/,
    operationId: 'stripePublicKey',
    handle: () =>
      json({
        provider: 'manual',
        bank_transfer: {
          beneficiary: 'Opérateur graal (démo)',
          iban: 'FR7630006000011234567890189',
          bic: 'GRALFRPPXXX',
        },
        sepa_creditor_identifier: 'FR12ZZZ123456',
        sepa_creditor_name: 'Opérateur graal (démo)',
      }),
  },
];

/** Facturation du faux (lot L01) : formes du contrat, IBAN d'un moyen SEPA PLANTÉ en clair. */
const INVOICES = [
  {
    id: 'GS41',
    tenant_id: 'energie-demo',
    status: 'UNPAID',
    start_period: '2026-08-01T00:00:00.000Z',
    end_period: '2026-08-31T23:59:59.999Z',
    sub_total: { amount: '1204.50', currency: 'EUR' },
    taxes_total: { amount: '240.90', currency: 'EUR' },
    total: { amount: '1445.40', currency: 'EUR' },
    created: '2026-09-01T02:00:00.000Z',
    metadata: { lines: 3 },
  },
  {
    id: 'GS40',
    tenant_id: 'energie-demo',
    status: 'PAID',
    start_period: '2026-07-01T00:00:00.000Z',
    end_period: '2026-07-31T23:59:59.999Z',
    sub_total: { amount: '538.25', currency: 'EUR' },
    taxes_total: { amount: '107.65', currency: 'EUR' },
    total: { amount: '645.90', currency: 'EUR' },
    created: '2026-08-01T02:00:00.000Z',
  },
  // Une facture émise ne se supprime pas : elle s'annule par un AVOIR de la même séquence (ADR 0038).
  {
    id: 'GS39',
    tenant_id: 'energie-demo',
    kind: 'invoice',
    status: 'CANCELLED',
    credit_note_id: 'GS42',
    start_period: '2026-06-01T00:00:00.000Z',
    end_period: '2026-06-30T23:59:59.999Z',
    sub_total: { amount: '412.60', currency: 'EUR' },
    taxes_total: { amount: '82.52', currency: 'EUR' },
    total: { amount: '495.12', currency: 'EUR' },
    created: '2026-07-01T02:00:00.000Z',
  },
  {
    id: 'GS42',
    tenant_id: 'energie-demo',
    kind: 'credit_note',
    status: 'ISSUED',
    credited_invoice_id: 'GS39',
    start_period: '2026-06-01T00:00:00.000Z',
    end_period: '2026-06-30T23:59:59.999Z',
    sub_total: { amount: '-412.60', currency: 'EUR' },
    taxes_total: { amount: '-82.52', currency: 'EUR' },
    total: { amount: '-495.12', currency: 'EUR' },
    created: '2026-09-15T10:00:00.000Z',
  },
];

const TRANSACTIONS = [
  {
    id: 'txn_gs41',
    tenant_id: 'energie-demo',
    type: 'payment',
    status: 'pending',
    provider: 'manual',
    invoice_id: 'GS41',
    payment_method_id: 'pm_virement',
    payment_reference: 'GS41',
    remote_transaction_id: 'remote-ne-doit-pas-sortir',
    initiator: 'usr_camille',
    total: { amount: '1445.40', currency: 'EUR' },
    created: '2026-09-02T09:00:00.000Z',
    updated: '2026-09-02T09:00:00.000Z',
  },
  {
    id: 'txn_gs40',
    tenant_id: 'energie-demo',
    type: 'payment',
    status: 'succeeded',
    provider: 'manual',
    invoice_id: 'GS40',
    payment_method_id: 'pm_sepa',
    payment_reference: 'GS40',
    initiator: 'usr_camille',
    total: { amount: '645.90', currency: 'EUR' },
    created: '2026-08-02T09:00:00.000Z',
    updated: '2026-08-05T09:00:00.000Z',
  },
];

/** IBAN EN CLAIR planté (le vrai serveur le masque) : `list_payment_methods` doit le masquer quand même. */
export const PLANTED_IBAN = 'FR7630006000011234567890189';

const PAYMENT_METHODS = [
  {
    id: 'pm_sepa',
    provider: 'manual',
    status: 'succeeded',
    favorite: true,
    remote_payment_method_id: 'GRAAL-K7MW3QX9PZ4TB2HD',
    details: {
      type: 'sepa',
      iban: PLANTED_IBAN,
      holder_name: 'Énergie Démo SAS',
      mandate_reference: 'GRAAL-K7MW3QX9PZ4TB2HD',
      mandate_signed_at: '2026-05-27T12:32:00.000Z',
    },
    created: '2026-05-27T12:32:00.000Z',
  },
  {
    id: 'pm_virement',
    provider: 'platform',
    status: 'succeeded',
    favorite: false,
    details: { type: 'in_person' },
  },
];

const INVOICE_PDF = '%PDF-1.4\n1 0 obj<</Type/Catalog>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n';

const WAREHOUSE = {
  id: 'dwh_trino',
  name: 'trino-conso',
  type: 'trino',
  version: '470',
  status: 'running',
  public_url: 'https://trino.energie-demo.test',
  username: 'admin',
  password: PLANTED_SECRETS.warehousePassword,
  options: { type: 'trino', password: PLANTED_SECRETS.optionsPassword },
  infrastructure_id: 'inf_k3d',
};

const EXPERIMENTS = [
  { id: 'exp_prev', name: 'prevision-conso', project_id: 'prj_conso', owner: 'usr_camille' },
];
const EXPERIMENT_RUNS = [
  {
    id: 'exr_xgb',
    name: 'xgboost',
    status: 'FINISHED',
    experiment_id: 'exp_prev',
    project_id: 'prj_conso',
    artifact_uri: 's3://mlflow/exr_xgb',
  },
  {
    id: 'exr_lin',
    name: 'lineaire',
    status: 'FINISHED',
    experiment_id: 'exp_prev',
    project_id: 'prj_conso',
    artifact_uri: 's3://mlflow/exr_lin',
  },
];
const LIBRARY: Record<string, unknown> = {
  key: 'lib_seed',
  filename: 'ingest.py',
  size: '2048',
  content_type: 'text/x-python',
  last_modified: '2026-09-20T00:00:00Z',
};

function pageOf<T>(request: FakeRequest, all: T[]) {
  return page(all, Number(request.query.get('page') ?? 0), Number(request.query.get('size') ?? 20));
}

function latestRuns(
  request: FakeRequest,
  context: ExtraContext,
  projectId: string | undefined,
): FakeResponse {
  const number = request.query.get('number');
  if (!number) return error(400, 'MISSING_PARAMETER', 'Parameter number is mandatory');
  const status = request.query.get('status');
  const runs = context.runs
    .map((run) => context.advance(run))
    .filter((run) => (!projectId || run.project_id === projectId) && (!status || run.status === status))
    .sort((a, b) => b.created.localeCompare(a.created))
    .slice(0, Number(number))
    .map((run) => ({ run, job: context.jobs.find((job) => job.id === run.job_id) ?? null }));
  return ok('jobrun-with-job', runs);
}

/** `POST /code?verify|download&source=etl&destination=<langage>` — le DAG arrive en pièce multipart. */
function codeRoute(request: FakeRequest): FakeResponse {
  const action = request.query.has('verify')
    ? 'verify'
    : request.query.has('download')
      ? 'download'
      : undefined;
  if (!action) return error(404, 'not_found', 'POST /code sans verify ni download.');
  const source = request.query.get('source');
  const destination = request.query.get('destination');
  if (!source || !destination) return error(400, 'MISSING_PARAMETER', 'Parameter source is mandatory');
  if (source !== 'etl')
    return error(
      400,
      'LANGUAGE_CONFIGURATION_ERROR',
      `Source ${source} or destination ${destination} not supported`,
    );
  const part = multipartParts(request.body)[0];
  let dag: { tasks?: Array<{ type?: string }> } | undefined;
  try {
    dag = part?.bytes ? (JSON.parse(new TextDecoder().decode(part.bytes)) as typeof dag) : undefined;
  } catch {
    dag = undefined;
  }
  extra.lastCodeRequest = { action, destination, dag };
  // Le moteur low-code refuse (422 pydantic → 400 INVALID_DEFINITION côté graal-api).
  const invalid = !dag?.tasks?.length
    ? 'DAG sans tâche'
    : dag.tasks.find((task) => task.type === 'inconnu')
      ? "Input tag 'inconnu' found using 'type' does not match any of the expected tags"
      : undefined;
  if (invalid) return error(400, 'INVALID_DEFINITION', invalid);
  if (action === 'verify') return empty(200);
  const ext = destination === 'java' ? 'java' : 'py';
  return {
    status: 200,
    headers: {
      'Content-Type': 'application/zip',
      'Content-Disposition': 'attachment; filename=etl_code_archive.zip',
    },
    body: writeZip([
      {
        name: `main.${ext}`,
        content: `# ${destination} généré par le moteur low-code\nimport pandas as pd\n`,
      },
      { name: ext === 'java' ? 'pom.xml' : 'requirements.txt', content: 'pandas==2.2.3\n' },
    ]),
  };
}

/** Rend la réponse d'une route ajoutée, ou `undefined` pour laisser `fake-api.ts` répondre. */
export function handleExtra(request: FakeRequest, context: ExtraContext): FakeResponse | undefined {
  // La gouvernance du catalogue (`fake-catalog.ts`) d'abord ; les routes du lot L07 (`fake-data.ts`)
  // suivent celles de l'ADR 0022, puis celles des devices (`fake-devices.ts`).
  for (const route of [
    ...CATALOG_ROUTES,
    ...WORKFLOW_ROUTES,
    ...ROUTES,
    ...DATA_ROUTES,
    ...DEVICE_ROUTES,
    // ADR 0120 : magasins gérés (`fake-datastores.ts`).
    ...DATASTORE_ROUTES,
  ]) {
    if (route.method !== request.method) continue;
    const match = route.pattern.exec(request.path);
    if (!match) continue;
    // `POST /code` sert deux opérations du contrat : la coupure vaut pour chacune.
    const operationId =
      route.operationId === 'verifyCode' && request.query.has('download')
        ? 'downloadCode'
        : route.operationId;
    // `GET /invoices/{id}?download` : une autre opération du contrat, sur le même chemin.
    if (operationId === 'findInvoiceById' && request.query.has('download')) {
      const imposed = context.fault('downloadInvoiceById');
      if (imposed) return imposed;
    }
    // `GET /buckets/{id}/data` sans `download` est le listing, servi par `fake-api.ts`.
    if (operationId === 'downloadFile' && !request.query.has('download')) return undefined;
    const imposed = context.fault(operationId);
    if (imposed) return imposed;
    return route.handle(
      request,
      match.slice(1).map((segment) => decodeURIComponent(segment)),
      context,
    );
  }
  return undefined;
}
