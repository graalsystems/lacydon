// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { DownloadSource } from '../file-preview/capped-read';

/**
 * Buckets et explorateur de fichiers — opérations du tag `bucket` de `merged.yaml` :
 * `findBuckets`, `findBucketById`, `getDataFiles`, `downloadFile`, `uploadFile`, `deleteFiles`, et
 * depuis le 2026-10-23 `createBucket`, `updateBucket`, `deleteBucketById`.
 *
 * TODO client généré : aucune de ces opérations n'est dans le client de la console
 * (`src/api/contract.ts`), et `web/packages/api` est régénéré depuis `backend/protocol` par C7.
 * Ces appels typés locaux disparaissent au profit du client orval quand il sera là.
 */

/** `Uri` du contrat, discriminée par `type` (`s3`, `managed`, `azure`, `gcp`, `generic`). */
export type ContractBucketUri = {
  type?: string;
  path?: string;
  endpoint?: string;
  region?: string;
  infrastructure_id?: string;
  // `access_key`, `secret_key`, `client_secret`… : côté backend ce sont des RÉFÉRENCES au magasin
  // de secrets (`BucketManager#createBucket`). La console ne les lit pas et ne les affiche jamais.
};

export type ContractBucket = {
  id?: string;
  name?: string;
  description?: string;
  scope?: string;
  locked?: boolean;
  uri?: ContractBucketUri;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  /** ADR 0108 : la connexion que graal a créée pour ce bucket GÉRÉ dans son projet (lecture seule). */
  connection_id?: string;
};

/** `BlobMetadata` : `size` est une chaîne au contrat, un nombre dans ce qu'émet le backend. */
export type ContractBlobMetadata = {
  key?: string;
  size?: number | string;
  filename?: string | null;
  last_modified?: string;
  content_type?: string;
};

/** `FileOrDirectory`. Un répertoire a pour `name` son dernier segment AVEC la barre finale. */
export type ContractFileOrDirectory = {
  directory?: boolean;
  path?: string;
  name?: string;
  metadata?: ContractBlobMetadata | null;
};

const bucketUrl = (bucketId: string) => `/buckets/${encodeURIComponent(bucketId)}`;

/** `GET /buckets` — tableau nu (`findBuckets`), filtré par `BUCKET_READ` côté backend. */
export const listBuckets = (signal?: AbortSignal) =>
  apiFetch<ContractBucket[]>({ url: '/buckets', method: 'GET', signal });

export const getBucket = (bucketId: string, signal?: AbortSignal) =>
  apiFetch<ContractBucket>({ url: bucketUrl(bucketId), method: 'GET', signal });

/**
 * `GET /buckets/{id}/data?path=` (`getDataFiles`) — un niveau de l'arborescence. `path` est
 * **requis** au contrat ; la racine s'écrit `/`. Le contrat n'a **aucune pagination** ici : le
 * backend rend tout le niveau d'un coup (au plus 1 000 entrées, `listObjectsV2` sans jeton de
 * continuation — revue DM-06), la pagination de l'écran est donc en mémoire.
 */
export const listBucketFiles = (bucketId: string, path: string, signal?: AbortSignal) =>
  apiFetch<ContractFileOrDirectory[]>({
    url: `${bucketUrl(bucketId)}/data`,
    method: 'GET',
    params: { path: path || '/' },
    signal,
  });

/**
 * `GET /buckets/{id}/data?download&path=` (`downloadFile`). L'`Accept` n'est PAS un détail : le
 * routeur backend déclare la route de listing (`accept(file+json)`) avant celle-ci, et un `Accept`
 * compatible (`*∕*`, `application/*+json`) liste au lieu de télécharger (`RestApiConfig.java`,
 * chemin `/buckets/{bucket_id}/data`). `application/octet-stream` ne l'est pas.
 */
export const downloadBucketFile = (bucketId: string, path: string) =>
  apiFetch<Blob>({
    url: `${bucketUrl(bucketId)}/data?download`,
    method: 'GET',
    params: { path },
    headers: { Accept: 'application/octet-stream' },
    responseType: 'blob',
  });

/**
 * La MÊME requête que {@link downloadBucketFile}, décrite pour l'aperçu (`file-preview/capped-read.ts`),
 * qui la lit en flux et l'interrompt à son plafond. Même `Accept`, même RBAC (lecture du bucket).
 */
export const bucketFileSource = (bucketId: string, path: string): DownloadSource => ({
  url: `${bucketUrl(bucketId)}/data?download`,
  params: { path },
  headers: { Accept: 'application/octet-stream' },
});

/**
 * `POST /buckets/{id}/data?path=` (`uploadFile`), multipart : une pièce `filename` par fichier. Le
 * prédicat backend est `accept(multipart/form-data)` — sur l'**Accept** : `*∕*` le satisfait,
 * l'`application/*+json` par défaut du client non (404). Réponse : 201 sans corps.
 */
export const uploadBucketFiles = (bucketId: string, path: string, files: readonly File[]) => {
  const form = new FormData();
  for (const file of files) form.append('filename', file, file.name);
  return apiFetch<void>({
    url: `${bucketUrl(bucketId)}/data`,
    method: 'POST',
    params: { path: path || '/' },
    headers: { Accept: '*/*' },
    body: form,
  });
};

/** `DELETE /buckets/{id}/data?path=…` (`deleteFiles`) — plusieurs `path` possibles ; 202. */
export const deleteBucketFiles = (bucketId: string, paths: readonly string[]) =>
  apiFetch<void>({ url: `${bucketUrl(bucketId)}/data`, method: 'DELETE', params: { path: [...paths] } });

/**
 * Corps de `POST /buckets` pour un bucket S3 existant (`S3Uri`) ou un conteneur Azure Blob (`AzureUri`,
 * 2026-10-27). Les clés partent UNE fois : `BucketManager#createBucket` les range dans le coffre du
 * locataire (ADR 0015, `TenantSecretStore` — le 501 `tenant-secret-store` du legacy Vault est levé
 * depuis le 2026-09-26) et ne garde que les identifiants des secrets (`uri.access_key` /
 * `uri.secret_key` ; `uri.account_key` ou `uri.client_id` / `uri.client_secret` pour Azure).
 */
export type BucketS3UriInput = {
  type: 's3';
  path: string;
  endpoint?: string;
  region?: string;
  access_key: string;
  secret_key: string;
};
/** Azure : la clé du compte, OU le principal de service (tenant, client, secret) — jamais les deux. */
export type BucketAzureUriInput =
  | { type: 'azure'; path: string; account_key: string }
  | { type: 'azure'; path: string; tenant_id: string; client_id: string; client_secret: string };
export type BucketInput = {
  name: string;
  description?: string;
  labels?: Record<string, string>;
  uri: BucketS3UriInput | BucketAzureUriInput;
};

/** `resource: 'bucket'` : `Content-Type: application/vnd.graal.systems.v1.bucket+json` exigé. */
export const createBucket = (input: BucketInput) =>
  apiFetch<ContractBucket>({ url: '/buckets', method: 'POST', data: input, resource: 'bucket' });

/**
 * `PATCH /buckets/{id}` — JSON Patch. Le type d'URI, `uri.path`, les clés et l'infrastructure d'un
 * bucket managé sont immuables (400 `BUCKET_IMMUTABLE`, `BucketManager#checkImmutableUri`) ; le point
 * d'accès et la région se changent.
 */
export const patchBucket = (bucketId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractBucket>({ url: bucketUrl(bucketId), method: 'PATCH', data: operations });

/** `DELETE /buckets/{id}` — 202 ; un bucket managé est vidé puis supprimé sur son infrastructure. */
export const deleteBucket = (bucketId: string) =>
  apiFetch<void>({ url: bucketUrl(bucketId), method: 'DELETE' });

/**
 * Créer un dossier comme le legacy (`bucket-details.component.ts#createDirectory`) : un dossier S3
 * n'existe que par ses objets, on dépose donc un fichier VIDE nommé `keep` sous `<préfixe><nom>/`, par
 * le même `uploadFile` que le dépôt de fichiers.
 */
export const FOLDER_PLACEHOLDER = 'keep';
export const createBucketFolder = (bucketId: string, prefix: string, name: string) =>
  uploadBucketFiles(bucketId, `${prefix}${name}/`, [
    new File([], FOLDER_PLACEHOLDER, { type: 'application/octet-stream' }),
  ]);

// --- requêtes ----------------------------------------------------------------

export const bucketKeys = {
  all: (tenant: string) => [tenant, 'buckets'] as const,
  bucket: (tenant: string, bucketId: string) => [tenant, 'bucket', bucketId] as const,
  files: (tenant: string, bucketId: string, path: string) =>
    [tenant, 'bucket', bucketId, 'files', path] as const,
};

export const bucketsQuery = (tenant: string) =>
  queryOptions({ queryKey: bucketKeys.all(tenant), queryFn: ({ signal }) => listBuckets(signal) });

export const bucketQuery = (tenant: string, bucketId: string) =>
  queryOptions({
    queryKey: bucketKeys.bucket(tenant, bucketId),
    queryFn: ({ signal }) => getBucket(bucketId, signal),
  });

export const bucketFilesQuery = (tenant: string, bucketId: string, path: string) =>
  queryOptions({
    queryKey: bucketKeys.files(tenant, bucketId, path),
    queryFn: ({ signal }) => listBucketFiles(bucketId, path, signal),
  });
