// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch, type JsonPatchOperation } from '@graal/api';
import type { ContractWorkflow, ContractWorkflowRevision } from '@/api/contract';

/**
 * History of the definitions of a workflow (ADR 0102 §6), without React. Restoring a revision means
 * saving its definition: a JSON Patch computed against the CURRENT workflow (rule 5 of `web/CLAUDE.md`),
 * which the server records as a new revision.
 */

/** What the server sets: never taken from a revision, always kept from the current workflow. */
const SERVER_KEYS = ['id', 'project_id', 'created', 'updated', 'identity_id', 'metadata'] as const;

/** The workflow after restoration: the definition of the revision, and what the server sets, as it is. */
export function restoredWorkflow(current: ContractWorkflow, definition: ContractWorkflow): ContractWorkflow {
  const next: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(definition))
    if (!(SERVER_KEYS as readonly string[]).includes(key)) next[key] = value;
  for (const key of SERVER_KEYS) if (key in current) next[key] = current[key];
  return next as ContractWorkflow;
}

/** The operations that bring the current workflow back to the definition of the revision (empty: identical). */
export const restorePatch = (current: ContractWorkflow, definition: ContractWorkflow): JsonPatchOperation[] =>
  toJsonPatch(current, restoredWorkflow(current, definition));

/** The most recent revision (the contract list arrives newest first, we do not rely on it). */
export function latestRevision(revisions: readonly ContractWorkflowRevision[]): number | undefined {
  const numbers = revisions.map((item) => item.revision).filter((value) => typeof value === 'number');
  return numbers.length > 0 ? Math.max(...numbers) : undefined;
}
