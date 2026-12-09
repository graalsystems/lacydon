// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import type { ContractInfrastructure } from '@/api/contract';

/**
 * Choix de l'infrastructure d'un run — la logique pure, testée seule (`infrastructure-choice.test.ts`).
 *
 * Règle, tirée du backend et de l'outil MCP `run_job` (`resolveInfrastructure`) :
 *   - une infrastructure **verrouillée** (`locked`) n'accueille pas de run : elle n'est pas proposée ;
 *   - **une seule** utilisable : elle est implicite, aucun dialogue ;
 *   - **plusieurs** : l'utilisateur choisit (dialogue `ResourceForm`) ;
 *   - **aucune** : le lancement est impossible, et on le dit — plutôt que d'envoyer une requête
 *     dont on sait qu'elle finira en 400 `MISSING_PARAMETER`.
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

/** Schéma du dialogue de choix : une infrastructure parmi celles proposées, rien d'autre. */
export const infrastructureChoiceSchema = (options: UsableInfrastructure[]) =>
  z.object({
    infrastructureId: z.custom<string>(
      (value) => typeof value === 'string' && options.some((option) => option.id === value),
      'required',
    ),
  });
