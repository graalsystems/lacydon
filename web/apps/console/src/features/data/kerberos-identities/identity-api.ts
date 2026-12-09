// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Les identités Kerberos d'un projet (ADR 0114, lots K2 et K3) — `findKerberosIdentities`, `createKerberosIdentity`,
 * `findKerberosIdentityById`, `updateKerberosIdentity` (JSON Patch), `deleteKerberosIdentity`
 * (`/projects/{projectId}/kerberos-identities`).
 *
 * Une identité = un principal, son realm (`realm_id`, `GET /kerberos/realms`) et la SOURCE de sa clé ; jamais une
 * valeur secrète : `secret_id` nomme un secret de la plateforme (keytab ou mot de passe), `secret_name` et
 * `secret_key` un Secret du namespace d'une infrastructure que graal ne lit jamais (K3). Une connexion HDFS, métastore
 * Hive ou Kafka la désigne par `kerberos_identity_id`.
 *
 * Lire : `/project/read` ; écrire : `/project/edit` (+ `/secret/read` sur le secret, `/infrastructure/edit` sur
 * l'infrastructure). Médias `application/vnd.graal.systems.v1.kerberos-identity+json`. Tant que le backend ne les sert
 * pas : 501 `kerberos.identities`. La source `cluster-secret` est SERVIE depuis le lot K3 (#954, 2026-11-25) : 201, ou
 * 400 `KERBEROS_IDENTITY_INVALID` nommé (`identity-refusals.ts`) ; un 501 `kerberos.identity.cluster-secret` ne reste
 * qu'un repli (port des infrastructures absent du serveur).
 */
export const IDENTITY_SOURCES = ['keytab', 'password', 'cluster-secret', 'managed'] as const;
export type IdentitySource = (typeof IDENTITY_SOURCES)[number];
export const IDENTITY_CONTENTS = ['keytab', 'delegation-token'] as const;
export type IdentityContent = (typeof IDENTITY_CONTENTS)[number];

export const isIdentitySource = (value: unknown): value is IdentitySource =>
  IDENTITY_SOURCES.some((source) => source === value);

/** Une identité à jetons de délégation Hadoop (lot K3b) : elle ne sert qu'une connexion `hdfs`. */
export const isTokenIdentity = (identity: { source?: string; content?: string }) =>
  identity.source === 'cluster-secret' && identity.content === 'delegation-token';

/** Schéma `KerberosIdentity` du contrat. */
export type KerberosIdentity = {
  id?: string;
  project_id?: string;
  name?: string;
  /** `nom[/instance]@REALM` ; `managed` : `run/<projectId>@<realm du KDC géré>`, posé par le serveur. */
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
  /** Déclarée : affichée seulement, graal ne l'applique pas. */
  expires_at?: string;
  owner?: string;
  created?: string;
  updated?: string;
};

export type KerberosIdentityInput = Omit<
  KerberosIdentity,
  'id' | 'project_id' | 'enctypes_observed' | 'kvno_observed_at' | 'owner' | 'created' | 'updated'
> & { name: string; source: IdentitySource };

/** Les labels qu'un secret de la plateforme doit porter pour servir d'identité (`DataConnectionManager`, K2). */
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
