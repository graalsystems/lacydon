// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import type { ContractInfrastructure } from '@/api/contract';

/**
 * Choice of the infrastructure of a run — the pure logic, tested on its own (`infrastructure-choice.test.ts`).
 *
 * Rule, taken from the backend and the `run_job` MCP tool (`resolveInfrastructure`):
 *   - a **locked** infrastructure (`locked`) takes no run: it is not offered;
 *   - **only one** usable: it is implicit, no dialog;
 *   - **several**: the user chooses (`ResourceForm` dialog);
 *   - **none**: launching is impossible, and we say so — rather than sending a request
 *     known to end in 400 `MISSING_PARAMETER`.
 */
export type UsableInfrastructure = { id: string; name: string; detail: string };

export function usableInfrastructures(items: ContractInfrastructure[] | undefined): UsableInfrastructure[] {
  return (items ?? [])
    .filter(
      (item): item is ContractInfrastructure & { id: string } =>
        typeof item.id === 'string' && item.id !== '',
    )
    .filter((item) => item.locked !== true)
    .map((item) => ({
      id: item.id,
      name: item.name?.trim() || item.id,
      detail: [item.type, item.location]
        .filter((part) => typeof part === 'string' && part !== '')
        .join(' · '),
    }));
}

export type InfrastructureDecision =
  | { kind: 'none' }
  | { kind: 'implicit'; infrastructureId: string }
  | { kind: 'choose'; options: UsableInfrastructure[] };

export function decideInfrastructure(items: ContractInfrastructure[] | undefined): InfrastructureDecision {
  const usable = usableInfrastructures(items);
  if (usable.length === 0) return { kind: 'none' };
  if (usable.length === 1) return { kind: 'implicit', infrastructureId: usable[0]!.id };
  return { kind: 'choose', options: usable };
}

/** Schema of the choice dialog: one infrastructure among those offered, nothing else. */
export const infrastructureChoiceSchema = (options: UsableInfrastructure[]) =>
  z.object({
    infrastructureId: z.custom<string>(
      (value) => typeof value === 'string' && options.some((option) => option.id === value),
      'required',
    ),
  });
