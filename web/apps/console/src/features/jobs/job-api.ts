// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import type { ContractJob } from '@/api/contract';

/**
 * `POST /projects/{projectId}/jobs` — `createJobForProject` au contrat (`merged.yaml`), corps et
 * réponse `Job`, média `application/vnd.graal.systems.v1.job+json` (d'où `resource: 'job'`).
 *
 * TODO client généré : l'opération manque au client de la console (`src/api/contract.ts` n'a
 * aucune création de job) et `web/packages/api` est régénéré depuis `backend/protocol` par C7.
 * Cet appel typé local disparaît au profit du client orval quand il sera là.
 *
 * Réponses attendues : 201 (le backend répond `created`, le contrat déclare 200), 400 si le corps
 * est incomplet, 409 si le nom existe déjà dans le projet, et **501 `feature_disabled`** pour un
 * type de job non encore prouvé (liste blanche de C10) — que l'assistant affiche « fonction
 * indisponible », jamais en erreur rouge.
 */
export const createJob = (projectId: string, job: Record<string, unknown>) =>
  apiFetch<ContractJob>({ url: `/projects/${projectId}/jobs`, method: 'POST', data: job, resource: 'job' });
