// SPDX-License-Identifier: Apache-2.0
import { ApiError, apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { classifyError, errorDetail } from '@/components/patterns';
import { identityProviderFamily } from '../access-forms';
import type { ContractGroup, ContractIdentityProvider, ContractMember } from '../access-api';

/**
 * SCIM provisioning of the tenant (ADR 0121, §6 console) — `scim` tag of `merged.yaml`, ADMINISTRATION
 * operations only (`/tenant/admin`): `getScimConfiguration`, `updateScimConfiguration`,
 * `rotateScimToken`, `deleteScimConfiguration`. The SCIM server itself (`/scim/v2/{tenantId}/…`) is
 * Entra's: the console never calls it.
 *
 * Everything is `application/json` (no `resource`). Local typed calls, like the rest of the Access area.
 *
 * **The token never enters the cache.** `POST /scim/configuration/token` returns it ONCE; the screen
 * keeps it in local state for the time of a display, and only the `configuration` of the response (without
 * token: last
 * four characters) is put in the cache.
 */

/** `ScimConfiguration` schema: never the token. Without configuration, `armed: false`. */
export type ScimConfiguration = {
  tenant_id: string;
  armed: boolean;
  /** `/api/v1/scim/v2/<tenantId>` */
  path: string;
  /** The full URL, when graal-api knows its public origin. */
  url?: string;
  /** The IdP the provisioned accounts are linked to; absent = none. */
  identity_provider_id?: string;
  token_last4?: string;
  created?: string;
  updated?: string;
  token_rotated?: string;
  last_used?: string;
};

/** `ScimToken` schema: the token (`graal_scim_` prefix), shown in THIS response only. */
export type ScimToken = { token: string; configuration: ScimConfiguration };

const JSON_BODY = { 'Content-Type': 'application/json' };

export const getScimConfiguration = (signal?: AbortSignal) =>
  apiFetch<ScimConfiguration>({ url: '/scim/configuration', method: 'GET', signal });

/** `PUT` (`ScimConfigurationUpdate` schema): the binding IdP, or `null` for none. Does not arm SCIM. */
export const updateScimConfiguration = (identityProviderId: string | null) =>
  apiFetch<ScimConfiguration>({
    url: '/scim/configuration',
    method: 'PUT',
    data: { identity_provider_id: identityProviderId },
    headers: JSON_BODY,
  });

/** Creates or rotates the token: the old one is IMMEDIATELY no longer accepted. */
export const rotateScimToken = () =>
  apiFetch<ScimToken>({ url: '/scim/configuration/token', method: 'POST' });

/** Disarms: no token accepted anymore, the binding IdP forgotten; provisioned accounts and groups remain. */
export const disarmScim = () => apiFetch<void>({ url: '/scim/configuration', method: 'DELETE' });

export const scimKeys = {
  configuration: (tenant: string) => [tenant, 'scim', 'configuration'] as const,
};

export const scimConfigurationQuery = (tenant: string) =>
  queryOptions({
    queryKey: scimKeys.configuration(tenant),
    queryFn: ({ signal }) => getScimConfiguration(signal),
    retry: false,
  });

// --- marks set by the SCIM server ------------------------------------------------------

/** An account created or adopted by the directory: `User.origin = scim`. */
export const isScimMember = (member: ContractMember | undefined): boolean => member?.origin === 'scim';

/** A group managed by the directory (`metadata.origin = scim`): read-only outside SCIM. */
export const isScimGroup = (group: ContractGroup | undefined): boolean =>
  group?.metadata?.['origin'] === 'scim';

/** The binding IdP: any provider of the tenant EXCEPT an LDAP / Active Directory federation (400 otherwise). */
export const linkableProviders = (providers: readonly ContractIdentityProvider[] | undefined) =>
  (providers ?? []).filter(
    (provider) => provider.id && identityProviderFamily(provider.type) !== 'directory',
  );

/** The URL to give Entra: the server's one, otherwise the console origin (same host as the API, ADR 0006). */
export const scimTenantUrl = (configuration: ScimConfiguration, origin: string): string =>
  configuration.url ?? `${origin.replace(/\/+$/u, '')}${configuration.path}`;

/** The text of a refused gesture on the SCIM configuration: never the backend's English `message`. */
export function scimFailure(t: TFunction, error: unknown): string {
  if (error instanceof ApiError && error.code === 'SCIM_IDENTITY_PROVIDER_INVALID')
    return t('access.scim.errors.identityProviderInvalid');
  const kind = classifyError(error);
  if (kind === 'forbidden') return t('access.scim.errors.forbidden');
  if (kind === 'unavailable') return t('access.scim.disabled.description');
  return t('access.scim.errors.failed', { detail: errorDetail(error) ?? t('security.common.unknownDetail') });
}
