// SPDX-License-Identifier: Apache-2.0
import { CATCH_UP_POLICIES, cronOf, type ContractTask, type ContractWorkflow } from '@/api/contract';
import { validateCron } from '@/components/patterns/form/cron';
import {
  contractKeyOf,
  FAN_OUT_TYPES,
  fieldsOf,
  isStepType,
  LONG_TIMEOUT_TYPES,
  STEP_DEFAULTS,
  TARGET_TYPES,
  TRIGGER_RULES,
  visibleFieldsOf,
  type Codec,
  type StepField,
  type StepType,
} from './step-types';

/**
 * Pure logic of the graph editor (ADR 0102): steps ↔ nodes and links, layout by
 * levels, conversion to the contract definition and local validation. Tested on its own
 * (`workflow-graph.test.ts`); the `validateWorkflow` mock uses it too.
 *
 * A step keeps its WHOLE `Task` object: a type or a field unknown to the console goes through
 * the editor without being lost. The links are the `depends` (names of the upstream steps): several incoming
 * links = fan-in, several outgoing = fan-out.
 */
export type EditorStep = { id: string; task: ContractTask };

export const NODE_WIDTH = 248;
const COLUMN_GAP = 300;
const ROW_GAP = 120;
const ORIGIN = 40;

/** Step name accepted by the editor (the elements of a fan-out are written `<name>[i]`). */
export const STEP_NAME = /^[A-Za-z0-9][A-Za-z0-9_-]{0,62}$/u;
export const WORKFLOW_NAME = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,62}$/u;
export const INPUT_NAME = /^[A-Za-z_][A-Za-z0-9_.-]{0,63}$/u;
export const LOCK_NAME = /^[A-Za-z0-9_.:-]{1,128}$/u;
const ISO_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})$/u;
/** Headers refused by the server: the identity comes from the connection (ADR 0102 §2). */
const FORBIDDEN_HEADER = /^(authorization|cookie|host|proxy-.*)$/iu;

const nameOf = (step: EditorStep) => step.task.name ?? '';
const dependsOf = (task: ContractTask): string[] => (Array.isArray(task.depends) ? task.depends : []);

// --- graph -----------------------------------------------------------------

/** The steps of an existing definition; without any position, they are laid out. */
export function stepsFromWorkflow(workflow: Pick<ContractWorkflow, 'tasks'>): EditorStep[] {
  const steps = (workflow.tasks ?? []).map((task, index) => ({ id: `step-${index + 1}`, task: { ...task } }));
  const placed = steps.some((step) => validPosition(step.task.position));
  return placed ? steps : autoLayout(steps);
}

const validPosition = (position: unknown): position is { x: number; y: number } =>
  typeof position === 'object' &&
  position !== null &&
  Number.isFinite((position as { x?: unknown }).x) &&
  Number.isFinite((position as { y?: unknown }).y);

/**
 * The steps by depth: level 0 = no dependency, then the longest path from a root.
 * The steps of a cycle, which have no level, form a last level (to be drawn).
 */
export function computeLevels(tasks: readonly ContractTask[]): string[][] {
  const names = tasks.map((task) => task.name ?? '');
  const level = stepLevels(tasks);
  const levels: string[][] = [];
  for (const name of names) {
    if (!level.has(name)) continue;
    (levels[level.get(name)!] ??= []).push(name);
  }
  const orphans = names.filter((name) => !level.has(name));
  return [...levels.filter(Boolean), ...(orphans.length > 0 ? [orphans] : [])];
}

/** Depth of each step; a step in (or behind) a cycle has none. */
function stepLevels(tasks: readonly ContractTask[]): Map<string, number> {
  const known = new Set(tasks.map((task) => task.name ?? ''));
  const level = new Map<string, number>();
  let changed = true;
  // Bounded relaxation: at most N passes for N steps; what stays without a level is in a cycle.
  for (let pass = 0; changed && pass <= tasks.length; pass += 1) {
    changed = false;
    for (const task of tasks) {
      const name = task.name ?? '';
      const parents = dependsOf(task).filter((parent) => known.has(parent) && parent !== name);
      if (!parents.every((parent) => level.has(parent))) continue;
      const next = parents.length === 0 ? 0 : Math.max(...parents.map((parent) => level.get(parent)!)) + 1;
      if (level.get(name) !== next) {
        level.set(name, next);
        changed = true;
      }
    }
  }
  return level;
}

/** Simple layout: one column per level, from left to right. */
export function autoLayout(steps: EditorStep[]): EditorStep[] {
  const levels = computeLevels(steps.map((step) => step.task));
  const place = new Map<string, { x: number; y: number }>();
  levels.forEach((names, column) =>
    names.forEach((name, row) => {
      if (!place.has(name)) place.set(name, { x: ORIGIN + column * COLUMN_GAP, y: ORIGIN + row * ROW_GAP });
    }),
  );
  let extra = 0;
  return steps.map((step) => {
    const position = place.get(nameOf(step)) ?? {
      x: ORIGIN + levels.length * COLUMN_GAP,
      y: ORIGIN + (extra += 1) * ROW_GAP,
    };
    return { ...step, task: { ...step.task, position } };
  });
}

export type GraphEdge = { id: string; source: string; target: string };

/** The links of the graph, from the `depends` (an unknown name draws nothing: validation says so). */
export function stepEdges(steps: readonly EditorStep[]): GraphEdge[] {
  const byName = new Map(steps.map((step) => [nameOf(step), step.id]));
  return steps.flatMap((step) =>
    dependsOf(step.task).flatMap((parent) => {
      const source = byName.get(parent);
      return source ? [{ id: `${source}->${step.id}`, source, target: step.id }] : [];
    }),
  );
}

/** The ancestors of a step (transitive): those its templates can cite. */
export function ancestorsOf(tasks: readonly ContractTask[], name: string): Set<string> {
  const byName = new Map(tasks.map((task) => [task.name ?? '', task]));
  const seen = new Set<string>();
  const stack = [...dependsOf(byName.get(name) ?? {})];
  while (stack.length > 0) {
    const current = stack.pop()!;
    if (seen.has(current) || current === name) continue;
    seen.add(current);
    stack.push(...dependsOf(byName.get(current) ?? {}));
  }
  return seen;
}

/** Link `source` → `target`; refused (nothing changes) for a loop or a cycle. */
export function connectSteps(steps: EditorStep[], sourceId: string, targetId: string): EditorStep[] {
  const source = steps.find((step) => step.id === sourceId);
  const target = steps.find((step) => step.id === targetId);
  if (!source || !target || source === target) return steps;
  const sourceName = nameOf(source);
  if (dependsOf(target.task).includes(sourceName)) return steps;
  // A cycle would arise if the target is already an ancestor of the source.
  if (
    ancestorsOf(
      steps.map((step) => step.task),
      sourceName,
    ).has(nameOf(target))
  )
    return steps;
  return steps.map((step) =>
    step.id === targetId
      ? { ...step, task: { ...step.task, depends: [...dependsOf(step.task), sourceName] } }
      : step,
  );
}

export function disconnectSteps(steps: EditorStep[], sourceId: string, targetId: string): EditorStep[] {
  const sourceName = nameOf(steps.find((step) => step.id === sourceId) ?? { id: '', task: {} });
  return steps.map((step) => (step.id === targetId ? withoutDependency(step, sourceName) : step));
}

function withoutDependency(step: EditorStep, name: string): EditorStep {
  const depends = dependsOf(step.task).filter((parent) => parent !== name);
  const task = { ...step.task };
  if (depends.length > 0) task.depends = depends;
  else delete task.depends;
  return { ...step, task };
}

/** Removing a step: those that depended on it lose it from their `depends`. */
export function removeStep(steps: EditorStep[], id: string): EditorStep[] {
  const removed = steps.find((step) => step.id === id);
  if (!removed) return steps;
  return steps.filter((step) => step.id !== id).map((step) => withoutDependency(step, nameOf(removed)));
}

/** Renaming a step: the `depends` that cited it follow. */
export function renameStep(steps: EditorStep[], id: string, name: string): EditorStep[] {
  const previous = nameOf(steps.find((step) => step.id === id) ?? { id: '', task: {} });
  return steps.map((step) => {
    if (step.id === id) return { ...step, task: { ...step.task, name } };
    if (!previous || !dependsOf(step.task).includes(previous)) return step;
    return {
      ...step,
      task: {
        ...step.task,
        depends: dependsOf(step.task).map((parent) => (parent === previous ? name : parent)),
      },
    };
  });
}

/** A new step of a type, with the next free name (`http-1`, `http-2`…). */
export function addStep(
  steps: EditorStep[],
  type: StepType,
  position: { x: number; y: number },
): { steps: EditorStep[]; id: string } {
  const names = new Set(steps.map(nameOf));
  let index = 1;
  while (names.has(`${type}-${index}`)) index += 1;
  let idIndex = steps.length + 1;
  const ids = new Set(steps.map((step) => step.id));
  while (ids.has(`step-${idIndex}`)) idIndex += 1;
  const id = `step-${idIndex}`;
  const task: ContractTask = {
    name: `${type}-${index}`,
    type,
    ...structuredClone(STEP_DEFAULTS[type]),
    position,
  };
  return { steps: [...steps, { id, task }], id };
}

// --- fields: contract value ↔ form value -------------------------------------

export const NONE_OPTION = '__none__';

/** The form value of a field, read from the step. */
export function readField(task: ContractTask, field: StepField): unknown {
  return readValue(task[contractKeyOf(field)], field.codec);
}

export function readValue(value: unknown, codec: Codec): unknown {
  switch (codec) {
    case 'lines':
      return typeof value === 'string' ? value.split('\n') : [''];
    case 'list':
      return Array.isArray(value) ? value.map(String) : [];
    case 'intList':
      return Array.isArray(value) ? value.map(String) : [];
    case 'mapList':
      return isRecord(value) ? Object.entries(value).map(([key, entry]) => `${key}=${String(entry)}`) : [];
    case 'bool':
      return value === true;
    case 'int':
    case 'number':
      return typeof value === 'number' ? value : undefined;
    default:
      return typeof value === 'string' ? value : '';
  }
}

/** The step after an input: an empty value REMOVES the key (absent = contract default). */
export function writeField(task: ContractTask, field: StepField, value: unknown): ContractTask {
  return writeValue(task, contractKeyOf(field), value, field.codec);
}

export function writeValue(task: ContractTask, key: string, value: unknown, codec: Codec): ContractTask {
  const next: ContractTask = { ...task };
  const encoded = encode(value, codec);
  if (encoded === undefined) delete next[key];
  else next[key] = encoded;
  return next;
}

function encode(value: unknown, codec: Codec): unknown {
  const strings = (raw: unknown) => (Array.isArray(raw) ? raw.map(String) : []);
  switch (codec) {
    case 'lines': {
      const text = strings(value).join('\n');
      return text.trim() === '' ? undefined : text;
    }
    case 'list': {
      const items = strings(value).filter((item) => item.trim() !== '');
      return items.length > 0 ? items : undefined;
    }
    case 'intList': {
      const items = strings(value)
        .map((item) => item.trim())
        .filter(Boolean)
        .map((item) => (/^-?\d+$/u.test(item) ? Number(item) : item));
      return items.length > 0 ? items : undefined;
    }
    case 'mapList': {
      const entries = strings(value)
        .filter((item) => item.trim() !== '')
        .map((item): [string, string] => {
          const at = item.indexOf('=');
          return at < 0 ? [item.trim(), ''] : [item.slice(0, at).trim(), item.slice(at + 1)];
        });
      return entries.length > 0 ? Object.fromEntries(entries) : undefined;
    }
    case 'bool':
      return value === true ? true : value === false ? false : undefined;
    case 'int':
    case 'number':
      return typeof value === 'number' && Number.isFinite(value) ? value : undefined;
    default:
      return typeof value === 'string' && value.trim() !== '' && value !== NONE_OPTION ? value : undefined;
  }
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

// --- definition ---------------------------------------------------------------

/**
 * The workflow settings the editor does not draw (everything except `tasks`, ignored here). No `Omit`:
 * on a type with an index signature, it would lose the named properties.
 */
export type WorkflowSettings = ContractWorkflow;

/**
 * The definition sent to the contract: the settings as is (unknown fields included), the steps
 * in editor order, positions rounded to the pixel.
 */
export function toDefinition(settings: WorkflowSettings, steps: readonly EditorStep[]): ContractWorkflow {
  const { tasks: _ignored, ...rest } = settings;
  return {
    ...rest,
    tasks: steps.map(({ task }) =>
      validPosition(task.position)
        ? { ...task, position: { x: Math.round(task.position.x), y: Math.round(task.position.y) } }
        : task,
    ),
  };
}

/** JSON of the definition (JSON tab); `parseDefinition` is its inverse, or a readable error. */
export const definitionJson = (definition: ContractWorkflow): string => JSON.stringify(definition, null, 2);

export function parseDefinition(
  text: string,
): { ok: true; workflow: ContractWorkflow } | { ok: false; reason: 'syntax' | 'shape'; detail?: string } {
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch (error) {
    return { ok: false, reason: 'syntax', detail: error instanceof Error ? error.message : undefined };
  }
  if (!isRecord(parsed)) return { ok: false, reason: 'shape' };
  if (parsed['tasks'] !== undefined && !(Array.isArray(parsed['tasks']) && parsed['tasks'].every(isRecord)))
    return { ok: false, reason: 'shape' };
  return { ok: true, workflow: parsed as ContractWorkflow };
}

// --- templates ------------------------------------------------------------------

export type TemplateScan = { steps: string[]; usesItem: boolean; unclosed: boolean };

const STEP_REFERENCE = /\bsteps\s*(?:\.\s*([A-Za-z0-9_-]+)|\[\s*["']([^"']+)["']\s*\])/gu;

/** The steps cited by an expression (`steps.x…` or `steps["x"]…`). */
export function expressionSteps(expression: string): string[] {
  return [...expression.matchAll(STEP_REFERENCE)].map((match) => match[1] ?? match[2] ?? '');
}

/** What a template field cites: steps, `item`, and a `{{` never closed. */
export function scanTemplate(text: string): TemplateScan {
  const expressions: string[] = [];
  let unclosed = false;
  let cursor = 0;
  for (;;) {
    const open = text.indexOf('{{', cursor);
    if (open < 0) break;
    const close = text.indexOf('}}', open + 2);
    if (close < 0) {
      unclosed = true;
      break;
    }
    expressions.push(text.slice(open + 2, close));
    cursor = close + 2;
  }
  return {
    steps: expressions.flatMap(expressionSteps),
    usesItem: expressions.some((expression) => /\bitem(_index)?\b/u.test(expression)),
    unclosed,
  };
}

/** The strings of a value (text, list, object): what a template can contain. */
const stringsIn = (value: unknown): string[] =>
  typeof value === 'string'
    ? [value]
    : Array.isArray(value)
      ? value.flatMap(stringsIn)
      : isRecord(value)
        ? Object.values(value).flatMap(stringsIn)
        : [];

// --- validation locale ----------------------------------------------------------

export const PROBLEM_CODES = [
  'noSteps',
  'nameRequired',
  'nameInvalid',
  'nameDuplicate',
  'dependencyUnknown',
  'dependencySelf',
  'cycle',
  'fieldRequired',
  'exactlyOne',
  'atMostOne',
  'tooLong',
  'range',
  'notInteger',
  'invalidInstant',
  'invalidLock',
  'invalidStatus',
  'invalidEnum',
  'forbiddenHeader',
  'forEachNotAllowed',
  'templateUnclosed',
  'templateNotUpstream',
  'templateItemOutsideForEach',
  'workflowNameRequired',
  'workflowNameInvalid',
  'inputNameInvalid',
  'inputDuplicate',
  'inputDefaultNotAllowed',
  'inputDefaultType',
  'cronInvalid',
  'cronNeedsInfrastructure',
  'slaFraction',
] as const;
export type ProblemCode = (typeof PROBLEM_CODES)[number];

export type Problem = {
  code: ProblemCode;
  /** Name of the step at fault (absent: the workflow itself). */
  step?: string;
  /** The field at fault (contract key, or `inputs.<i>.<field>`). */
  field?: string;
  params?: Record<string, string | number>;
};

type Bounds = { field: string; min: number; max: number; integer: boolean };

const commonBounds = (type: string | undefined): Bounds[] => [
  { field: 'retries', min: 0, max: 10, integer: true },
  { field: 'retry_delay_seconds', min: 0, max: 86_400, integer: true },
  {
    field: 'timeout_seconds',
    min: 1,
    max: LONG_TIMEOUT_TYPES.includes(type ?? '') ? 604_800 : 86_400,
    integer: true,
  },
  { field: 'max_parallel', min: 1, max: 64, integer: true },
];

/**
 * Local validation, before any request: what the server would refuse without question (graph, required
 * fields, bounds, templates citing a step that is not upstream). The server remains the judge
 * (`validateWorkflow`): expression grammar, existence of jobs, connections, permissions.
 */
export function validateDefinition(workflow: ContractWorkflow, savedName?: string): Problem[] {
  const problems: Problem[] = [];
  const tasks = workflow.tasks ?? [];
  const name = (workflow.name ?? '').trim();
  if (!name) problems.push({ code: 'workflowNameRequired', field: 'name' });
  else if (name !== savedName?.trim() && !WORKFLOW_NAME.test(name))
    problems.push({ code: 'workflowNameInvalid', field: 'name' });
  checkNumber(problems, workflow.max_parallel_tasks, {
    field: 'max_parallel_tasks',
    min: 1,
    max: 256,
    integer: true,
  });
  checkNumber(problems, workflow.max_active_runs, {
    field: 'max_active_runs',
    min: 1,
    max: Number.MAX_SAFE_INTEGER,
    integer: true,
  });
  problems.push(...validateInputs(workflow.inputs ?? []));
  problems.push(...validateSchedule(workflow.schedule), ...validateSla(workflow['sla']));

  if (tasks.length === 0) problems.push({ code: 'noSteps' });
  const names = new Set<string>();
  const counted = new Map<string, number>();
  for (const task of tasks) counted.set(task.name ?? '', (counted.get(task.name ?? '') ?? 0) + 1);
  for (const task of tasks) if (task.name) names.add(task.name);

  for (const task of tasks) {
    const step = task.name ?? '';
    const at = (problem: Omit<Problem, 'step'>) => problems.push({ step, ...problem });
    if (!step.trim()) at({ code: 'nameRequired', field: 'name' });
    else if (!STEP_NAME.test(step)) at({ code: 'nameInvalid', field: 'name' });
    else if ((counted.get(step) ?? 0) > 1) at({ code: 'nameDuplicate', field: 'name' });

    for (const parent of dependsOf(task)) {
      if (parent === step) at({ code: 'dependencySelf', field: 'depends' });
      else if (!names.has(parent))
        at({ code: 'dependencyUnknown', field: 'depends', params: { step: parent } });
    }
    validateStep(task, tasks, at);
  }

  const leveled = stepLevels(tasks);
  for (const task of tasks)
    if (task.name && !leveled.has(task.name))
      problems.push({ step: task.name, code: 'cycle', field: 'depends' });
  return problems;
}

function checkNumber(problems: Problem[], value: unknown, bounds: Bounds, step?: string) {
  if (value === undefined || value === null) return;
  const base = { field: bounds.field, ...(step === undefined ? {} : { step }) };
  if (typeof value !== 'number' || !Number.isFinite(value) || (bounds.integer && !Number.isInteger(value)))
    problems.push({ ...base, code: 'notInteger' });
  else if (value < bounds.min || value > bounds.max)
    problems.push({ ...base, code: 'range', params: { min: bounds.min, max: bounds.max } });
}

function validateStep(
  task: ContractTask,
  tasks: readonly ContractTask[],
  at: (problem: Omit<Problem, 'step'>) => void,
) {
  const type = task.type;
  const local: Problem[] = [];
  for (const bounds of commonBounds(type)) checkNumber(local, task[bounds.field], bounds);
  for (const problem of local) at(problem);
  if (
    task.trigger_rule !== undefined &&
    !(TRIGGER_RULES as readonly string[]).includes(String(task.trigger_rule))
  )
    at({ code: 'invalidEnum', field: 'trigger_rule' });
  if (task.lock !== undefined && !LOCK_NAME.test(String(task.lock)))
    at({ code: 'invalidLock', field: 'lock' });
  if (typeof task.description === 'string' && task.description.length > 1024)
    at({ code: 'tooLong', field: 'description', params: { max: 1024 } });
  if (task.for_each !== undefined) {
    if (!FAN_OUT_TYPES.includes(type ?? '') && isStepType(type))
      at({ code: 'forEachNotAllowed', field: 'for_each' });
    if (String(task.for_each).length > 4096)
      at({ code: 'tooLong', field: 'for_each', params: { max: 4096 } });
  }
  if (TARGET_TYPES.includes(type ?? '') && task.infrastructure_id && task.device_id)
    at({ code: 'atMostOne', field: 'device_id', params: { a: 'infrastructure_id', b: 'device_id' } });

  if (!isStepType(type)) return;
  for (const field of visibleFieldsOf(task)) {
    const key = contractKeyOf(field);
    const value = task[key];
    const empty = value === undefined || value === null || (typeof value === 'string' && value.trim() === '');
    if (field.required && empty) at({ code: 'fieldRequired', field: key });
    if (empty) continue;
    if (field.maxLength !== undefined && typeof value === 'string' && value.length > field.maxLength)
      at({ code: 'tooLong', field: key, params: { max: field.maxLength } });
    if (field.enumValues && typeof value === 'string' && !field.enumValues.includes(value))
      at({ code: 'invalidEnum', field: key });
  }
  for (const field of visibleFieldsOf(task)) {
    if (field.codec !== 'int' && field.codec !== 'number') continue;
    const sink: Problem[] = [];
    checkNumber(sink, task[contractKeyOf(field)], {
      field: contractKeyOf(field),
      min: field.min ?? Number.MIN_SAFE_INTEGER,
      max: field.max ?? Number.MAX_SAFE_INTEGER,
      integer: field.codec === 'int',
    });
    sink.forEach(at);
  }

  const exactlyOne = (a: string, b: string) => {
    const count = [task[a], task[b]].filter((value) => value !== undefined && value !== '').length;
    if (count !== 1) at({ code: 'exactlyOne', field: a, params: { a, b } });
  };
  if (type === 'time') {
    exactlyOne('duration_seconds', 'until');
    if (typeof task['until'] === 'string' && !ISO_INSTANT.test(task['until']))
      at({ code: 'invalidInstant', field: 'until' });
  }
  if (type === 'http') exactlyOne('connection_id', 'url');
  if (type === 'wait' && task['sensor'] === 'http') exactlyOne('connection_id', 'url');
  if (type === 'wait' && task['sensor'] === 'run') exactlyOne('job_id', 'workflow_id');
  if (type === 'wait' && task['sensor'] === 'object' && !task['bucket_id'])
    at({ code: 'fieldRequired', field: 'bucket_id' });
  if (type === 'inference' && task['provider'] === 'endpoint' && !task['endpoint_id'])
    at({ code: 'fieldRequired', field: 'endpoint_id' });
  if (
    (type === 'inference' && (task['provider'] === 'openai' || task['provider'] === 'kserve_v2')) ||
    (type === 'agent' && task['provider'] === 'a2a')
  )
    if (!task['connection_id']) at({ code: 'fieldRequired', field: 'connection_id' });
  if (type === 'catalog' && task['action'] === 'run_ingestion' && !task['pipeline'])
    at({ code: 'fieldRequired', field: 'pipeline' });
  if (type === 'catalog' && task['action'] !== 'run_ingestion' && !task['entity'])
    at({ code: 'fieldRequired', field: 'entity' });
  if (type === 'http') {
    for (const header of Object.keys(isRecord(task['headers']) ? task['headers'] : {}))
      if (FORBIDDEN_HEADER.test(header))
        at({ code: 'forbiddenHeader', field: 'headers', params: { header } });
    const statuses = Array.isArray(task['expected_status']) ? task['expected_status'] : [];
    if (statuses.some((status) => !Number.isInteger(status) || Number(status) < 100 || Number(status) > 599))
      at({ code: 'invalidStatus', field: 'expected_status' });
  }

  // Templates and expressions: a cited step must be upstream; `item` exists only under `for_each`.
  const upstream = ancestorsOf(tasks, task.name ?? '');
  const checkReferences = (key: string, cited: string[]) => {
    for (const reference of new Set(cited))
      if (!upstream.has(reference))
        at({ code: 'templateNotUpstream', field: key, params: { step: reference } });
  };
  const templated: [string, string[]][] = [
    ...fieldsOf(type)
      .filter((field) => field.template)
      .map((field): [string, string[]] => [contractKeyOf(field), stringsIn(task[contractKeyOf(field)])]),
    ['for_each', stringsIn(task.for_each)],
  ];
  for (const [key, texts] of templated) {
    for (const text of texts) {
      const scan = scanTemplate(text);
      if (scan.unclosed) at({ code: 'templateUnclosed', field: key });
      checkReferences(key, scan.steps);
      if (scan.usesItem && key !== 'for_each' && task.for_each === undefined)
        at({ code: 'templateItemOutsideForEach', field: key });
    }
  }
  for (const field of fieldsOf(type).filter((candidate) => candidate.expression)) {
    const value = task[contractKeyOf(field)];
    if (typeof value === 'string') checkReferences(contractKeyOf(field), expressionSteps(value));
  }
}

/** One year (366 days): the cap of `sla.max_age_seconds` on the server side (`SlaValidation`). */
export const SLA_MAX_AGE_LIMIT = 366 * 24 * 3600;

/**
 * A cron schedule: valid expression, and an infrastructure — without it, every due time ends in
 * 400 (same rule as the workflow summary, `cronNeedsInfrastructure`).
 */
function validateSchedule(schedule: ContractWorkflow['schedule']): Problem[] {
  const cron = cronOf(schedule);
  if (!cron) return [];
  const problems: Problem[] = [];
  const expression = (cron.cron_expression ?? '').trim();
  if (!expression) problems.push({ code: 'fieldRequired', field: 'schedule.cron_expression' });
  else if (validateCron(expression))
    problems.push({ code: 'cronInvalid', field: 'schedule.cron_expression' });
  if (!cron.infrastructure_id?.trim())
    problems.push({ code: 'cronNeedsInfrastructure', field: 'schedule.infrastructure_id' });
  if (cron.catch_up !== undefined && !(CATCH_UP_POLICIES as readonly string[]).includes(cron.catch_up))
    problems.push({ code: 'invalidEnum', field: 'schedule.catch_up' });
  return problems;
}

/** The bounds of the service level agreement (lot L5), those of the server. */
function validateSla(sla: unknown): Problem[] {
  if (!isRecord(sla)) return [];
  const problems: Problem[] = [];
  checkNumber(problems, sla['max_age_seconds'], {
    field: 'sla.max_age_seconds',
    min: 1,
    max: SLA_MAX_AGE_LIMIT,
    integer: true,
  });
  checkNumber(problems, sla['slow_factor'], { field: 'sla.slow_factor', min: 1, max: 100, integer: false });
  const fraction = sla['timeout_fraction'];
  if (fraction !== undefined && fraction !== null)
    if (typeof fraction !== 'number' || !(fraction > 0 && fraction <= 1))
      problems.push({ code: 'slaFraction', field: 'sla.timeout_fraction' });
  return problems;
}

const INPUT_TYPES = ['string', 'number', 'boolean', 'json', 'date'];
const DATE = /^\d{4}-\d{2}-\d{2}([T ]\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})?)?$/u;

/** Is a value of this input type? (same rule at launch: `workflow-inputs.ts`). */
export function matchesInputType(type: string | undefined, value: string): boolean {
  switch (type) {
    case 'number':
      return value.trim() !== '' && Number.isFinite(Number(value));
    case 'boolean':
      return value === 'true' || value === 'false';
    case 'json':
      try {
        JSON.parse(value);
        return true;
      } catch {
        return false;
      }
    case 'date':
      return DATE.test(value) && !Number.isNaN(Date.parse(value));
    default:
      return true;
  }
}

function validateInputs(inputs: NonNullable<ContractWorkflow['inputs']>): Problem[] {
  const problems: Problem[] = [];
  const seen = new Set<string>();
  inputs.forEach((input, index) => {
    const field = (key: string) => `inputs.${index}.${key}`;
    const name = input.name ?? '';
    if (!INPUT_NAME.test(name)) problems.push({ code: 'inputNameInvalid', field: field('name') });
    else if (seen.has(name)) problems.push({ code: 'inputDuplicate', field: field('name') });
    seen.add(name);
    if (input.type !== undefined && !INPUT_TYPES.includes(input.type))
      problems.push({ code: 'invalidEnum', field: field('type') });
    if (input.default !== undefined && input.default !== '') {
      if (input.enum && input.enum.length > 0 && !input.enum.includes(input.default))
        problems.push({ code: 'inputDefaultNotAllowed', field: field('default') });
      else if (!matchesInputType(input.type, input.default))
        problems.push({ code: 'inputDefaultType', field: field('default') });
    }
  });
  return problems;
}
