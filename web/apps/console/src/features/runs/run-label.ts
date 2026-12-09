// SPDX-License-Identifier: Apache-2.0
import { shortId } from '@/features/references/reference-kinds';

/**
 * Comment désigner un run dans une liste ou un titre (retour de Vincent du 2026-11-06 : « #— » sur tous les
 * runs d'un job dlt en prod, dont l'API ne pose pas `metadata.number`) : son NUMÉRO s'il existe, sinon son
 * NOM, sinon son identifiant court (8 caractères d'un UUID, en chasse fixe). Jamais un tiret seul.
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

/** Clé de tri d'une liste de runs : le numéro d'abord, puis la date de création (les runs sans numéro). */
export const runSortValue = (run: LabelledRun & { created?: string }): string => {
  const number = run.metadata?.['number'];
  return typeof number === 'number' && number > 0
    ? `1:${String(number).padStart(12, '0')}`
    : `0:${run.created ?? ''}`;
};
