// SPDX-License-Identifier: Apache-2.0
import type { ContractRun } from '@/api/contract';
import { PROJECT_LABEL } from '@/features/data/connections/connection-api';

/**
 * What is attached to a project (feedback from Vincent of 2026-11-06: overview "very empty") —
 * the attachment rules, pure and tested (`project-contents.test.ts`).
 *
 * Three ways of belonging to a project, as in the backend:
 *   - the resource LIVES under the project (`/projects/{id}/jobs|workflows|triggers|connections|endpoints`):
 *     the project list is enough;
 *   - it carries `project_id` (workspace, `WorkspaceManager`);
 *   - it carries the label `graal.systems/project` (warehouse, stream, bucket, secret:
 *     `DataResourceRights#project`, ADR 0096). A MANAGED warehouse or stream pointed to by a connection
 *     of the project (`data_warehouse_id`, `stream_id`, ADR 0108) is part of it too.
 *
 * The tenant lists (warehouses, streams, workspaces) are read ONCE and filtered here:
 * no request per row.
 */
/** Rows shown per section; the counter and "See all" tell the rest. */
export const SECTION_PREVIEW = 5;

type Labelled = { id?: string | null; labels?: Record<string, string> | null };
type Linked = { data_warehouse_id?: string | null; stream_id?: string | null };

export const attachedByLabel = (projectId: string, item: Labelled): boolean =>
  item.labels?.[PROJECT_LABEL] === projectId;

/** Warehouses (databases) of the project: attachment label, or pointed to by a connection of the project. */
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

/** Streams of the project: attachment label, or pointed to by a connection of the project. */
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

/** Workspaces of the project (`project_id`, optional in the contract). */
export const projectWorkspaces = <T extends { project_id?: string | null }>(
  projectId: string,
  workspaces: T[],
): T[] => workspaces.filter((workspace) => workspace.project_id === projectId);

/**
 * The last run of each job, from `GET /projects/{id}/runs` (the most recent of the project, one
 * request). A job absent from this window has no KNOWN last run here — the screen says "no recent
 * run", never "never launched".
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

/** Number of jobs per type (`options.type`), from the most frequent to the rarest, then by type name. */
export function jobTypeCounts(jobs: { options?: { type?: string } | undefined }[]): [string, number][] {
  const counts = new Map<string, number>();
  for (const job of jobs) {
    const type = job.options?.type ?? 'python';
    counts.set(type, (counts.get(type) ?? 0) + 1);
  }
  return [...counts].sort(([a, x], [b, y]) => y - x || a.localeCompare(b));
}

/** "Most recent first" sort on an ISO date (absent = the oldest). */
export const byRecent =
  <T>(at: (item: T) => string | null | undefined) =>
  (a: T, b: T): number =>
    (at(b) ?? '').localeCompare(at(a) ?? '');
