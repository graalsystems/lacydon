// SPDX-License-Identifier: Apache-2.0
/**
 * The definitions of a project as a zip (ADR 0137): export (`GET /projects/{projectId}/export`, with
 * `summary=true` for what it would hold and leave out) and import
 * (`POST /projects/{projectId}/imports/project`: a dry run, then the write of the plan that was read).
 */
import { apiFetch } from '@graal/api';

export type ExportSummary = {
  counts?: Record<string, number>;
  left_out?: Record<string, number>;
  requires?: string[];
};

export type ImportField = { path: string; before?: unknown; after?: unknown };
export type ImportChange = {
  kind: string;
  name: string;
  action: 'create' | 'update' | 'unchanged';
  fields?: ImportField[];
  schedule_held_back?: boolean;
};
export type ImportMissing = { reference: string; reason: string; cited_by?: string[] };
export type ImportPlan = {
  digest: string;
  applicable: boolean;
  changes: ImportChange[];
  missing?: ImportMissing[];
};

export type ImportedItem = {
  kind: string;
  name: string;
  outcome: 'created' | 'updated' | 'unchanged' | 'refused' | 'not_reached';
  error?: string;
};
export type ImportResult = { complete: boolean; items: ImportedItem[] };

const base = (projectId: string) => `/projects/${encodeURIComponent(projectId)}`;

export const exportSummary = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ExportSummary>({
    url: `${base(projectId)}/export`,
    method: 'GET',
    params: { summary: true },
    ...(signal ? { signal } : {}),
  });

export const exportArchive = (projectId: string) =>
  apiFetch<Blob>({ url: `${base(projectId)}/export`, method: 'GET', responseType: 'blob' });

const send = <T>(projectId: string, archive: Blob, params: Record<string, unknown>) =>
  apiFetch<T>({
    url: `${base(projectId)}/imports/project`,
    method: 'POST',
    params,
    body: archive,
    headers: { 'Content-Type': 'application/zip' },
  });

export const planImport = (projectId: string, archive: Blob, startSchedules: boolean) =>
  send<ImportPlan>(projectId, archive, { dry_run: true, start_schedules: startSchedules });

export const applyImport = (projectId: string, archive: Blob, startSchedules: boolean, digest: string) =>
  send<ImportResult>(projectId, archive, {
    dry_run: false,
    start_schedules: startSchedules,
    expected: digest,
  });
