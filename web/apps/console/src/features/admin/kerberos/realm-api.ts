// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * The tenant's Kerberos realms (ADR 0114, lot K2) — `findKerberosRealms`, `createKerberosRealm`,
 * `findKerberosRealmById`, `updateKerberosRealm` (JSON Patch), `deleteKerberosRealm` (`/kerberos/realms`).
 *
 * Local typed calls on the contract, like the rest of the console (the regenerated orval client is
 * gitignored and is not
 * exported by `@graal/api`). Media types `application/vnd.graal.systems.v1.kerberos-realm+json`
 * (`resource`), PATCH in
 * `application/json-patch+json` (set by the mutator). Read: `/tenant/admin` or `/project/edit` on at least one
 * project; write: `/tenant/admin`. The realm of the managed KDC is a read-only PROJECTION (`managed: true`).
 *
 * As long as the backend does not serve realms, all these routes answer 501 `feature_disabled`, reason
 * `kerberos.realms`: a named state of the screen, never an outage.
 */
export const REALM_ENCTYPES = [
  'aes256-cts-hmac-sha1-96',
  'aes128-cts-hmac-sha1-96',
  'aes256-cts-hmac-sha384-192',
  'aes128-cts-hmac-sha256-128',
] as const;
export type RealmEnctype = (typeof REALM_ENCTYPES)[number];

/** `KerberosRealm` schema of the contract. */
export type KerberosRealm = {
  id?: string;
  name?: string;
  kdcs?: string[];
  enctypes?: RealmEnctype[];
  domain_realm?: string[];
  capaths?: Record<string, string>;
  /** Seconds, at least 300; absent: that of the KDC. */
  ticket_lifetime?: number;
  renew_lifetime?: number;
  description?: string;
  /** The realm of the managed KDC (read-only projection); absent otherwise. */
  managed?: boolean;
  owner?: string;
  created?: string;
  updated?: string;
};

/** Body of a declaration: never the server fields. */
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
