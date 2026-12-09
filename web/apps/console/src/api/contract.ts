// SPDX-License-Identifier: Apache-2.0
/**
 * Accès REST de la console — écrit à la main, strictement sur `packages/api/contract/merged.yaml`.
 *
 * Pourquoi pas les hooks orval générés : `src/generated/` est gitignoré et régénéré à la demande.
 * Si la console l'importait, `pnpm -r typecheck` dépendrait d'une génération préalable — décision
 * prise au J1 et conservée. La CI régénère et typecheck le client généré dans une étape dédiée :
 * une dérive du contrat casse donc la CI, sans rendre le dépôt intypecheckable hors ligne.
 */
import {
  ApiError,
  apiFetch,
  apiRequest,
  fetchAllPages,
  getCurrentTenant,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import type { ContractRunDelivery } from '@/features/runs/run-delivery';
import { JOB_TYPES, type Job, type JobType, type Owner, type Run } from '@/features/jobs/types';
import type { RunStatus } from '@/components/patterns/status-badge';
import { redact, redactAll } from './redact';

// --- formes du contrat ------------------------------------------------------

export type ContractTenant = { id?: string; name?: string; realm?: string };
export type ContractProject = {
  id?: string;
  name?: string;
  description?: string;
  owner?: string;
  created?: string;
  updated?: string;
  badge?: string;
  labels?: Record<string, string>;
};
export type ContractJob = {
  id?: string;
  name?: string;
  project_id?: string;
  /** Le compte machine (`Identity`) sous lequel le job s'exécute ; `owner` est l'utilisateur qui l'a créé. */
  identity_id?: string;
  owner?: string;
  updated?: string;
  options?: { type?: string; instance_type?: string; docker_image?: string };
  /** `Schedule` du contrat : la console garde TOUTE la planification cron (voir `ContractCronSchedule`). */
  schedule?: ContractSchedule;
  labels?: Record<string, string>;
  /** Les alertes du job (`Notifications`), éditées par l'onglet Alertes (chantier P2, 2026-10-19). */
  notifications?: ContractAlertNotifications;
};
export type ContractRun = {
  id?: string;
  job_id?: string;
  project_id?: string;
  /** Infrastructure d'exécution : requise à la création, rendue ensuite (schéma `JobRun`). */
  infrastructure_id?: string;
  /** Le device qui exécute le run, quand il en a un (schéma `JobRun`). */
  device_id?: string;
  /** Livraison au device en mode agent (ADR 0085, `RunDelivery`) ; absent pour un run sur cluster. */
  delivery?: ContractRunDelivery;
  name?: string;
  status?: string;
  initiator?: string;
  owner?: string;
  created?: string;
  updated?: string;
  parameters?: string[];
  metadata?: Record<string, unknown>;
};
export type ContractLogEntry = { at?: string; message?: string; source?: string; level?: string };
export type ContractRunStats = {
  total?: number;
  completed?: number;
  failed?: number;
  running?: number;
  unknown?: number;
  window_days?: number;
  finished?: number;
  duration_p50_seconds?: number;
  duration_p95_seconds?: number;
  failure_rate?: number;
  last_success_at?: string;
};

// --- adaptateurs contrat → modèle d'écran -----------------------------------

const RUN_STATUSES: RunStatus[] = [
  'queued',
  'pending',
  'running',
  'succeeded',
  'failed',
  'cancelled',
  'retrying',
  'skipped',
];

export const asJobType = (value: unknown): JobType => JOB_TYPES.find((type) => type === value) ?? 'python';

/**
 * Les statuts que l'API rend vraiment (`EventManager`, `JobManager.TERMINAL`) ne sont pas ceux de
 * l'interface : `complete` y était inconnu et retombait sur `pending` — un run terminé s'affichait
 * « En attente » (répétitions de la démo sur dev, 2026-10-06).
 */
const API_RUN_STATUSES: Readonly<Record<string, RunStatus>> = {
  complete: 'succeeded',
  completed: 'succeeded',
  started: 'running',
  killed: 'cancelled',
  error: 'failed',
};

export const asRunStatus = (value: unknown): RunStatus =>
  RUN_STATUSES.find((status) => status === value) ??
  (typeof value === 'string' ? API_RUN_STATUSES[value.toLowerCase()] : undefined) ??
  'pending';

const num = (value: unknown): number | null => (typeof value === 'number' ? value : null);
const str = (value: unknown, fallback = ''): string => (typeof value === 'string' ? value : fallback);

function ownerOf(run: ContractRun | undefined, fallback: string): Owner {
  const name = str(run?.metadata?.['triggered_by'], run?.initiator ?? fallback);
  if (str(run?.metadata?.['triggered_by_kind']) === 'agent') {
    return { kind: 'agent', name, client: 'mcp-client', onBehalfOf: fallback };
  }
  const initials = name
    .split(/\s+/u)
    .slice(0, 2)
    .map((part) => [...part][0] ?? '')
    .join('')
    .toLocaleUpperCase();
  return { kind: 'user', name, initials: initials || '??' };
}

export function toUiJob(job: ContractJob, lastRun: ContractRun | undefined): Job {
  return {
    id: str(job.id),
    name: str(job.name),
    type: asJobType(job.options?.type ?? job.labels?.['graal.systems/type']),
    status: asRunStatus(lastRun?.status),
    lastRunNumber: num(lastRun?.metadata?.['number']) ?? 0,
    lastRunAt: str(lastRun?.created, str(job.updated)),
    durationSec: num(lastRun?.metadata?.['duration_seconds']),
    schedule: cronOf(job.schedule)?.cron_expression ?? null,
    owner: ownerOf(lastRun, str(job.owner, '—')),
  };
}

export function toUiRun(run: ContractRun, jobName: string, project: string): Run {
  return {
    id: str(run.id),
    number: num(run.metadata?.['number']) ?? 0,
    jobName,
    project,
    status: asRunStatus(run.status),
    startedAt: str(run.created),
    elapsedSec: num(run.metadata?.['duration_seconds']) ?? 0,
    image: str(run.metadata?.['image'], '—'),
    resources: str(run.metadata?.['resources'], '—'),
    instanceType: str(run.metadata?.['instance_type'], '—'),
    attempt: str(run.metadata?.['attempt'], '1 / 1'),
    schedule: null,
    triggeredBy: ownerOf(run, str(run.owner, '—')),
  };
}

// --- appels -----------------------------------------------------------------

export const listTenants = (signal?: AbortSignal) =>
  apiFetch<ContractTenant[]>({ url: '/tenants', method: 'GET', signal });

/** `GET /projects` rend un **tableau nu** au contrat (mesuré aussi sur graal-api) : `toPage` le normalise. */
export const listProjects = (signal?: AbortSignal) =>
  apiFetch<ContractProject[] | SpringPage<ContractProject>>({ url: '/projects', method: 'GET', signal }).then(
    (payload): NormalizedPage<ContractProject> => toPage(payload),
  );

export const getProject = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractProject>({ url: `/projects/${projectId}`, method: 'GET', signal });

export const getProjectStats = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunStats>({ url: `/projects/${projectId}/stats`, method: 'GET', signal });

export const listJobs = (projectId: string, params: { page?: number; size?: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractJob>>({
    url: `/projects/${projectId}/jobs`,
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractJob> => toPage(payload));

/** Ligne de `GET /projects/{id}/runs` : composite `RunWithJob`, au contrat comme au backend. */
export type ContractRunWithJob = { run?: ContractRun; job?: ContractJob };

/** Nombre de runs demandés pour la vue d'ensemble et la liste des jobs (`number` est requis). */
export const PROJECT_RUNS_LIMIT = 50;

/**
 * `GET /projects/{id}/runs` (`findLatestRunsByProjectId`) rend des lignes `{run, job}` — média
 * `jobrun-with-job`, `ProjectHandler` — et exige `number` (le backend retombe sinon sur 5). La
 * console lisait ces lignes comme des runs à plat : invisible tant qu'aucun run n'existait en live
 * (J3-13), faux dès le premier. On aplatit ici, une fois.
 */
export const listProjectRuns = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunWithJob[]>({
    url: `/projects/${projectId}/runs`,
    method: 'GET',
    params: { number: PROJECT_RUNS_LIMIT },
    signal,
  }).then((rows): ContractRun[] =>
    (rows ?? []).flatMap((row) => (row.run ? [{ ...row.run, job_id: row.run.job_id ?? row.job?.id }] : [])),
  );

export const listJobRuns = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractRun[]>({ url: `/jobs/${jobId}/runs`, method: 'GET', signal });

export const getRun = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractRun>({ url: `/jobs/${jobId}/runs/${runId}`, method: 'GET', signal });

/**
 * Corps de `POST /jobs/{jobId}/runs`. `infrastructure_id` n'est pas facultatif en pratique :
 * sans lui (ni `device_id`), `JobManager#createRunForJob` répond **400 `MISSING_PARAMETER`**
 * (`infrastructure_id`). La console envoyait `{}` : le bouton « Exécuter » ne pouvait qu'échouer.
 * On le résout par `useRunLauncher` (infrastructure du tenant, implicite s'il n'y en a qu'une).
 */
export type CreateRunInput = {
  infrastructure_id: string;
  name?: string;
  parameters?: string[];
  /** Type d'instance choisi au lancement (F4.2) : remplace celui du job pour CE run. */
  instance_type?: string;
};

export const createRun = (jobId: string, input: CreateRunInput) =>
  apiFetch<ContractRun>({ url: `/jobs/${jobId}/runs`, method: 'POST', data: input, resource: 'jobrun' });

/** Le curseur du contrat voyage en en-tête `X-Cursor`, pas dans le corps. */
export async function getRunLogs(
  jobId: string,
  runId: string,
  cursor: string | undefined,
  signal?: AbortSignal,
): Promise<{ entries: ContractLogEntry[]; cursor: string | undefined }> {
  const { data, response } = await apiRequest<ContractLogEntry[]>({
    url: `/jobs/${jobId}/runs/${runId}/logs`,
    method: 'GET',
    ...(cursor ? { params: { cursor } } : {}),
    signal,
  });
  return { entries: data ?? [], cursor: response.headers.get('X-Cursor') ?? undefined };
}

// --- détail d'un run : événements, métriques, fichiers, annulation ----------

/** `GET /jobs/{jobId}/runs/{runId}/events` (`findEventsByJobIdAndRunId`) — tableau nu d'`Event`. */
export const listRunEvents = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractEvent[]>({ url: `/jobs/${jobId}/runs/${runId}/events`, method: 'GET', signal });

/** `Metric` du contrat : un point `{at, value}` d'une série. */
/** `resolution: 'hour'` : point issu du cumul horaire (au-delà de 7 jours) ; absent : relevé de 30 s. */
export type ContractMetric = { at?: string; value?: number; resolution?: string };

/**
 * `GET /jobs/{jobId}/runs/{runId}/metrics?metric=…&from=…&to=…` (`getMetricsForRun`). `metric` est
 * requis. Le backend retombe sur la dernière heure sans `from`/`to` : on passe la fenêtre du run.
 * Aujourd'hui l'adaptateur de métriques est coupé (`DisabledAdapters`) : 501 `feature_disabled`,
 * que l'onglet affiche « fonction indisponible ».
 */
export const getRunMetrics = (
  jobId: string,
  runId: string,
  params: { metric: string; from?: string | undefined; to?: string | undefined },
  signal?: AbortSignal,
) =>
  apiFetch<ContractMetric[]>({
    url: `/jobs/${jobId}/runs/${runId}/metrics`,
    method: 'GET',
    params,
    signal,
  });

/** `GET /jobs/{jobId}/runs/{runId}/files` (`getRunFiles`) — noms des fichiers rattachés au run. */
export const listRunFiles = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<string[]>({ url: `/jobs/${jobId}/runs/${runId}/files`, method: 'GET', signal });

/** `GET /jobs/{jobId}/runs/{runId}/files/{filename}` (`getFile`) — contenu brut. */
export const getRunFile = (jobId: string, runId: string, filename: string) =>
  apiFetch<Blob>({
    url: `/jobs/${jobId}/runs/${runId}/files/${encodeURIComponent(filename)}`,
    method: 'GET',
    responseType: 'blob',
  });

/**
 * `GET /jobs/{jobId}/runs/{runId}/logs/download` (`downloadLogs`) — le journal complet en texte, lu
 * côté serveur (archive du run, sinon pods) : l'écran n'en garde que les 100 000 dernières lignes.
 */
export const downloadRunLogs = (jobId: string, runId: string) =>
  apiFetch<Blob>({
    url: `/jobs/${jobId}/runs/${runId}/logs/download`,
    method: 'GET',
    responseType: 'blob',
  });

/**
 * `PATCH /jobs/{jobId}/runs/{runId}` — JSON Patch. Annuler = `replace /status` → `killed` : c'est
 * le `kill()` du legacy, et `JobManager#internalUpdateRun` nettoie alors le run (`cleanForRun`)
 * sans toucher au statut, que l'observateur d'événements fera ensuite évoluer.
 */
export const patchRun = (jobId: string, runId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractRun>({ url: `/jobs/${jobId}/runs/${runId}`, method: 'PATCH', data: operations });

// --- identité et droits -----------------------------------------------------

export type ContractUser = {
  id?: string;
  username?: string;
  firstname?: string;
  lastname?: string;
  email?: string;
};

/** `GET /me` — principal courant, utilisé comme `principal_id` par le pattern `Can`. */
export const getCurrentUser = (signal?: AbortSignal) =>
  apiFetch<ContractUser>({ url: '/me', method: 'GET', signal });

/**
 * `GET /permissions` (`findPermissions`) — permissions effectives d'un principal sur une
 * ressource. Les 4 paramètres sont **requis** par le contrat.
 */
export const listPermissions = (
  resourceType: string,
  resourceId: string,
  principalType: string,
  principalId: string,
  signal?: AbortSignal,
) =>
  apiFetch<string[]>({
    url: '/permissions',
    method: 'GET',
    params: {
      resource_type: resourceType,
      resource_id: resourceId,
      principal_type: principalType,
      principal_id: principalId,
    },
    signal,
  });

// --- projets ----------------------------------------------------------------

export type CreateProjectInput = {
  name: string;
  description?: string;
  badge?: string;
  labels?: Record<string, string>;
};

/**
 * `resource: 'project'` : le backend exige `Content-Type: application/vnd.graal.systems.v1.project+json`
 * (`RequestPredicates.contentType`), sinon la route n'est pas trouvée (404). Vrai pour chaque écriture.
 */
export const createProject = (input: CreateProjectInput) =>
  apiFetch<ContractProject>({ url: '/projects', method: 'POST', data: input, resource: 'project' });

/**
 * `PATCH /projects/{projectId}` (`updateProject`) — JSON Patch : nom, description, repère (`badge`),
 * libellés (`R2dbcProjectRepositoryAdapterImpl#updateProject` les écrit tous). Droit `/project/edit`.
 */
export const patchProject = (projectId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractProject>({
    url: `/projects/${encodeURIComponent(projectId)}`,
    method: 'PATCH',
    data: operations,
  });

/**
 * `DELETE /projects/{projectId}` (`deleteProjectById`) — 202 ; jobs, runs, workflows et affectations
 * du projet partent avec lui (`ProjectManager#deleteProjectById`). Droit `/project/delete` ; un projet
 * verrouillé est refusé en 400 `PROJECT_LOCKED`.
 */
export const deleteProject = (projectId: string) =>
  apiFetch<void>({ url: `/projects/${encodeURIComponent(projectId)}`, method: 'DELETE' });

// --- job : détail, statistiques, édition ------------------------------------

export const getJob = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractJob>({ url: `/jobs/${jobId}`, method: 'GET', signal });

export const getJobStats = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunStats>({ url: `/jobs/${jobId}/stats`, method: 'GET', signal });

/** `PATCH /jobs/{jobId}` — JSON Patch RFC 6902, jamais un PUT complet (règle 5 de web/CLAUDE.md). */
export const patchJob = (jobId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractJob>({ url: `/jobs/${jobId}`, method: 'PATCH', data: operations });

// --- alertes d'un job (chantier P2 « alertes produit », 2026-10-19) ----------------------------

/** `WebHookNotification` : `id` et `secret` sont posés par le serveur ; le secret n'est rendu qu'une fois. */
export type ContractWebhookNotification = {
  type: 'webhook';
  id?: string;
  url?: string;
  method?: string;
  headers?: Record<string, string>;
  /** Rendu UNE fois, dans la réponse de l'écriture qui a créé la notification ; jamais relu. */
  secret?: string;
  include_log_tail?: boolean;
};
export type ContractMailNotification = { type: 'mail'; to?: string; subject?: string };
export type ContractEventHubNotification = { type: 'eventhub'; connection_string?: string; data?: string };
/** Les autres types du contrat (`ai` : jamais implémenté, 501) ne s'éditent pas ici. */
export type ContractAlertNotification =
  | ContractWebhookNotification
  | ContractMailNotification
  | ContractEventHubNotification
  | { type: string; [key: string]: unknown };
export const NOTIFICATION_EVENTS = ['on_start', 'on_success', 'on_failure'] as const;
export type NotificationEvent = (typeof NOTIFICATION_EVENTS)[number];
export type ContractAlertNotifications = Partial<Record<NotificationEvent, ContractAlertNotification[]>>;

/** `NotificationDelivery` : un envoi d'alerte, reprises comprises. */
export type ContractNotificationDelivery = {
  id?: string;
  source_kind?: 'job' | 'workflow' | string;
  source_id?: string;
  run_id?: string;
  notification_id?: string;
  type?: 'webhook' | 'mail' | 'eventhub' | string;
  event?: string;
  outcome?: 'delivered' | 'failed' | 'blocked' | string;
  attempts?: number;
  status_code?: number;
  error?: string;
  destination?: string;
  duration_ms?: number;
  created?: string;
};

/**
 * Remplace les alertes d'un job : UNE opération JSON Patch `add /notifications` (RFC 6902 : `add`
 * remplace la valeur existante). Les webhooks déjà connus gardent leur `id` (et donc leur secret) ;
 * un nouveau reçoit un `id` et un secret, rendus dans la réponse et nulle part ailleurs. La réponse
 * n'entre jamais dans le cache : l'appelant invalide la requête du job, relue sans secret.
 */
export const setJobNotifications = (jobId: string, notifications: ContractAlertNotifications) =>
  patchJob(jobId, [{ op: 'add', path: '/notifications', value: notifications }]);

/** `findJobNotificationDeliveries` — les derniers envois, du plus récent au plus ancien. */
export const listJobNotificationDeliveries = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractNotificationDelivery[]>({
    url: `/jobs/${jobId}/notification-deliveries`,
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

// --- workflows --------------------------------------------------------------

/**
 * `CronSchedule.catch_up` (2026-10-10) : ce que le planificateur fait des échéances manquées pendant
 * qu'il était arrêté — `none` (les ignorer), `last` (rejouer la plus récente, le défaut), `all`
 * (rejouer chacune).
 */
export const CATCH_UP_POLICIES = ['none', 'last', 'all'] as const;
export type CatchUpPolicy = (typeof CATCH_UP_POLICIES)[number];
export const DEFAULT_CATCH_UP: CatchUpPolicy = 'last';
export const isCatchUpPolicy = (value: unknown): value is CatchUpPolicy =>
  typeof value === 'string' && (CATCH_UP_POLICIES as readonly string[]).includes(value);

/**
 * `CronSchedule` du contrat. `infrastructure_id` n'est pas facultatif en pratique : un job ou un
 * workflow planifié crée ses runs SEUL, et sans infrastructure (ni appareil) chaque échéance finit
 * en 400 `MISSING_PARAMETER`. Le formulaire de définition du job reconstruisait ce schedule en
 * `{type, cron_expression}` : il perdait `infrastructure_id` et `timezone` à chaque enregistrement
 * (corrigé le 2026-10-10, `scheduleFromValues`).
 */
export type ContractCronSchedule = {
  type: 'cron';
  cron_expression?: string;
  timezone?: string;
  infrastructure_id?: string;
  device_id?: string;
  catch_up?: CatchUpPolicy;
};
export type ContractSchedule = { type: 'once' } | ContractCronSchedule;

/** La planification cron d'une ressource, ou rien (manuelle, absente). */
export const cronOf = (schedule: { type?: string } | undefined | null): ContractCronSchedule | undefined =>
  schedule?.type === 'cron' ? (schedule as ContractCronSchedule) : undefined;

/** Fuseau par défaut d'une planification créée par la console (celui de l'assistant de job). */
export const DEFAULT_TIMEZONE = 'Europe/Paris';

/**
 * Valeurs plates d'un formulaire de planification → `Schedule` du contrat. Part de la planification
 * EXISTANTE (`previous`) : ce que le formulaire n'édite pas (`device_id`, `timezone`) est gardé, et le
 * JSON Patch n'émet que ce qui a changé. Une valeur vide n'efface pas l'existante.
 */
export function scheduleFromValues(
  values: {
    scheduleType?: unknown;
    cronExpression?: unknown;
    infrastructureId?: unknown;
    timezone?: unknown;
    catchUp?: unknown;
  },
  previous: { type?: string } | undefined | null,
): ContractSchedule {
  if (values.scheduleType !== 'cron') return { type: 'once' };
  const before = cronOf(previous);
  const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
  const infrastructure = text(values.infrastructureId) || before?.infrastructure_id;
  // Un cron existant sans fuseau le reste (le planificateur prend alors le sien) ; un cron NOUVEAU
  // reçoit celui de l'assistant de job.
  const timezone = text(values.timezone) || before?.timezone || (before ? undefined : DEFAULT_TIMEZONE);
  // `last` est le défaut du contrat : on ne l'écrit sur un cron existant que s'il y figurait déjà,
  // pour qu'un enregistrement sans changement de politique n'émette aucune opération de plus.
  const catchUp = isCatchUpPolicy(values.catchUp) ? values.catchUp : before?.catch_up;
  const writeCatchUp =
    catchUp !== undefined && (catchUp !== DEFAULT_CATCH_UP || !before || before.catch_up !== undefined);
  return {
    ...before,
    type: 'cron',
    cron_expression: text(values.cronExpression),
    ...(timezone ? { timezone } : {}),
    ...(infrastructure ? { infrastructure_id: infrastructure } : {}),
    ...(writeCatchUp ? { catch_up: catchUp } : {}),
  };
}

/**
 * `Task` du contrat (union discriminée par `type`). La console la garde OUVERTE : un type ou un champ
 * qu'elle ne connaît pas est conservé tel quel à l'enregistrement (éditeur de graphe, ADR 0102).
 * `JobTask` porte `ref` (le job lancé), `ScriptTask` `script`. Depuis le 2026-10-10, chaque étape peut
 * être reprise : `retries` (0-10) nouvelles tentatives, espacées de `retry_delay_seconds` (10 par défaut).
 */
export type ContractTask = {
  name?: string;
  type?: string;
  depends?: string[];
  description?: string;
  ref?: string;
  script?: string;
  retries?: number;
  retry_delay_seconds?: number;
  timeout_seconds?: number;
  trigger_rule?: 'all_success' | 'all_done' | 'one_failed' | string;
  /**
   * Expression (grammaire fermée des conditions) qui doit être vraie pour que l'étape réussisse : `http`
   * depuis l'ADR 0102 (lit `response.*`), `job` et `script` depuis le 2026-11-05 (ajout au contrat de la
   * console, le backend le pose en parallèle sur `JobTask` / `ScriptTask`).
   */
  success_condition?: string;
  /** ADR 0102 : éventail (gabarit qui rend un tableau JSON), `max_parallel` à la fois. */
  for_each?: string;
  max_parallel?: number;
  lock?: string;
  infrastructure_id?: string;
  device_id?: string;
  /** Où l'éditeur dessine l'étape (`TaskPosition`) ; sans effet sur l'exécution. */
  position?: { x?: number; y?: number };
  [field: string]: unknown;
};

/** `WorkflowInput` (ADR 0102) : un paramètre déclaré, vérifié et complété à chaque lancement. */
export const WORKFLOW_INPUT_TYPES = ['string', 'number', 'boolean', 'json', 'date'] as const;
export type WorkflowInputType = (typeof WORKFLOW_INPUT_TYPES)[number];
export type ContractWorkflowInput = {
  name: string;
  type?: WorkflowInputType | string;
  default?: string;
  description?: string;
  required?: boolean;
  enum?: string[];
};

export type ContractWorkflow = {
  id?: string;
  name?: string;
  description?: string;
  project_id?: string;
  /** Identité d'exécution du workflow (schéma `Workflow` du contrat). */
  identity_id?: string;
  created?: string;
  updated?: string;
  schedule?: ContractSchedule;
  tasks?: ContractTask[];
  labels?: Record<string, string>;
  /** Paramètres déclarés (ADR 0102, 64 au plus). */
  inputs?: ContractWorkflowInput[];
  /** Étapes en vol à la fois dans UN run (1-256, ADR 0102) ; absent : sans plafond. */
  max_parallel_tasks?: number;
  /** Runs actifs du workflow (lot L2) ; au-delà, un lancement manuel reçoit 409. */
  max_active_runs?: number;
  [field: string]: unknown;
};

export const listWorkflows = (
  projectId: string,
  params: { page?: number; size?: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractWorkflow>>({
    url: `/projects/${projectId}/workflows`,
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractWorkflow> => toPage(payload));

export const createWorkflow = (projectId: string, input: ContractWorkflow) =>
  apiFetch<ContractWorkflow>({
    url: `/projects/${projectId}/workflows`,
    method: 'POST',
    data: input,
    resource: 'workflow',
  });

// --- coûts ------------------------------------------------------------------

// Les coûts (`GET /costs`) : features/admin/usage/usage-api.ts (dimensions tenant, projet, job, workflow).

// --- infrastructures d'exécution -------------------------------------------

/** `Infrastructure` du contrat — ce que la console en lit. */
export type ContractInfrastructure = {
  id?: string;
  name?: string;
  type?: string;
  description?: string;
  location?: string;
  country?: string;
  locked?: boolean;
};

/**
 * `GET /infrastructures` (`findInfrastructures`) — tableau nu. Le chantier 12 en a livré une
 * **globale** (`tenant_id` vide), visible de tous les tenants : c'est elle que l'outil MCP
 * `run_job` prend par défaut, et elle que la console prend quand elle est seule.
 */
export const listInfrastructures = (signal?: AbortSignal) =>
  apiFetch<ContractInfrastructure[]>({ url: '/infrastructures', method: 'GET', signal });

// --- catalogues du formulaire de job ----------------------------------------

export type ContractInstanceType = { id?: string; family?: string; cpus?: number; memory?: string };
export type ContractGraph = { id?: string; name?: string; type?: string; owner?: string };

/** `GET /instance-types` — alimente les sélecteurs de ressources du registre de types de job. */
export const listInstanceTypes = (signal?: AbortSignal) =>
  apiFetch<ContractInstanceType[]>({ url: '/instance-types', method: 'GET', signal });

const GRAPHS_PAGE_SIZE = 100;

/**
 * `GET /graphs` — graphes de l'éditeur low-code, choix `definition` du type `lowcode`. TOUTES les pages
 * (`fetchAllPages`, 100 par page) : sans `size`, le serveur n'en rend que 20 (2026-10-31, le contrat déclarait 200),
 * et un graphe au-delà manquait au sélecteur.
 */
export const listGraphs = (signal?: AbortSignal): Promise<NormalizedPage<ContractGraph>> =>
  fetchAllPages((page) =>
    apiFetch<SpringPage<ContractGraph> | ContractGraph[]>({
      url: '/graphs',
      method: 'GET',
      params: { page, size: GRAPHS_PAGE_SIZE },
      signal,
    }),
  );

// --- workflow : détail, statistiques, runs, événements -----------------------

export type ContractWorkflowRun = {
  id?: string;
  workflow_id?: string;
  project_id?: string;
  infrastructure_id?: string;
  name?: string;
  description?: string;
  status?: string;
  owner?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

/**
 * `Event` du contrat. Le legacy (`workflow-run-details.component.ts`) discrimine les événements
 * du run lui-même de ceux d'une étape par `metadata.step` : pas de champ dédié au contrat.
 */
export type ContractEvent = {
  id?: string;
  object_type?: string;
  object_id?: string;
  type?: string;
  message?: string;
  at?: string;
  metadata?: Record<string, unknown>;
};

export const getWorkflow = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflow>({ url: `/workflows/${workflowId}`, method: 'GET', signal });

/** `PATCH /workflows/{workflowId}` — JSON Patch RFC 6902, jamais un PUT complet. */
export const patchWorkflow = (workflowId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractWorkflow>({ url: `/workflows/${workflowId}`, method: 'PATCH', data: operations });

export const deleteWorkflow = (workflowId: string) =>
  apiFetch<void>({ url: `/workflows/${workflowId}`, method: 'DELETE' });

export const getWorkflowStats = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunStats>({ url: `/workflows/${workflowId}/stats`, method: 'GET', signal });

/** Tableau nu au contrat (ni `page` ni `size`) : la pagination de l'écran est en mémoire. */
export const listWorkflowRuns = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRun[]>({ url: `/workflows/${workflowId}/runs`, method: 'GET', signal });

/** Même exigence que pour un job : `WorkflowManager#createRun` refuse un run sans infrastructure (400). */
export const createWorkflowRun = (
  workflowId: string,
  input: { infrastructure_id: string; name?: string; parameters?: string[] },
) =>
  apiFetch<ContractWorkflowRun>({
    url: `/workflows/${workflowId}/runs`,
    method: 'POST',
    data: input,
    resource: 'workflowrun',
  });

export const getWorkflowRun = (workflowId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRun>({
    url: `/workflows/${workflowId}/runs/${runId}`,
    method: 'GET',
    signal,
  });

/** Arrêt d'un run : `replace /status` → `killed`, exactement le `kill()` du legacy. */
export const patchWorkflowRun = (workflowId: string, runId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractWorkflowRun>({
    url: `/workflows/${workflowId}/runs/${runId}`,
    method: 'PATCH',
    data: operations,
  });

export const deleteWorkflowRun = (workflowId: string, runId: string) =>
  apiFetch<void>({ url: `/workflows/${workflowId}/runs/${runId}`, method: 'DELETE' });

export const listWorkflowRunEvents = (workflowId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractEvent[]>({
    url: `/workflows/${workflowId}/runs/${runId}/events`,
    method: 'GET',
    signal,
  });

// --- éditeur bas-code : graphes et génération de code ------------------------

/**
 * Le schéma `Graph` du contrat n'a **aucun champ pour les nœuds et les arêtes** : le legacy les
 * range dans `metadata.flow` (et l'aperçu dans `metadata.preview`), cf.
 * `draw/draw.service.ts#createPatchDraftJob`. On reprend la même convention, faute de mieux —
 * c'est un manque du contrat, signalé dans le rapport de portage.
 */
export type ContractGraphDetail = ContractGraph & {
  description?: string;
  version?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

export const getGraph = (graphId: string, signal?: AbortSignal) =>
  apiFetch<ContractGraphDetail>({ url: `/graphs/${graphId}`, method: 'GET', signal });

export const createGraph = (input: ContractGraphDetail) =>
  apiFetch<ContractGraphDetail>({ url: '/graphs', method: 'POST', data: input, resource: 'graph' });

export const patchGraph = (graphId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractGraphDetail>({ url: `/graphs/${graphId}`, method: 'PATCH', data: operations });

export const deleteGraph = (graphId: string) =>
  apiFetch<void>({ url: `/graphs/${graphId}`, method: 'DELETE' });

/**
 * Le bouton « Exporter » de l'acte 3 — `POST /code?download&source=etl&destination=<langage>`
 * (`downloadCode`), multipart : le DAG low-code en pièce jointe, une archive zip en retour.
 *
 * Le contrat décrit aussi `POST /tasks/actions` (`applyTask`), que le legacy appelait depuis
 * `draw.component.ts`. Mesuré le 2026-09-25 : **le monolithe ne l'expose pas** (404) — cette
 * route était celle du service low-code, jointe directement par l'ancien ingress. Le chemin qui
 * existe est le module `code` → `EtlInterpreter` → low-code `/tasks/actions` : 200, zip de
 * 1 264 octets (`src/code.py` PySpark). C'est donc lui qu'on appelle. `source` vaut `etl`
 * (`EtlInterpreter.isSupported`), `destination` le langage (`LowCodeLanguages`).
 */
export const exportGraphCode = (dag: unknown, language: string) => {
  const form = new FormData();
  form.append('file', new Blob([JSON.stringify(dag)], { type: 'application/json' }), 'dag.json');
  return apiFetch<Blob>({
    url: '/code?download',
    method: 'POST',
    params: { source: 'etl', destination: language },
    body: form,
    responseType: 'blob',
  });
};

// --- gouvernance : rôles, affectations, audit, notifications (acte 7b) -----

export type ContractRole = {
  id?: string;
  name?: string;
  type?: string;
  tenant_id?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown> | null;
};

export type ContractRoleAssignment = {
  id?: string;
  resource_id?: string;
  resource_type?: string;
  principal_type?: string;
  principal_id?: string;
  role_id?: string;
  tenant_id?: string;
  created?: string;
  updated?: string;
};

export type ContractIdentity = {
  id?: string;
  type?: string;
  name?: string;
  description?: string;
  locked?: boolean;
  created?: string;
  updated?: string;
};

/**
 * Forme RÉELLE de `GET /assignments` (média type `roleprincipalassignment`, mesurée le
 * 2026-09-25) : une ligne composite `{assignment, role, principal}`, pas le `RoleAssignment`
 * plat que décrit le contrat. Le `principal` est un `User` ou une `Identity` selon
 * `assignment.principal_type` (`user` | `identity` | `group`). Écart signalé dans J3-13.
 */
export type ContractAssignmentRow = {
  assignment?: ContractRoleAssignment;
  role?: ContractRole;
  principal?: (ContractUser & ContractIdentity) | null;
};

/** `AuditLog` du contrat : à ce jour, uniquement des connexions (`type: 'login'`). */
export type ContractAuditLog = {
  type?: string;
  ip?: string;
  location?: { country?: string; city?: string } | null;
  user?: ContractUser;
  created?: string;
};

/**
 * Notification telle que le backend la porte (`graal.systems.notification.Notification`) :
 * `{icon, to, subject, body, vars}`. Le schéma `Notification` du contrat décrit autre chose
 * (une configuration de canal mail/webhook) — écart signalé. Convention avec le serveur MCP :
 * `icon: 'agent'` et `vars.actor` = l'identité de l'agent (`agent-mcp`).
 */
export type ContractNotification = {
  icon?: string;
  to?: string;
  subject?: string;
  body?: string;
  vars?: Record<string, unknown>;
};

export const listRoles = (signal?: AbortSignal) =>
  apiFetch<ContractRole[]>({ url: '/roles', method: 'GET', signal });

export const getRole = (roleId: string, signal?: AbortSignal) =>
  apiFetch<ContractRole>({ url: `/roles/${roleId}`, method: 'GET', signal });

/** `GET /roles/{id}/permissions` — tableau de motifs (`/*`, `/job/*`, `/project/read`…). */
export const listRolePermissions = (roleId: string, signal?: AbortSignal) =>
  apiFetch<string[]>({ url: `/roles/${roleId}/permissions`, method: 'GET', signal });

export type CreateRoleInput = { name: string; description?: string; type?: string };

export const createRole = (input: CreateRoleInput) =>
  apiFetch<ContractRole>({ url: '/roles', method: 'POST', data: input, resource: 'role' });

export const deleteRole = (roleId: string) => apiFetch<void>({ url: `/roles/${roleId}`, method: 'DELETE' });

/**
 * Le `principal` d'une ligne est lu en base par `RoleManager#principalOf` SANS le masquage de
 * `UserManager` (`password`) ; une Application y garde `remote_application_secret`. Caviardé ici,
 * pour toutes les lectures d'affectations (lot L4, `redact.ts`).
 */
const withoutPrincipalSecrets = (rows: ContractAssignmentRow[] | undefined): ContractAssignmentRow[] =>
  (rows ?? []).map((row) => (row.principal ? { ...row, principal: redact(row.principal) } : row));

const assignmentsOf = (filter: { resourceType: string; resourceId: string }, signal?: AbortSignal) =>
  apiFetch<ContractAssignmentRow[]>({
    url: '/assignments',
    method: 'GET',
    params: { resource_type: filter.resourceType, resource_id: filter.resourceId },
    signal,
  }).then(withoutPrincipalSecrets);

/**
 * Affectations du tenant. Sans filtre, c'est l'appel du legacy (`findRoleAssignments(null, null)`)
 * — et il est **cassé côté backend** :
 *
 * ```
 * GET /api/v1/assignments            → 400 {"code":"UNKNOWN"}
 * journal : RoleManager : Unknown principal type client
 * GET /api/v1/assignments?resource_type=project&resource_id=<id> → 200
 * ```
 *
 * `RoleManager` ne sait résoudre que `user`, `identity` et `group` ; une seule affectation portée
 * par un **client** OAuth (il en existe une sur cette base depuis qu'un runner a été provisionné)
 * fait échouer la liste ENTIÈRE. C'est exactement la situation de l'acte 7b, où `agent-mcp`
 * portera un rôle : l'écran Affectations serait rouge le jour de la démo.
 *
 * Repli, tant que le backend n'est pas corrigé : on interroge **par ressource** (le tenant, puis
 * chaque projet), ce qui répond 200. C'est plus de requêtes et ça ne voit pas les affectations
 * portées par un job ou un workflow — c'est dit à l'écran et dans `docs/handoff/J3-13.md`.
 * Le jour où la liste globale répond, le repli ne se déclenche plus : rien à défaire.
 */
export async function listAssignments(
  filter?: { resourceType: string; resourceId: string } | undefined,
  signal?: AbortSignal,
): Promise<ContractAssignmentRow[]> {
  if (filter) return assignmentsOf(filter, signal);
  try {
    return await apiFetch<ContractAssignmentRow[]>({ url: '/assignments', method: 'GET', signal }).then(
      withoutPrincipalSecrets,
    );
  } catch (error) {
    // 401 : la session est à refaire, le repli n'y changerait rien. 403 (depuis la dette 13 du
    // backend, 2026-10-02 ; c'était un 400 UNAUTHORIZED) : pas le droit sur la liste GLOBALE — le
    // repli par ressource montre ce que l'appelant peut voir, comme avant.
    if (!(error instanceof ApiError) || error.status === 401) throw error;
    const tenantId = getCurrentTenant();
    const projects = await listProjects(signal);
    const scopes = [
      ...(tenantId ? [{ resourceType: 'tenant', resourceId: tenantId }] : []),
      ...projects.items
        .map((project) => project.id)
        .filter((id): id is string => Boolean(id))
        .map((id) => ({ resourceType: 'project', resourceId: id })),
    ];
    const perScope = await Promise.all(
      // Une ressource qui échoue ne doit pas emporter les autres : le repli est déjà une
      // situation dégradée, il ne doit pas en plus être tout-ou-rien.
      scopes.map((scope) => assignmentsOf(scope, signal).catch(() => [] as ContractAssignmentRow[])),
    );
    return perScope.flat();
  }
}

export const createAssignment = (input: ContractRoleAssignment) =>
  apiFetch<ContractRoleAssignment>({
    url: '/assignments',
    method: 'POST',
    data: input,
    resource: 'assignment',
  });

/** La révocation de l'acte 7b : un `DELETE` par affectation (aucune suppression groupée au contrat). */
export const deleteAssignment = (assignmentId: string) =>
  apiFetch<void>({ url: `/assignments/${assignmentId}`, method: 'DELETE' });

export const listAuditLogs = (signal?: AbortSignal) =>
  apiFetch<ContractAuditLog[]>({ url: '/auditlogs', method: 'GET', signal });

/**
 * `GET /identities` — le backend rend `secret` OUVERT à un administrateur (`Views.Internal`,
 * `IdentityManager#findIdentities` → `open`) : caviardé avant le cache (lot L4, `redact.ts`).
 */
export const listIdentities = (signal?: AbortSignal) =>
  apiFetch<ContractIdentity[]>({ url: '/identities', method: 'GET', signal }).then(redactAll);

/** `GET /notifications` — celles de l'utilisateur courant (le backend refuse un jeton machine : 401). */
export const listNotifications = (signal?: AbortSignal) =>
  apiFetch<ContractNotification[]>({ url: '/notifications', method: 'GET', signal });

// --- orchestration (2026-10-10) : tentatives d'étape, backfills, déclencheurs ------------------

/**
 * Les opérations de l'orchestration (`OrchestrationRestApiConfig` du backend) sont déclarées en
 * `application/json` au contrat, sans média `vnd`, et leur routeur ne pose aucun prédicat de média.
 * On nomme quand même ce média en `Accept` : c'est celui que déclare le contrat, et le mock MSW le
 * vérifie. Les écritures partent en `application/json` (aucune `resource`), les éditions en JSON Patch.
 */
const PLAIN_JSON = { Accept: 'application/json' } as const;

/**
 * `WorkflowRunStep` : une tentative d'une étape d'un run de workflow (une étape reprise en a plusieurs ;
 * un élément d'un `for_each` est une ligne `<étape>[i]`). Depuis l'ADR 0102 : `outputs` (ce que la
 * tentative a produit, lu par les gabarits en aval) et `progress` (où en est une étape qui attend).
 */
export type ContractWorkflowRunStep = {
  task_name?: string;
  attempt?: number;
  job_id?: string;
  job_run_id?: string;
  status?: 'starting' | 'running' | 'succeeded' | 'failed' | 'skipped' | string;
  error?: string;
  outputs?: Record<string, unknown>;
  progress?: string;
  created?: string;
  updated?: string;
};

/** `GET /workflows/{workflowId}/runs/{runId}/steps` (`findWorkflowRunSteps`) — tableau nu. */
export const listWorkflowRunSteps = (workflowId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRunStep[]>({
    url: `/workflows/${workflowId}/runs/${runId}/steps`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `WorkflowStepDecision` : la décision sur une étape `approval` qui attend. */
export type ContractWorkflowStepDecision = { approved: boolean; comment?: string };

/**
 * `decideWorkflowRunStep` (ADR 0102) — 200 avec la tentative décidée ; 409 `workflow_step_not_waiting`
 * quand l'étape n'attend pas de décision, 403 hors des `approvers`. Corps en `application/json`.
 */
export const decideWorkflowRunStep = (
  workflowId: string,
  runId: string,
  taskName: string,
  decision: ContractWorkflowStepDecision,
) =>
  apiFetch<ContractWorkflowRunStep>({
    url: `/workflows/${workflowId}/runs/${runId}/steps/${encodeURIComponent(taskName)}/decision`,
    method: 'POST',
    data: decision,
    headers: PLAIN_JSON,
  });

/** `WorkflowValidation` : `valid`, les raisons du refus, et les étapes par profondeur. */
export type ContractWorkflowValidation = { valid?: boolean; errors?: string[]; levels?: string[][] };

/**
 * `validateWorkflow` (ADR 0102) — la validation complète d'une définition, SANS écriture : toujours 200
 * quand le projet se lit. L'éditeur de graphe l'appelle (débouncé) à chaque modification.
 */
export const validateWorkflow = (projectId: string, workflow: ContractWorkflow, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowValidation>({
    url: `/projects/${projectId}/workflows/validate`,
    method: 'POST',
    data: workflow,
    headers: PLAIN_JSON,
    signal,
  });

/** `WorkflowRevision` (ADR 0102 §6) : une définition enregistrée ; `definition` seulement à la lecture d'UNE révision. */
export type ContractWorkflowRevision = {
  workflow_id?: string;
  revision?: number;
  created?: string;
  author?: string;
  name?: string;
  tasks_count?: number;
  definition?: ContractWorkflow;
};

/** `findWorkflowRevisions` — les plus récentes d'abord, sans leur définition ; même droit que lire le workflow. */
export const listWorkflowRevisions = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRevision[]>({
    url: `/workflows/${workflowId}/revisions`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `findWorkflowRevision` — une révision avec sa définition (un `Workflow`). */
export const getWorkflowRevision = (workflowId: string, revision: number, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRevision>({
    url: `/workflows/${workflowId}/revisions/${revision}`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

export type BackfillKind = 'job' | 'workflow';

/** `Backfill` : le rejeu d'une planification cron sur un intervalle passé, un run par échéance. */
export type ContractBackfill = {
  id?: string;
  kind?: BackfillKind;
  target_id?: string;
  start?: string;
  end?: string;
  infrastructure_id?: string;
  device_id?: string;
  max_parallel?: number;
  status?: 'running' | 'complete' | 'cancelled' | string;
  total?: number;
  pending?: number;
  launched?: number;
  succeeded?: number;
  failed?: number;
  cancelled?: number;
  created_by?: string;
  created?: string;
  updated?: string;
};

/** Corps de `POST …/backfills` : `end` ne doit pas être dans le futur, `max_parallel` de 1 à 5. */
export type CreateBackfillInput = {
  start: string;
  end: string;
  max_parallel: number;
  infrastructure_id?: string;
};

const backfillsUrl = (kind: BackfillKind, targetId: string) => `/${kind}s/${targetId}/backfills`;

/** `findJobBackfills` / `findWorkflowBackfills` — du plus récent au plus ancien. */
export const listBackfills = (kind: BackfillKind, targetId: string, signal?: AbortSignal) =>
  apiFetch<ContractBackfill[]>({
    url: backfillsUrl(kind, targetId),
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `createJobBackfill` / `createWorkflowBackfill` — 201, ou 400 `BACKFILL_INVALID` / `BACKFILL_OVERLAP`. */
export const createBackfill = (kind: BackfillKind, targetId: string, input: CreateBackfillInput) =>
  apiFetch<ContractBackfill>({
    url: backfillsUrl(kind, targetId),
    method: 'POST',
    data: input,
    headers: PLAIN_JSON,
  });

/**
 * `cancelJobBackfill` / `cancelWorkflowBackfill` — 202 avec le backfill `cancelled` en corps ; le
 * client ne lit pas le corps d'un 202 (`readBody`) : l'écran relit la liste.
 */
export const cancelBackfill = (kind: BackfillKind, targetId: string, backfillId: string) =>
  apiFetch<ContractBackfill | undefined>({
    url: `${backfillsUrl(kind, targetId)}/${backfillId}`,
    method: 'DELETE',
    headers: PLAIN_JSON,
  });

export const TRIGGER_TYPES = ['run_completed', 'object_created', 'webhook'] as const;
export type TriggerType = (typeof TRIGGER_TYPES)[number];
export const TRIGGER_END_STATUSES = ['complete', 'failed', 'killed'] as const;
export type TriggerEndStatus = (typeof TRIGGER_END_STATUSES)[number];

/** `Trigger` du contrat (ADR 0046). `type` est immuable ; `secret` n'est rendu qu'à la création et à la rotation. */
export type ContractTrigger = {
  id?: string;
  project_id?: string;
  name?: string;
  description?: string;
  enabled?: boolean;
  type?: TriggerType | string;
  target_kind?: BackfillKind;
  target_id?: string;
  infrastructure_id?: string;
  device_id?: string;
  source_kind?: 'job' | 'workflow' | 'bucket';
  source_id?: string;
  statuses?: TriggerEndStatus[];
  prefix?: string;
  secret?: string;
  /** webhook : l'URL PUBLIQUE à appeler (`GRAAL_TRIGGERS_PUBLIC_URL` côté API ; défaut : la console). */
  hook_url?: string;
  owner?: string;
  created?: string;
  updated?: string;
  last_fired_at?: string;
};

/** `TriggerEvent` : un événement vu par un déclencheur ; il lance au plus un run. */
export type ContractTriggerEvent = {
  event_key?: string;
  status?: 'pending' | 'fired' | 'failed' | 'duplicate' | string;
  run_id?: string;
  detail?: string;
  created?: string;
};

/**
 * Le secret d'un webhook ne doit jamais entrer dans le cache (règle de l'aire Accès, `redact.ts`) :
 * toute LECTURE est caviardée. La création et la rotation, elles, le rendent à l'appelant, qui le
 * garde dans l'état local d'un seul écran (`TriggerSecretReveal`).
 */
export const listTriggers = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractTrigger[]>({
    url: `/projects/${projectId}/triggers`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  }).then(redactAll);

export const getTrigger = (triggerId: string, signal?: AbortSignal) =>
  apiFetch<ContractTrigger>({
    url: `/triggers/${triggerId}`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  }).then(redact);

/** `createTrigger` — 201 ; pour un webhook, le corps porte `secret` en clair, UNE fois. */
export const createTrigger = (projectId: string, input: ContractTrigger) =>
  apiFetch<ContractTrigger>({
    url: `/projects/${projectId}/triggers`,
    method: 'POST',
    data: input,
    headers: PLAIN_JSON,
  });

/** `updateTrigger` — JSON Patch : activer ou couper = `replace /enabled`. */
export const patchTrigger = (triggerId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractTrigger>({
    url: `/triggers/${triggerId}`,
    method: 'PATCH',
    data: operations,
    headers: PLAIN_JSON,
  }).then(redact);

/** `deleteTriggerById` — 202 sans corps. */
export const deleteTrigger = (triggerId: string) =>
  apiFetch<void>({ url: `/triggers/${triggerId}`, method: 'DELETE', headers: PLAIN_JSON });

/** `findTriggerEvents` — les derniers événements, du plus récent au plus ancien. */
export const listTriggerEvents = (triggerId: string, signal?: AbortSignal) =>
  apiFetch<ContractTriggerEvent[]>({
    url: `/triggers/${triggerId}/events`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `rotateTriggerSecret` — rend le déclencheur avec son NOUVEAU secret, une fois ; l'ancien ne signe plus rien. */
export const rotateTriggerSecret = (triggerId: string) =>
  apiFetch<ContractTrigger>({ url: `/triggers/${triggerId}/secret`, method: 'POST', headers: PLAIN_JSON });
