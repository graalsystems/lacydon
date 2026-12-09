// SPDX-License-Identifier: Apache-2.0
import { apiFetch, apiRequest } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Aperçu d'une étape d'un job low-code (lot L07, F2.4) — `createLowCodePreview`, `findLowCodePreview`.
 * Un run ÉPHÉMÈRE (le DAG réduit à l'étape et à ses ancêtres), lancé comme n'importe quel run : il
 * exige `/run/create` et consomme du quota ; le job n'est pas modifié. Le statut se RELIT toutes les
 * 2,5 s jusqu'à `complete` ou `failed`.
 */
export type PreviewStatus = 'pending' | 'running' | 'complete' | 'failed';
export type LowCodePreview = {
  id?: string;
  job_id?: string;
  project_id?: string;
  task_id?: string;
  run_id?: string;
  status?: PreviewStatus;
  result?: {
    task_id?: string;
    columns?: { name?: string; type?: string }[];
    rows?: unknown[][];
    truncated?: boolean;
  };
  error?: string;
  created?: string;
  updated?: string;
};

export const PREVIEW_POLL_MS = 2_500;
export const PREVIEW_DEFAULT_LIMIT = 100;
export const PREVIEW_MAX_LIMIT = 500;

export const isPreviewDone = (status: string | undefined) => status === 'complete' || status === 'failed';

const previewsUrl = (jobId: string) => `/jobs/${encodeURIComponent(jobId)}/previews`;

/**
 * `POST /jobs/{id}/previews` → **202 avec un corps** (l'aperçu créé). Le mutator de `@graal/api` ne
 * lit aucun corps de 202 (`readBody`, pensé pour les suppressions) : on relit donc la réponse ici,
 * dont le flux n'a pas été consommé. Défaut signalé au propriétaire de `packages/api`.
 */
export async function createPreview(
  jobId: string,
  input: { task: string; limit?: number; infrastructure_id?: string },
): Promise<LowCodePreview> {
  const { data, response } = await apiRequest<LowCodePreview | undefined>({
    url: previewsUrl(jobId),
    method: 'POST',
    data: input,
  });
  if (data) return data;
  const text = response.bodyUsed ? '' : await response.text();
  return (text ? JSON.parse(text) : {}) as LowCodePreview;
}

export const getPreview = (jobId: string, previewId: string, signal?: AbortSignal) =>
  apiFetch<LowCodePreview>({
    url: `${previewsUrl(jobId)}/${encodeURIComponent(previewId)}`,
    method: 'GET',
    signal,
  });

export const previewKeys = {
  preview: (tenant: string, jobId: string, previewId: string) =>
    [tenant, 'job', jobId, 'preview', previewId] as const,
};

export const previewQuery = (tenant: string, jobId: string, previewId: string) =>
  queryOptions({
    queryKey: previewKeys.preview(tenant, jobId, previewId),
    queryFn: ({ signal }) => getPreview(jobId, previewId, signal),
    refetchInterval: (query) => (isPreviewDone(query.state.data?.status) ? false : PREVIEW_POLL_MS),
  });

/** Les étapes du DAG d'un job low-code (`options.definition.tasks`), dans l'ordre du DAG. */
export function dagTasks(options: unknown): { id: string; type?: string }[] {
  const definition = (options as { definition?: unknown } | undefined)?.definition;
  const parsed: unknown = typeof definition === 'string' ? safeJson(definition) : definition;
  const tasks = (parsed as { tasks?: unknown } | undefined)?.tasks;
  if (!Array.isArray(tasks)) return [];
  return tasks
    .filter(
      (task): task is { id: string; type?: string } => typeof (task as { id?: unknown })?.id === 'string',
    )
    .map((task) => ({ id: task.id, ...(typeof task.type === 'string' ? { type: task.type } : {}) }));
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}
