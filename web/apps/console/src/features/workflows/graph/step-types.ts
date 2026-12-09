// SPDX-License-Identifier: Apache-2.0
import {
  BookOpenIcon,
  BotIcon,
  BrainCircuitIcon,
  CircleDotIcon,
  CirclePlayIcon,
  FileCodeIcon,
  FlagIcon,
  GlobeIcon,
  OctagonXIcon,
  PlayIcon,
  RadarIcon,
  SplitIcon,
  TimerIcon,
  UserCheckIcon,
  WorkflowIcon,
  type LucideIcon,
} from 'lucide-react';
import type { TFunction } from 'i18next';
import type { ContractTask } from '@/api/contract';
import type { FieldKind } from '@/components/patterns';
import { workflowEditorFr } from '@/i18n/locales/workflow-editor.fr';

/**
 * Les 12 types d'étape d'un workflow (contrat `Task`, ADR 0102) et la description déclarative de leurs
 * champs propres. Le panneau latéral de l'éditeur, la validation locale et la conversion vers le contrat
 * sont dérivés de cette seule table.
 */
export const STEP_TYPES = [
  'job',
  'script',
  'workflow',
  'condition',
  'time',
  'error',
  'http',
  'agent',
  'inference',
  'catalog',
  'wait',
  'approval',
] as const;
export type StepType = (typeof STEP_TYPES)[number];

export const isStepType = (value: unknown): value is StepType =>
  typeof value === 'string' && (STEP_TYPES as readonly string[]).includes(value);

/** Groupes de la palette : lancer, contrôler le flot, appeler un service externe. */
export const PALETTE_GROUPS: { id: 'run' | 'flow' | 'call'; types: StepType[] }[] = [
  { id: 'run', types: ['job', 'script', 'workflow'] },
  { id: 'flow', types: ['condition', 'time', 'wait', 'approval', 'error'] },
  { id: 'call', types: ['http', 'agent', 'inference', 'catalog'] },
];

export const STEP_ICONS: Record<StepType, LucideIcon> = {
  job: PlayIcon,
  script: FileCodeIcon,
  workflow: WorkflowIcon,
  condition: SplitIcon,
  time: TimerIcon,
  error: OctagonXIcon,
  http: GlobeIcon,
  agent: BotIcon,
  inference: BrainCircuitIcon,
  catalog: BookOpenIcon,
  wait: RadarIcon,
  approval: UserCheckIcon,
};
export const UNKNOWN_STEP_ICON = CircleDotIcon;

/**
 * Jalons des workflows d'avant l'éditeur (`start`, `end`, posés par l'ancien assistant) : le moteur les
 * traverse sans rien lancer. Ils se lisent avec un nom et une icône, mais ne sont ni dans la palette ni éditables.
 */
export const MARKER_TYPES = ['start', 'end'] as const;
export type MarkerType = (typeof MARKER_TYPES)[number];
export const isMarkerType = (value: unknown): value is MarkerType =>
  typeof value === 'string' && (MARKER_TYPES as readonly string[]).includes(value);
export const MARKER_ICONS: Record<MarkerType, LucideIcon> = { start: CirclePlayIcon, end: FlagIcon };

/** Le libellé d'un type d'étape : type de l'éditeur, jalon, ou type inconnu nommé tel quel. */
export const stepTypeLabel = (t: TFunction, type: string | undefined): string =>
  isStepType(type)
    ? t(`workflowEditor.types.${type}`)
    : isMarkerType(type)
      ? t(`workflowEditor.markers.${type}`)
      : t('workflowEditor.typeUnknown', { type: type ?? '—' });

/** Teinte de l'icône d'un type (tokens uniquement). */
export const STEP_TONES: Record<StepType, string> = {
  job: 'bg-primary-subtle text-primary-text',
  script: 'bg-primary-subtle text-primary-text',
  workflow: 'bg-primary-subtle text-primary-text',
  condition: 'bg-scheduled-subtle text-scheduled-text',
  time: 'bg-scheduled-subtle text-scheduled-text',
  wait: 'bg-scheduled-subtle text-scheduled-text',
  approval: 'bg-warning-subtle text-warning-text',
  error: 'bg-danger-subtle text-danger-text',
  http: 'bg-info-subtle text-info-text',
  agent: 'bg-agent-subtle text-agent-text',
  inference: 'bg-info-subtle text-info-text',
  catalog: 'bg-success-subtle text-success-text',
};

/** Les listes du projet qu'un champ peut proposer (sinon : un champ texte). */
export type OptionSource =
  | 'jobs'
  | 'workflows'
  | 'httpConnections'
  | 'endpoints'
  | 'ragIndexes'
  | 'buckets'
  | 'infrastructures'
  | 'devices'
  /** Les modèles de la passerelle LLM (`GET /llm/v1/models`) : le `model` d'une étape au fournisseur `llm`. */
  | 'llmModels';

/**
 * Comment une valeur du contrat devient une valeur de formulaire (et inversement) :
 * `text` chaîne, `int`/`number` nombre, `bool` booléen, `lines` script (une ligne par entrée),
 * `list` tableau de chaînes, `intList` tableau d'entiers saisi en chaînes, `mapList` objet chaîne → chaîne
 * saisi en lignes `clé=valeur` (le champ `keyvalue` des patterns n'ajoute pas de première paire).
 */
export type Codec = 'text' | 'int' | 'number' | 'bool' | 'lines' | 'list' | 'intList' | 'mapList';

/** Clés des champs propres aux types (libellés `workflowEditor.fields.<clé>`). */
export const FIELD_KEYS = [
  'ref',
  'workflowRef',
  'parameters',
  'script',
  'expression',
  'duration_seconds',
  'until',
  'message',
  'connection_id',
  'url',
  'method',
  'path',
  'query',
  'headers',
  'body',
  'content_type',
  'expected_status',
  'success_condition',
  'provider',
  'prompt',
  'system',
  'model',
  'rag_index_id',
  'output_format',
  'temperature',
  'max_tokens',
  'poll_interval_seconds',
  'endpoint_id',
  'operation',
  'input',
  'action',
  'pipeline',
  'wait',
  'entity',
  'entity_type',
  'max_failures',
  'upstream',
  'sensor',
  'condition',
  'bucket_id',
  'prefix',
  'min_count',
  'job_id',
  'workflow_id',
  'since',
  'poke_interval_seconds',
  'soft_fail',
  'approvers',
  'on_timeout',
  'forbid_self_approval',
] as const;
export type FieldKey = (typeof FIELD_KEYS)[number];

export type StepField = {
  /** Clé du libellé (et du texte d'aide) ; `contractKey` quand le champ du contrat porte un autre nom. */
  key: FieldKey;
  contractKey?: string;
  kind: FieldKind;
  codec: Codec;
  required?: boolean;
  /** Valeurs permises (select) — libellés `workflowEditor.enums.<valeur>` quand ils existent, sinon la valeur. */
  enumValues?: readonly string[];
  /** Une liste du projet (select) quand une requête existe ; sinon un champ texte. */
  source?: OptionSource;
  /** Champ qui accepte les gabarits `{{ … }}` (aide en ligne et insertion de références). */
  template?: boolean;
  /** Expression de la grammaire fermée (`steps.x.status`…) : ses références sont vérifiées aussi. */
  expression?: boolean;
  /** Texte d'aide d'une autre clé (`workflowEditor.help.<clé>`) quand le même champ se lit autrement selon le type. */
  helpKey?: keyof typeof workflowEditorFr.help;
  min?: number;
  max?: number;
  maxLength?: number;
  rows?: number;
  placeholder?: string;
  visibleWhen?: (task: ContractTask) => boolean;
};

/** Le nom de la clé du contrat d'un champ. */
export const contractKeyOf = (field: StepField): string => field.contractKey ?? field.key;

const when =
  (key: string, ...values: string[]) =>
  (task: ContractTask): boolean =>
    values.includes(String(task[key] ?? ''));

const AGENT_PROVIDERS = ['llm', 'a2a'] as const;
const INFERENCE_PROVIDERS = ['endpoint', 'llm', 'openai', 'kserve_v2'] as const;
const CATALOG_ACTIONS = ['run_ingestion', 'get_entity', 'check_quality', 'add_lineage'] as const;
const SENSORS = ['http', 'object', 'run'] as const;
export const HTTP_METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD'] as const;
export const TRIGGER_RULES = ['all_success', 'all_done', 'one_failed'] as const;

const parameters: StepField = {
  key: 'parameters',
  kind: 'list',
  codec: 'list',
  template: true,
  placeholder: 'region={{ item }}',
};

/**
 * Condition de succès d'une étape qui lance un run (`JobTask` / `ScriptTask`, 2026-11-05) : même saisie
 * que celle d'une étape `http` (grammaire fermée, 1 024 caractères), lue sur les résultats que le run
 * a publiés (`GRAAL_RUN_RESULTS`) plutôt que sur une réponse HTTP.
 */
const runSuccessCondition: StepField = {
  key: 'success_condition',
  kind: 'textarea',
  codec: 'text',
  expression: true,
  maxLength: 1024,
  rows: 2,
  placeholder: 'outputs.rows > 0',
  helpKey: 'success_condition_run',
};

/** Champs propres à chaque type, dans l'ordre du panneau. */
export const STEP_FIELDS: Record<StepType, StepField[]> = {
  job: [
    { key: 'ref', kind: 'select', codec: 'text', required: true, source: 'jobs' },
    parameters,
    runSuccessCondition,
  ],
  script: [
    { key: 'script', kind: 'script', codec: 'lines', required: true, rows: 6 },
    parameters,
    runSuccessCondition,
  ],
  workflow: [
    {
      key: 'workflowRef',
      contractKey: 'ref',
      kind: 'select',
      codec: 'text',
      required: true,
      source: 'workflows',
    },
    parameters,
  ],
  condition: [
    {
      key: 'expression',
      kind: 'textarea',
      codec: 'text',
      required: true,
      expression: true,
      maxLength: 1024,
      rows: 3,
      placeholder: 'steps.extract.outputs.rows > 0',
    },
  ],
  time: [
    { key: 'duration_seconds', kind: 'number', codec: 'int', min: 0, max: 604_800 },
    { key: 'until', kind: 'text', codec: 'text', placeholder: '2026-11-04T06:00:00Z' },
  ],
  error: [{ key: 'message', kind: 'textarea', codec: 'text', maxLength: 4096, rows: 3 }],
  http: [
    { key: 'connection_id', kind: 'select', codec: 'text', source: 'httpConnections' },
    { key: 'url', kind: 'text', codec: 'text', maxLength: 2048, placeholder: 'https://api.example.org/v1' },
    { key: 'method', kind: 'select', codec: 'text', enumValues: HTTP_METHODS },
    { key: 'path', kind: 'text', codec: 'text', template: true, maxLength: 2048, placeholder: '/records' },
    { key: 'query', kind: 'list', codec: 'mapList', template: true },
    { key: 'headers', kind: 'list', codec: 'mapList', template: true },
    { key: 'body', kind: 'textarea', codec: 'text', template: true, maxLength: 65_536, rows: 4 },
    { key: 'content_type', kind: 'text', codec: 'text', placeholder: 'application/json' },
    { key: 'expected_status', kind: 'list', codec: 'intList', placeholder: '200' },
    {
      key: 'success_condition',
      kind: 'textarea',
      codec: 'text',
      expression: true,
      maxLength: 1024,
      rows: 2,
      placeholder: 'response.body.total > 0',
    },
  ],
  agent: [
    { key: 'provider', kind: 'select', codec: 'text', enumValues: AGENT_PROVIDERS },
    { key: 'prompt', kind: 'textarea', codec: 'text', required: true, template: true, maxLength: 32_768 },
    {
      key: 'system',
      kind: 'textarea',
      codec: 'text',
      template: true,
      maxLength: 32_768,
      rows: 2,
      visibleWhen: (task) => (task['provider'] ?? 'llm') === 'llm',
    },
    {
      key: 'model',
      kind: 'text',
      codec: 'text',
      source: 'llmModels',
      placeholder: 'mistral-small',
      visibleWhen: (task) => (task['provider'] ?? 'llm') === 'llm',
    },
    {
      key: 'rag_index_id',
      kind: 'select',
      codec: 'text',
      source: 'ragIndexes',
      visibleWhen: (task) => (task['provider'] ?? 'llm') === 'llm',
    },
    {
      key: 'output_format',
      kind: 'select',
      codec: 'text',
      enumValues: ['text', 'json'],
      visibleWhen: (task) => (task['provider'] ?? 'llm') === 'llm',
    },
    {
      key: 'temperature',
      kind: 'number',
      codec: 'number',
      min: 0,
      max: 2,
      visibleWhen: (task) => (task['provider'] ?? 'llm') === 'llm',
    },
    {
      key: 'max_tokens',
      kind: 'number',
      codec: 'int',
      min: 1,
      max: 32_768,
      visibleWhen: (task) => (task['provider'] ?? 'llm') === 'llm',
    },
    {
      key: 'connection_id',
      kind: 'select',
      codec: 'text',
      source: 'httpConnections',
      visibleWhen: when('provider', 'a2a'),
    },
    { key: 'path', kind: 'text', codec: 'text', placeholder: '/', visibleWhen: when('provider', 'a2a') },
    {
      key: 'poll_interval_seconds',
      kind: 'number',
      codec: 'int',
      min: 5,
      max: 3600,
      visibleWhen: when('provider', 'a2a'),
    },
  ],
  inference: [
    { key: 'provider', kind: 'select', codec: 'text', required: true, enumValues: INFERENCE_PROVIDERS },
    {
      key: 'endpoint_id',
      kind: 'select',
      codec: 'text',
      source: 'endpoints',
      visibleWhen: when('provider', 'endpoint'),
    },
    {
      key: 'connection_id',
      kind: 'select',
      codec: 'text',
      source: 'httpConnections',
      visibleWhen: when('provider', 'openai', 'kserve_v2'),
    },
    // Passerelle : la liste de ses modèles ; serveur compatible OpenAI ou KServe : un nom libre.
    {
      key: 'model',
      kind: 'text',
      codec: 'text',
      source: 'llmModels',
      visibleWhen: when('provider', 'llm'),
    },
    {
      key: 'model',
      kind: 'text',
      codec: 'text',
      visibleWhen: when('provider', 'openai', 'kserve_v2'),
    },
    {
      key: 'operation',
      kind: 'select',
      codec: 'text',
      enumValues: ['chat', 'embeddings', 'completions'],
      visibleWhen: when('provider', 'llm', 'openai'),
    },
    {
      key: 'prompt',
      kind: 'textarea',
      codec: 'text',
      template: true,
      maxLength: 32_768,
      rows: 3,
      visibleWhen: when('provider', 'llm', 'openai'),
    },
    { key: 'input', kind: 'textarea', codec: 'text', template: true, maxLength: 1_048_576, rows: 4 },
  ],
  catalog: [
    { key: 'provider', kind: 'select', codec: 'text', enumValues: ['openmetadata'] },
    { key: 'connection_id', kind: 'select', codec: 'text', required: true, source: 'httpConnections' },
    { key: 'action', kind: 'select', codec: 'text', required: true, enumValues: CATALOG_ACTIONS },
    {
      key: 'pipeline',
      kind: 'text',
      codec: 'text',
      template: true,
      visibleWhen: when('action', 'run_ingestion'),
    },
    { key: 'wait', kind: 'switch', codec: 'bool', visibleWhen: when('action', 'run_ingestion') },
    {
      key: 'entity',
      kind: 'text',
      codec: 'text',
      template: true,
      placeholder: 'warehouse.conso.public.eco2mix',
      visibleWhen: when('action', 'get_entity', 'check_quality', 'add_lineage'),
    },
    {
      key: 'entity_type',
      kind: 'select',
      codec: 'text',
      enumValues: ['table', 'topic', 'dashboard', 'pipeline', 'mlmodel', 'container'],
      visibleWhen: when('action', 'get_entity', 'check_quality', 'add_lineage'),
    },
    {
      key: 'max_failures',
      kind: 'number',
      codec: 'int',
      min: 0,
      visibleWhen: when('action', 'check_quality'),
    },
    {
      key: 'upstream',
      kind: 'list',
      codec: 'list',
      template: true,
      visibleWhen: when('action', 'add_lineage'),
    },
    {
      key: 'poll_interval_seconds',
      kind: 'number',
      codec: 'int',
      min: 5,
      max: 3600,
      visibleWhen: when('action', 'run_ingestion'),
    },
  ],
  wait: [
    { key: 'sensor', kind: 'select', codec: 'text', required: true, enumValues: SENSORS },
    {
      key: 'connection_id',
      kind: 'select',
      codec: 'text',
      source: 'httpConnections',
      visibleWhen: when('sensor', 'http'),
    },
    { key: 'url', kind: 'text', codec: 'text', visibleWhen: when('sensor', 'http') },
    { key: 'path', kind: 'text', codec: 'text', template: true, visibleWhen: when('sensor', 'http') },
    {
      key: 'condition',
      kind: 'textarea',
      codec: 'text',
      expression: true,
      maxLength: 1024,
      rows: 2,
      placeholder: 'response.status == 200',
      visibleWhen: when('sensor', 'http'),
    },
    {
      key: 'bucket_id',
      kind: 'select',
      codec: 'text',
      source: 'buckets',
      visibleWhen: when('sensor', 'object'),
    },
    {
      key: 'prefix',
      kind: 'text',
      codec: 'text',
      template: true,
      placeholder: 'meteo/{{ run.logical_date }}/',
      visibleWhen: when('sensor', 'object'),
    },
    { key: 'min_count', kind: 'number', codec: 'int', min: 1, visibleWhen: when('sensor', 'object') },
    { key: 'job_id', kind: 'select', codec: 'text', source: 'jobs', visibleWhen: when('sensor', 'run') },
    {
      key: 'workflow_id',
      kind: 'select',
      codec: 'text',
      source: 'workflows',
      visibleWhen: when('sensor', 'run'),
    },
    {
      key: 'since',
      kind: 'text',
      codec: 'text',
      placeholder: 'run_start',
      visibleWhen: when('sensor', 'run'),
    },
    { key: 'poke_interval_seconds', kind: 'number', codec: 'int', min: 10, max: 3600 },
    { key: 'soft_fail', kind: 'switch', codec: 'bool' },
  ],
  approval: [
    { key: 'message', kind: 'textarea', codec: 'text', template: true, maxLength: 4096, rows: 3 },
    { key: 'approvers', kind: 'list', codec: 'list' },
    { key: 'on_timeout', kind: 'select', codec: 'text', enumValues: ['fail', 'approve', 'skip'] },
    // Quatre yeux (ADR 0102 §6) : le lanceur du run ne peut pas décider l'étape (403).
    { key: 'forbid_self_approval', kind: 'switch', codec: 'bool' },
  ],
};

/** Les étapes qui se reprennent : celles qui lancent un run ou appellent un service. */
export const RETRIABLE_TYPES: readonly string[] = [
  'job',
  'script',
  'workflow',
  'http',
  'agent',
  'inference',
  'catalog',
  'wait',
];
/** `for_each` n'existe pas sur une approbation, un jalon, une condition ni une erreur (ADR 0102 §3). */
export const FAN_OUT_TYPES: readonly string[] = [
  'job',
  'script',
  'workflow',
  'time',
  'http',
  'agent',
  'inference',
  'catalog',
  'wait',
];
/** Une étape qui tourne sur une cible (infrastructure ou device) : job et script. */
export const TARGET_TYPES: readonly string[] = ['job', 'script'];
/** Une attente longue (capteur, approbation) peut durer 7 jours ; les autres 24 h. */
export const LONG_TIMEOUT_TYPES: readonly string[] = ['wait', 'approval'];

/** La forme d'une étape neuve de chaque type : ce qui la rend valide ou presque. */
export const STEP_DEFAULTS: Record<StepType, Record<string, unknown>> = {
  job: {},
  script: { script: '' },
  workflow: {},
  condition: { expression: '' },
  time: { duration_seconds: 60 },
  error: {},
  http: { method: 'GET' },
  agent: { provider: 'llm', prompt: '' },
  inference: { provider: 'llm', operation: 'chat' },
  catalog: { provider: 'openmetadata', action: 'get_entity' },
  wait: { sensor: 'object', min_count: 1 },
  approval: { on_timeout: 'fail' },
};

/** Les champs propres au type d'une étape (aucun pour un type inconnu, gardé tel quel). */
export const fieldsOf = (type: string | undefined): StepField[] =>
  isStepType(type) ? STEP_FIELDS[type] : [];

/** Les champs visibles d'une étape, selon son fournisseur, son capteur ou son action. */
export const visibleFieldsOf = (task: ContractTask): StepField[] =>
  fieldsOf(task.type).filter((field) => !field.visibleWhen || field.visibleWhen(task));

/** Les champs qui ont un texte d'aide (`workflowEditor.help.<clé>`). */
export const hasHelp = (key: FieldKey): key is FieldKey & keyof typeof workflowEditorFr.help =>
  key in workflowEditorFr.help;
/** Les valeurs d'énumération qui ont un libellé traduit (`workflowEditor.enums.<valeur>`). */
export const hasEnumLabel = (value: string): value is keyof typeof workflowEditorFr.enums =>
  value in workflowEditorFr.enums;
