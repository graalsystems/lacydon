// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * The MANAGED Kerberos KDC of the tenant (ADR 0114, lots KG1, KG2b; screen KG2e) — `kerberos` tag of
 * `merged.yaml`.
 * Local typed calls on the contract, like the rest of the console (the regenerated orval client is
 * gitignored and
 * is not exported by `@graal/api`).
 *
 * Everything is in `application/json` (no `resource`, no `accept` predicate on the router side). The
 * administrator
 * routes (`/kerberos/kdc`, `/kerberos/kdc/principals…`) require `/tenant/admin`; `me/client-config` is
 * that of the HUMAN user of the tenant realm (console or `graal-cli` token), 403 for a
 * platform administrator or a machine token.
 *
 * The console NEVER calls `POST /kerberos/kdc/me/certificate`: a PKINIT certificate is requested from the
 * workstation
 * (`graal kinit`, `web/apps/cli`), which keeps its private key. No key, no user certificate goes through here.
 */
export const KDC_STATES = ['stopped', 'starting', 'running', 'failed', 'unknown'] as const;
export type KdcState = (typeof KDC_STATES)[number];

/** `ManagedKdc` schema: never the id of the sealed secret of the root key. */
export type ManagedKdc = {
  id?: string;
  realm?: string;
  infrastructure_id?: string;
  state?: KdcState;
  /** `<name>.<namespace>.svc.cluster.local` */
  host?: string;
  port?: number;
  /** Absent = faux. */
  sso_users?: boolean;
  created?: string;
};

/** `ManagedKdcRequest` schema. */
export type ManagedKdcRequest = { infrastructure_id: string; realm?: string };

export const PRINCIPAL_KINDS = ['run', 'service', 'user'] as const;
export type PrincipalKind = (typeof PRINCIPAL_KINDS)[number];

/**
 * `KerberosPrincipal` schema. A revoked user principal is only listed with `include_retired=true`
 * (`retired: true`); `POST …/restore` puts it back in the KDC (KG2c).
 */
export type KerberosPrincipal = {
  id?: string;
  /** Sans realm. */
  name?: string;
  /** `name@REALM`. */
  principal?: string;
  kind?: PrincipalKind;
  kvno?: number;
  project_id?: string;
  /** `kind: user`: the Keycloak `sub` to which the principal is frozen. */
  user_subject?: string;
  /** `kind: user`, with `include_retired=true` only: REVOKED (out of the KDC, its name kept). */
  retired?: boolean;
  created?: string;
};

/** `KerberosClientConfig` schema: nothing secret (the PKINIT authority is the PUBLIC anchor of every workstation). */
export type KerberosClientConfig = {
  realm?: string;
  /** `host:88`, inside the cluster. */
  kdc?: string;
  /** The HTTPS relay (MS-KKDCP); absent as long as lot KG2c does not exist. */
  proxy_url?: string;
  ca_pem?: string;
  /** Rendered by graal; `@GRAAL_PKINIT_ANCHORS@` is to be replaced by the absolute path of `ca_pem`. */
  krb5_conf?: string;
  /** `nom@REALM` of the caller. */
  principal?: string;
};

/** The marker that the workstation replaces with the absolute path of the authority (`KerberosUserSso.krb5Conf`). */
export const PKINIT_ANCHORS_MARKER = '@GRAAL_PKINIT_ANCHORS@';

/**
 * The named refusals of the managed KDC (`StandardErrorCodes`, backend): each has its translated text
 * (`kerberos.codes.*`). `KERBEROS_USER_LIMIT` and `KERBEROS_USER_REVOKED` come from the issuance of a
 * certificate (the CLI); they are translated here for the day the console restores a user.
 */
export const KERBEROS_CODES = [
  'KERBEROS_KDC_NOT_FOUND',
  'KERBEROS_KDC_INVALID',
  'KERBEROS_KDC_ALREADY_EXISTS',
  'KERBEROS_KDC_NOT_READY',
  'KERBEROS_PRINCIPAL_NOT_FOUND',
  'KERBEROS_SSO_USERS_DISABLED',
  'KERBEROS_USER_NAME_INVALID',
  'KERBEROS_USER_NAME_TAKEN',
  'KERBEROS_USER_REVOKED',
  'KERBEROS_USER_LIMIT',
] as const;
export type KerberosCode = (typeof KERBEROS_CODES)[number];

export const isKerberosCode = (code: unknown): code is KerberosCode =>
  KERBEROS_CODES.some((known) => known === code);

const JSON_BODY = { 'Content-Type': 'application/json' };

export const getManagedKdc = (signal?: AbortSignal) =>
  apiFetch<ManagedKdc>({ url: '/kerberos/kdc', method: 'GET', signal });
export const createManagedKdc = (request: ManagedKdcRequest) =>
  apiFetch<ManagedKdc>({ url: '/kerberos/kdc', method: 'POST', data: request });
export const deleteManagedKdc = () => apiFetch<void>({ url: '/kerberos/kdc', method: 'DELETE' });
/**
 * `PATCH /kerberos/kdc`: `ManagedKdcUpdate` (`sso_users` ONLY) in `application/json`. A written departure
 * from the rule of
 * editing by JSON Patch (`web/CLAUDE.md`, convention 5): the contract only declares that body, and the
 * mutator would otherwise
 * set `application/json-patch+json` on a `PATCH`.
 */
export const updateSsoUsers = (ssoUsers: boolean) =>
  apiFetch<ManagedKdc>({
    url: '/kerberos/kdc',
    method: 'PATCH',
    data: { sso_users: ssoUsers },
    headers: JSON_BODY,
  });

/** Revoked ones included (`include_retired=true`): the screen shows them so they can be restored. */
export const listKdcPrincipals = (signal?: AbortSignal) =>
  apiFetch<KerberosPrincipal[]>({
    url: '/kerberos/kdc/principals',
    method: 'GET',
    params: { include_retired: true },
    signal,
  });
export const createServicePrincipal = (name: string) =>
  apiFetch<KerberosPrincipal>({ url: '/kerberos/kdc/principals', method: 'POST', data: { name } });
/** A service principal is removed; a USER principal is REVOKED (its name remains its own). */
export const deleteKdcPrincipal = (id: string) =>
  apiFetch<void>({ url: `/kerberos/kdc/principals/${encodeURIComponent(id)}`, method: 'DELETE' });
/** Puts a REVOKED member back in the KDC (KG2c), under the cap of 500 members (409 `KERBEROS_USER_LIMIT`). */
export const restoreKdcPrincipal = (id: string) =>
  apiFetch<KerberosPrincipal>({
    url: `/kerberos/kdc/principals/${encodeURIComponent(id)}/restore`,
    method: 'POST',
  });
export const rotateKdcPrincipal = (id: string) =>
  apiFetch<KerberosPrincipal>({
    url: `/kerberos/kdc/principals/${encodeURIComponent(id)}/rotate`,
    method: 'POST',
  });
/** The keytab of a SERVICE principal (that of a run is never downloaded: 400 `KERBEROS_KDC_INVALID`). */
export const downloadKeytab = (id: string) =>
  apiFetch<Blob>({
    url: `/kerberos/kdc/principals/${encodeURIComponent(id)}/keytab`,
    method: 'GET',
    responseType: 'blob',
    headers: { Accept: 'application/octet-stream' },
  });

/** Read-only, without effect: the returned principal is the one the caller WILL HAVE at their first `graal kinit`. */
export const getKerberosClientConfig = (signal?: AbortSignal) =>
  apiFetch<KerberosClientConfig>({ url: '/kerberos/kdc/me/client-config', method: 'GET', signal });

export const kerberosKeys = {
  kdc: (tenant: string) => [tenant, 'kerberos', 'kdc'] as const,
  principals: (tenant: string) => [tenant, 'kerberos', 'principals'] as const,
  clientConfig: (tenant: string) => [tenant, 'kerberos', 'client-config'] as const,
};

/** Re-read every 3 s as long as the KDC is starting (same pace as managed warehouses). */
export const managedKdcQuery = (tenant: string) =>
  queryOptions({
    queryKey: kerberosKeys.kdc(tenant),
    queryFn: ({ signal }) => getManagedKdc(signal),
    retry: false,
    refetchInterval: (query) => (query.state.data?.state === 'starting' ? 3_000 : false),
  });

export const kdcPrincipalsQuery = (tenant: string) =>
  queryOptions({
    queryKey: kerberosKeys.principals(tenant),
    queryFn: ({ signal }) => listKdcPrincipals(signal),
    retry: false,
  });

export const kerberosClientConfigQuery = (tenant: string) =>
  queryOptions({
    queryKey: kerberosKeys.clientConfig(tenant),
    queryFn: ({ signal }) => getKerberosClientConfig(signal),
    retry: false,
    // `Cache-Control: no-store` on the server side; on the console side, kept only for the life of the tab.
    gcTime: 0,
  });
