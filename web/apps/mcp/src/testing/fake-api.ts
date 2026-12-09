// SPDX-License-Identifier: Apache-2.0
/**
 * Faux `graal-api` + faux Keycloak, pour éprouver le serveur MCP.
 *
 * Pourquoi il existe : `graal-api` n'a **jamais démarré** et ne démarrera pas avant le S2/S3
 * (contrainte de la relance). Les outils ne peuvent donc pas être validés contre un vrai serveur.
 * Ce faux tient lieu de banc d'essai, et il est écrit sur deux appuis :
 * - les **formes du contrat** (`backend/protocol/src/main/resources/merged.yaml`), pas des formes
 *   inventées — y compris les media types propriétaires ;
 * - les **mocks MSW de la console** (`web/apps/console/src/mocks/db.ts`), dont il reprend les
 *   identifiants (`energie-demo`, `prj_conso`, `job_8f2c`…) et la mécanique « à états » : un run
 *   créé progresse `queued → running → succeeded` selon le temps écoulé, sans minuterie.
 *
 * Il est **volontairement programmable** sur les points que les mocks de la console ne
 * modélisent pas, dont l'acte 7 et la suite live dépendent :
 * - `disable(operationId)` → l'opération répond `501 feature_disabled` (périmètre v1) ;
 * - `respond(operationId, réponse)` → l'opération rend exactement cette réponse (un `400`
 *   UNAUTHORIZED, des coûts à 0 €…) : c'est ainsi que `test/live-strict.test.ts` rejoue les faux
 *   verts relevés par la revue du 2026-09-27 ;
 * - `revoke()` → l'API répond `403` (acte 7b : « et si je retire son rôle… ») ;
 * - `breakKeycloak()` → le point de jeton refuse (jeton absent / identifiants faux) ;
 * - `setRunTimings()` et `simulateScheduler()` → un run qui aboutit vite, une planification cron
 *   qui se déclenche : de quoi éprouver la suite live sans attendre une minute d'horloge.
 *
 * ⚠️ Un faux n'est pas une preuve : il dit que le serveur MCP parle correctement au contrat,
 * il ne dit rien de ce que fera le vrai backend.
 */

import { fakeAi, governAi, handleAi } from './fake-ai.ts';
import { DEVICES } from './fake-devices.ts';
import { CATALOG_PLANTED } from './fake-catalog.ts';
import { handleExtra, resetExtra, usageSeries, type ExtraContext } from './fake-extra.ts';
import { handleOrchestration, resetOrchestration } from './fake-orchestration.ts';

export type FakeRequest = {
  method: string;
  path: string;
  query: URLSearchParams;
  headers: Record<string, string>;
  body: unknown;
};

/** `body` en `Uint8Array` : une réponse binaire (téléchargement de fichier, archive de code). */
export type FakeResponse = { status: number; headers: Record<string, string>; body: unknown };

const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });

const NOW = new Date('2026-09-24T14:32:00+02:00');
export const FAKE_TENANT = 'energie-demo';
export const FAKE_REALM = 'energie-demo';
export const FAKE_PROJECT = 'prj_conso';
export const FAKE_CLIENT_ID = 'agent-mcp';
export const FAKE_CLIENT_SECRET = 'secret-de-test-non-reel';

type Job = {
  id: string;
  name: string;
  project_id: string;
  owner?: string;
  identity_id?: string;
  created?: string;
  updated?: string;
  options?: Record<string, unknown>;
  schedule?: Record<string, unknown>;
  libraries?: unknown[];
  secrets?: string[];
  labels?: Record<string, string>;
  /** Les alertes (`Notifications`) : le faux pose `id` et secret des webhooks nouveaux, comme le backend. */
  notifications?: Record<string, Array<Record<string, unknown>>>;
};

type Run = {
  id: string;
  job_id: string;
  project_id: string;
  infrastructure_id?: string;
  /** Device edge du run (ADR 0085), à la place de l'infrastructure. */
  device_id?: string;
  name?: string;
  status: string;
  initiator?: string;
  created: string;
  updated: string;
  parameters?: string[];
  /** Type d'instance choisi au lancement (F4.2) : rendu tel quel, comme le vrai `JobRun.instance_type`. */
  instance_type?: string;
  /** Référence externe libre posée au lancement (bornée à 256, rendue telle quelle). */
  external_ref?: string;
  /** Propriétés libres ; `failure` (#1048) : la raison nommée d'un échec, posée par graal-api seul. */
  metadata?: Record<string, unknown>;
};

type State = {
  projects: Array<Record<string, unknown>>;
  jobs: Job[];
  runs: Run[];
  libraries: Array<Record<string, unknown>>;
  notifications: Array<Record<string, unknown>>;
  /** Référentiel des types d'instance (seed Liquibase sur le vrai backend) et identités du tenant. */
  instanceTypes: Array<{
    id: string;
    cpus: number;
    memory: string;
    price_per_minute?: number;
    price_currency?: string;
  }>;
  identities: Array<Record<string, unknown>>;
  /** Infrastructures exposées au tenant (le chantier 12 en a livré une globale). */
  infrastructures: Array<Record<string, unknown>>;
  /** Arborescence et contenus des buckets (`upload_bucket_file`, `delete_bucket_file`, `read_bucket_file`). */
  files: Record<string, Array<Record<string, unknown>>>;
  contents: Map<string, Uint8Array>;
  nextRun: number;
  /** Réponse imposée par opération (`disable`, `respond`) : elle court-circuite le comportement normal. */
  faults: Map<string, FakeResponse>;
  /** Durées de la progression d'un run neuf : en file, puis en exécution, puis réussi. */
  queuedMs: number;
  runningMs: number;
  /** Simule l'ordonnanceur : une planification cron posée se déclenche à la lecture suivante des runs. */
  schedulerSimulated: boolean;
  /** Jobs dont la planification cron n'a pas encore été déclenchée par le faux ordonnanceur. */
  pendingSchedules: Set<string>;
  /** `Idempotency-Key` déjà servies : clé + job → run (le vrai backend garde 24 h). */
  idempotentRuns: Map<string, string>;
  /** Les `traceparent` reçus (un par requête qui en porte un), pour prouver la propagation. */
  traceparents: string[];
  revoked: boolean;
  /** Les jetons déjà émis ne valent plus : l'API répond 401 (jeton expiré, client révoqué). */
  tokensExpired: boolean;
  keycloakBroken: boolean;
  /** Revendication `user` posée sur les jetons émis : l'Application agit pour ce propriétaire. */
  applicationUser: string | undefined;
};

/** `#1284` littéral déclencherait la règle « couleur en dur » du dépôt (4 chiffres hexadécimaux). */
const runName = (number: number) => `#${number}`;

/** Mêmes seuils que les mocks de la console : 3 s en file, 12 s d'exécution, puis réussi. */
const QUEUED_MS = 3_000;
const RUNNING_MS = 12_000;

function seed(): State {
  const iso = (offsetDays: number) => new Date(NOW.getTime() - offsetDays * 86_400_000).toISOString();
  return {
    projects: [
      {
        id: FAKE_PROJECT,
        name: 'conso-energie',
        description: 'Consommation électrique régionale — éco2mix, températures, prévisions.',
        // `owner` est l'identifiant INTERNE d'un utilisateur : c'est lui que les notifications visent.
        owner: 'usr_camille',
        created: iso(200),
        updated: iso(1),
      },
      { id: 'prj_meteo', name: 'meteo-ref', description: 'Référentiel météo.', owner: 'usr_camille' },
    ],
    jobs: [
      {
        id: 'job_8f2c',
        name: 'conso-regionale-daily',
        project_id: FAKE_PROJECT,
        owner: 'Claude Code',
        created: iso(90),
        updated: iso(1),
        options: { type: 'spark', instance_type: 'standard-4' },
        // Planification complète, infrastructure comprise : c'est la forme que `schedule_job` pose
        // désormais, et celle qui permet de vérifier le cas « rien à changer ».
        schedule: { type: 'cron', cron_expression: '0 6 * * *', infrastructure_id: 'inf_k3d' },
        labels: { 'graal.systems/type': 'spark' },
      },
      {
        id: 'job_1a7e',
        name: 'eco2mix-ingest',
        project_id: FAKE_PROJECT,
        owner: 'Camille Martin',
        created: iso(120),
        updated: iso(1),
        options: { type: 'python', instance_type: 'standard-2', module: 'ingest.py' },
        labels: { 'graal.systems/type': 'python' },
      },
    ],
    runs: [
      {
        id: 'run_8f2c_1284',
        job_id: 'job_8f2c',
        project_id: FAKE_PROJECT,
        name: runName(1284),
        status: 'running',
        initiator: 'Claude Code',
        created: new Date(NOW.getTime() - 252_000).toISOString(),
        updated: new Date(NOW.getTime() - 1_000).toISOString(),
      },
      {
        id: 'run_1a7e_3310',
        job_id: 'job_1a7e',
        project_id: FAKE_PROJECT,
        name: runName(3310),
        status: 'succeeded',
        initiator: 'Camille Martin',
        created: new Date(NOW.getTime() - 540_000).toISOString(),
        updated: new Date(NOW.getTime() - 440_000).toISOString(),
      },
    ],
    libraries: [],
    notifications: [],
    // Volontairement dans le désordre : `create_job` doit choisir le plus petit, pas le premier.
    instanceTypes: [
      // Sans prix dans la grille : graal-api omet price_per_minute (NON_EMPTY).
      { id: 'standard-4', cpus: 4, memory: '16G' },
      // 100 EUR/mois ÷ 43 200 min, le prix à la minute du garde-fou de dépense (tranibor-agents#104).
      { id: 'standard-2', cpus: 2, memory: '8G', price_per_minute: 0.0023148148, price_currency: 'EUR' },
    ],
    identities: [{ id: 'idn_conso', name: 'conso-energie', type: 'internal' }],
    infrastructures: [
      {
        id: 'inf_k3d',
        name: 'k3d (smoke)',
        type: 'kubernetes',
        mode: 'kubeconfig',
        location: 'Paris',
        allowed_instance_types: ['standard-2', 'standard-4'],
        // Le contrat range le kubeconfig dans `target` : aucun outil ne doit le rendre.
        target: { type: 'kubernetes', kubeconfig: 'apiVersion: v1\nkind: Config # faux, de test' },
      },
    ],
    files: seedFiles(),
    contents: new Map<string, Uint8Array>([
      ['/README.md', new TextEncoder().encode('# conso-energie\n\nDonnées éco2mix brutes, par région.\n')],
      [
        '/raw/eco2mix-2026-09.csv',
        new TextEncoder().encode(
          'code_insee_region;date;consommation_mw;eolien\n11;2026-09-01;8123;ND\n24;2026-09-01;2210;412\n',
        ),
      ],
    ]),
    nextRun: 1285,
    faults: new Map<string, FakeResponse>(),
    queuedMs: QUEUED_MS,
    runningMs: RUNNING_MS,
    schedulerSimulated: false,
    pendingSchedules: new Set<string>(),
    idempotentRuns: new Map<string, string>(),
    traceparents: [],
    revoked: false,
    tokensExpired: false,
    keycloakBroken: false,
    applicationUser: undefined,
  };
}

let state = seed();

export const fake = {
  reset: () => {
    state = seed();
    resetExtra();
    resetOrchestration();
    fakeAi.reset();
  },
  /** Coupe une opération : elle répondra 501 `feature_disabled`, comme le fait le périmètre v1. */
  disable: (operationId: string) => state.faults.set(operationId, featureDisabled(operationId)),
  /** Rend à l'opération son comportement normal (annule `disable` comme `respond`). */
  enable: (operationId: string) => state.faults.delete(operationId),
  /** Impose la réponse d'une opération — un refus, ou un succès vide de sens métier. */
  respond: (operationId: string, response: FakeResponse) => state.faults.set(operationId, response),
  /** Accélère la vie d'un run neuf (défaut : 3 s en file, 12 s d'exécution). */
  setRunTimings: (queuedMs: number, runningMs: number) => {
    state.queuedMs = queuedMs;
    state.runningMs = runningMs;
  },
  /** Fait déclencher les planifications cron par un faux ordonnanceur (désactivé par défaut). */
  simulateScheduler: (enabled = true) => {
    state.schedulerSimulated = enabled;
  },
  /** Acte 7b : le rôle de l'agent est retiré, l'API répond 403. */
  revoke: () => {
    state.revoked = true;
  },
  restore: () => {
    state.revoked = false;
  },
  /** Les jetons en cache expirent : l'API répond 401, le serveur MCP doit en redemander un. */
  expireTokens: (expired = true) => {
    state.tokensExpired = expired;
  },
  breakKeycloak: (broken = true) => {
    state.keycloakBroken = broken;
  },
  /** Fait émettre des jetons d'Application « pour le compte de » cet utilisateur (revendication `user`). */
  actAsUser: (userId: string | undefined) => {
    state.applicationUser = userId;
  },
  notifications: () => state.notifications,
  /** Un tenant sans identité : `create_job` doit le dire, pas inventer un identifiant. */
  clearIdentities: () => {
    state.identities = [];
  },
  /** Une plateforme sans infrastructure : `run_job` doit le dire, pas lancer dans le vide. */
  clearInfrastructures: () => {
    state.infrastructures = [];
  },
  libraries: () => state.libraries,
  jobs: () => state.jobs,
  runs: () => state.runs,
  traceparents: () => state.traceparents,
};

// --- jetons ----------------------------------------------------------------

function base64url(value: object): string {
  return Buffer.from(JSON.stringify(value)).toString('base64url');
}

/**
 * Jeton non signé : le serveur MCP ne lit que `iss` (realm), `azp` et `user` (propriétaire).
 * `user` reproduit la revendication qu'une Application graal créée par `POST /applications` porte
 * (mesuré le 2026-09-25 : `user` = identifiant interne de son propriétaire).
 */
export function fakeToken(issuer: string, realm: string, clientId: string, user?: string): string {
  const header = base64url({ alg: 'none', typ: 'JWT' });
  const payload = base64url({
    iss: `${issuer}/realms/${realm}`,
    azp: clientId,
    exp: Math.floor(Date.now() / 1000) + 300,
    realm_access: { roles: ['agent'] },
    ...(user ? { user } : {}),
  });
  return `${header}.${payload}.signature-de-test`;
}

/**
 * Règle du résolveur de `graal-api` (`TenantBasedReactiveAuthenticationManagerResolver`) :
 * `azp == graal-ui` ⇒ jeton d'UTILISATEUR (le backend connaît le propriétaire) ; sinon jeton
 * MACHINE, qui doit nommer `owner` sur ce qu'il crée — y compris une Application qui porte
 * encore la revendication `user` (R2.1, revue du 2026-09-28 : elle n'hérite plus de son créateur).
 */
export function bearerUser(headers: Record<string, string>): string | undefined {
  const token = /^Bearer (.+)$/.exec(headers['authorization'] ?? '')?.[1];
  const payload = token?.split('.')[1];
  if (!payload) return undefined;
  try {
    const claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as {
      azp?: string;
    };
    if (claims.azp === 'graal-ui') return 'usr_ui';
  } catch {
    /* jeton illisible : traité comme machine */
  }
  return undefined;
}

export function handleToken(issuer: string, realm: string, body: URLSearchParams): FakeResponse {
  if (state.keycloakBroken) {
    return {
      status: 503,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'temporarily_unavailable' },
    };
  }
  if (realm !== FAKE_REALM) {
    return {
      status: 404,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'Realm does not exist' },
    };
  }
  if (body.get('grant_type') !== 'client_credentials') {
    return {
      status: 400,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'unsupported_grant_type' },
    };
  }
  if (body.get('client_id') !== FAKE_CLIENT_ID || body.get('client_secret') !== FAKE_CLIENT_SECRET) {
    return {
      status: 401,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'invalid_client', error_description: 'Invalid client or Invalid client credentials' },
    };
  }
  return {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
    body: {
      access_token: fakeToken(issuer, realm, FAKE_CLIENT_ID, state.applicationUser),
      expires_in: 300,
      token_type: 'Bearer',
    },
  };
}

// --- API -------------------------------------------------------------------

export const error = (status: number, code: string, message: string, hint?: string): FakeResponse => ({
  status,
  headers: MEDIA('error'),
  body: { code, message, ...(hint ? { hint } : {}) },
});

export const featureDisabled = (operationId: string) =>
  error(
    501,
    'feature_disabled',
    `L'opération ${operationId} est désactivée sur cette installation (périmètre v1).`,
    'Le contrat reste stable : 501, jamais 404.',
  );

/**
 * La portée d'un `GET /costs` ou `GET /usages`, lue comme le backend (`CostHandler`,
 * `UsageHandler`) : `for` absent = `tenant` ; une dimension inconnue (un identifiant de projet passé
 * tel quel, par exemple) → 400 `WRONG_TYPE_PARAMETER` ; une dimension sans son identifiant → 400
 * `MISSING_PARAMETER`.
 */
export function costScope(
  query: URLSearchParams,
  dimensions: readonly string[],
): { dimension: string; id: string | undefined } | FakeResponse {
  const dimension = query.get('for') ?? 'tenant';
  if (!dimensions.includes(dimension)) {
    return error(
      400,
      'WRONG_TYPE_PARAMETER',
      `Parameter for is expected to be one of ${dimensions.join(', ')}, got value: ${dimension}`,
    );
  }
  if (dimension === 'tenant') return { dimension, id: undefined };
  // `jobrun` exige `job` ET `jobrun`, `workflowrun` exige `workflow` ET `workflowrun`.
  const required = { jobrun: ['job', 'jobrun'], workflowrun: ['workflow', 'workflowrun'] }[dimension] ?? [
    dimension,
  ];
  const missing = required.find((name) => !query.get(name));
  if (missing) return error(400, 'MISSING_PARAMETER', `Parameter ${missing} is mandatory`);
  return { dimension, id: query.get(dimension) ?? undefined };
}

/** Réponse imposée à une opération par `disable` ou `respond`. */
const fault = (operationId: string): FakeResponse =>
  state.faults.get(operationId) ?? featureDisabled(operationId);

export function page<T>(all: T[], pageNumber: number, size: number) {
  const start = pageNumber * size;
  const content = all.slice(start, start + size);
  const pages = Math.max(1, Math.ceil(all.length / size));
  return {
    content,
    number: pageNumber,
    size,
    total: all.length,
    pages,
    first: pageNumber === 0,
    last: pageNumber >= pages - 1,
  };
}

function advance(run: Run): Run {
  if (run.status !== 'queued' && run.status !== 'running') return run;
  if (Date.parse(run.created) < NOW.getTime()) return run;
  const elapsed = Date.now() - Date.parse(run.created);
  const status =
    elapsed < state.queuedMs
      ? 'queued'
      : elapsed < state.queuedMs + state.runningMs
        ? 'running'
        : 'succeeded';
  return { ...run, status, updated: new Date().toISOString() };
}

const LOG_LINES = Array.from({ length: 40 }, (_, index) => ({
  at: new Date(NOW.getTime() - (40 - index) * 1_000).toISOString(),
  message:
    index === 17
      ? 'WARN  colonne `eolien` : 3 valeurs `ND` converties en null'
      : `INFO  étape ${index + 1}/40 — agrégation quotidienne`,
  source: 'driver',
  level: index === 17 ? 'WARN' : 'INFO',
}));

/** Opération du contrat servie par une route `/jobs/{jobId}…` (pour les réponses imposées). */
function jobOperation(method: string, segments: string[]): string | undefined {
  if (segments.length === 2) {
    return { GET: 'findJobByJobId', DELETE: 'deleteJobById', PATCH: 'updateJob' }[method];
  }
  if (segments[2] !== 'runs') return undefined;
  if (segments.length === 3) return { GET: 'findRunsByJobId', POST: 'createRunForJob' }[method];
  if (segments.length === 4 && method === 'GET') return 'findRunByJobIdAndRunId';
  if (segments[4] === 'logs' && segments[5] === 'stream' && method === 'GET') return 'streamLogs';
  if (segments[4] === 'logs' && method === 'GET') return 'getLogs';
  return undefined;
}

/** Sortie simulée d'un job bash : chaque `echo "…"` écrit son texte, le reste est tracé tel quel. */
function scriptOutput(job: Job, run: Run): typeof LOG_LINES {
  const script = job.options?.['lines'];
  if (!Array.isArray(script)) return [];
  return script.map((line) => ({
    at: run.updated,
    message: String(/^echo\s+"(.*)"$/.exec(String(line))?.[1] ?? line),
    source: 'driver',
    level: 'INFO',
  }));
}

export const CATALOG = {
  bronze: {
    eco2mix: {
      conso_regionale: ['code_insee_region', 'date', 'consommation_mw', 'eolien'],
      temperature: ['code_insee_region', 'date', 'temperature_c'],
    },
  },
  gold: {
    previsions: { conso_temp_daily: ['code_insee_region', 'date', 'consommation_mw', 'temperature_c'] },
  },
} as const;

/**
 * Une entrée du catalogue telle que le vrai backend la rend : un `id` opaque, un `technical_name`
 * (la clé du faux) et un `name` affiché qui en DIFFÈRE — sans quoi un outil qui passe le nom
 * affiché passerait contre le faux et échouerait contre le vrai.
 */
function catalogEntry(key: string): { id: string; technical_name: string; name: string } {
  return { id: `id-${key}`, technical_name: key, name: key.charAt(0).toUpperCase() + key.slice(1) };
}

/** Résout un segment d'URL du catalogue par `id` ou `technical_name`, comme `find*ByIdOrName`. */
function resolveCatalogKey(keys: string[], segment: string | undefined): string | undefined {
  if (!segment) return undefined;
  const wanted = decodeURIComponent(segment);
  return keys.find((key) => key === wanted || catalogEntry(key).id === wanted);
}

export const BUCKETS = [
  { id: 'bkt_conso', name: 'conso-energie', created: NOW.toISOString() },
  { id: 'bkt_libs', name: 'libraries', created: NOW.toISOString() },
];

/** Arborescence des buckets (commune à tous les buckets du faux) : mutable, remise à neuf par `reset`. */
function seedFiles(): Record<string, Array<Record<string, unknown>>> {
  return {
    '/': [
      { directory: true, path: '/raw', name: 'raw' },
      {
        directory: false,
        path: '/README.md',
        name: 'README.md',
        metadata: { size: '412', content_type: 'text/markdown' },
      },
    ],
    '/raw': [
      {
        directory: false,
        path: '/raw/eco2mix-2026-09.csv',
        name: 'eco2mix-2026-09.csv',
        metadata: { size: '9218764', content_type: 'text/csv' },
      },
    ],
  };
}

/** Ce que les routes de `fake-extra.ts` lisent et écrivent de l'état principal. */
function extraContext(): ExtraContext {
  return {
    fault: (operationId) => (state.faults.has(operationId) ? fault(operationId) : undefined),
    projects: state.projects,
    jobs: state.jobs,
    runs: state.runs,
    advance,
    notifications: state.notifications,
    instanceTypes: state.instanceTypes,
    infrastructures: state.infrastructures,
    libraries: state.libraries,
    files: state.files,
    contents: state.contents,
    now: NOW,
  };
}

/**
 * Point d'entrée unique du faux `graal-api`. Fonction pure vis-à-vis du réseau : elle sert
 * à la fois les handlers MSW des tests et le vrai serveur HTTP de `serve-fake-api.ts`.
 */
export function handleApi(request: FakeRequest): FakeResponse {
  const { method, path, query } = request;
  const inboundTrace = request.headers['traceparent'];
  if (inboundTrace) state.traceparents.push(inboundTrace);

  if (!request.headers['x-tenant']) return error(400, 'missing_tenant', 'En-tête X-Tenant absent.');
  if (request.headers['x-tenant'] !== FAKE_TENANT) {
    return error(
      403,
      'forbidden_tenant',
      `Le jeton ne vaut pas pour le tenant ${request.headers['x-tenant']}.`,
    );
  }
  if (!/^Bearer .+/.test(request.headers['authorization'] ?? '')) {
    return error(401, 'unauthorized', 'Jeton absent.');
  }
  if (state.tokensExpired) return error(401, 'unauthorized', 'Jeton expiré.');
  if (state.revoked) {
    return error(
      403,
      'forbidden',
      "Le rôle de l'agent a été retiré sur ce projet.",
      'Gouvernance : acte 7b.',
    );
  }

  // Gouvernance des agents (ADR 0080 §6), comme `AgentPolicyWebFilter` : avant toute route.
  const governance = governAi(request);
  if (governance) return governance;
  // Passerelle LLM, RAG, assistants, dérive, agents (ADR 0080, `fake-ai.ts`).
  const aiRoute = handleAi(request);
  if (aiRoute) return aiRoute;

  const segments = path.split('/').filter(Boolean);

  // Les routes de l'orchestration (`fake-orchestration.ts`, 2026-10-10), puis celles de l'ADR 0022
  // (`fake-extra.ts`), passent en premier.
  const orchestration = handleOrchestration(request, extraContext());
  if (orchestration) return orchestration;
  const extra = handleExtra(request, extraContext());
  if (extra) return extra;

  // GET /projects
  if (method === 'GET' && path === '/projects') {
    if (state.faults.has('findProjects')) return fault('findProjects');
    return { status: 200, headers: MEDIA('project'), body: state.projects };
  }

  // GET /projects/{id} — le propriétaire est le destinataire des notifications « Agent ».
  if (method === 'GET' && segments[0] === 'projects' && segments.length === 2) {
    if (state.faults.has('findProjectById')) return fault('findProjectById');
    const project = state.projects.find((item) => item['id'] === decodeURIComponent(segments[1] ?? ''));
    if (!project) return error(404, 'PROJECT_NOT_FOUND', `Projet ${segments[1]} inconnu.`);
    return { status: 200, headers: MEDIA('project'), body: project };
  }

  // POST /projects/{id}/imports/oozie (ADR 0105, H5) : le traducteur est côté graal-api, le faux rend un rapport.
  if (
    method === 'POST' &&
    segments[0] === 'projects' &&
    segments[2] === 'imports' &&
    segments[3] === 'oozie'
  ) {
    const body = (request.body ?? {}) as {
      workflow_xml?: string;
      coordinator_xml?: string;
      infrastructure_id?: string;
      dry_run?: boolean;
      name_prefix?: string;
    };
    if (!String(body.workflow_xml ?? '').includes('<workflow-app')) {
      return error(400, 'INVALID_DEFINITION', 'workflow_xml : élément racine <workflow-app> attendu');
    }
    const dryRun = body.dry_run !== false;
    // Comme graal-api (2026-11-05) : un coordinateur appliqué devient un cron, qui nomme son infrastructure.
    if (!dryRun && body.coordinator_xml && !body.infrastructure_id) {
      return error(400, 'MISSING_PARAMETER', 'infrastructure_id');
    }
    const name = body.name_prefix ?? 'ventes-quotidien';
    return {
      status: dryRun ? 200 : 201,
      headers: MEDIA('oozieimport'),
      body: {
        dry_run: dryRun,
        workflow: { name, type: 'workflow', ...(dryRun ? {} : { id: 'wf_oozie', created: true }) },
        jobs: [
          {
            name: `${name}-agregat`,
            type: 'spark',
            node: 'agregat',
            ...(dryRun ? {} : { id: 'job_oz1', created: true }),
          },
        ],
        untranslated: [{ node: 'nettoyage', type: 'pig', reason: 'Pig : pas de Pig dans graal' }],
        unresolved: [],
        missing: [],
        actions: 2,
        translated_actions: 1,
      },
    };
  }

  // Référentiels que `create_job` lit quand l'appelant ne précise rien.
  if (method === 'GET' && path === '/instance-types') {
    if (state.faults.has('findInstanceTypes')) return fault('findInstanceTypes');
    return { status: 200, headers: MEDIA('instance-type'), body: state.instanceTypes };
  }
  if (method === 'GET' && path === '/identities') {
    if (state.faults.has('findIdentities')) return fault('findIdentities');
    return { status: 200, headers: MEDIA('identity'), body: state.identities };
  }
  if (method === 'GET' && path === '/infrastructures') {
    if (state.faults.has('findInfrastructures')) return fault('findInfrastructures');
    return { status: 200, headers: MEDIA('infrastructure'), body: state.infrastructures };
  }

  // Séries d'usage d'un espace et d'un endpoint (ADR 0053) ; run, job et projet : `fake-extra.ts`.
  if (method === 'GET' && /^\/(projects\/[^/]+\/endpoints\/[^/]+|workspaces\/[^/]+)\/metrics$/u.test(path)) {
    if (state.faults.has('metrics')) return fault('metrics');
    return usageSeries({ method, path, query, headers: {}, body: undefined });
  }

  // GET /search?q= — ADR 0043 : le vrai graal-api filtre par droit ; le faux cherche dans ses projets et
  // ses jobs (nom ou description, casse ignorée) et rend des `Result` du contrat. Un `q` vide : 400.
  if (method === 'GET' && path === '/search') {
    if (state.faults.has('search')) return fault('search');
    const q = (query.get('q') ?? '').trim().toLowerCase();
    if (!q)
      return {
        status: 400,
        headers: MEDIA('error'),
        body: { code: 'MISSING_PARAMETER', message: 'Parameter q is mandatory' },
      };
    const matches = (name: unknown, description: unknown) =>
      `${String(name ?? '')} ${String(description ?? '')}`.toLowerCase().includes(q);
    const results = [
      ...state.projects
        .filter((project) => matches(project['name'], project['description']))
        .map((project) => ({
          type: 'project',
          result: { id: project['id'], name: project['name'], description: project['description'] },
        })),
      ...state.jobs
        .filter((job) => matches(job.name, undefined))
        .map((job) => ({
          type: 'job',
          result: { id: job.id, name: job.name, project_id: job.project_id },
        })),
    ];
    return { status: 200, headers: MEDIA('result'), body: results };
  }

  // GET /jobs  |  POST/GET /projects/{id}/jobs
  const pageNumber = Number(query.get('page') ?? 0);
  const size = Number(query.get('size') ?? 200);
  const typeFilter = query.get('type');

  if (method === 'GET' && path === '/jobs') {
    if (state.faults.has('findJobs')) return fault('findJobs');
    const all = state.jobs.filter((job) => !typeFilter || job.options?.['type'] === typeFilter);
    return { status: 200, headers: MEDIA('job'), body: page(all, pageNumber, size) };
  }

  if (segments[0] === 'projects' && segments[1] && segments[2] === 'jobs' && segments.length === 3) {
    const projectId = decodeURIComponent(segments[1]);
    const project = state.projects.find((item) => item['id'] === projectId);
    if (!project) return error(404, 'project_not_found', `Projet ${projectId} inconnu.`);

    if (method === 'GET') {
      if (state.faults.has('findJobsByProjectId')) return fault('findJobsByProjectId');
      const all = state.jobs.filter(
        (job) => job.project_id === projectId && (!typeFilter || job.options?.['type'] === typeFilter),
      );
      return { status: 200, headers: MEDIA('job'), body: page(all, pageNumber, size) };
    }

    if (method === 'POST') {
      if (state.faults.has('createJobForProject')) return fault('createJobForProject');
      const input = (request.body ?? {}) as Partial<Job>;
      if (!input.name) return error(400, 'bad_request', '`name` est obligatoire.');
      // Les trois refus ci-dessous sont ceux du vrai graal-api, mesurés le 2026-09-25, dans son ordre.
      if (!input.options?.['instance_type']) {
        return error(400, 'MISSING_PARAMETER', 'Parameter instanceType is mandatory');
      }
      const user = bearerUser(request.headers);
      if (!user && !input.owner) return error(400, 'MISSING_OWNER', 'No owner defined for resource');
      // Colonne NOT NULL liée sans bindNull : le backend répond 500, pas 400. Reproduit tel quel.
      if (!input.identity_id) return error(500, 'UNKNOWN', 'Unknown error');
      const now = new Date().toISOString();
      const job: Job = {
        id: `job_${Math.random().toString(36).slice(2, 6)}`,
        name: input.name,
        project_id: projectId,
        // Le vrai backend ignore `owner` pour un utilisateur (et le laisse même null : JobManager:463).
        // Le faux retient l'utilisateur, ce qui rend la différence de mode observable.
        owner: user ?? input.owner,
        identity_id: input.identity_id,
        created: now,
        updated: now,
        // Tout job neuf porte `{type: "once"}` sur le vrai backend : schedule_job fera un `replace`.
        schedule: { type: 'once' },
        ...(input.options ? { options: input.options } : {}),
        ...(input.libraries ? { libraries: input.libraries } : {}),
        ...(input.secrets ? { secrets: input.secrets } : {}),
        ...(input.labels ? { labels: input.labels } : {}),
      };
      state.jobs.push(job);
      return { status: 200, headers: MEDIA('job'), body: job };
    }
  }

  // /jobs/{jobId}...
  if (segments[0] === 'jobs' && segments[1]) {
    const jobId = decodeURIComponent(segments[1]);
    // Une réponse imposée vaut AVANT le contrôle d'existence, comme sur le vrai backend : le
    // périmètre y répond 501 quel que soit l'identifiant, et `GET /jobs/{inconnu}/runs` y rendait
    // 400 JOB_NOT_FOUND (mesuré le 2026-09-25).
    const operation = jobOperation(method, segments);
    if (operation && state.faults.has(operation)) return fault(operation);
    const job = state.jobs.find((item) => item.id === jobId);
    if (!job) return error(404, 'job_not_found', `Job ${jobId} inconnu.`);

    if (segments.length === 2 && method === 'GET') {
      return { status: 200, headers: MEDIA('job'), body: job };
    }

    // Aucun outil MCP ne supprime : cette route sert le nettoyage de la suite live (appel brut).
    if (segments.length === 2 && method === 'DELETE') {
      state.jobs = state.jobs.filter((item) => item.id !== jobId);
      state.runs = state.runs.filter((run) => run.job_id !== jobId);
      state.pendingSchedules.delete(jobId);
      return { status: 204, headers: {}, body: undefined };
    }

    if (segments.length === 2 && method === 'PATCH') {
      const patch = request.body;
      if (!Array.isArray(patch))
        return error(400, 'bad_request', 'Le corps doit être un tableau JSON Patch.');
      // Les webhooks sans id AVANT l'écriture : renvoyés tels quels, ils restent sans secret (comme le backend).
      const legacy = Object.values(job.notifications ?? {})
        .flat()
        .filter((item) => item['type'] === 'webhook' && !item['id'])
        .map(webhookFingerprint);
      for (const operation of patch as Array<{ op: string; path: string; value?: unknown }>) {
        if (!/^\/(schedule|description|labels|notifications$)/.test(operation.path)) {
          return error(400, 'bad_request', `Chemin de patch refusé : ${operation.path}`);
        }
        // Une notification `ai` n'a jamais été implémentée : 501, comme `NotificationSecrets` (2026-10-19).
        if (
          operation.path === '/notifications' &&
          JSON.stringify(operation.value ?? null).includes('"type":"ai"')
        ) {
          return error(
            501,
            'feature_disabled',
            'La fonction « notifications.ai » n’est pas activée sur cette installation.',
          );
        }
        if (operation.op === 'remove') delete (job as Record<string, unknown>)[operation.path.slice(1)];
        else if (operation.path === '/schedule') job.schedule = operation.value as Record<string, unknown>;
        else if (operation.path.startsWith('/schedule/')) {
          job.schedule = { ...(job.schedule ?? {}), [operation.path.slice(10)]: operation.value };
        } else (job as Record<string, unknown>)[operation.path.slice(1)] = operation.value;
      }
      job.updated = new Date().toISOString();
      if (state.schedulerSimulated && job.schedule?.['type'] === 'cron') state.pendingSchedules.add(job.id);
      return { status: 200, headers: MEDIA('job'), body: revealNotificationSecrets(job, legacy) };
    }

    if (segments[2] === 'runs' && segments.length === 3) {
      if (method === 'GET') {
        // Le faux ordonnanceur n'a pas d'horloge : une planification cron posée se déclenche à la
        // lecture suivante des runs du job. Il prouve que la suite live SAIT constater un
        // déclenchement, pas que le vrai ordonnanceur en produira un.
        if (state.pendingSchedules.delete(jobId)) {
          const now = new Date().toISOString();
          state.runs.unshift({
            id: `run_${Math.random().toString(36).slice(2, 10)}`,
            job_id: jobId,
            project_id: job.project_id,
            name: runName(state.nextRun),
            status: 'queued',
            initiator: 'scheduler',
            ...(typeof job.schedule?.['infrastructure_id'] === 'string'
              ? { infrastructure_id: job.schedule['infrastructure_id'] }
              : {}),
            created: now,
            updated: now,
          });
          state.nextRun += 1;
        }
        const wanted = request.query.get('external_ref');
        const runs = state.runs
          .filter((run) => run.job_id === jobId)
          .filter((run) => wanted === null || run.external_ref === wanted)
          .map(advance)
          .sort((a, b) => b.created.localeCompare(a.created));
        return { status: 200, headers: MEDIA('jobrun'), body: runs };
      }
      if (method === 'POST') {
        const input = (request.body ?? {}) as {
          parameters?: string[];
          initiator?: string;
          owner?: string;
          infrastructure_id?: string;
          device_id?: string;
          name?: string;
          instance_type?: string;
          external_ref?: string;
        };
        // `name` lié sans `bindNull` côté backend : absent ⇒ 500, pas 400 (mesuré le 2026-09-26).
        if (!input.name) return error(500, 'UNKNOWN', 'Unknown error');
        // Même règle que pour un job : un jeton machine doit dire sous quel propriétaire il lance.
        if (!bearerUser(request.headers) && !input.owner) {
          return error(400, 'MISSING_OWNER', 'No owner defined for resource');
        }
        // Mesuré le 2026-09-25 : sans infrastructure, le backend lève une RuntimeException nue et
        // répond 500 « Unknown error » (« Need at least an infrastructure or a device » au journal).
        // Un device (ADR 0085) remplace l'infrastructure ; inconnu, le backend répond 400
        // `DEVICE_NOT_FOUND` (`JobManager.deviceReadyForRun`).
        if (input.device_id && !input.infrastructure_id) {
          if (!DEVICES.some((device) => device.id === input.device_id)) {
            return error(400, 'DEVICE_NOT_FOUND', `Device id ${input.device_id} doesn't exist`);
          }
        } else if (!input.infrastructure_id) return error(500, 'UNKNOWN', 'Unknown error');
        if (input.external_ref !== undefined && input.external_ref.length > 256) {
          return error(400, 'EXTERNAL_REF_INVALID', 'external_ref: 256 characters at most');
        }
        // Idempotence : même clé + même job = le run déjà lancé, rendu avec `Idempotent-Replayed`.
        const idemKey = request.headers['idempotency-key'];
        const idemSlot = idemKey ? `${jobId}\u0000${idemKey}` : undefined;
        const served = idemSlot ? state.idempotentRuns.get(idemSlot) : undefined;
        const servedRun = served ? state.runs.find((candidate) => candidate.id === served) : undefined;
        if (servedRun) {
          return {
            status: 200,
            headers: { ...MEDIA('jobrun'), 'Idempotent-Replayed': 'true' },
            body: servedRun,
          };
        }
        const now = new Date().toISOString();
        const run: Run = {
          id: `run_${Math.random().toString(36).slice(2, 10)}`,
          job_id: jobId,
          project_id: job.project_id,
          name: input.name,
          ...(input.external_ref ? { external_ref: input.external_ref } : {}),
          status: 'queued',
          initiator: input.initiator ?? 'agent-mcp',
          ...(input.infrastructure_id ? { infrastructure_id: input.infrastructure_id } : {}),
          ...(input.device_id && !input.infrastructure_id ? { device_id: input.device_id } : {}),
          created: now,
          updated: now,
          ...(input.parameters ? { parameters: input.parameters } : {}),
          ...(input.instance_type ? { instance_type: input.instance_type } : {}),
        };
        state.nextRun += 1;
        state.runs.unshift(run);
        if (idemSlot) state.idempotentRuns.set(idemSlot, run.id);
        return { status: 200, headers: MEDIA('jobrun'), body: run };
      }
    }

    if (segments[2] === 'runs' && segments[3]) {
      const runId = decodeURIComponent(segments[3]);
      const found = state.runs.find((run) => run.id === runId);
      if (!found) return error(404, 'run_not_found', `Run ${runId} inconnu.`);
      const run = advance(found);

      if (segments.length === 4 && method === 'GET') {
        return { status: 200, headers: MEDIA('jobrun'), body: run };
      }

      // Journal en direct (SSE) : `status`, un lot `log` (id = curseur), `end` si le run est fini. Le
      // faux backend ferme après les lignes disponibles : l'appelant rouvre avec Last-Event-ID.
      if (segments[4] === 'logs' && segments[5] === 'stream' && method === 'GET') {
        const cursor = Number(request.headers['last-event-id'] ?? query.get('cursor') ?? 0);
        const lines = run.status === 'succeeded' ? [...LOG_LINES, ...scriptOutput(job, run)] : LOG_LINES;
        const available = run.status === 'queued' ? 0 : run.status === 'running' ? 13 : lines.length;
        const from = Number.isFinite(cursor) ? cursor : 0;
        const entries = lines.slice(from, available);
        const terminal = !['queued', 'running'].includes(run.status);
        const frames = [
          ': connected\n\n',
          `event: status\ndata: ${JSON.stringify({ status: run.status, terminal })}\n\n`,
        ];
        if (entries.length > 0)
          frames.push(`id: ${Math.max(from, available)}\nevent: log\ndata: ${JSON.stringify(entries)}\n\n`);
        if (terminal) frames.push(`event: end\ndata: ${JSON.stringify({ status: run.status })}\n\n`);
        return {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
          body: new TextEncoder().encode(frames.join('')),
        };
      }

      if (segments[4] === 'logs' && method === 'GET') {
        const cursor = Number(query.get('cursor') ?? 0);
        // Un run bash réussi rend aussi la sortie de son script (`echo "x"` → `x`) : c'est ce que la
        // suite live vérifie sur le vrai backend, le marqueur qu'elle a fait écrire à son job.
        const lines = run.status === 'succeeded' ? [...LOG_LINES, ...scriptOutput(job, run)] : LOG_LINES;
        const available = run.status === 'queued' ? 0 : run.status === 'running' ? 13 : lines.length;
        const entries = lines.slice(Number.isFinite(cursor) ? cursor : 0, available);
        return {
          status: 200,
          headers: { ...MEDIA('log'), 'X-Cursor': String(Math.max(cursor, available)) },
          body: entries,
        };
      }
    }
  }

  // Catalogue : couches > bases > tables > champs. Comme le vrai backend
  // (`R2Dbc*RepositoryAdapterImpl.find*ByIdOrName`), un niveau se désigne par son `id` ou son
  // `technical_name`, JAMAIS par son `name` affiché : `GET /layers/Raw/databases` rend 404 quand la
  // couche s'appelle « Raw » et a pour `technical_name` « raw » (mesuré le 2026-09-28).
  if (segments[0] === 'layers') {
    if (state.faults.has('findLayers')) return fault('findLayers');
    const layerName = resolveCatalogKey(Object.keys(CATALOG), segments[1]);
    const layer = layerName ? (CATALOG as Record<string, unknown>)[layerName] : undefined;
    if (segments[1] && !layer) return error(404, 'LAYER_NOT_FOUND', 'Layer not found');

    if (!segments[1] && method === 'GET') {
      return {
        status: 200,
        headers: MEDIA('layer'),
        body: Object.keys(CATALOG).map((name) => ({ ...catalogEntry(name), description: `Couche ${name}` })),
      };
    }
    const databases = layer as Record<string, Record<string, readonly string[]>>;
    if (segments[2] === 'databases' && segments.length === 3 && method === 'GET') {
      return {
        status: 200,
        headers: MEDIA('database'),
        body: Object.keys(databases).map((name) => ({ ...catalogEntry(name), layer_name: layerName })),
      };
    }
    const databaseName = resolveCatalogKey(Object.keys(databases), segments[3]);
    const tables = databaseName ? databases[databaseName] : undefined;
    if (segments[3] && !tables) return error(404, 'DATABASE_NOT_FOUND', 'Database not found');
    if (segments[4] === 'tables' && segments.length === 5 && method === 'GET') {
      return {
        status: 200,
        headers: MEDIA('table'),
        body: Object.keys(tables ?? {}).map((name) => ({
          ...catalogEntry(name),
          // Un emplacement à identifiants (`fake-catalog.ts`) : `list_catalog` doit le masquer.
          ...(layerName === 'gold'
            ? { uri: `s3://agent-gold:${CATALOG_PLANTED.uriSecret}@minio.internal:9000/gold/${name}` }
            : {}),
          database_name: databaseName,
          layer_name: layerName,
        })),
      };
    }
    // Une table, ses colonnes et sa gouvernance : `fake-catalog.ts` (servi avant ce bloc).
  }

  // Buckets et fichiers
  if (segments[0] === 'buckets' && segments.length === 1 && method === 'GET') {
    if (state.faults.has('findBuckets')) return fault('findBuckets');
    return { status: 200, headers: MEDIA('bucket'), body: BUCKETS };
  }
  if (segments[0] === 'buckets' && segments[2] === 'data' && method === 'GET') {
    if (state.faults.has('getDataFiles')) return fault('getDataFiles');
    const bucketId = decodeURIComponent(segments[1] ?? '');
    if (!BUCKETS.some((bucket) => bucket.id === bucketId)) {
      return error(404, 'bucket_not_found', `Bucket ${bucketId} inconnu.`);
    }
    const wanted = query.get('path');
    if (wanted === null) return error(400, 'bad_request', 'Le paramètre `path` est obligatoire.');
    const files = state.files[wanted];
    if (!files) return error(404, 'file_not_found', `Chemin ${wanted} inconnu.`);
    return { status: 200, headers: MEDIA('file'), body: files };
  }

  // Coûts
  if (method === 'GET' && path === '/costs') {
    if (state.faults.has('getCosts')) return fault('getCosts');
    // `for` nomme la DIMENSION et l'identifiant suit dans son propre paramètre, comme
    // `CostHandler.findCosts` : `for=<id-de-projet>` y est un 400 (le bogue corrigé le 2026-10-10).
    const scope = costScope(query, ['tenant', 'project', 'job', 'jobrun', 'workflow', 'workflowrun']);
    if ('status' in scope) return scope;
    if (scope.dimension === 'project') {
      return {
        status: 200,
        headers: MEDIA('costs'),
        body: {
          amount: scope.id === 'prj_conso' ? 412.2 : 0,
          currency: 'EUR',
          type: null,
          period: [new Date(NOW.getTime() - 30 * 86_400_000).toISOString(), NOW.toISOString()],
          cumulative: [0, 412.2],
          by_type: scope.id === 'prj_conso' ? { INSTANCE: 400.2, EGRESS: 12 } : {},
        },
      };
    }
    return {
      status: 200,
      headers: MEDIA('costs'),
      body: {
        // La forme du VRAI graal-api (mesurée le 2026-09-28) : `amount` + `currency`, pas le
        // `total: number` de merged.yaml.
        amount: 1284.5,
        currency: 'EUR',
        type: null,
        period: [new Date(NOW.getTime() - 30 * 86_400_000).toISOString(), NOW.toISOString()],
        cumulative: [0, 412.2, 830.1, 1284.5],
        by_type: { spark: 812.3, python: 401.7, bash: 70.5 },
      },
    };
  }

  // Librairies (upload de code)
  if (path === '/libraries' && method === 'POST') {
    if (state.faults.has('uploadLibrary')) return fault('uploadLibrary');
    const uploads = (request.body ?? []) as Array<{ filename: string; size: number }>;
    if (uploads.length === 0) return error(400, 'bad_request', 'Aucun fichier reçu.');
    const blobs = uploads.map((upload) => ({
      key: `lib_${Math.random().toString(36).slice(2, 10)}`,
      filename: upload.filename,
      size: String(upload.size),
      content_type: 'application/octet-stream',
      last_modified: new Date().toISOString(),
    }));
    state.libraries.push(...blobs);
    return { status: 201, headers: MEDIA('blobmetadata'), body: blobs };
  }

  // Notifications (le fil « Agents » de la console)
  if (path === '/notifications' && method === 'POST') {
    if (state.faults.has('sendNotification')) return fault('sendNotification');
    const input = (request.body ?? {}) as { to?: unknown; vars?: unknown };
    // `vars` est un objet (arbitrage 4 du S3) : le vrai backend répond 400 à une chaîne. `to` est
    // l'identifiant d'un utilisateur ; sans lui, la notification n'irait à personne.
    if (typeof input.to !== 'string' || !input.to) return error(400, 'bad_request', '`to` est obligatoire.');
    if (input.vars !== undefined && (typeof input.vars !== 'object' || input.vars === null)) {
      return error(400, 'bad_request', '`vars` doit être un objet.');
    }
    state.notifications.push({ received_at: new Date().toISOString(), ...(request.body as object) });
    // Le contrat dit 201 ; le vrai graal-api répond 200 (mesuré). L'un et l'autre sont un succès.
    return { status: 200, headers: {}, body: undefined };
  }

  return error(404, 'not_found', `${method} ${path} n'est pas servi par le faux graal-api.`);
}

/**
 * Comme le backend (`NotificationSecrets`, 2026-10-19) : un webhook sans `id` en reçoit un et un
 * secret, rendu dans CETTE réponse seulement ; le job gardé n'a jamais de secret (celui envoyé par le
 * client est effacé). Secret FACTICE, déterministe pour les tests.
 */
function webhookFingerprint(item: Record<string, unknown>): string {
  return `${String(item['url'] ?? '')} ${String(item['method'] ?? 'POST').toUpperCase()}`;
}

function revealNotificationSecrets(job: Job, legacy: string[] = []): Job {
  const remaining = [...legacy];
  const created = new Map<string, string>();
  for (const list of Object.values(job.notifications ?? {})) {
    for (const notification of list) {
      delete notification['secret'];
      if (notification['type'] === 'webhook' && !notification['id']) {
        const index = remaining.indexOf(webhookFingerprint(notification));
        if (index >= 0) {
          remaining.splice(index, 1);
          continue;
        }
        const id = `ntf_${created.size + 1}_${Math.random().toString(36).slice(2, 8)}`;
        notification['id'] = id;
        created.set(id, `${'f'.repeat(56)}${String(created.size).padStart(8, '0')}`);
      }
    }
  }
  const copy = structuredClone(job);
  for (const list of Object.values(copy.notifications ?? {})) {
    for (const notification of list) {
      const secret = created.get(String(notification['id'] ?? ''));
      if (secret) notification['secret'] = secret;
    }
  }
  return copy;
}
