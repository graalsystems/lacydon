// SPDX-License-Identifier: Apache-2.0
import { ApiError, apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { classifyError, errorDetail } from '@/components/patterns';
import { identityProviderFamily } from '../access-forms';
import type { ContractGroup, ContractIdentityProvider, ContractMember } from '../access-api';

/**
 * Provisionnement SCIM du locataire (ADR 0121, §6 console) — tag `scim` de `merged.yaml`, opérations
 * d'ADMINISTRATION seulement (`/tenant/admin`) : `getScimConfiguration`, `updateScimConfiguration`,
 * `rotateScimToken`, `deleteScimConfiguration`. Le serveur SCIM lui-même (`/scim/v2/{tenantId}/…`) est celui
 * d'Entra : la console ne l'appelle jamais.
 *
 * Tout est en `application/json` (aucune `resource`). Appels typés locaux, comme le reste de l'aire Accès.
 *
 * **Le jeton ne rentre jamais dans le cache.** `POST /scim/configuration/token` le rend UNE fois ; l'écran le
 * garde en état local le temps d'un affichage, et seule la `configuration` de la réponse (sans jeton : quatre
 * derniers caractères) est posée dans le cache.
 */

/** Schéma `ScimConfiguration` : jamais le jeton. Sans configuration, `armed: false`. */
export type ScimConfiguration = {
  tenant_id: string;
  armed: boolean;
  /** `/api/v1/scim/v2/<tenantId>` */
  path: string;
  /** L'URL complète, quand graal-api connaît son origine publique. */
  url?: string;
  /** L'IdP auquel les comptes provisionnés sont liés ; absent = aucun. */
  identity_provider_id?: string;
  token_last4?: string;
  created?: string;
  updated?: string;
  token_rotated?: string;
  last_used?: string;
};

/** Schéma `ScimToken` : le jeton (préfixe `graal_scim_`), montré dans CETTE réponse seulement. */
export type ScimToken = { token: string; configuration: ScimConfiguration };

const JSON_BODY = { 'Content-Type': 'application/json' };

export const getScimConfiguration = (signal?: AbortSignal) =>
  apiFetch<ScimConfiguration>({ url: '/scim/configuration', method: 'GET', signal });

/** `PUT` (schéma `ScimConfigurationUpdate`) : l'IdP de liaison, ou `null` pour aucun. N'arme pas SCIM. */
export const updateScimConfiguration = (identityProviderId: string | null) =>
  apiFetch<ScimConfiguration>({
    url: '/scim/configuration',
    method: 'PUT',
    data: { identity_provider_id: identityProviderId },
    headers: JSON_BODY,
  });

/** Crée ou fait tourner le jeton : l'ancien cesse AUSSITÔT d'être accepté. */
export const rotateScimToken = () =>
  apiFetch<ScimToken>({ url: '/scim/configuration/token', method: 'POST' });

/** Désarme : plus aucun jeton accepté, l'IdP de liaison oublié ; les comptes et groupes provisionnés restent. */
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

// --- marques posées par le serveur SCIM ------------------------------------------------------

/** Un compte créé ou adopté par l'annuaire : `User.origin = scim`. */
export const isScimMember = (member: ContractMember | undefined): boolean => member?.origin === 'scim';

/** Un groupe géré par l'annuaire (`metadata.origin = scim`) : en lecture seule hors SCIM. */
export const isScimGroup = (group: ContractGroup | undefined): boolean =>
  group?.metadata?.['origin'] === 'scim';

/** L'IdP de liaison : tout fournisseur du locataire SAUF une fédération LDAP / Active Directory (400 sinon). */
export const linkableProviders = (providers: readonly ContractIdentityProvider[] | undefined) =>
  (providers ?? []).filter(
    (provider) => provider.id && identityProviderFamily(provider.type) !== 'directory',
  );

/** L'URL à donner à Entra : celle du serveur, sinon l'origine de la console (même hôte que l'API, ADR 0006). */
export const scimTenantUrl = (configuration: ScimConfiguration, origin: string): string =>
  configuration.url ?? `${origin.replace(/\/+$/u, '')}${configuration.path}`;

/** Le texte d'un geste refusé sur la configuration SCIM : jamais le `message` anglais du backend. */
export function scimFailure(t: TFunction, error: unknown): string {
  if (error instanceof ApiError && error.code === 'SCIM_IDENTITY_PROVIDER_INVALID')
    return t('access.scim.errors.identityProviderInvalid');
  const kind = classifyError(error);
  if (kind === 'forbidden') return t('access.scim.errors.forbidden');
  if (kind === 'unavailable') return t('access.scim.disabled.description');
  return t('access.scim.errors.failed', { detail: errorDetail(error) ?? t('security.common.unknownDetail') });
}
