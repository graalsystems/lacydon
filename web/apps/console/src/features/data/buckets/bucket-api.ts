// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { DownloadSource } from '../file-preview/capped-read';

/**
 * Buckets and file explorer — operations of the `bucket` tag of `merged.yaml`:
 * `findBuckets`, `findBucketById`, `getDataFiles`, `downloadFile`, `uploadFile`, `deleteFiles`, and
 * since 2026-10-23 `createBucket`, `updateBucket`, `deleteBucketById`.
 *
 * TODO generated client: none of these operations is in the console client
 * (`src/api/contract.ts`), and `web/packages/api` is regenerated from `backend/protocol` by C7.
 * These local typed calls disappear in favor of the orval client once it is there.
 */

/** The contract's `Uri`, discriminated by `type` (`s3`, `managed`, `azure`, `gcp`, `generic`). */
export type ContractBucketUri = {
  type?: string;
  path?: string;
  endpoint?: string;
  region?: string;
  infrastructure_id?: string;
  // `access_key`, `secret_key`, `client_secret`…: on the backend side these are REFERENCES to the secret
  // store (`BucketManager#createBucket`). The console does not read them and never displays them.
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
  /** ADR 0108: the connection graal created for this MANAGED bucket in its project (read-only). */
  connection_id?: string;
};

/** `BlobMetadata`: `size` is a string in the contract, a number in what the backend emits. */
export type ContractBlobMetadata = {
  key?: string;
  size?: number | string;
  filename?: string | null;
  last_modified?: string;
  content_type?: string;
};

/** `FileOrDirectory`. A directory has as `name` its last segment WITH the trailing slash. */
export type ContractFileOrDirectory = {
  directory?: boolean;
  path?: string;
  name?: string;
  metadata?: ContractBlobMetadata | null;
};

const bucketUrl = (bucketId: string) => `/buckets/${encodeURIComponent(bucketId)}`;

/** `GET /buckets` — bare array (`findBuckets`), filtered by `BUCKET_READ` on the backend side. */
export const listBuckets = (signal?: AbortSignal) =>
  apiFetch<ContractBucket[]>({ url: '/buckets', method: 'GET', signal });

export const getBucket = (bucketId: string, signal?: AbortSignal) =>
  apiFetch<ContractBucket>({ url: bucketUrl(bucketId), method: 'GET', signal });

/**
 * `GET /buckets/{id}/data?path=` (`getDataFiles`) — one level of the tree. `path` is
 * **required** in the contract; the root is written `/`. The contract has **no pagination** here: the
 * backend returns the whole level at once (at most 1,000 entries, `listObjectsV2` without a continuation
 * token — review DM-06), so the screen's pagination is in memory.
 */
export const listBucketFiles = (bucketId: string, path: string, signal?: AbortSignal) =>
  apiFetch<ContractFileOrDirectory[]>({
    url: `${bucketUrl(bucketId)}/data`,
    method: 'GET',
    params: { path: path || '/' },
    signal,
  });

/**
 * `GET /buckets/{id}/data?download&path=` (`downloadFile`). The `Accept` is NOT a detail: the
 * backend router declares the listing route (`accept(file+json)`) before this one, and a compatible
 * `Accept` (`*∕*`, `application/*+json`) lists instead of downloading (`RestApiConfig.java`,
 * path `/buckets/{bucket_id}/data`). `application/octet-stream` is not compatible.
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
 * The SAME request as {@link downloadBucketFile}, described for the preview (`file-preview/capped-read.ts`),
 * which reads it as a stream and interrupts it at its cap. Same `Accept`, same RBAC (bucket read).
 */
export const bucketFileSource = (bucketId: string, path: string): DownloadSource => ({
  url: `${bucketUrl(bucketId)}/data?download`,
  params: { path },
  headers: { Accept: 'application/octet-stream' },
});

/**
 * `POST /buckets/{id}/data?path=` (`uploadFile`), multipart: one `filename` part per file. The
 * backend predicate is `accept(multipart/form-data)` — on the **Accept**: `*∕*` satisfies it,
 * the client's default `application/*+json` does not (404). Response: 201 without a body.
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

/** `DELETE /buckets/{id}/data?path=…` (`deleteFiles`): several `path` allowed; 202. */
export const deleteBucketFiles = (bucketId: string, paths: readonly string[]) =>
  apiFetch<void>({ url: `${bucketUrl(bucketId)}/data`, method: 'DELETE', params: { path: [...paths] } });

/**
 * Body of `POST /buckets` for an existing S3 bucket (`S3Uri`) or an Azure Blob container (`AzureUri`,
 * 2026-10-27). The keys are sent ONCE: `BucketManager#createBucket` puts them in the tenant's
 * vault (ADR 0015, `TenantSecretStore` — the legacy Vault's 501 `tenant-secret-store` has been lifted
 * since 2026-09-26) and only keeps the ids of the secrets (`uri.access_key` /
 * `uri.secret_key`; `uri.account_key` or `uri.client_id` / `uri.client_secret` for Azure).
 */
export type BucketS3UriInput = {
  type: 's3';
  path: string;
  endpoint?: string;
  region?: string;
  access_key: string;
  secret_key: string;
};
/** Azure: the account key, OR the service principal (tenant, client, secret) — never both. */
export type BucketAzureUriInput =
  | { type: 'azure'; path: string; account_key: string }
  | { type: 'azure'; path: string; tenant_id: string; client_id: string; client_secret: string };
export type BucketInput = {
  name: string;
  description?: string;
  labels?: Record<string, string>;
  uri: BucketS3UriInput | BucketAzureUriInput;
};

/** `resource: 'bucket'`: `Content-Type: application/vnd.graal.systems.v1.bucket+json` required. */
export const createBucket = (input: BucketInput) =>
  apiFetch<ContractBucket>({ url: '/buckets', method: 'POST', data: input, resource: 'bucket' });

/**
 * `PATCH /buckets/{id}` — JSON Patch. The URI type, `uri.path`, the keys and the infrastructure of a
 * managed bucket are immutable (400 `BUCKET_IMMUTABLE`, `BucketManager#checkImmutableUri`); the endpoint
 * and the region can be changed.
 */
export const patchBucket = (bucketId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractBucket>({ url: bucketUrl(bucketId), method: 'PATCH', data: operations });

/** `DELETE /buckets/{id}` — 202; a managed bucket is emptied then deleted on its infrastructure. */
export const deleteBucket = (bucketId: string) =>
  apiFetch<void>({ url: bucketUrl(bucketId), method: 'DELETE' });

/**
 * Create a folder like the legacy (`bucket-details.component.ts#createDirectory`): an S3 folder
 * only exists through its objects, so we upload an EMPTY file named `keep` under `<prefix><name>/`, through
 * the same `uploadFile` as file uploads.
 */
export const FOLDER_PLACEHOLDER = 'keep';
export const createBucketFolder = (bucketId: string, prefix: string, name: string) =>
  uploadBucketFiles(bucketId, `${prefix}${name}/`, [
    new File([], FOLDER_PLACEHOLDER, { type: 'application/octet-stream' }),
  ]);

// --- queries -----------------------------------------------------------------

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
