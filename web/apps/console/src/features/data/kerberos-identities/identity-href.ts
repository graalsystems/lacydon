// SPDX-License-Identifier: Apache-2.0
/** Adresses des identités Kerberos d'un projet (ADR 0114, lot K2). */
const enc = encodeURIComponent;
const base = (tenant: string, projectId: string) =>
  `/${tenant}/projects/${enc(projectId)}/kerberos-identities`;

export const identityHref = {
  identities: base,
  newIdentity: (tenant: string, projectId: string) => `${base(tenant, projectId)}/new`,
  identity: (tenant: string, projectId: string, id: string) => `${base(tenant, projectId)}/${enc(id)}`,
};

/** Lire = `/project/read` ; écrire = `/project/edit` (+ `/secret/read`, `/infrastructure/edit`, vérifiés au serveur). */
export const identityGuard = (projectId: string) => ({
  permission: '/project/edit',
  resource: { type: 'project', id: projectId },
});

export const IDENTITY_TABS = ['summary', 'definition'] as const;
export type IdentityTab = (typeof IDENTITY_TABS)[number];
export const isIdentityTab = (value: unknown): value is IdentityTab =>
  IDENTITY_TABS.some((tab) => tab === value);
