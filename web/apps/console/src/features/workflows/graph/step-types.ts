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
 * The 12 step types of a workflow (contract `Task`, ADR 0102) and the declarative description of their
 * own fields. The editor's side panel, local validation and conversion to the contract
 * are derived from this single table.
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

/** Groups of the palette: launch, control the flow, call an external service. */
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
 * Milestones of pre-editor workflows (`start`, `end`, set by the old wizard): the engine goes
 * through them without launching anything. They read with a name and an icon, but are neither in the palette
 * nor editable.
 */
export const MARKER_TYPES = ['start', 'end'] as const;
export type MarkerType = (typeof MARKER_TYPES)[number];
export const isMarkerType = (value: unknown): value is MarkerType =>
  typeof value === 'string' && (MARKER_TYPES as readonly string[]).includes(value);
export const MARKER_ICONS: Record<MarkerType, LucideIcon> = { start: CirclePlayIcon, end: FlagIcon };

/** The label of a step type: editor type, milestone, or unknown type named as is. */
export const stepTypeLabel = (t: TFunction, type: string | undefined): string =>
  isStepType(type)
    ? t(`workflowEditor.types.${type}`)
    : isMarkerType(type)
      ? t(`workflowEditor.markers.${type}`)
      : t('workflowEditor.typeUnknown', { type: type ?? '—' });

/** Hue of the icon of a type (tokens only). */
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

/** The project lists a field can offer (otherwise: a text field). */
export type OptionSource =
  | 'jobs'
  | 'workflows'
  | 'httpConnections'
  | 'endpoints'
  | 'ragIndexes'
  | 'buckets'
  | 'infrastructures'
  | 'devices'
  /** The models of the LLM gateway (`GET /llm/v1/models`): the `model` of a step with provider `llm`. */
  | 'llmModels';

/**
 * How a contract value becomes a form value (and conversely):
 * `text` string, `int`/`number` number, `bool` boolean, `lines` script (one line per entry),
 * `list` array of strings, `intList` array of integers typed as strings, `mapList` string → string object
 * typed as `key=value` lines (the patterns' `keyvalue` field does not add a first pair).
 */
export type Codec = 'text' | 'int' | 'number' | 'bool' | 'lines' | 'list' | 'intList' | 'mapList';

/** Keys of the type-specific fields (labels `workflowEditor.fields.<key>`). */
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
  /** Key of the label (and of the help text); `contractKey` when the contract field has another name. */
  key: FieldKey;
  contractKey?: string;
  kind: FieldKind;
  codec: Codec;
  required?: boolean;
  /** Allowed values (select) — labels `workflowEditor.enums.<value>` when they exist, otherwise the value. */
  enumValues?: readonly string[];
  /** A project list (select) when a query exists; otherwise a text field. */
  source?: OptionSource;
  /** Field that accepts `{{ … }}` templates (inline help and reference insertion). */
  template?: boolean;
  /** Expression of the closed grammar (`steps.x.status`…): its references are checked too. */
  expression?: boolean;
  /** Help text of another key (`workflowEditor.help.<key>`) when the same field reads differently per type. */
  helpKey?: keyof typeof workflowEditorFr.help;
  min?: number;
  max?: number;
  maxLength?: number;
  rows?: number;
  placeholder?: string;
  visibleWhen?: (task: ContractTask) => boolean;
};

/** The contract key name of a field. */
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
 * Success condition of a step that launches a run (`JobTask` / `ScriptTask`, 2026-11-05): same input
 * as that of an `http` step (closed grammar, 1,024 characters), read on the results the run
 * published (`GRAAL_RUN_RESULTS`) rather than on an HTTP response.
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

/** Fields specific to each type, in panel order. */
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
    // Gateway: the list of its models; OpenAI-compatible or KServe server: a free name.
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
    // Four eyes (ADR 0102 §6): the one who launched the run cannot decide the step (403).
    { key: 'forbid_self_approval', kind: 'switch', codec: 'bool' },
  ],
};

/** The steps that are retried: those that launch a run or call a service. */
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
/** `for_each` does not exist on an approval, a milestone, a condition or an error (ADR 0102 §3). */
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
/** A step that runs on a target (infrastructure or device): job and script. */
export const TARGET_TYPES: readonly string[] = ['job', 'script'];
/** A long wait (sensor, approval) can last 7 days; the others 24 h. */
export const LONG_TIMEOUT_TYPES: readonly string[] = ['wait', 'approval'];

/** The shape of a new step of each type: what makes it valid or nearly so. */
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

/** The fields specific to the type of a step (none for an unknown type, kept as is). */
export const fieldsOf = (type: string | undefined): StepField[] =>
  isStepType(type) ? STEP_FIELDS[type] : [];

/** The visible fields of a step, according to its provider, sensor or action. */
export const visibleFieldsOf = (task: ContractTask): StepField[] =>
  fieldsOf(task.type).filter((field) => !field.visibleWhen || field.visibleWhen(task));

/** The fields that have a help text (`workflowEditor.help.<key>`). */
export const hasHelp = (key: FieldKey): key is FieldKey & keyof typeof workflowEditorFr.help =>
  key in workflowEditorFr.help;
/** The enum values that have a translated label (`workflowEditor.enums.<value>`). */
export const hasEnumLabel = (value: string): value is keyof typeof workflowEditorFr.enums =>
  value in workflowEditorFr.enums;
