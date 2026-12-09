// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { PreconditionError } from '../api/errors.ts';
import { JSON_MEDIA, MEDIA } from '../api/media.ts';
import { isSecretKey } from '../api/redact.ts';
import { recipientsFor } from '../notify.ts';
import { catchUpShape, CRON, readableOutputs } from './orchestration.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import {
  id,
  isoDate,
  items,
  notification,
  NOTIFY_OPERATIONS,
  pick,
  resolveIdentity,
  resolveInfrastructure,
} from './shared.ts';

/**
 * Écrire, valider et piloter un workflow complet (ADR 0102) : `validate_workflow` (lecture, sans
 * effet), `get_workflow_revisions` (lecture des révisions, §6), `create_workflow`, `update_workflow`
 * (apply par nom, idempotent) et `decide_workflow_step` (décision sur une étape `approval`, notifiée,
 * non destructive).
 *
 * Le schéma d'entrée décrit TOUS les types d'étape du contrat (`Task` et ses 14 sous-types), en objets
 * stricts : un champ inconnu est refusé au lieu d'être retiré en silence. Les contrôles croisés bon
 * marché (noms uniques, dépendances connues, cycle, « exactement un de », paramètres) se font avant le
 * réseau ; le reste (gabarits, ancêtres cités, droits sur les références) est le travail de graal-api.
 */

const LABELS = { 'graal.systems/created-by': 'agent', 'graal.systems/agent': 'agent-mcp' };

// eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
const CONTROL = /[\u0000-\u001f\u007f]/;

const label = (what: string, max: number) =>
  z
    .string()
    .min(1)
    .max(max)
    .refine(
      (value) => !CONTROL.test(value) && value.trim() === value,
      `${what}: no control character nor surrounding space`,
    )
    .describe(what);

const workflowName = (what: string) =>
  label(what, 200).refine((value) => !value.includes('/'), `${what}: no '/'`);

// --- paramètres "name=value" ------------------------------------------------------------------

const PARAMETER_NAME = /^[A-Za-z_][A-Za-z0-9_.-]{0,63}$/;
const MAX_PARAMETERS = 64;
const MAX_PARAMETER_VALUE = 1024;

export const parametersShape = (what: string) =>
  z
    .union([
      z.array(z.string().min(1).max(1100)).max(MAX_PARAMETERS),
      z.record(z.string(), z.union([z.string(), z.number(), z.boolean()])),
    ])
    .describe(
      `${what} Either ["name=value", ...] or {"name": value}; at most 64, values up to 1024 characters. ` +
        'Never a secret: anyone who reads the workflow or the run reads them.',
    );

export type Parameters = string[] | Record<string, string | number | boolean>;

/** `name=value` du contrat, et ce qui ne va pas (nom, valeur, nom de secret). */
export function parameterList(value: Parameters, where: string): { list: string[]; problems: string[] } {
  const pairs: Array<[string, string | undefined]> = Array.isArray(value)
    ? value.map((entry) => {
        const at = entry.indexOf('=');
        return at < 0 ? [entry, undefined] : [entry.slice(0, at), entry.slice(at + 1)];
      })
    : Object.entries(value).map(([name, inner]) => [name, String(inner)]);
  const problems: string[] = [];
  if (pairs.length > MAX_PARAMETERS) problems.push(`${where}: at most ${MAX_PARAMETERS} parameters`);
  for (const [name, inner] of pairs) {
    if (inner === undefined) problems.push(`${where}: "${name}" is not name=value`);
    else if (!PARAMETER_NAME.test(name))
      problems.push(`${where}: parameter name "${name}" must match ${PARAMETER_NAME.source}`);
    else if (inner.length > MAX_PARAMETER_VALUE)
      problems.push(`${where}: value of "${name}" exceeds ${MAX_PARAMETER_VALUE} characters`);
    else if (isSecretKey(name))
      problems.push(`${where}: "${name}" names a secret; secrets never go in parameters`);
  }
  return { list: pairs.map(([name, inner]) => `${name}=${inner ?? ''}`), problems };
}

// --- types d'étape (union discriminée sur `type`) -----------------------------------------------

const WEEK = 604_800;

const common = {
  name: label('Unique step name; downstream templates cite it as steps.<name>.', 128),
  depends: z.array(z.string().min(1).max(128)).max(64).optional().describe('Steps this one waits for.'),
  description: z.string().max(1024).optional(),
  retries: z.number().int().min(0).max(10).optional(),
  retry_delay_seconds: z.number().int().min(0).max(86_400).optional(),
  timeout_seconds: z.number().int().min(1).max(86_400).optional().describe('Max duration of one attempt.'),
  trigger_rule: z.enum(['all_success', 'all_done', 'one_failed']).optional(),
  for_each: z
    .string()
    .min(1)
    .max(4096)
    .optional()
    .describe(
      'Fan-out: a template rendering a JSON array (or an array literal); one attempt per item (≤ 1000).',
    ),
  max_parallel: z
    .number()
    .int()
    .min(1)
    .max(64)
    .optional()
    .describe('With for_each: items in flight (default 4).'),
  lock: z
    .string()
    .regex(/^[A-Za-z0-9_.:-]{1,128}$/)
    .optional()
    .describe('Named lock of the project: two steps holding it never run at the same time.'),
  position: z.strictObject({ x: z.number(), y: z.number() }).optional().describe('Console layout only.'),
};

/** Une étape qui attend (capteur, approbation) peut attendre sept jours. */
const longTimeout = {
  timeout_seconds: z.number().int().min(1).max(WEEK).optional().describe('Max wait, up to 7 days.'),
};

const target = {
  infrastructure_id: id('Run this step on this infrastructure instead of the run target.').optional(),
  device_id: id('Run this step on this edge device instead of the run target.').optional(),
};

const template = (max: number, what?: string) => {
  const shape = z.string().max(max);
  return what ? shape.describe(what) : shape;
};
const templates = z.record(z.string().min(1).max(256), z.string().max(4096));
const pollInterval = z.number().int().min(5).max(3600).optional();

const milestone = (type: 'start' | 'end') => z.strictObject({ ...common, type: z.literal(type) });

const jobTask = z.strictObject({
  ...common,
  ...target,
  type: z.literal('job'),
  ref: id('Job id (same project).'),
  parameters: parametersShape('Step parameters; values are templates.').optional(),
});

const scriptTask = z.strictObject({
  ...common,
  ...target,
  type: z.literal('script'),
  script: z
    .string()
    .min(1)
    .max(65_536)
    .describe('Bash script. Never templated: it reads its values from GRAAL_WORKFLOW_PARAMETERS (JSON).'),
  parameters: parametersShape('Script parameters; values are templates.').optional(),
});

const subWorkflowTask = z.strictObject({
  ...common,
  type: z.literal('workflow'),
  ref: id('Workflow id (same project), run as a sub-workflow and waited for.'),
  parameters: parametersShape('Parameters of the sub-workflow run; values are templates.').optional(),
});

const timeTask = z.strictObject({
  ...common,
  type: z.literal('time'),
  duration_seconds: z.number().int().min(0).max(WEEK).optional(),
  until: isoDate('Wait until this instant (ISO 8601).').optional(),
});

const conditionTask = z.strictObject({
  ...common,
  type: z.literal('condition'),
  expression: z
    .string()
    .min(1)
    .max(1024)
    .describe('Closed grammar: steps.<n>.status|outputs..., params.x, == != < <= > >=, ! && ||, len(x).'),
});

const errorTask = z.strictObject({
  ...common,
  type: z.literal('error'),
  message: z.string().max(4096).optional(),
});

const httpTask = z.strictObject({
  ...common,
  type: z.literal('http'),
  method: z.enum(['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD']).optional(),
  connection_id: id('An `http` connection of the project. Exactly one of connection_id and url.').optional(),
  url: z
    .string()
    .max(2048)
    .regex(/^https?:\/\//, 'url: absolute http(s) URL')
    .optional()
    .describe('A PUBLIC http(s) URL (private addresses are refused).'),
  path: template(2048, 'Path appended to the connection base URL (template).').optional(),
  query: templates.optional(),
  headers: templates
    .optional()
    .describe(
      'Extra headers (templates). Authorization, Cookie, Host, Proxy-* are refused: credentials come from the connection.',
    ),
  body: template(65_536, 'Request body (template).').optional(),
  content_type: z.string().max(255).optional(),
  expected_status: z
    .array(z.number().int().min(100).max(599))
    .max(32)
    .optional()
    .describe('Default: any 2xx.'),
  success_condition: z.string().max(1024).optional().describe('Expression on response.status|body|headers.'),
});

const agentTask = z.strictObject({
  ...common,
  type: z.literal('agent'),
  provider: z.enum(['llm', 'a2a']).optional().describe('Default llm.'),
  prompt: z.string().min(1).max(32_768).describe('The instruction (template).'),
  system: template(32_768).optional(),
  model: z.string().max(256).optional(),
  rag_index_id: id('llm: RAG index of the project grounding the answer.').optional(),
  output_format: z.enum(['text', 'json']).optional(),
  max_tokens: z.number().int().min(1).max(32_768).optional(),
  temperature: z.number().min(0).max(2).optional(),
  connection_id: id('a2a: the `http` connection reaching the agent.').optional(),
  path: z.string().max(2048).optional(),
  poll_interval_seconds: pollInterval,
});

const inferenceTask = z.strictObject({
  ...common,
  type: z.literal('inference'),
  provider: z.enum(['endpoint', 'llm', 'openai', 'kserve_v2']),
  endpoint_id: id('endpoint: a serving endpoint of the project.').optional(),
  connection_id: id('openai, kserve_v2: an `http` connection of the project.').optional(),
  model: z.string().max(256).optional(),
  operation: z.enum(['chat', 'embeddings', 'completions']).optional(),
  input: template(1_048_576, 'Template rendering the JSON request body, inputs or chat messages.').optional(),
  prompt: template(32_768).optional(),
});

const catalogTask = z.strictObject({
  ...common,
  type: z.literal('catalog'),
  provider: z.enum(['openmetadata']).optional(),
  action: z.enum(['run_ingestion', 'get_entity', 'check_quality', 'add_lineage']),
  connection_id: id('The `http` connection to the catalog.'),
  entity: template(1024, 'FQN of the entity (template).').optional(),
  entity_type: z.enum(['table', 'topic', 'dashboard', 'pipeline', 'mlmodel', 'container']).optional(),
  pipeline: template(1024, 'run_ingestion: FQN of the ingestion pipeline.').optional(),
  upstream: z.array(z.string().max(1024)).max(64).optional(),
  max_failures: z.number().int().min(0).optional(),
  wait: z.boolean().optional(),
  poll_interval_seconds: pollInterval,
});

const waitTask = z.strictObject({
  ...common,
  ...longTimeout,
  type: z.literal('wait'),
  sensor: z.enum(['http', 'object', 'run']),
  connection_id: id('http: an `http` connection of the project.').optional(),
  url: z
    .string()
    .max(2048)
    .regex(/^https?:\/\//, 'url: absolute http(s) URL')
    .optional(),
  path: template(2048).optional(),
  condition: z
    .string()
    .max(1024)
    .optional()
    .describe('http: expression on response.* (default: a 2xx status).'),
  bucket_id: id('object: a bucket of the tenant.').optional(),
  prefix: template(2048, 'object: prefix of the expected objects (template).').optional(),
  min_count: z.number().int().min(1).optional(),
  job_id: id('run: a job of the project.').optional(),
  workflow_id: id('run: a workflow of the project.').optional(),
  since: z
    .string()
    .max(64)
    .optional()
    .describe('run: run_start (default), logical_date or an ISO 8601 duration.'),
  poke_interval_seconds: z.number().int().min(10).max(3600).optional(),
  soft_fail: z.boolean().optional(),
});

const approvalTask = z.strictObject({
  ...common,
  ...longTimeout,
  type: z.literal('approval'),
  approvers: z
    .array(z.string().min(1).max(256))
    .max(64)
    .optional()
    .describe('User ids allowed to decide; an Application or job identity id is refused.'),
  message: template(4096, 'What the approvers are asked (template).').optional(),
  on_timeout: z.enum(['fail', 'approve', 'skip']).optional(),
  forbid_self_approval: z
    .boolean()
    .optional()
    .describe('Four eyes: whoever launched the run cannot decide this step (403). Default false.'),
});

export const TASK_TYPES = [
  'start',
  'end',
  'job',
  'script',
  'workflow',
  'time',
  'condition',
  'error',
  'http',
  'agent',
  'inference',
  'catalog',
  'wait',
  'approval',
] as const;

export const taskShape = z.discriminatedUnion('type', [
  milestone('start'),
  milestone('end'),
  jobTask,
  scriptTask,
  subWorkflowTask,
  timeTask,
  conditionTask,
  errorTask,
  httpTask,
  agentTask,
  inferenceTask,
  catalogTask,
  waitTask,
  approvalTask,
]);

export type TaskInput = z.infer<typeof taskShape>;

const inputDeclaration = z.strictObject({
  name: z.string().regex(/^[A-Za-z_][A-Za-z0-9_.-]{0,63}$/, 'input name: [A-Za-z_][A-Za-z0-9_.-]{0,63}'),
  type: z.enum(['string', 'number', 'boolean', 'json', 'date']).optional(),
  default: z.union([z.string().max(1024), z.number(), z.boolean()]).optional(),
  required: z.boolean().optional(),
  enum: z.array(z.string().max(1024)).max(64).optional(),
  description: z.string().max(1024).optional(),
});

type InputDeclaration = z.infer<typeof inputDeclaration>;

const scheduleShape = z
  .strictObject({
    cron_expression: z.string().min(1).describe('5 fields, e.g. "0 5 * * *".'),
    timezone: z.string().optional().describe('IANA time zone, e.g. Europe/Paris.'),
    infrastructure_id: id(
      'Target of the scheduled runs. Omitted (and no device_id): the first one exposed.',
    ).optional(),
    device_id: id('Edge device running the scheduled runs, instead of an infrastructure.').optional(),
    catch_up: catchUpShape,
  })
  .describe('Cron schedule of the workflow.');

type ScheduleInput = z.infer<typeof scheduleShape>;

// --- contrôles croisés, avant le réseau ---------------------------------------------------------

const NO_FAN_OUT = new Set(['approval', 'start', 'end', 'condition', 'error']);
const REFUSED_HEADER = /^(authorization|cookie|host|proxy-.*)$/i;
const CREDENTIAL_HEADER = /(api[-_]?key|token|secret|password)/i;

const exactlyOne = (a: unknown, b: unknown) => (a === undefined) !== (b === undefined);

function taskProblems(task: TaskInput): string[] {
  const at = `step "${task.name}"`;
  const problems: string[] = [];
  if (task.for_each !== undefined && NO_FAN_OUT.has(task.type))
    problems.push(`${at}: for_each is not allowed on ${task.type}`);
  if (task.max_parallel !== undefined && task.for_each === undefined)
    problems.push(`${at}: max_parallel needs for_each`);
  if ('parameters' in task && task.parameters !== undefined) {
    problems.push(...parameterList(task.parameters, `${at} parameters`).problems);
  }
  switch (task.type) {
    case 'job':
    case 'script':
      if (task.infrastructure_id !== undefined && task.device_id !== undefined) {
        problems.push(`${at}: at most one of infrastructure_id and device_id`);
      }
      break;
    case 'time':
      if (!exactlyOne(task.duration_seconds, task.until))
        problems.push(`${at}: exactly one of duration_seconds and until`);
      break;
    case 'http':
      if (!exactlyOne(task.connection_id, task.url))
        problems.push(`${at}: exactly one of connection_id and url`);
      for (const header of Object.keys(task.headers ?? {})) {
        if (REFUSED_HEADER.test(header) || CREDENTIAL_HEADER.test(header)) {
          problems.push(`${at}: header "${header}" refused; credentials come from the connection's secret`);
        }
      }
      break;
    case 'agent':
      if (task.provider === 'a2a' && task.connection_id === undefined) {
        problems.push(`${at}: provider ${task.provider} needs connection_id`);
      }
      break;
    case 'inference':
      if (task.provider === 'endpoint' && task.endpoint_id === undefined)
        problems.push(`${at}: provider endpoint needs endpoint_id`);
      if ((task.provider === 'openai' || task.provider === 'kserve_v2') && task.connection_id === undefined) {
        problems.push(`${at}: provider ${task.provider} needs connection_id`);
      }
      if (task.provider === 'kserve_v2' && task.model === undefined)
        problems.push(`${at}: provider kserve_v2 needs model`);
      break;
    case 'catalog':
      if (task.action === 'run_ingestion' && task.pipeline === undefined)
        problems.push(`${at}: run_ingestion needs pipeline`);
      if (task.action !== 'run_ingestion' && task.entity === undefined)
        problems.push(`${at}: ${task.action} needs entity`);
      if (task.action === 'add_lineage' && !task.upstream?.length)
        problems.push(`${at}: add_lineage needs upstream`);
      break;
    case 'wait':
      if (task.sensor === 'http' && !exactlyOne(task.connection_id, task.url)) {
        problems.push(`${at}: sensor http needs exactly one of connection_id and url`);
      }
      if (task.sensor === 'object' && (task.bucket_id === undefined || task.prefix === undefined)) {
        problems.push(`${at}: sensor object needs bucket_id and prefix`);
      }
      if (task.sensor === 'run' && !exactlyOne(task.job_id, task.workflow_id)) {
        problems.push(`${at}: sensor run needs exactly one of job_id and workflow_id`);
      }
      break;
    default:
      break;
  }
  return problems;
}

/** Le premier cycle trouvé, en noms d'étape (`a → b → a`), ou `undefined`. */
function findCycle(tasks: TaskInput[]): string[] | undefined {
  const graph = new Map<string, string[]>();
  // Un nom en double est signalé à part : la première étape de ce nom fait foi pour le graphe.
  for (const task of tasks) if (!graph.has(task.name)) graph.set(task.name, task.depends ?? []);
  const state = new Map<string, 'visiting' | 'done'>();
  const path: string[] = [];
  const visit = (name: string): string[] | undefined => {
    if (state.get(name) === 'done') return undefined;
    if (state.get(name) === 'visiting') return [...path.slice(path.indexOf(name)), name];
    state.set(name, 'visiting');
    path.push(name);
    for (const dependency of graph.get(name) ?? []) {
      if (!graph.has(dependency)) continue;
      const cycle = visit(dependency);
      if (cycle) return cycle;
    }
    path.pop();
    state.set(name, 'done');
    return undefined;
  };
  for (const name of graph.keys()) {
    const cycle = visit(name);
    if (cycle) return cycle;
  }
  return undefined;
}

function inputProblems(inputs: InputDeclaration[]): string[] {
  const problems: string[] = [];
  const seen = new Set<string>();
  for (const input of inputs) {
    if (seen.has(input.name)) problems.push(`input "${input.name}" declared twice`);
    seen.add(input.name);
    if (input.default !== undefined && input.enum && !input.enum.includes(String(input.default))) {
      problems.push(`input "${input.name}": default is not one of enum`);
    }
  }
  return problems;
}

export type Definition = {
  tasks: TaskInput[];
  inputs?: InputDeclaration[] | undefined;
  schedule?: ScheduleInput | undefined;
};

/** Ce qu'on refuse avant le réseau : graphe, champs croisés, paramètres, entrées, planification. */
export function definitionProblems(definition: Definition): string[] {
  const problems: string[] = [];
  const names = new Set<string>();
  for (const task of definition.tasks) {
    if (names.has(task.name)) problems.push(`step name "${task.name}" is used twice`);
    names.add(task.name);
  }
  for (const task of definition.tasks) {
    for (const dependency of task.depends ?? []) {
      if (dependency === task.name) problems.push(`step "${task.name}" depends on itself`);
      else if (!names.has(dependency))
        problems.push(`step "${task.name}" depends on unknown step "${dependency}"`);
    }
    problems.push(...taskProblems(task));
  }
  const cycle = findCycle(definition.tasks);
  if (cycle && !problems.some((problem) => problem.includes('depends on itself'))) {
    problems.push(`cycle: ${cycle.join(' → ')}`);
  }
  problems.push(...inputProblems(definition.inputs ?? []));
  const schedule = definition.schedule;
  if (schedule) {
    if (!CRON.test(schedule.cron_expression))
      problems.push(`schedule: "${schedule.cron_expression}" is not a 5-field cron`);
    if (schedule.infrastructure_id !== undefined && schedule.device_id !== undefined) {
      problems.push('schedule: at most one of infrastructure_id and device_id');
    }
  }
  return problems;
}

function refuseProblems(definition: Definition): void {
  const problems = definitionProblems(definition);
  if (problems.length > 0) {
    throw new PreconditionError(
      `Workflow definition refused before sending: ${problems.join('; ')}.`,
      'Fix these fields and call the tool again (validate_workflow gives the server verdict once they pass).',
    );
  }
}

// --- sérialisation vers le contrat --------------------------------------------------------------

/** L'étape telle que le contrat la lit (`Task` et son sous-type) : paramètres en "name=value", sans vide. */
export function toContractTask(task: TaskInput): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(task)) {
    if (value === undefined) continue;
    out[key] = key === 'parameters' ? parameterList(value as Parameters, task.name).list : value;
  }
  return out;
}

function toContractInput(input: InputDeclaration): Record<string, unknown> {
  return { ...input, ...(input.default === undefined ? {} : { default: String(input.default) }) };
}

async function toContractSchedule(context: ToolContext, schedule: ScheduleInput) {
  const infrastructureId =
    schedule.infrastructure_id ??
    (schedule.device_id === undefined ? await resolveInfrastructure(context, undefined) : undefined);
  return {
    type: 'cron',
    cron_expression: schedule.cron_expression.trim(),
    ...(infrastructureId ? { infrastructure_id: infrastructureId } : {}),
    ...(schedule.device_id ? { device_id: schedule.device_id } : {}),
    ...(schedule.timezone ? { timezone: schedule.timezone } : {}),
    ...(schedule.catch_up ? { catch_up: schedule.catch_up } : {}),
  };
}

type DefinitionArgs = Definition & {
  name?: string | undefined;
  description?: string | undefined;
  max_parallel_tasks?: number | null | undefined;
  max_active_runs?: number | null | undefined;
};

/** Le corps `Workflow` des champs fournis (aucun champ absent n'est envoyé). */
async function definitionBody(context: ToolContext, args: DefinitionArgs): Promise<Record<string, unknown>> {
  return {
    ...(args.name === undefined ? {} : { name: args.name }),
    ...(args.description === undefined ? {} : { description: args.description }),
    tasks: args.tasks.map(toContractTask),
    ...(args.inputs === undefined ? {} : { inputs: args.inputs.map(toContractInput) }),
    ...(args.max_parallel_tasks == null ? {} : { max_parallel_tasks: args.max_parallel_tasks }),
    ...(args.max_active_runs == null ? {} : { max_active_runs: args.max_active_runs }),
    ...(args.schedule === undefined ? {} : { schedule: await toContractSchedule(context, args.schedule) }),
  };
}

type WorkflowLike = {
  id?: string;
  name?: string;
  project_id?: string;
  tasks?: Array<{ name?: string; type?: string; depends?: string[] }>;
} & Record<string, unknown>;

/** Une vue compacte du workflow écrit : l'agent relit la définition entière avec `get_workflow`. */
function workflowView(workflow: WorkflowLike | undefined) {
  return {
    ...pick(workflow, [
      'id',
      'name',
      'project_id',
      'description',
      'inputs',
      'max_parallel_tasks',
      'max_active_runs',
      'schedule',
      'updated',
    ]),
    steps: (workflow?.tasks ?? []).map((task) => pick(task, ['name', 'type', 'depends'])),
  };
}

// --- les outils ---------------------------------------------------------------------------------

const TASKS_DESCRIPTION =
  'The steps (at least one), each with a unique name and a `type`. `depends` lists upstream steps; ' +
  'a step without depends starts first.';

const definitionShape = {
  project_id: id('Project id.'),
  description: z.string().max(1024).optional().describe('What the workflow does.'),
  tasks: z.array(taskShape).min(1).max(500).describe(TASKS_DESCRIPTION),
  inputs: z
    .array(inputDeclaration)
    .max(64)
    .optional()
    .describe('Declared parameters, checked at each launch (type, required, enum) and given their default.'),
  max_parallel_tasks: z
    .number()
    .int()
    .min(1)
    .max(256)
    .optional()
    .describe('Steps in flight at once in one run (1-256). Absent: the platform default, 16 unless changed.'),
  max_active_runs: z.number().int().min(1).optional().describe('Active runs of the workflow at once.'),
  schedule: scheduleShape.optional(),
};

const TEMPLATES =
  'Templates `{{ expr }}` (parameters; http path, query, headers, body; prompts; FQNs; prefixes; for_each) read: ' +
  'steps.<name>.outputs.<key> | .status | .error (UPSTREAM steps only), params.<name>, item and item_index ' +
  '(inside for_each), run.id | run.name | run.logical_date, workflow.id | workflow.name, attempt; paths .key, ' +
  '["key"], [0]; len(x); filters | json, | default(\'x\'), | urlencode. A field that is a single {{ }} keeps ' +
  'its JSON type. Nothing is executed (no Jinja, no shell): a script reads its values from ' +
  'GRAAL_WORKFLOW_PARAMETERS. Never put a secret in parameters, headers or prompts: credentials come from ' +
  'connections (connection_id).';

const STEP_TYPES =
  'Step types: job, script, workflow (sub-workflow), time, condition, error, start/end (milestones); run by ' +
  'the platform without a pod: http (API call by an `http` connection or a public URL), agent (llm, ' +
  'a2a), inference (endpoint, llm, openai, kserve_v2), catalog (OpenMetadata), wait ' +
  '(sensor: http, object, run) and approval (a human decides, see decide_workflow_step). Any step but ' +
  'approval, milestones, condition and error takes for_each/max_parallel; lock serialises steps across runs.';

export const validateWorkflow = defineTool({
  name: 'validate_workflow',
  title: 'Validate a workflow definition',
  description:
    'Check a workflow definition exactly as create_workflow / update_workflow would, WITHOUT writing ' +
    'anything: graph (unique names, known dependencies, no cycle), fields of every step type, templates and ' +
    'the references (jobs, connections, endpoints, infrastructures) the caller may use. Returns valid, ' +
    'errors and levels (steps by depth; a level runs in parallel). Same input as create_workflow.',
  readOnly: true,
  inputShape: { ...definitionShape, name: workflowName('Workflow name.').optional() },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/workflows/validate', operationId: 'validateWorkflow' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'schedule sans infrastructure_id ni device_id',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const problems = definitionProblems(args);
    // Les refus bon marché répondent sans réseau, sous la même forme que ceux du serveur.
    if (problems.length > 0) return { valid: false, errors: problems, levels: [], checked_by: 'mcp' };
    const { data } = await context.api.call<{ valid?: boolean; errors?: string[]; levels?: string[][] }>({
      method: 'POST',
      path: `/projects/${encodeURIComponent(args.project_id)}/workflows/validate`,
      contentType: JSON_MEDIA,
      accept: JSON_MEDIA,
      body: { project_id: args.project_id, ...(await definitionBody(context, args)) },
    });
    return {
      valid: data?.valid === true,
      errors: data?.errors ?? [],
      levels: data?.levels ?? [],
      checked_by: 'graal-api',
      next: data?.valid
        ? 'create_workflow (new) or update_workflow (by name).'
        : 'Fix the errors and validate again.',
    };
  },
});

export const createWorkflow = defineTool({
  name: 'create_workflow',
  title: 'Create a workflow',
  description:
    `Create a workflow (a DAG of steps) in a project. ${STEP_TYPES} ${TEMPLATES} ` +
    'Call validate_workflow first. A second workflow of the same name is allowed: to change one, use ' +
    'update_workflow. Then run_workflow (with parameters for the declared inputs).',
  readOnly: false,
  inputShape: {
    ...definitionShape,
    name: workflowName(
      'Workflow name, unique in the project by convention (update_workflow finds it by name).',
    ),
    identity_id: id(
      'Identity the runs execute under. Omitted: GRAAL_MCP_IDENTITY_ID, else the first identity of the tenant.',
    ).optional(),
  },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/workflows', operationId: 'createWorkflowForProject' },
    { method: 'GET', path: '/identities', operationId: 'findIdentities', when: 'identity_id omis' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'schedule sans infrastructure_id ni device_id',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    refuseProblems(args);
    const identityId = await resolveIdentity(context, args.identity_id);
    const owner = await context.api.principal();
    const { data } = await context.api.call<WorkflowLike>({
      method: 'POST',
      path: `/projects/${encodeURIComponent(args.project_id)}/workflows`,
      contentType: MEDIA.workflow,
      accept: MEDIA.workflow,
      body: {
        project_id: args.project_id,
        ...(await definitionBody(context, args)),
        identity_id: identityId,
        // Jeton machine : le backend pose `owner = azp` s'il manque ; le donner rend le corps explicite.
        ...(owner ? { owner } : {}),
        labels: LABELS,
      },
    });
    const notified = await context.notify({
      icon: 'plus',
      subject: `Workflow créé : ${data?.name ?? args.name}`,
      body: `Un agent MCP a créé le workflow « ${args.name} » (${args.tasks.length} étapes) dans le projet ${args.project_id}.`,
      vars: {
        action: 'create_workflow',
        project_id: args.project_id,
        workflow_id: data?.id ?? '',
        workflow_name: args.name,
      },
      to: await recipientsFor(context.api, args.project_id),
    });
    return {
      workflow: workflowView(data),
      workflow_id: data?.id ?? null,
      identity_id: identityId,
      ...notification(notified),
      next: 'run_workflow with this workflow_id, then get_workflow_run_steps.',
    };
  },
});

/** Les champs qu'`update_workflow` garde du workflow en place quand l'appelant ne les redit pas. */
const KEPT_WHEN_OMITTED = [
  'description',
  'inputs',
  'max_parallel_tasks',
  'max_active_runs',
  'schedule',
] as const;
/** Ceux que l'outil ne sait pas écrire : toujours repris (alertes et leurs secrets, SLA, étiquettes). */
const ALWAYS_KEPT = ['notifications', 'sla', 'labels', 'metadata', 'identity_id'] as const;

const PAGE_SIZE = 200;
const MAX_PAGES = 20;

/** Les workflows du projet qui portent ce nom (pages lues jusqu'au bout, bornées). */
async function workflowsNamed(
  context: ToolContext,
  projectId: string,
  name: string,
): Promise<WorkflowLike[]> {
  const found: WorkflowLike[] = [];
  for (let page = 0; page < MAX_PAGES; page += 1) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/projects/${encodeURIComponent(projectId)}/workflows`,
      query: { page, size: PAGE_SIZE },
      accept: MEDIA.workflow,
    });
    const listed = items<WorkflowLike>(data);
    found.push(...listed.items.filter((workflow) => workflow.name === name));
    if (listed.items.length < PAGE_SIZE || page + 1 >= listed.pages) break;
  }
  return found;
}

export const updateWorkflow = defineTool({
  name: 'update_workflow',
  title: 'Create or update a workflow by name',
  description:
    'Apply a complete workflow definition by NAME in a project (idempotent): creates it when the project has ' +
    'none of this name, replaces its steps otherwise. Same definition, step types and templates as ' +
    'create_workflow. tasks is always the full list. An omitted description, inputs, max_parallel_tasks, ' +
    'max_active_runs or schedule keeps its current value (listed in kept_from_current); [] clears inputs, ' +
    'null clears the two ceilings. Alerts, SLA and labels are always kept. Removing a schedule stays a human ' +
    'action. Call validate_workflow first.',
  readOnly: false,
  idempotent: true,
  inputShape: {
    ...definitionShape,
    name: workflowName('Name of the workflow in the project (the apply key).'),
    max_parallel_tasks: z
      .number()
      .int()
      .min(1)
      .max(256)
      .nullable()
      .optional()
      .describe('null clears the ceiling.'),
    max_active_runs: z.number().int().min(1).nullable().optional().describe('null clears the ceiling.'),
    identity_id: id('Only when the workflow is created. Omitted: as create_workflow.').optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/workflows',
      operationId: 'findWorkflowsByProjectId',
      when: 'lecture du workflow en place (champs gardés)',
    },
    {
      method: 'PUT',
      path: '/projects/{projectId}/apply/workflows/{name}',
      operationId: 'applyWorkflowByName',
    },
    { method: 'GET', path: '/identities', operationId: 'findIdentities', when: 'création, identity_id omis' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'schedule sans infrastructure_id ni device_id',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    refuseProblems(args);
    const same = await workflowsNamed(context, args.project_id, args.name);
    if (same.length > 1) {
      throw new PreconditionError(
        `${same.length} workflows are named "${args.name}" in project ${args.project_id}: the name is ambiguous.`,
        'Rename or remove the duplicates in the console; update_workflow needs a unique name.',
      );
    }
    const current = same[0];
    const kept: string[] = [];
    const body: Record<string, unknown> = {
      project_id: args.project_id,
      ...(await definitionBody(context, args)),
    };
    if (current) {
      for (const field of KEPT_WHEN_OMITTED) {
        if (args[field] === undefined && current[field] !== undefined && current[field] !== null) {
          body[field] = current[field];
          kept.push(field);
        }
      }
      for (const field of ALWAYS_KEPT) {
        if (current[field] !== undefined && current[field] !== null) body[field] = current[field];
      }
    } else {
      body['identity_id'] = await resolveIdentity(context, args.identity_id);
      const owner = await context.api.principal();
      if (owner) body['owner'] = owner;
      body['labels'] = LABELS;
    }
    const { data, response } = await context.api.call<WorkflowLike>({
      method: 'PUT',
      path: `/projects/${encodeURIComponent(args.project_id)}/apply/workflows/${encodeURIComponent(args.name)}`,
      contentType: JSON_MEDIA,
      accept: MEDIA.workflow,
      body,
    });
    const created = response.status === 201;
    const notified = await context.notify({
      icon: created ? 'plus' : 'pencil',
      subject: `Workflow ${created ? 'créé' : 'mis à jour'} : ${args.name}`,
      body: `Un agent MCP a ${created ? 'créé' : 'mis à jour'} le workflow « ${args.name} » (${args.tasks.length} étapes) du projet ${args.project_id}.`,
      vars: {
        action: 'update_workflow',
        project_id: args.project_id,
        workflow_id: data?.id ?? current?.id ?? '',
        workflow_name: args.name,
        created: String(created),
      },
      to: await recipientsFor(context.api, args.project_id),
    });
    return {
      workflow: workflowView(data),
      workflow_id: data?.id ?? current?.id ?? null,
      created,
      kept_from_current: kept,
      ...notification(notified),
      next: 'run_workflow to launch it; get_workflow for the full definition.',
    };
  },
});

export const decideWorkflowStep = defineTool({
  name: 'decide_workflow_step',
  title: 'Approve or reject a waiting approval step',
  description:
    'Decide an `approval` step that is waiting in a running workflow run (get_workflow_run_steps shows it with ' +
    'progress "waiting for approval"). Approved: the step succeeds and the run goes on. Rejected: the step ' +
    'fails, with the comment as reason. Call it ONLY on the explicit instruction of a human user: the step ' +
    'exists so that a person decides. graal-api refuses any machine token (this server in Application mode, an ' +
    'agent), named in the approvers or not (403): only a user token decides. 409 workflow_step_not_waiting when ' +
    'the step is not waiting.',
  readOnly: false,
  inputShape: {
    workflow_id: id('Workflow id.'),
    run_id: id('Workflow run id.'),
    task_name: label('Name of the approval step.', 128),
    approved: z.boolean().describe('true approves, false rejects.'),
    comment: z
      .string()
      .max(4096)
      .optional()
      .describe('Why (shown to the run owner; the reason of a rejection).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/workflows/{workflowId}/runs/{runId}',
      operationId: 'findRunByWorkflowIdAndRunId',
      when: 'lecture avant décision (garde de projet)',
    },
    {
      method: 'POST',
      path: '/workflows/{workflowId}/runs/{runId}/steps/{taskName}/decision',
      operationId: 'decideWorkflowRunStep',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const runPath = `/workflows/${encodeURIComponent(args.workflow_id)}/runs/${encodeURIComponent(args.run_id)}`;
    const { data: run } = await context.api.call<{ project_id?: string; name?: string }>({
      method: 'GET',
      path: runPath,
      accept: MEDIA.workflowrun,
    });
    if (run?.project_id) assertProjectAllowed(context.tenant, run.project_id);
    const { data: step } = await context.api.call<Record<string, unknown>>({
      method: 'POST',
      path: `${runPath}/steps/${encodeURIComponent(args.task_name)}/decision`,
      contentType: JSON_MEDIA,
      accept: JSON_MEDIA,
      body: { approved: args.approved, ...(args.comment === undefined ? {} : { comment: args.comment }) },
    });
    const verdict = args.approved ? 'approuvée' : 'rejetée';
    const notified = await context.notify({
      icon: args.approved ? 'check' : 'x',
      subject: `Étape ${verdict} : ${args.task_name}`,
      body: `Un agent MCP a ${args.approved ? 'approuvé' : 'rejeté'} l'étape « ${args.task_name} » du run ${args.run_id} (workflow ${args.workflow_id})${args.comment ? ` : ${args.comment}` : ''}.`,
      vars: {
        action: 'decide_workflow_step',
        workflow_id: args.workflow_id,
        run_id: args.run_id,
        task_name: args.task_name,
        approved: String(args.approved),
      },
      to: await recipientsFor(context.api, run?.project_id),
    });
    return {
      step: pick(step, ['task_name', 'attempt', 'status', 'outputs', 'error', 'updated']),
      approved: args.approved,
      ...notification(notified),
      next: 'get_workflow_run_steps to follow the run.',
    };
  },
});

const REVISION_FIELDS = ['workflow_id', 'revision', 'created', 'author', 'name', 'tasks_count'] as const;

type RevisionLike = { revision?: number; definition?: { project_id?: string } & Record<string, unknown> };

export const getWorkflowRevisions = defineTool({
  name: 'get_workflow_revisions',
  title: 'Get the revisions of a workflow',
  description:
    'Saved definitions of a workflow: every create and every update that changes the definition writes a ' +
    'numbered revision (1 = the creation) with its author. Without `revision`: the list, newest first ' +
    '(revision, created, author, name, tasks_count). With `revision`: that revision and its full definition ' +
    '(long strings and lists shortened past max_definition_chars, flagged definition_truncated) — to see ' +
    'what changed and who changed it. Restoring one is update_workflow with that definition (a new revision).',
  readOnly: true,
  inputShape: {
    workflow_id: id('Workflow id.'),
    revision: z
      .number()
      .int()
      .min(1)
      .optional()
      .describe('Revision number (1 = the creation). Omitted: the list of revisions.'),
    limit: z
      .number()
      .int()
      .min(1)
      .max(100)
      .optional()
      .describe('Revisions listed when `revision` is omitted (default 20, newest first).'),
    max_definition_chars: z
      .number()
      .int()
      .min(1000)
      .max(100_000)
      .optional()
      .describe('JSON size kept of the definition when `revision` is given (default 20000).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/workflows/{workflowId}',
      operationId: 'findWorkflowById',
      when: 'revision omis, agent limité à un projet (garde de projet)',
    },
    {
      method: 'GET',
      path: '/workflows/{workflowId}/revisions',
      operationId: 'findWorkflowRevisions',
      when: 'revision omis',
    },
    {
      method: 'GET',
      path: '/workflows/{workflowId}/revisions/{revision}',
      operationId: 'findWorkflowRevision',
      when: 'revision fourni',
    },
  ],
  async run(context, args) {
    const path = `/workflows/${encodeURIComponent(args.workflow_id)}`;
    if (args.revision !== undefined) {
      const { data } = await context.api.call<RevisionLike>({
        method: 'GET',
        path: `${path}/revisions/${args.revision}`,
        accept: JSON_MEDIA,
      });
      const projectId = data?.definition?.project_id;
      if (projectId) assertProjectAllowed(context.tenant, projectId);
      const shown = readableOutputs(data?.definition, args.max_definition_chars ?? 20_000);
      return {
        workflow_id: args.workflow_id,
        revision: pick(data, REVISION_FIELDS),
        definition: shown.outputs ?? null,
        ...(shown.truncated ? { definition_truncated: true } : {}),
        next: 'To restore it: update_workflow with this definition (it becomes a new revision).',
      };
    }
    // La liste ne porte pas le projet : un agent limité à un projet relit le workflow d'abord.
    if (context.tenant.projectId) {
      const { data: workflow } = await context.api.call<{ project_id?: string }>({
        method: 'GET',
        path,
        accept: MEDIA.workflow,
      });
      if (workflow?.project_id) assertProjectAllowed(context.tenant, workflow.project_id);
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/revisions`,
      accept: JSON_MEDIA,
    });
    const revisions = [...items<RevisionLike>(data).items].sort(
      (a, b) => (b.revision ?? 0) - (a.revision ?? 0),
    );
    const limit = args.limit ?? 20;
    return {
      workflow_id: args.workflow_id,
      total: revisions.length,
      revisions: revisions.slice(0, limit).map((revision) => pick(revision, REVISION_FIELDS)),
      ...(revisions.length > limit ? { truncated: true } : {}),
      next: 'get_workflow_revisions with `revision` for its definition.',
    };
  },
});

export const WORKFLOW_TOOL_NAMES = [
  'validate_workflow',
  'get_workflow_revisions',
  'create_workflow',
  'update_workflow',
  'decide_workflow_step',
];

/** Les lectures : valider ne crée rien (le `POST` est sans état, comme `verify_dag`) ; les révisions. */
export const workflowReadTools = [validateWorkflow, getWorkflowRevisions];
/** Les écritures, aucune destructive. */
export const workflowWriteTools = [createWorkflow, updateWorkflow, decideWorkflowStep];
