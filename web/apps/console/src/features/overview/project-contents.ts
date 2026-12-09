// SPDX-License-Identifier: Apache-2.0
import type { ContractRun } from '@/api/contract';
import { PROJECT_LABEL } from '@/features/data/connections/connection-api';

/**
 * Ce qui est rattaché à un projet (retour de Vincent du 2026-11-06 : vue d'ensemble « très vide ») —
 * les règles de rattachement, pures et testées (`project-contents.test.ts`).
 *
 * Trois façons d'appartenir à un projet, comme au backend :
 *   - la ressource VIT sous le projet (`/projects/{id}/jobs|workflows|triggers|connections|endpoints`) :
 *     la liste du projet suffit ;
 *   - elle porte `project_id` (espace de travail, `WorkspaceManager`) ;
 *   - elle porte le label `graal.systems/project` (entrepôt, flux, bucket, secret :
 *     `DataResourceRights#project`, ADR 0096). Un entrepôt ou un flux GÉRÉ que désigne une connexion du
 *     projet (`data_warehouse_id`, `stream_id`, ADR 0108) en fait partie aussi.
 *
 * Les listes du locataire (entrepôts, flux, espaces de travail) sont lues UNE fois et filtrées ici :
 * aucune requête par ligne.
 */
/** Lignes montrées par section ; le compteur et « Voir tout » disent le reste. */
export const SECTION_PREVIEW = 5;

type Labelled = { id?: string | null; labels?: Record<string, string> | null };
type Linked = { data_warehouse_id?: string | null; stream_id?: string | null };

export const attachedByLabel = (projectId: string, item: Labelled): boolean =>
  item.labels?.[PROJECT_LABEL] === projectId;

/** Entrepôts (bases) du projet : label de rattachement, ou désignés par une connexion du projet. */
export function projectWarehouses<T extends Labelled>(
  projectId: string,
  warehouses: T[],
  connections: Linked[],
): T[] {
  const linked = new Set(connections.map((connection) => connection.data_warehouse_id).filter(Boolean));
  return warehouses.filter(
    (item) => attachedByLabel(projectId, item) || (item.id ? linked.has(item.id) : false),
  );
}

/** Flux du projet : label de rattachement, ou désignés par une connexion du projet. */
export function projectStreams<T extends Labelled>(
  projectId: string,
  streams: T[],
  connections: Linked[],
): T[] {
  const linked = new Set(connections.map((connection) => connection.stream_id).filter(Boolean));
  return streams.filter(
    (item) => attachedByLabel(projectId, item) || (item.id ? linked.has(item.id) : false),
  );
}

/** Espaces de travail du projet (`project_id`, facultatif au contrat). */
export const projectWorkspaces = <T extends { project_id?: string | null }>(
  projectId: string,
  workspaces: T[],
): T[] => workspaces.filter((workspace) => workspace.project_id === projectId);

/**
 * Le dernier run de chaque job, d'après `GET /projects/{id}/runs` (les plus récents du projet, une
 * requête). Un job absent de cette fenêtre n'a pas de dernier run CONNU ici — l'écran dit « aucun run
 * récent », jamais « jamais lancé ».
 */
export function lastRunByJob(runs: ContractRun[]): Map<string, ContractRun> {
  const latest = new Map<string, ContractRun>();
  for (const run of runs) {
    if (!run.job_id) continue;
    const known = latest.get(run.job_id);
    if (!known || (run.created ?? '') > (known.created ?? '')) latest.set(run.job_id, run);
  }
  return latest;
}

/** Nombre de jobs par type (`options.type`), du plus fréquent au plus rare, puis par nom de type. */
export function jobTypeCounts(jobs: { options?: { type?: string } | undefined }[]): [string, number][] {
  const counts = new Map<string, number>();
  for (const job of jobs) {
    const type = job.options?.type ?? 'python';
    counts.set(type, (counts.get(type) ?? 0) + 1);
  }
  return [...counts].sort(([a, x], [b, y]) => y - x || a.localeCompare(b));
}

/** Tri « le plus récent d'abord » sur une date ISO (absente = la plus ancienne). */
export const byRecent =
  <T>(at: (item: T) => string | null | undefined) =>
  (a: T, b: T): number =>
    (at(b) ?? '').localeCompare(at(a) ?? '');
