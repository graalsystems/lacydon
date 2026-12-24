// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * The Kerberos identities of a project (ADR 0114, lots K2 and K3) — `findKerberosIdentities`,
 * `createKerberosIdentity`, `findKerberosIdentityById`, `updateKerberosIdentity` (JSON Patch),
 * `deleteKerberosIdentity` (`/projects/{projectId}/kerberos-identities`).
 *
 * An identity = a principal, its realm (`realm_id`, `GET /kerberos/realms`) and the SOURCE of its key; never a
 * secret value: `secret_id` names a platform secret (keytab or password), `secret_name` and
 * `secret_key` a Secret of an infrastructure's namespace that graal never reads (K3). An HDFS, Hive metastore
 * or Kafka connection points to it through `kerberos_identity_id`.
 *
 * Read: `/project/read`; write: `/project/edit` (+ `/secret/read` on the secret, `/infrastructure/edit` on
 * the infrastructure). Media types `application/vnd.graal.systems.v1.kerberos-identity+json`. As long as the
 * backend does not serve them: 501 `kerberos.identities`. The `cluster-secret` source has been SERVED since
 * lot K3 (#954, 2026-11-25): 201, or an explicit 400 `KERBEROS_IDENTITY_INVALID` (`identity-refusals.ts`); a 501
 * `kerberos.identity.cluster-secret` only remains as a fallback (infrastructure port absent from the server).
 */
export const IDENTITY_SOURCES = ['keytab', 'password', 'cluster-secret', 'managed'] as const;
export type IdentitySource = (typeof IDENTITY_SOURCES)[number];
export const IDENTITY_CONTENTS = ['keytab', 'delegation-token'] as const;
export type IdentityContent = (typeof IDENTITY_CONTENTS)[number];

export const isIdentitySource = (value: unknown): value is IdentitySource =>
  IDENTITY_SOURCES.some((source) => source === value);

/** An identity with Hadoop delegation tokens (lot K3b): it only serves an `hdfs` connection. */
export const isTokenIdentity = (identity: { source?: string; content?: string }) =>
  identity.source === 'cluster-secret' && identity.content === 'delegation-token';

/** The contract's `KerberosIdentity` schema. */
export type KerberosIdentity = {
  id?: string;
  project_id?: string;
  name?: string;
  /** `name[/instance]@REALM`; `managed`: `run/<projectId>@<realm of the managed KDC>`, set by the server. */
  principal?: string;
  realm_id?: string;
  source?: IdentitySource;
  secret_id?: string;
  infrastructure_id?: string;
  secret_name?: string;
  secret_key?: string;
  content?: IdentityContent;
  kvno?: number;
  enctypes_observed?: string[];
  kvno_observed_at?: string;
  /** Declared: only displayed, graal does not apply it. */
  expires_at?: string;
  owner?: string;
  created?: string;
  updated?: string;
};

export type KerberosIdentityInput = Omit<
  KerberosIdentity,
  'id' | 'project_id' | 'enctypes_observed' | 'kvno_observed_at' | 'owner' | 'created' | 'updated'
> & { name: string; source: IdentitySource };

/** The labels a platform secret must carry to serve as identity (`DataConnectionManager`, K2). */
export const KEYTAB_SECRET_LABEL = 'graal.systems/kerberos-keytab';
export const PASSWORD_SECRET_LABEL = 'graal.systems/kerberos-password';
export const REALM_SECRET_LABEL = 'graal.systems/kerberos-realm';

const RESOURCE = 'kerberos-identity';
const enc = encodeURIComponent;
const identitiesUrl = (projectId: string) => `/projects/${enc(projectId)}/kerberos-identities`;
const identityUrl = (projectId: string, id: string) => `${identitiesUrl(projectId)}/${enc(id)}`;

export const listIdentities = (projectId: string, signal?: AbortSignal) =>
  apiFetch<KerberosIdentity[]>({ url: identitiesUrl(projectId), method: 'GET', resource: RESOURCE, signal });
export const getIdentity = (projectId: string, id: string, signal?: AbortSignal) =>
  apiFetch<KerberosIdentity>({ url: identityUrl(projectId, id), method: 'GET', resource: RESOURCE, signal });
export const createIdentity = (projectId: string, input: KerberosIdentityInput) =>
  apiFetch<KerberosIdentity>({
    url: identitiesUrl(projectId),
    method: 'POST',
    resource: RESOURCE,
    data: input,
  });
export const patchIdentity = (projectId: string, id: string, operations: JsonPatchOperation[]) =>
  apiFetch<KerberosIdentity>({
    url: identityUrl(projectId, id),
    method: 'PATCH',
    resource: RESOURCE,
    data: operations,
  });
export const deleteIdentity = (projectId: string, id: string) =>
  apiFetch<void>({ url: identityUrl(projectId, id), method: 'DELETE' });

export const identityKeys = {
  all: (tenant: string, projectId: string) => [tenant, 'projects', projectId, 'kerberos-identities'] as const,
  one: (tenant: string, projectId: string, id: string) =>
    [tenant, 'projects', projectId, 'kerberos-identities', id] as const,
};

export const identitiesQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: identityKeys.all(tenant, projectId),
    queryFn: ({ signal }) => listIdentities(projectId, signal),
    retry: false,
  });

export const identityQuery = (tenant: string, projectId: string, id: string) =>
  queryOptions({
    queryKey: identityKeys.one(tenant, projectId, id),
    queryFn: ({ signal }) => getIdentity(projectId, id, signal),
    retry: false,
  });
