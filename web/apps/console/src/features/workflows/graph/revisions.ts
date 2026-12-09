// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch, type JsonPatchOperation } from '@graal/api';
import type { ContractWorkflow, ContractWorkflowRevision } from '@/api/contract';

/**
 * Historique des définitions d'un workflow (ADR 0102 §6), sans React. Restaurer une révision, c'est
 * enregistrer sa définition : un JSON Patch calculé contre le workflow COURANT (règle 5 de `web/CLAUDE.md`),
 * que le serveur inscrit comme une nouvelle révision.
 */

/** Ce que pose le serveur : jamais repris d'une révision, toujours gardé du workflow courant. */
const SERVER_KEYS = ['id', 'project_id', 'created', 'updated', 'identity_id', 'metadata'] as const;

/** Le workflow après restauration : la définition de la révision, et ce que le serveur pose, tel qu'il est. */
export function restoredWorkflow(current: ContractWorkflow, definition: ContractWorkflow): ContractWorkflow {
  const next: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(definition))
    if (!(SERVER_KEYS as readonly string[]).includes(key)) next[key] = value;
  for (const key of SERVER_KEYS) if (key in current) next[key] = current[key];
  return next as ContractWorkflow;
}

/** Les opérations qui ramènent le workflow courant à la définition de la révision (vide : identiques). */
export const restorePatch = (current: ContractWorkflow, definition: ContractWorkflow): JsonPatchOperation[] =>
  toJsonPatch(current, restoredWorkflow(current, definition));

/** La révision la plus récente (la liste du contrat arrive les plus récentes d'abord, on ne s'y fie pas). */
export function latestRevision(revisions: readonly ContractWorkflowRevision[]): number | undefined {
  const numbers = revisions.map((item) => item.revision).filter((value) => typeof value === 'number');
  return numbers.length > 0 ? Math.max(...numbers) : undefined;
}
