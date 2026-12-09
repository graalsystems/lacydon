// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { LowCodeColumn } from '../dag';
import type { ExportLanguage } from '../node-types';

/**
 * Galerie de gabarits low-code et actions sur un DAG (#54, 2026-10-06) — `findTemplates`,
 * `findTemplateVersions`, `findTemplateMetadata`, `GenerateTemplate`, `findTasks`, `applyTask`.
 * Appels typés locaux sur `packages/api/contract/merged.yaml` (même décision que `src/api/contract.ts`).
 *
 * Ce que le backend rend (`LowCodeHandler`, lu le 2026-10-06), là où le contrat reste flou :
 *   - les métadonnées d'une version et le DAG rendu sortent en `application/json`, alors que le
 *     contrat ne leur déclare AUCUN corps ; `applyTask` rend `verify.json` (`application/json`)
 *     là où le contrat déclare `*\/*` binaire. Écarts déclarés dans `handlers.contract.test.ts` ;
 *   - droits sur le locataire : `/lowcode/read` pour lire la galerie, `/lowcode/execute` pour
 *     rendre un gabarit et vérifier un DAG (le Tenant Member ne porte que la lecture) ;
 *   - interpréteur coupé (`graal.code.etl-interpreter.enabled`) → 501 `feature_disabled`.
 */
export type ContractTemplateSummary = { name: string; latest_version?: string; description?: string };

/** Type d'un paramètre de gabarit (`metadata.json` : `string`, `array`…). */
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

/** Adresses de la galerie (`/$tenant/editor/templates[/$templateName]`). */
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

/** `POST /renders/{name}/versions/{version}` : le DAG du moteur, rempli DANS l'arbre JSON (201). */
export const generateTemplate = (name: string, version: string, values: Record<string, unknown>) =>
  apiFetch<unknown>({ url: `/renders/${enc(name)}/versions/${enc(version)}`, method: 'POST', data: values });

/** Le rapport de `verify` du moteur : `[schéma par tâche, frameworks capables de l'exécuter]`. */
export type VerifyReport = { schemas: Record<string, LowCodeColumn[]>; frameworks: string[] };

/** Lit le rapport du moteur sans lui faire confiance (`full_dag_check`, rendu tel quel). */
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

/** `POST /tasks/actions` `{type: 'verify', language, dag}` — le moteur juge le DAG sans rien produire. */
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

/** 501 : une galerie coupée ne se retente pas. */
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
