// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { LowCodeColumn } from '../dag';
import type { ExportLanguage } from '../node-types';

/**
 * Low-code template gallery and actions on a DAG (#54, 2026-10-06) — `findTemplates`,
 * `findTemplateVersions`, `findTemplateMetadata`, `GenerateTemplate`, `findTasks`, `applyTask`.
 * Local typed calls on `packages/api/contract/merged.yaml` (same decision as `src/api/contract.ts`).
 *
 * What the backend returns (`LowCodeHandler`, read on 2026-10-06), where the contract stays vague:
 *   - the metadata of a version and the rendered DAG come out as `application/json`, while the
 *     contract declares NO body for them; `applyTask` returns `verify.json` (`application/json`)
 *     where the contract declares a binary `*\/*`. Gaps declared in `handlers.contract.test.ts`;
 *   - permissions on the tenant: `/lowcode/read` to read the gallery, `/lowcode/execute` to
 *     render a template and check a DAG (the Tenant Member only has read);
 *   - interpreter switched off (`graal.code.etl-interpreter.enabled`) → 501 `feature_disabled`.
 */
export type ContractTemplateSummary = { name: string; latest_version?: string; description?: string };

/** Type of a template parameter (`metadata.json`: `string`, `array`…). */
export type TemplateParameterType = 'string' | 'integer' | 'number' | 'boolean' | 'array' | 'object';
export type TemplateParameter = {
  name: string;
  type?: TemplateParameterType | string;
  description?: string;
  example?: unknown;
};
export type ContractTemplateMetadata = {
  name?: string;
  version?: string;
  description?: string;
  parameters?: TemplateParameter[];
};

const enc = encodeURIComponent;

/** Addresses of the gallery (`/$tenant/editor/templates[/$templateName]`). */
export const templatesHref = (tenantId: string): string => `/${tenantId}/editor/templates`;
export const templateHref = (tenantId: string, name: string): string =>
  `/${tenantId}/editor/templates/${enc(name)}`;

export const findTemplates = (signal?: AbortSignal) =>
  apiFetch<ContractTemplateSummary[]>({ url: '/templates', method: 'GET', signal });

export const findTemplateVersions = (name: string, signal?: AbortSignal) =>
  apiFetch<string[]>({ url: `/templates/${enc(name)}/versions`, method: 'GET', signal });

export const findTemplateMetadata = (name: string, version: string, signal?: AbortSignal) =>
  apiFetch<ContractTemplateMetadata>({
    url: `/templates/${enc(name)}/versions/${enc(version)}`,
    method: 'GET',
    signal,
  });

/** `POST /renders/{name}/versions/{version}`: the engine's DAG, filled INSIDE the JSON tree (201). */
export const generateTemplate = (name: string, version: string, values: Record<string, unknown>) =>
  apiFetch<unknown>({ url: `/renders/${enc(name)}/versions/${enc(version)}`, method: 'POST', data: values });

/** The report of the engine's `verify`: `[schema per task, frameworks able to run it]`. */
export type VerifyReport = { schemas: Record<string, LowCodeColumn[]>; frameworks: string[] };

/** Reads the engine's report without trusting it (`full_dag_check`, returned as is). */
export function parseVerifyReport(raw: unknown): VerifyReport {
  const [schemas, frameworks] = Array.isArray(raw) ? raw : [];
  const table: Record<string, LowCodeColumn[]> = {};
  if (typeof schemas === 'object' && schemas !== null && !Array.isArray(schemas)) {
    for (const [task, columns] of Object.entries(schemas as Record<string, unknown>)) {
      table[task] = Array.isArray(columns)
        ? columns
            .filter(
              (column): column is { name: string; type: string } =>
                typeof column === 'object' &&
                column !== null &&
                typeof (column as { name?: unknown }).name === 'string',
            )
            .map((column) => ({ name: column.name, type: String(column.type) as LowCodeColumn['type'] }))
        : [];
    }
  }
  return {
    schemas: table,
    frameworks: Array.isArray(frameworks) ? frameworks.filter((item) => typeof item === 'string') : [],
  };
}

/** `POST /tasks/actions` `{type: 'verify', language, dag}` — the engine judges the DAG without producing anything. */
export const verifyDag = (dag: unknown, language: ExportLanguage) =>
  apiFetch<unknown>({
    url: '/tasks/actions',
    method: 'POST',
    data: { type: 'verify', language, dag },
  }).then(parseVerifyReport);

export const templateKeys = {
  all: (tenant: string) => [tenant, 'templates'] as const,
  versions: (tenant: string, name: string) => [tenant, 'templates', name, 'versions'] as const,
  metadata: (tenant: string, name: string, version: string) =>
    [tenant, 'templates', name, 'versions', version] as const,
};

/** 501: a switched-off gallery is not retried. */
const retry = (failures: number, error: unknown) =>
  !(typeof error === 'object' && error !== null && (error as { status?: number }).status === 501) &&
  failures < 2;

export const templatesQuery = (tenant: string) =>
  queryOptions({
    queryKey: templateKeys.all(tenant),
    queryFn: ({ signal }) => findTemplates(signal),
    staleTime: 5 * 60_000,
    retry,
  });

export const templateVersionsQuery = (tenant: string, name: string) =>
  queryOptions({
    queryKey: templateKeys.versions(tenant, name),
    queryFn: ({ signal }) => findTemplateVersions(name, signal),
    staleTime: 5 * 60_000,
    retry,
  });

export const templateMetadataQuery = (tenant: string, name: string, version: string) =>
  queryOptions({
    queryKey: templateKeys.metadata(tenant, name, version),
    queryFn: ({ signal }) => findTemplateMetadata(name, version, signal),
    staleTime: 5 * 60_000,
    retry,
  });
