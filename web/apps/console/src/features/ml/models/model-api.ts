// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type JsonPatchOperation, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Registre de modèles — tag `model` de `merged.yaml`, au niveau du tenant (`/models/…`), servi
 * depuis le 2026-10-10 par une façade du registre MLflow (ADR 0042 §1) : un modèle appartient à un
 * projet (`project_id`, identifiant `<projet>.<nom>`), ses droits sont ceux des expériences du projet,
 * une version naît d'une source du projet (`runs:/…`), le téléchargement est une archive zip.
 * Opérations :
 * `findModels`, `createModel`, `findModelById`, `updateModel`, `deleteModelById`,
 * `findVersionsForModel`, `createModelVersion`, `updateModelVersion`, `deleteModelVersionById`,
 * `downloadModel`, `findModelVersionMetadata`.
 *
 * Aucune lecture unitaire d'une version au contrat : `GET …/versions/{id}` rend l'ARCHIVE. Le
 * détail d'une version la retrouve dans `findVersionsForModel`.
 */

export type ContractModel = {
  /** `<projet>.<nom>` : l'identifiant suit le nom (un renommage le change). */
  id?: string;
  name?: string;
  /** Projet propriétaire, obligatoire à la création, immuable (ADR 0042 §1). */
  project_id?: string;
  description?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

export type ContractModelVersion = {
  id?: string;
  /** Numéro de version (`"1"`, `"2"`…) : la façade MLflow incrémente un nom numérique. */
  name?: string;
  description?: string;
  created?: string;
  updated?: string;
  /** Porte l'étape et le run d'origine — convention décrite dans `model-stage.ts`. */
  metadata?: Record<string, unknown>;
  /** Champs du contrat depuis l'ADR 0042 §1 (la convention `metadata.*` reste remplie par le backend). */
  model_id?: string;
  project_id?: string;
  source?: string;
  run_id?: string;
  experiment_id?: string;
  stage?: 'None' | 'Staging' | 'Production' | 'Archived';
  status?: string;
  aliases?: string[];
};

/** `BlobMetadata` : `size` est une chaîne au contrat, un nombre au backend (`BlobMetadata.java`). */
export type ContractBlobMetadata = {
  key?: string;
  filename?: string;
  size?: string | number;
  content_type?: string;
  last_modified?: string;
};

const enc = encodeURIComponent;

/** Le projet d'un modèle : son identifiant est `<projet>.<nom>` (ADR 0042 §1). */
export const modelProject = (modelId: string) => modelId.split('.', 1)[0] ?? modelId;
const modelUrl = (modelId: string) => `/models/${enc(modelId)}`;
const versionsUrl = (modelId: string) => `${modelUrl(modelId)}/versions`;
const versionUrl = (modelId: string, versionId: string) => `${versionsUrl(modelId)}/${enc(versionId)}`;

/** `GET /models?page&size` — `ModelPage` : pagination serveur au contrat. */
export const listModels = (params: { page: number; size: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractModel>>({ url: '/models', method: 'GET', params, signal }).then(
    (payload): NormalizedPage<ContractModel> => toPage(payload),
  );

export const getModel = (modelId: string, signal?: AbortSignal) =>
  apiFetch<ContractModel>({ url: modelUrl(modelId), method: 'GET', signal });

export const createModel = (input: ContractModel) =>
  apiFetch<ContractModel>({ url: '/models', method: 'POST', data: input, resource: 'model' });

export const patchModel = (modelId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractModel>({ url: modelUrl(modelId), method: 'PATCH', data: operations });

export const deleteModel = (modelId: string) => apiFetch<void>({ url: modelUrl(modelId), method: 'DELETE' });

/** `GET /models/{id}/versions?page&size` — `ModelVersionPage`. */
export const listModelVersions = (
  modelId: string,
  params: { page: number; size: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractModelVersion>>({
    url: versionsUrl(modelId),
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractModelVersion> => toPage(payload));

export const createModelVersion = (modelId: string, input: ContractModelVersion) =>
  apiFetch<ContractModelVersion>({
    url: versionsUrl(modelId),
    method: 'POST',
    data: input,
    resource: 'modelversion',
  });

export const patchModelVersion = (modelId: string, versionId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractModelVersion>({ url: versionUrl(modelId, versionId), method: 'PATCH', data: operations });

export const deleteModelVersion = (modelId: string, versionId: string) =>
  apiFetch<void>({ url: versionUrl(modelId, versionId), method: 'DELETE' });

/** `GET …/versions/{id}/metadata` — le backend exige `Accept` compatible `blobmetadata+json`. */
export const getModelVersionMetadata = (modelId: string, versionId: string, signal?: AbortSignal) =>
  apiFetch<ContractBlobMetadata>({
    url: `${versionUrl(modelId, versionId)}/metadata`,
    method: 'GET',
    signal,
  });

/** `GET …/versions/{id}` (`downloadModel`) — les artefacts de la version en archive zip. */
export const downloadModelVersion = (modelId: string, versionId: string) =>
  apiFetch<Blob>({
    url: versionUrl(modelId, versionId),
    method: 'GET',
    headers: { Accept: 'application/octet-stream' },
    responseType: 'blob',
  });

// --- requêtes ----------------------------------------------------------------

export const MODELS_PAGE_SIZE = 20;
/** Les versions d'un modèle se lisent d'un bloc : le détail d'une version et les étapes en dépendent. */
export const VERSIONS_FETCH_SIZE = 100;

export const modelKeys = {
  all: (tenant: string) => [tenant, 'models'] as const,
  list: (tenant: string, page: number) => [tenant, 'models', 'list', page] as const,
  model: (tenant: string, modelId: string) => [tenant, 'models', modelId] as const,
  versions: (tenant: string, modelId: string) => [tenant, 'models', modelId, 'versions'] as const,
  metadata: (tenant: string, modelId: string, versionId: string) =>
    [tenant, 'models', modelId, 'versions', versionId, 'metadata'] as const,
};

export const modelsQuery = (tenant: string, page: number) =>
  queryOptions({
    queryKey: modelKeys.list(tenant, page),
    queryFn: ({ signal }) => listModels({ page, size: MODELS_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

export const modelQuery = (tenant: string, modelId: string) =>
  queryOptions({
    queryKey: modelKeys.model(tenant, modelId),
    queryFn: ({ signal }) => getModel(modelId, signal),
  });

export const modelVersionsQuery = (tenant: string, modelId: string) =>
  queryOptions({
    queryKey: modelKeys.versions(tenant, modelId),
    queryFn: ({ signal }) => listModelVersions(modelId, { page: 0, size: VERSIONS_FETCH_SIZE }, signal),
  });

export const modelVersionMetadataQuery = (tenant: string, modelId: string, versionId: string) =>
  queryOptions({
    queryKey: modelKeys.metadata(tenant, modelId, versionId),
    queryFn: ({ signal }) => getModelVersionMetadata(modelId, versionId, signal),
  });

export const modelsHref = (tenant: string) => `/${tenant}/models`;
export const modelHref = (tenant: string, modelId: string) => `${modelsHref(tenant)}/${enc(modelId)}`;
export const modelVersionHref = (tenant: string, modelId: string, versionId: string) =>
  `${modelHref(tenant, modelId)}/versions/${enc(versionId)}`;
