// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Les realms Kerberos du locataire (ADR 0114, lot K2) — `findKerberosRealms`, `createKerberosRealm`,
 * `findKerberosRealmById`, `updateKerberosRealm` (JSON Patch), `deleteKerberosRealm` (`/kerberos/realms`).
 *
 * Appels typés locaux sur le contrat, comme le reste de la console (le client orval régénéré est gitignoré et n'est
 * pas exporté par `@graal/api`). Médias `application/vnd.graal.systems.v1.kerberos-realm+json` (`resource`), PATCH en
 * `application/json-patch+json` (posé par le mutator). Lire : `/tenant/admin` ou `/project/edit` sur au moins un
 * projet ; écrire : `/tenant/admin`. Le realm du KDC géré est une PROJECTION en lecture seule (`managed: true`).
 *
 * Tant que le backend ne sert pas les realms, toutes ces routes répondent 501 `feature_disabled`, raison
 * `kerberos.realms` : un état nommé de l'écran, jamais une panne.
 */
export const REALM_ENCTYPES = [
  'aes256-cts-hmac-sha1-96',
  'aes128-cts-hmac-sha1-96',
  'aes256-cts-hmac-sha384-192',
  'aes128-cts-hmac-sha256-128',
] as const;
export type RealmEnctype = (typeof REALM_ENCTYPES)[number];

/** Schéma `KerberosRealm` du contrat. */
export type KerberosRealm = {
  id?: string;
  name?: string;
  kdcs?: string[];
  enctypes?: RealmEnctype[];
  domain_realm?: string[];
  capaths?: Record<string, string>;
  /** Secondes, 300 au moins ; absent : celle du KDC. */
  ticket_lifetime?: number;
  renew_lifetime?: number;
  description?: string;
  /** Le realm du KDC géré (projection en lecture seule) ; absent sinon. */
  managed?: boolean;
  owner?: string;
  created?: string;
  updated?: string;
};

/** Corps d'une déclaration : jamais les champs du serveur. */
export type KerberosRealmInput = Omit<KerberosRealm, 'id' | 'managed' | 'owner' | 'created' | 'updated'> & {
  name: string;
  kdcs: string[];
};

const RESOURCE = 'kerberos-realm';
const enc = encodeURIComponent;

export const listRealms = (signal?: AbortSignal) =>
  apiFetch<KerberosRealm[]>({ url: '/kerberos/realms', method: 'GET', resource: RESOURCE, signal });
export const getRealm = (id: string, signal?: AbortSignal) =>
  apiFetch<KerberosRealm>({ url: `/kerberos/realms/${enc(id)}`, method: 'GET', resource: RESOURCE, signal });
export const createRealm = (input: KerberosRealmInput) =>
  apiFetch<KerberosRealm>({ url: '/kerberos/realms', method: 'POST', resource: RESOURCE, data: input });
export const patchRealm = (id: string, operations: JsonPatchOperation[]) =>
  apiFetch<KerberosRealm>({
    url: `/kerberos/realms/${enc(id)}`,
    method: 'PATCH',
    resource: RESOURCE,
    data: operations,
  });
export const deleteRealm = (id: string) =>
  apiFetch<void>({ url: `/kerberos/realms/${enc(id)}`, method: 'DELETE' });

export const realmKeys = {
  all: (tenant: string) => [tenant, 'kerberos', 'realms'] as const,
  one: (tenant: string, id: string) => [tenant, 'kerberos', 'realms', id] as const,
};

export const realmsQuery = (tenant: string) =>
  queryOptions({
    queryKey: realmKeys.all(tenant),
    queryFn: ({ signal }) => listRealms(signal),
    retry: false,
  });

export const realmQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: realmKeys.one(tenant, id),
    queryFn: ({ signal }) => getRealm(id, signal),
    retry: false,
  });
