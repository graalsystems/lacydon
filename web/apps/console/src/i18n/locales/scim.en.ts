// SPDX-License-Identifier: Apache-2.0
import type { scimFr } from './scim.fr';

type DeepStrings<T> = { [K in keyof T]: T[K] extends string ? string : DeepStrings<T[K]> };

/** English texts of the SCIM provisioning of a tenant (ADR 0121, §6). Same keys as `scim.fr.ts`. */
export const scimEn: DeepStrings<typeof scimFr> = {
  title: 'SCIM provisioning',
  description:
    'Microsoft Entra ID (or any SCIM 2.0 client) creates, updates, disables and deletes the accounts and groups of the organisation, even before their first sign-in.',
  badge: 'SCIM',
  badgeHint: 'Provisioned by the directory of the organisation (SCIM).',
  states: { armed: 'Armed', disarmed: 'Not armed' },
  facts: {
    url: 'Tenant URL',
    token: 'Secret token',
    tokenNone: 'No token: the directory is refused.',
    tokenMasked: 'ends with {{last4}}',
    rotated: 'created {{when}}',
    lastUsed: 'Last used',
    neverUsed: 'Never',
  },
  token: {
    create: 'Create the token',
    rotate: 'Rotate the token',
    created: 'SCIM token created: SCIM is armed.',
    rotated: 'New SCIM token: the previous one is refused from now on.',
    revealTitle: 'The SCIM token of the organisation',
    once: 'Copy it now into the “Secret Token” field of Entra: it will never be shown again. Lost, rotate the token.',
    done: 'I have copied the token',
    rotateTitle: 'Rotate the SCIM token?',
    rotateConfirm:
      'The previous token stops being accepted AT ONCE: Entra provisioning will fail until you paste the new one there.',
  },
  disarm: {
    action: 'Disarm',
    title: 'Disarm SCIM provisioning?',
    confirm:
      'No token is accepted any more and the linked identity provider is forgotten. Accounts and groups already provisioned stay in the organisation.',
    done: 'SCIM provisioning disarmed.',
  },
  link: {
    label: 'Linked identity provider',
    none: 'None',
    help: 'Each provisioned account is linked to its identity at this provider (the SCIM externalId): its first sign-in opens THAT account. LDAP and Active Directory federations cannot be linked.',
    noneWarning:
      'Without a linked identity provider, a provisioned account has no password and no federated sign-in opens it.',
    saved: 'Linked identity provider saved.',
  },
  entra: {
    title: 'Connect Microsoft Entra ID',
    steps: {
      app: 'Entra admin center › Enterprise applications › New application › “Create your own application” (non-gallery).',
      provisioning: 'Provisioning › Provisioning Mode “Automatic”.',
      credentials:
        'Admin Credentials: “Tenant URL” = the URL above, “Secret Token” = the SCIM token; then “Test Connection”.',
      mapping:
        'Mappings › users: map objectId → externalId. It is the identity Microsoft returns at sign-in: without this mapping, the first sign-in does not open the provisioned account.',
      scope:
        'Settings › Scope: “Sync only assigned users and groups”; assign them to the application, then start provisioning.',
    },
  },
  disabled: {
    title: 'SCIM provisioning disabled',
    description: 'SCIM provisioning is turned off on this graal installation.',
  },
  forbidden: 'SCIM provisioning is set up by the administrator of the organisation.',
  errors: {
    forbidden: 'Refused: this is reserved to the administrator of the organisation.',
    identityProviderInvalid:
      'This provider cannot be linked: it is unknown, or it is an LDAP / Active Directory federation.',
    failed: 'The action failed: {{detail}}',
  },
  group: {
    readOnly:
      'Group managed by the directory (SCIM): its name, its members and its deletion are decided in Microsoft Entra ID. It receives roles here like any group.',
    managed:
      'This group is managed by the directory (SCIM): rename it, change its members or delete it in Microsoft Entra ID.',
  },
  member: {
    externalId: 'Identifier in the directory',
    note: 'Account provisioned by the directory (SCIM): its deactivation and deletion come from Microsoft Entra ID.',
  },
};
