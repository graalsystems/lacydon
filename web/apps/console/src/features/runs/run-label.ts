// SPDX-License-Identifier: Apache-2.0
import { shortId } from '@/features/references/reference-kinds';

/**
 * How to designate a run in a list or a title (feedback from Vincent of 2026-11-06: "#—" on all the
 * runs of a dlt job in production, whose API does not set `metadata.number`): its NUMBER if there is one,
 * otherwise its NAME, otherwise its short id (8 characters of a UUID, in monospace). Never a lone dash.
 */
export type RunLabel = { kind: 'number' | 'name' | 'id'; text: string };

type LabelledRun = { id?: string; name?: string; metadata?: Record<string, unknown> };

export function runLabel(run: LabelledRun): RunLabel {
  const number = run.metadata?.['number'];
  if (typeof number === 'number' && Number.isFinite(number) && number > 0)
    return { kind: 'number', text: `#${number}` };
  const name = typeof run.name === 'string' ? run.name.trim() : '';
  if (name !== '') return { kind: 'name', text: name };
  return { kind: 'id', text: run.id ? shortId(run.id) : '' };
}

/** Sort key of a run list: the number first, then the creation date (runs without a number). */
export const runSortValue = (run: LabelledRun & { created?: string }): string => {
  const number = run.metadata?.['number'];
  return typeof number === 'number' && number > 0
    ? `1:${String(number).padStart(12, '0')}`
    : `0:${run.created ?? ''}`;
};
