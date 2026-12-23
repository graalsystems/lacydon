// SPDX-License-Identifier: Apache-2.0
import { bindingsOf, type BindingRole } from '@/features/jobs/connection-bindings';
import { stepTarget } from './step-links';
import type { EditorStep } from './workflow-graph';

/**
 * The INPUTS and OUTPUTS of a step, carried by its card (feedback from Vincent of 2026-11-08: "put the
 * inputs and outputs directly on the job card"). The graph now draws only the CONTROL flow;
 * the DATA flow reads on the cards (chips), through the highlighting of a connection (hover of a
 * chip, row of the "Data" panel) and in that panel.
 *
 * Source of the bindings (ADR 0109): `options.connection_bindings` of the job a `job` step launches (the list of
 * the project's jobs, one request); a `script` step that itself carries `connection_bindings` (unknown field
 * kept by the editor) shows them too. Derived, never written into the definition.
 */
export type IoPill = {
  connectionId: string;
  role: BindingRole;
  /** Prefixes of the run variables, without duplicates (a job can bind the same connection twice). */
  prefixes: string[];
  /** Name of the connection, if known from the project list; otherwise the short id is shown. */
  name?: string;
  /** Type of the connection (icon, tooltip). */
  type?: string;
};

export type StepIo = { sources: IoPill[]; destinations: IoPill[] };

/** A connection of the workflow, for the "Data" panel: who reads it, who writes it (step ids). */
export type DataConnection = {
  connectionId: string;
  name?: string;
  type?: string;
  readers: string[];
  writers: string[];
};

export type WorkflowIo = {
  byStep: Map<string, StepIo>;
  connections: DataConnection[];
  /** Prefix common to the connection names ("c360-"), removed from the chips. */
  commonPrefix: string;
};

/** At most two chips per row; beyond that, "+N". */
export const IO_PILLS_PER_ROW = 2;

type JobLike = { id?: string; options?: unknown };
type ConnectionLike = { id?: string; name?: string; type?: string };

export const EMPTY_IO: WorkflowIo = { byStep: new Map(), connections: [], commonPrefix: '' };

/** The bindings of each step and the inventory of the workflow's connections, in step order. */
export function workflowIo(
  steps: readonly EditorStep[],
  jobs: readonly JobLike[] | undefined,
  connections?: readonly ConnectionLike[],
): WorkflowIo {
  const byJob = new Map((jobs ?? []).flatMap((job) => (job.id ? [[job.id, job] as const] : [])));
  const byId = new Map((connections ?? []).flatMap((item) => (item.id ? [[item.id, item] as const] : [])));
  const byStep = new Map<string, StepIo>();
  const inventory = new Map<string, DataConnection>();
  for (const step of steps) {
    const target = stepTarget(step.task);
    const options =
      target?.kind === 'job'
        ? byJob.get(target.id)?.options
        : step.task.type === 'script'
          ? step.task
          : undefined;
    const bindings = bindingsOf(options).filter((binding) => binding.connection_id);
    if (bindings.length === 0) continue;
    const io: StepIo = { sources: [], destinations: [] };
    for (const binding of bindings) {
      const known = byId.get(binding.connection_id);
      const row = binding.role === 'source' ? io.sources : io.destinations;
      let pill = row.find((item) => item.connectionId === binding.connection_id);
      if (!pill) {
        pill = {
          connectionId: binding.connection_id,
          role: binding.role,
          prefixes: [],
          ...(known?.name ? { name: known.name } : {}),
          ...(known?.type ? { type: known.type } : {}),
        };
        row.push(pill);
      }
      if (binding.prefix && !pill.prefixes.includes(binding.prefix)) pill.prefixes.push(binding.prefix);
      let entry = inventory.get(binding.connection_id);
      if (!entry) {
        entry = {
          connectionId: binding.connection_id,
          ...(known?.name ? { name: known.name } : {}),
          ...(known?.type ? { type: known.type } : {}),
          readers: [],
          writers: [],
        };
        inventory.set(binding.connection_id, entry);
      }
      const list = binding.role === 'source' ? entry.readers : entry.writers;
      if (!list.includes(step.id)) list.push(step.id);
    }
    byStep.set(step.id, io);
  }
  const list = [...inventory.values()];
  return {
    byStep,
    connections: list,
    commonPrefix: commonNamePrefix(list.flatMap((item) => (item.name ? [item.name] : []))),
  };
}

/** Number of rows (sources, destinations) a card carries: 0, 1 or 2. */
export const ioRowsOf = (io: StepIo | undefined): number =>
  io ? (io.sources.length > 0 ? 1 : 0) + (io.destinations.length > 0 ? 1 : 0) : 0;

/** The chips shown in a row, and the number of those that go into "+N". */
export function visiblePills<T>(pills: readonly T[], max = IO_PILLS_PER_ROW): { shown: T[]; more: T[] } {
  // Beyond `max`, the following ones go into "+N" (tooltip: their names).
  if (pills.length <= max) return { shown: [...pills], more: [] };
  return { shown: pills.slice(0, max), more: pills.slice(max) };
}

/** Characters of a label when two chips share a row (measured: ~10 fit in a card). */
export const IO_PAIR_LABEL_MAX = 10;

/**
 * The label of a chip sharing its row, cut IN THE MIDDLE: the end of the name is what distinguishes two
 * neighboring connections (`pennylanemock-lyon`, `pennylanemock-paris` → `penny…lyon`, `penn…paris`) — a cut at
 * the end made them identical (`pennylane…`). The last segment is kept whole if it leaves 3 leading characters.
 */
export function pairLabel(label: string, max = IO_PAIR_LABEL_MAX): string {
  if (label.length <= max) return label;
  const last = label.split(/[-_.]/u).at(-1) ?? '';
  const tail = last && last.length <= max - 4 ? last : label.slice(-Math.floor((max - 1) / 2));
  return `${label.slice(0, max - 1 - tail.length)}…${tail}`;
}

/**
 * The labels of a row: intact if they fit TOGETHER (≈ 2 × `IO_PAIR_LABEL_MAX` characters), otherwise each
 * cut in the middle within the room its neighbor leaves it (at least `IO_PAIR_LABEL_MAX`).
 */
export function rowLabels(labels: readonly string[], max = IO_PAIR_LABEL_MAX): string[] {
  const total = labels.reduce((sum, label) => sum + label.length, 0);
  if (labels.length < 2 || total <= 2 * max) return [...labels];
  return labels.map((label) => pairLabel(label, Math.max(max, 2 * max - (total - label.length))));
}

/** Does a step read or write this connection? */
export const stepUses = (io: StepIo | undefined, connectionId: string): boolean =>
  Boolean(
    io &&
    (io.sources.some((pill) => pill.connectionId === connectionId) ||
      io.destinations.some((pill) => pill.connectionId === connectionId)),
  );

/**
 * The prefix common to the names (at a "-" or "_" boundary), if something remains of each name:
 * `c360-ui-boondmanager-com`, `c360-base-dlt` → `c360-`. A single name: no prefix (nothing to compare).
 */
export function commonNamePrefix(names: readonly string[]): string {
  if (names.length < 2) return '';
  let prefix = names[0]!;
  for (const name of names.slice(1)) {
    let index = 0;
    while (index < prefix.length && index < name.length && prefix[index] === name[index]) index += 1;
    prefix = prefix.slice(0, index);
  }
  const cut = Math.max(prefix.lastIndexOf('-'), prefix.lastIndexOf('_'));
  if (cut < 0) return '';
  const result = prefix.slice(0, cut + 1);
  return names.every((name) => name.length > result.length) ? result : '';
}

/** Domain suffixes recognized in a name derived from a host (`api-webflow-com`). */
const TLDS = new Set([
  'com',
  'fr',
  'net',
  'org',
  'io',
  'eu',
  'de',
  'uk',
  'co',
  'ai',
  'app',
  'dev',
  'cloud',
  'systems',
  'internal',
  'local',
]);

/**
 * The SHORT name of a connection on a chip: without the common prefix of the workflow, and a name taken from a
 * host reduced to its domain name (`c360-ui-boondmanager-com` → `boondmanager`,
 * `c360-app-pennylane-com-france` → `pennylane-france`, `c360-login-microsoftonline-com` → `microsoftonline`).
 * The full name stays in the tooltip and the "Data" panel.
 */
export function shortConnectionName(name: string, commonPrefix = ''): string {
  const rest = commonPrefix && name.startsWith(commonPrefix) ? name.slice(commonPrefix.length) : name;
  const parts = rest.split(/[-_.]/u).filter(Boolean);
  // The LAST domain suffix that is not the first word: what precedes is the host, what follows a
  // qualifier (`-france`, the account).
  let tld = -1;
  for (let index = parts.length - 1; index > 0; index -= 1)
    if (TLDS.has(parts[index]!.toLowerCase())) {
      tld = index;
      break;
    }
  if (tld < 1) return rest || name;
  return [parts[tld - 1]!, ...parts.slice(tld + 1)].join('-');
}

/** The label of a chip: the short name, otherwise the id (short if opaque). */
export const pillLabel = (
  pill: { name?: string; connectionId: string },
  commonPrefix: string,
  short: (id: string) => string,
) => (pill.name ? shortConnectionName(pill.name, commonPrefix) : short(pill.connectionId));
