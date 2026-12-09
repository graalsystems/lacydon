// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { JsonPatchOperation } from '@graal/api';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import type { ContractRoleAssignment } from '@/api/contract';
import type { TokenKind } from './access-api';

/**
 * Formulaires de l'aire **Accès et gouvernance** (lot L4) : jeton (assistant), octroi d'un rôle,
 * secret (création, définition, remplacement de la valeur), utilisateur, groupe, fournisseur
 * d'identité. Pur : schémas zod, `FieldSpec` et codage vers le contrat, testés par
 * `access-forms.test.ts`. Les messages génériques sont des clés de `patterns.form.errors`
 * (`required`, `invalid`, `tooLong`) ; les messages propres à un champ arrivent déjà traduits.
 *
 * Une valeur secrète (valeur d'un secret, mot de passe, `client_secret`) n'est JAMAIS rognée : un
 * espace en tête peut en faire partie.
 */
export const NAME_MAX = 128;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const raw = (value: unknown) => (typeof value === 'string' ? value : '');
const nonEmpty = (value: unknown): value is string => text(value) !== '';

const requiredName = z
  .custom<string>(nonEmpty, 'required')
  .refine((value) => text(value).length <= NAME_MAX, 'tooLong');
const optional = z.unknown().optional();

/** Ajoute `description` au corps seulement si elle n'est pas vide. */
const withDescription = (values: FormValues) => {
  const description = text(values['description']);
  return description ? { description } : {};
};

/**
 * Objet COMPLET édité (`toJsonPatch` compare à l'original) : les clés non éditées restent, un champ
 * vidé est retiré — jamais mis à `''`.
 */
function edited(entry: Record<string, unknown>, values: FormValues, keys: readonly string[]) {
  const next: Record<string, unknown> = { ...entry };
  for (const key of keys) {
    const value = text(values[key]);
    if (value) next[key] = value;
    else delete next[key];
  }
  return next;
}

type DescriptionPrefix =
  | 'access.tokens.fields'
  | 'access.secrets.fields'
  | 'access.members.fields'
  | 'access.groups.fields'
  | 'access.identityProviders.fields';

const descriptionField = (t: TFunction, prefix: DescriptionPrefix): FieldSpec => ({
  name: 'description',
  kind: 'textarea',
  label: t(`${prefix}.description`),
  rows: 2,
  wide: true,
});

// --- octroi d'un rôle (affectation) -----------------------------------------------

/**
 * Types de principal qu'on peut viser depuis la console. `client` est un jeton machine (identité ou
 * Application) : c'est le type que le RBAC du backend évalue pour un jeton `client_credentials`
 * (mesuré au chantier 11). `identity` n'ouvre aucun droit, on ne le propose donc pas.
 */
export const GRANT_PRINCIPAL_TYPES = ['user', 'group', 'client'] as const;
export type GrantPrincipalType = (typeof GRANT_PRINCIPAL_TYPES)[number];

const PRINCIPAL_FIELD: Record<GrantPrincipalType, string> = {
  user: 'principalUser',
  group: 'principalGroup',
  client: 'principalClient',
};

/**
 * Tout est vérifié dans UN raffinement : zod ne raffine pas un objet dont un champ a déjà échoué, et
 * l'utilisateur découvrirait sinon l'erreur du principal seulement après avoir choisi le rôle.
 */
export const grantSchema = z
  .object({
    principalType: optional,
    principalUser: optional,
    principalGroup: optional,
    principalClient: optional,
    roleId: optional,
  })
  .superRefine((values, context) => {
    const type = GRANT_PRINCIPAL_TYPES.find((candidate) => candidate === values.principalType);
    if (!type) context.addIssue({ code: 'custom', path: ['principalType'], message: 'required' });
    else if (!nonEmpty(values[PRINCIPAL_FIELD[type] as keyof typeof values]))
      context.addIssue({ code: 'custom', path: [PRINCIPAL_FIELD[type]], message: 'required' });
    if (!nonEmpty(values.roleId)) context.addIssue({ code: 'custom', path: ['roleId'], message: 'required' });
  });

export function grantDefaults(principalType: GrantPrincipalType = 'user'): FormValues {
  return { principalType, principalUser: '', principalGroup: '', principalClient: '', roleId: '' };
}

export function grantFields(
  t: TFunction,
  options: { users: FieldOption[]; groups: FieldOption[]; clients: FieldOption[]; roles: FieldOption[] },
): FieldSpec[] {
  const principal = (type: GrantPrincipalType, choices: FieldOption[]): FieldSpec => ({
    name: PRINCIPAL_FIELD[type],
    kind: 'select',
    label: t(`access.grant.principals.${type}`),
    required: true,
    options: choices,
    visibleWhen: (values) => values['principalType'] === type,
  });
  return [
    {
      name: 'principalType',
      kind: 'select',
      label: t('access.grant.principalType'),
      required: true,
      options: GRANT_PRINCIPAL_TYPES.map((type) => ({ value: type, label: t(`access.grant.types.${type}`) })),
    },
    principal('user', options.users),
    principal('group', options.groups),
    principal('client', options.clients),
    {
      name: 'roleId',
      kind: 'select',
      label: t('access.grant.role'),
      description: t('access.grant.roleHelp'),
      required: true,
      options: options.roles,
      wide: true,
    },
  ];
}

/** Valeurs de l'octroi → corps `RoleAssignment` du contrat (`POST /assignments`). */
export function toGrantPayload(
  resource: { type: string; id: string },
  values: FormValues,
): ContractRoleAssignment {
  const type = GRANT_PRINCIPAL_TYPES.find((candidate) => candidate === values['principalType']) ?? 'user';
  return {
    resource_type: resource.type,
    resource_id: resource.id,
    principal_type: type,
    principal_id: text(values[PRINCIPAL_FIELD[type]]),
    role_id: text(values['roleId']),
  };
}

// --- jeton (assistant) --------------------------------------------------------------

export const TOKEN_KINDS = ['agent', 'api'] as const satisfies readonly TokenKind[];

/**
 * Sortes qu'un utilisateur peut créer. Un jeton API personnel est ouvert à TOUT utilisateur :
 * `ApplicationManager#createApplication` ne vérifie aucun droit, il rattache l'Application à son
 * créateur (et le legacy l'offrait à chacun, menu utilisateur › « Personal access tokens »). Un jeton
 * d'agent crée une identité du TENANT : il demande `/identity/create`. Sans elle, l'assistant ne
 * propose que le jeton API — il ne se ferme pas.
 */
export function tokenKindsFor(canCreateAgent: boolean): readonly TokenKind[] {
  return canCreateAgent ? TOKEN_KINDS : ['api'];
}

/** Seule une sorte OFFERTE passe : un agent n'est pas accepté quand il n'est pas proposé. */
export const tokenKindSchemaFor = (kinds: readonly TokenKind[]) =>
  z.object({
    kind: z.custom<TokenKind>((value) => kinds.some((kind) => kind === value), 'required'),
  });

export const tokenKindSchema = tokenKindSchemaFor(TOKEN_KINDS);

export const tokenIdentitySchema = z.object({ name: requiredName, description: optional });

/** Un jeton d'agent n'a AUCUN droit sans affectation : projet et rôle sont exigés pour lui seul. */
export const tokenRightsSchema = z
  .object({ kind: z.enum(TOKEN_KINDS).optional(), projectId: optional, roleId: optional })
  .superRefine((values, context) => {
    if (values.kind !== 'agent') return;
    for (const field of ['projectId', 'roleId'] as const)
      if (!nonEmpty(values[field])) context.addIssue({ code: 'custom', path: [field], message: 'required' });
  });

/** La première sorte offerte est présélectionnée : l'agent quand il est permis, sinon le jeton API. */
export function tokenDefaults(kinds: readonly TokenKind[] = TOKEN_KINDS): FormValues {
  return { kind: kinds[0] ?? 'api', name: '', description: '', projectId: '', roleId: '' };
}

export function tokenKindFields(t: TFunction, kinds: readonly TokenKind[] = TOKEN_KINDS): FieldSpec[] {
  return [
    {
      name: 'kind',
      kind: 'select',
      label: t('access.tokens.fields.kind'),
      required: true,
      options: kinds.map((kind) => ({ value: kind, label: t(`access.tokens.kinds.${kind}`) })),
      wide: true,
    },
  ];
}

export function tokenIdentityFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('access.tokens.fields.name'),
      description: t('access.tokens.fields.nameHelp'),
      required: true,
      placeholder: 'agent-mcp-previsions',
    },
    descriptionField(t, 'access.tokens.fields'),
  ];
}

export function tokenRightsFields(t: TFunction, projects: FieldOption[], roles: FieldOption[]): FieldSpec[] {
  const agent = (values: Record<string, unknown>) => values['kind'] === 'agent';
  return [
    {
      name: 'projectId',
      kind: 'select',
      label: t('access.tokens.fields.project'),
      description: t('access.tokens.fields.projectHelp'),
      required: true,
      options: projects,
      visibleWhen: agent,
    },
    {
      name: 'roleId',
      kind: 'select',
      label: t('access.tokens.fields.role'),
      description: t('access.tokens.fields.roleHelp'),
      required: true,
      options: roles,
      visibleWhen: agent,
    },
  ];
}

export const tokenKindOf = (values: FormValues): TokenKind => (values['kind'] === 'api' ? 'api' : 'agent');

/** Corps `Identity` / `Application` : les deux ne portent que `name` et `description` à la création. */
export function toTokenPayload(values: FormValues): { name: string; description?: string } {
  return { name: text(values['name']), ...withDescription(values) };
}

/**
 * L'affectation qui borne un jeton d'agent à un projet : `principal_type = client`,
 * `principal_id` = l'identifiant du client Keycloak (l'`id` de l'identité). Aucune pour un jeton API.
 */
export function toTokenGrant(values: FormValues, clientId: string): ContractRoleAssignment | undefined {
  if (tokenKindOf(values) !== 'agent' || !clientId) return undefined;
  return {
    resource_type: 'project',
    resource_id: text(values['projectId']),
    principal_type: 'client',
    principal_id: clientId,
    role_id: text(values['roleId']),
  };
}

/** Définition d'un jeton d'agent (`PATCH /identities/{id}`) : nom et description. */
export const tokenEditSchema = tokenIdentitySchema;
export const toTokenEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['name', 'description']);

// --- secrets ------------------------------------------------------------------------

/**
 * Le nom d'un secret est la CLÉ que lit un job (`unseal.properties.ftl` : `${secret.name}=${secret.data}`) :
 * ni espace, ni `=`, ni `:`, sinon le fichier de propriétés est faux.
 */
export const SECRET_NAME = /^[A-Za-z_][A-Za-z0-9_.-]*$/u;
/** Une ligne par secret dans ce même fichier : une valeur sur plusieurs lignes le casserait. */
const SINGLE_LINE = /^[^\r\n]*$/u;

const secretName = requiredName.refine((value) => SECRET_NAME.test(text(value)), 'invalid');
const secretValue = z
  .custom<string>((value) => raw(value) !== '', 'required')
  .refine((value) => SINGLE_LINE.test(raw(value)), 'invalid');

export const secretCreateSchema = z.object({ name: secretName, description: optional, value: secretValue });
export const secretEditSchema = z.object({ name: secretName, description: optional });
export const secretRotateSchema = z.object({ value: secretValue });

export function secretFields(t: TFunction, mode: 'create' | 'edit'): FieldSpec[] {
  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('access.secrets.fields.name'),
      description: t('access.secrets.fields.nameHelp'),
      required: true,
      placeholder: 'PG_CONSO_PASSWORD',
    },
    descriptionField(t, 'access.secrets.fields'),
  ];
  return mode === 'create' ? [...fields, ...secretValueFields(t, 'value')] : fields;
}

export function secretValueFields(t: TFunction, label: 'value' | 'newValue'): FieldSpec[] {
  return [
    {
      name: 'value',
      kind: 'secret',
      label: t(`access.secrets.fields.${label}`),
      description: t('access.secrets.fields.valueHelp'),
      required: true,
      wide: true,
    },
  ];
}

/** Création : la valeur part dans `data`, telle que saisie (jamais rognée). */
export function toSecretCreatePayload(values: FormValues): {
  name: string;
  data: string;
  description?: string;
} {
  return { name: text(values['name']), data: raw(values['value']), ...withDescription(values) };
}

export const toSecretEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['name', 'description']);

/** Remplacer la valeur : un seul `replace /data`. L'ancienne valeur n'est jamais lue. */
export const toSecretRotatePatch = (values: FormValues): JsonPatchOperation[] => [
  { op: 'replace', path: '/data', value: raw(values['value']) },
];

// --- utilisateurs -------------------------------------------------------------------

/** Identifiant Keycloak : minuscules, chiffres, `.`, `_`, `-` (Keycloak met les logins en minuscules). */
export const USERNAME = /^[a-z0-9][a-z0-9._-]{1,62}$/u;
const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/u;
/** Longueur minimale d'un mot de passe initial (recommandation ANSSI : 12 caractères et plus). */
export const PASSWORD_MIN = 12;

export function memberCreateSchema(t: TFunction) {
  return z
    .object({
      username: z
        .custom<string>(nonEmpty, 'required')
        .refine((value) => USERNAME.test(text(value)), t('access.members.errors.username')),
      firstname: requiredName,
      lastname: requiredName,
      email: z
        .custom<string>(nonEmpty, 'required')
        .refine((value) => EMAIL.test(text(value)), t('access.members.errors.email')),
      description: optional,
      password: z
        .custom<string>((value) => raw(value) !== '', 'required')
        .refine(
          (value) => raw(value).length >= PASSWORD_MIN,
          t('access.members.errors.passwordLength', { min: PASSWORD_MIN }),
        ),
      confirm: z.custom<string>((value) => raw(value) !== '', 'required'),
    })
    .superRefine((values, context) => {
      if (raw(values.password) !== raw(values.confirm))
        context.addIssue({ code: 'custom', path: ['confirm'], message: t('access.members.errors.mismatch') });
    });
}

export function memberEditSchema(t: TFunction) {
  return z.object({
    firstname: requiredName,
    lastname: requiredName,
    email: z
      .custom<string>(nonEmpty, 'required')
      .refine((value) => EMAIL.test(text(value)), t('access.members.errors.email')),
    description: optional,
  });
}

export function memberFields(t: TFunction, mode: 'create' | 'edit'): FieldSpec[] {
  const identity: FieldSpec[] = [
    { name: 'firstname', kind: 'text', label: t('access.members.fields.firstname'), required: true },
    { name: 'lastname', kind: 'text', label: t('access.members.fields.lastname'), required: true },
    {
      name: 'email',
      kind: 'text',
      label: t('access.members.fields.email'),
      required: true,
      placeholder: 'prenom.nom@exemple.fr',
      wide: mode === 'edit',
    },
  ];
  if (mode === 'edit') return [...identity, descriptionField(t, 'access.members.fields')];
  return [
    {
      name: 'username',
      kind: 'text',
      label: t('access.members.fields.username'),
      description: t('access.members.fields.usernameHelp'),
      required: true,
      placeholder: 'yanis.benali',
    },
    ...identity,
    descriptionField(t, 'access.members.fields'),
    {
      name: 'password',
      kind: 'secret',
      label: t('access.members.fields.password'),
      description: t('access.members.fields.passwordHelp', { min: PASSWORD_MIN }),
      required: true,
    },
    { name: 'confirm', kind: 'secret', label: t('access.members.fields.confirm'), required: true },
  ];
}

export function toMemberCreatePayload(values: FormValues) {
  return {
    username: text(values['username']),
    firstname: text(values['firstname']),
    lastname: text(values['lastname']),
    email: text(values['email']),
    password: raw(values['password']),
    ...withDescription(values),
  };
}

export const toMemberEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['firstname', 'lastname', 'email', 'description']);

// --- groupes ------------------------------------------------------------------------

export const groupSchema = z.object({ name: requiredName, description: optional });

export function groupFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('access.groups.fields.name'),
      description: t('access.groups.fields.nameHelp'),
      required: true,
      placeholder: 'data-team',
    },
    descriptionField(t, 'access.groups.fields'),
  ];
}

export const toGroupPayload = (values: FormValues) => ({
  name: text(values['name']),
  ...withDescription(values),
});

// --- fournisseurs d'identité --------------------------------------------------------

/**
 * Types de fournisseur que le backend sait créer dans le realm Keycloak du locataire (F8.8,
 * 2026-10-10, `IdentityProviderTypes.java`) — et ce que chacun exige :
 *
 * | Famille     | Types                                               | Exige                                                                   |
 * | ----------- | --------------------------------------------------- | ----------------------------------------------------------------------- |
 * | `social`    | google, github, gitlab, microsoft, linkedin-oidc    | `client_id`, `client_secret`                                            |
 * | `oidc`      | oidc, keycloak-oidc                                 | les deux, et `discovery_url` OU `authorization_url` + `token_url`       |
 * | `saml`      | saml                                                | `metadata_url` OU `sso_url` + `entity_id`                               |
 * | `directory` | ldap, active-directory (fédération en lecture seule) | `connection_url` (ldap:// ou ldaps://), `users_dn` ; DN de liaison et mot de passe ENSEMBLE ou pas du tout |
 *
 * La configuration propre au type part dans `metadata`, sous les clés EXACTES du backend (une clé
 * inconnue est refusée en 400 `IDENTITY_PROVIDER_INVALID`) ; `client_id` porte l'identifiant client
 * OIDC ou le DN de liaison, `client_secret` le secret client ou le mot de passe de liaison (écriture
 * seule, jamais relu). Bitbucket (liste du legacy) n'est plus proposé : le backend le refuse.
 */
export const IDENTITY_PROVIDER_TYPES = [
  'microsoft',
  'google',
  'github',
  'gitlab',
  'linkedin-openid-connect',
  'oidc',
  'keycloak-oidc',
  'saml',
  'ldap',
  'active-directory',
] as const;
export type IdentityProviderType = (typeof IDENTITY_PROVIDER_TYPES)[number];
export const asIdentityProviderType = (value: unknown): IdentityProviderType | undefined =>
  IDENTITY_PROVIDER_TYPES.find((type) => type === value);

export type IdentityProviderFamily = 'social' | 'oidc' | 'saml' | 'directory';
export function identityProviderFamily(type: unknown): IdentityProviderFamily {
  if (type === 'oidc' || type === 'keycloak-oidc') return 'oidc';
  if (type === 'saml') return 'saml';
  if (type === 'ldap' || type === 'active-directory') return 'directory';
  return 'social';
}

/** Champ du formulaire → clé de `metadata`, par famille (clés EXACTES du backend). */
export const IDENTITY_PROVIDER_METADATA: Record<
  Exclude<IdentityProviderFamily, 'social'>,
  Record<string, string>
> = {
  oidc: { discoveryUrl: 'discovery_url', authorizationUrl: 'authorization_url', tokenUrl: 'token_url' },
  saml: {
    metadataUrl: 'metadata_url',
    ssoUrl: 'sso_url',
    entityId: 'entity_id',
    signingCertificate: 'signing_certificate',
    nameIdFormat: 'name_id_format',
    principalType: 'principal_type',
    principalAttribute: 'principal_attribute',
  },
  directory: {
    connectionUrl: 'connection_url',
    usersDn: 'users_dn',
    usernameAttribute: 'username_attribute',
    searchScope: 'search_scope',
  },
};

export const SAML_NAME_ID_FORMATS = [
  'urn:oasis:names:tc:SAML:2.0:nameid-format:persistent',
  'urn:oasis:names:tc:SAML:2.0:nameid-format:transient',
  'urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress',
  'urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified',
] as const;
const nameIdFormatKey = (
  format: (typeof SAML_NAME_ID_FORMATS)[number],
): 'persistent' | 'transient' | 'emailAddress' | 'unspecified' =>
  (
    ({
      'urn:oasis:names:tc:SAML:2.0:nameid-format:persistent': 'persistent',
      'urn:oasis:names:tc:SAML:2.0:nameid-format:transient': 'transient',
      'urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress': 'emailAddress',
      'urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified': 'unspecified',
    }) as const
  )[format];

type IdentityProviderFieldKey =
  | 'clientId'
  | 'clientIdHelp'
  | 'clientSecret'
  | 'clientSecretHelp'
  | 'discoveryUrl'
  | 'discoveryUrlHelp'
  | 'authorizationUrl'
  | 'tokenUrl'
  | 'metadataUrl'
  | 'metadataUrlHelp'
  | 'ssoUrl'
  | 'entityId'
  | 'signingCertificate'
  | 'signingCertificateHelp'
  | 'nameIdFormat'
  | 'principalType'
  | 'principalTypeHelp'
  | 'principalAttribute'
  | 'connectionUrl'
  | 'connectionUrlHelp'
  | 'usersDn'
  | 'bindDn'
  | 'bindDnHelp'
  | 'bindCredential'
  | 'usernameAttribute'
  | 'usernameAttributeHelp'
  | 'searchScope'
  | 'secretKeepHelp';

export const SAML_PRINCIPAL_TYPES = ['SUBJECT', 'ATTRIBUTE', 'FRIENDLY_ATTRIBUTE'] as const;
export const LDAP_SEARCH_SCOPES = ['subtree', 'one'] as const;

/** URL absolue d'un des schémas donnés, sans identifiants (comme `IdentityProviderTypes#urls`). */
function isUrl(value: unknown, schemes: readonly string[]): boolean {
  try {
    const url = new URL(text(value));
    return (
      schemes.includes(url.protocol.replace(/:$/u, '')) &&
      url.hostname !== '' &&
      !url.username &&
      !url.password
    );
  } catch {
    return false;
  }
}
const HTTP = ['https', 'http'] as const;
const LDAP = ['ldap', 'ldaps'] as const;

/**
 * Le schéma d'un fournisseur. En ÉDITION, les secrets ne sont pas exigés (vide = garder celui en
 * place, le backend ne le relit jamais) et un type hors liste (fournisseur d'avant F8.8) passe : il ne
 * se change pas en place.
 */
const identityProviderSchema = (mode: 'create' | 'edit') =>
  z
    .object({
      name: requiredName,
      description: optional,
      type: mode === 'create' ? z.enum(IDENTITY_PROVIDER_TYPES, { message: 'required' }) : optional,
    })
    .loose()
    .superRefine((parsed, context) => {
      const values = parsed as Record<string, unknown>;
      const creating = mode === 'create';
      const issue = (path: string, message: 'required' | 'invalid') =>
        context.addIssue({ code: 'custom', path: [path], message });
      const url = (field: string, schemes: readonly string[]) => {
        if (nonEmpty(values[field]) && !isUrl(values[field], schemes)) issue(field, 'invalid');
      };
      const family = identityProviderFamily(values['type']);
      if (family === 'social' || family === 'oidc') {
        if (!nonEmpty(values['clientId'])) issue('clientId', 'required');
        if (creating && raw(values['clientSecret']) === '') issue('clientSecret', 'required');
      }
      if (family === 'oidc') {
        const endpoints = nonEmpty(values['authorizationUrl']) || nonEmpty(values['tokenUrl']);
        if (!nonEmpty(values['discoveryUrl'])) {
          if (!endpoints) issue('discoveryUrl', 'required');
          else {
            if (!nonEmpty(values['authorizationUrl'])) issue('authorizationUrl', 'required');
            if (!nonEmpty(values['tokenUrl'])) issue('tokenUrl', 'required');
          }
        }
        for (const field of ['discoveryUrl', 'authorizationUrl', 'tokenUrl']) url(field, HTTP);
      }
      if (family === 'saml') {
        if (!nonEmpty(values['metadataUrl'])) {
          if (!nonEmpty(values['ssoUrl']))
            issue(nonEmpty(values['entityId']) ? 'ssoUrl' : 'metadataUrl', 'required');
          if (nonEmpty(values['ssoUrl']) && !nonEmpty(values['entityId'])) issue('entityId', 'required');
        }
        for (const field of ['metadataUrl', 'ssoUrl']) url(field, HTTP);
        if (usesPrincipalAttribute(values) && !nonEmpty(values['principalAttribute']))
          issue('principalAttribute', 'required');
      }
      if (family === 'directory') {
        if (!nonEmpty(values['connectionUrl'])) issue('connectionUrl', 'required');
        else url('connectionUrl', LDAP);
        if (!nonEmpty(values['usersDn'])) issue('usersDn', 'required');
        // DN de liaison et mot de passe vont ENSEMBLE (sans eux : liaison anonyme). En édition, le mot
        // de passe en place n'est pas connu de la console : seul un mot de passe sans DN est refusé.
        const dn = nonEmpty(values['bindDn']);
        const credential = raw(values['bindCredential']) !== '';
        if (creating && dn && !credential) issue('bindCredential', 'required');
        if (credential && !dn) issue('bindDn', 'required');
      }
    });

export const identityProviderCreateSchema = identityProviderSchema('create');
export const identityProviderEditSchema = identityProviderSchema('edit');

const usesPrincipalAttribute = (values: Record<string, unknown>) =>
  values['principalType'] === 'ATTRIBUTE' || values['principalType'] === 'FRIENDLY_ATTRIBUTE';

/** Valeurs initiales du formulaire de création : tous les champs de toutes les familles. */
export const identityProviderDefaults = (): FormValues => ({
  name: '',
  description: '',
  type: 'microsoft',
  clientId: '',
  clientSecret: '',
  discoveryUrl: '',
  authorizationUrl: '',
  tokenUrl: '',
  metadataUrl: '',
  ssoUrl: '',
  entityId: '',
  signingCertificate: '',
  nameIdFormat: SAML_NAME_ID_FORMATS[0],
  principalType: 'SUBJECT',
  principalAttribute: '',
  connectionUrl: '',
  usersDn: '',
  bindDn: '',
  bindCredential: '',
  usernameAttribute: '',
  searchScope: 'subtree',
});

const when =
  (...families: IdentityProviderFamily[]) =>
  (values: Record<string, unknown>) =>
    families.includes(identityProviderFamily(values['type']));

/**
 * Les champs du formulaire. En édition, le type est figé (le backend refuse de le changer) : seuls
 * les champs de SA famille sont proposés, secrets facultatifs (vide = inchangé).
 */
export function identityProviderFields(t: TFunction, mode: 'create' | 'edit', type?: string): FieldSpec[] {
  const labels: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('access.identityProviders.fields.name'),
      description: t('access.identityProviders.fields.nameHelp'),
      required: true,
      placeholder: 'Entra ID — energie-demo',
    },
    descriptionField(t, 'access.identityProviders.fields'),
  ];
  const f = (key: IdentityProviderFieldKey) => t(`access.identityProviders.fields.${key}`);
  const specific = identityProviderSpecificFields(t, f);
  if (mode === 'edit') {
    if (type === undefined) return labels;
    const family = identityProviderFamily(type);
    return [
      ...labels,
      ...specific
        .filter((field) => !field.visibleWhen || field.visibleWhen({ ...EDIT_PROBE, type }))
        .map((field) => ({
          ...field,
          // Un secret ne se relit pas : vide = garder celui en place.
          ...(field.kind === 'secret' ? { required: false, description: f('secretKeepHelp') } : {}),
          // Le reste de la famille reste conditionnel (attribut SAML selon l'identifiant choisi).
          ...(field.name === 'principalAttribute' ? {} : { visibleWhen: undefined }),
        }))
        .filter((field) => family !== 'social' || field.name === 'clientId' || field.name === 'clientSecret'),
    ];
  }
  return [
    ...labels,
    {
      name: 'type',
      kind: 'select',
      label: t('access.identityProviders.fields.type'),
      description: t('access.identityProviders.fields.typeHelp'),
      required: true,
      options: IDENTITY_PROVIDER_TYPES.map((type) => ({
        value: type,
        label: t(`access.identityProviders.types.${type}`),
      })),
      wide: true,
    },
    ...specific,
  ];
}

/** Valeur de sondage : `principalAttribute` est de la famille SAML quel que soit l'identifiant. */
const EDIT_PROBE = { principalType: 'ATTRIBUTE' };

function identityProviderSpecificFields(
  t: TFunction,
  f: (key: IdentityProviderFieldKey) => string,
): FieldSpec[] {
  return [
    // Social et OIDC : l'application déclarée chez le fournisseur.
    {
      name: 'clientId',
      kind: 'text',
      label: f('clientId'),
      description: f('clientIdHelp'),
      required: true,
      visibleWhen: when('social', 'oidc'),
    },
    {
      name: 'clientSecret',
      kind: 'secret',
      label: f('clientSecret'),
      description: f('clientSecretHelp'),
      required: true,
      visibleWhen: when('social', 'oidc'),
    },
    // OIDC générique : la découverte, ou les deux URL.
    {
      name: 'discoveryUrl',
      kind: 'text',
      label: f('discoveryUrl'),
      description: f('discoveryUrlHelp'),
      placeholder: 'https://idp.example.org/.well-known/openid-configuration',
      wide: true,
      visibleWhen: when('oidc'),
    },
    {
      name: 'authorizationUrl',
      kind: 'text',
      label: f('authorizationUrl'),
      placeholder: 'https://idp.example.org/authorize',
      visibleWhen: when('oidc'),
    },
    {
      name: 'tokenUrl',
      kind: 'text',
      label: f('tokenUrl'),
      placeholder: 'https://idp.example.org/token',
      visibleWhen: when('oidc'),
    },
    // SAML 2.0 : le descripteur de l'IdP, ou son point SSO et son entité.
    {
      name: 'metadataUrl',
      kind: 'text',
      label: f('metadataUrl'),
      description: f('metadataUrlHelp'),
      placeholder: 'https://idp.example.org/saml/metadata',
      wide: true,
      visibleWhen: when('saml'),
    },
    {
      name: 'ssoUrl',
      kind: 'text',
      label: f('ssoUrl'),
      placeholder: 'https://idp.example.org/saml/sso',
      visibleWhen: when('saml'),
    },
    {
      name: 'entityId',
      kind: 'text',
      label: f('entityId'),
      placeholder: 'https://idp.example.org/saml',
      visibleWhen: when('saml'),
    },
    {
      name: 'signingCertificate',
      kind: 'textarea',
      label: f('signingCertificate'),
      description: f('signingCertificateHelp'),
      rows: 4,
      wide: true,
      visibleWhen: when('saml'),
    },
    {
      name: 'nameIdFormat',
      kind: 'select',
      label: f('nameIdFormat'),
      options: SAML_NAME_ID_FORMATS.map((format) => ({
        value: format,
        label: t(`access.identityProviders.nameIdFormats.${nameIdFormatKey(format)}`),
      })),
      visibleWhen: when('saml'),
    },
    {
      name: 'principalType',
      kind: 'select',
      label: f('principalType'),
      description: f('principalTypeHelp'),
      options: SAML_PRINCIPAL_TYPES.map((type) => ({
        value: type,
        label: t(`access.identityProviders.principalTypes.${type}`),
      })),
      visibleWhen: when('saml'),
    },
    {
      name: 'principalAttribute',
      kind: 'text',
      label: f('principalAttribute'),
      placeholder: 'uid',
      visibleWhen: (values) => when('saml')(values) && usesPrincipalAttribute(values),
    },
    // LDAP / Active Directory : fédération d'utilisateurs, en lecture seule.
    {
      name: 'connectionUrl',
      kind: 'text',
      label: f('connectionUrl'),
      description: f('connectionUrlHelp'),
      placeholder: 'ldaps://ldap.example.org:636',
      required: true,
      wide: true,
      visibleWhen: when('directory'),
    },
    {
      name: 'usersDn',
      kind: 'text',
      label: f('usersDn'),
      placeholder: 'ou=people,dc=example,dc=org',
      required: true,
      wide: true,
      visibleWhen: when('directory'),
    },
    {
      name: 'bindDn',
      kind: 'text',
      label: f('bindDn'),
      description: f('bindDnHelp'),
      placeholder: 'cn=graal,ou=services,dc=example,dc=org',
      visibleWhen: when('directory'),
    },
    {
      name: 'bindCredential',
      kind: 'secret',
      label: f('bindCredential'),
      description: f('clientSecretHelp'),
      visibleWhen: when('directory'),
    },
    {
      name: 'usernameAttribute',
      kind: 'text',
      label: f('usernameAttribute'),
      description: f('usernameAttributeHelp'),
      placeholder: 'uid',
      visibleWhen: when('directory'),
    },
    {
      name: 'searchScope',
      kind: 'select',
      label: f('searchScope'),
      options: LDAP_SEARCH_SCOPES.map((scope) => ({
        value: scope,
        label: t(`access.identityProviders.searchScopes.${scope}`),
      })),
      visibleWhen: when('directory'),
    },
  ];
}

/**
 * Le corps de `POST /identity-providers` : seuls les champs de la famille du type choisi partent
 * (un champ saisi puis masqué par un changement de type ne fuit pas dans `metadata`, où il serait
 * refusé), sous les clés exactes du backend ; une valeur vide n'est pas envoyée. Un secret n'est
 * JAMAIS rogné ; un certificat garde ses retours à la ligne.
 */
export function toIdentityProviderCreatePayload(values: FormValues) {
  const type = asIdentityProviderType(values['type']) ?? 'microsoft';
  const family = identityProviderFamily(type);
  const metadata: Record<string, string> = {};
  if (family !== 'social') {
    for (const [field, key] of Object.entries(IDENTITY_PROVIDER_METADATA[family])) {
      if (field === 'principalAttribute' && !usesPrincipalAttribute(values)) continue;
      const value = field === 'signingCertificate' ? raw(values[field]).trim() : text(values[field]);
      if (value) metadata[key] = value;
    }
  }
  const directory = family === 'directory';
  const clientId = text(values[directory ? 'bindDn' : 'clientId']);
  const clientSecret = raw(values[directory ? 'bindCredential' : 'clientSecret']);
  return {
    name: text(values['name']),
    type,
    ...(family === 'saml' ? {} : clientId ? { client_id: clientId } : {}),
    ...(family === 'saml' ? {} : clientSecret ? { client_secret: clientSecret } : {}),
    ...withDescription(values),
    ...(Object.keys(metadata).length > 0 ? { metadata } : {}),
  };
}

/** Valeurs initiales de l'édition : nom, description, type figé, et la configuration en place. */
export function identityProviderEditValues(provider: {
  name?: string;
  description?: string;
  type?: string;
  client_id?: string;
  metadata?: Record<string, unknown>;
}): FormValues {
  const family = identityProviderFamily(provider.type);
  const values: FormValues = {
    name: provider.name ?? '',
    description: provider.description ?? '',
    type: provider.type ?? '',
  };
  if (family === 'saml') {
    // SAML n'a ni identifiant ni secret client.
  } else if (family === 'directory') {
    values['bindDn'] = provider.client_id ?? '';
    values['bindCredential'] = '';
  } else {
    values['clientId'] = provider.client_id ?? '';
    values['clientSecret'] = '';
  }
  if (family !== 'social')
    for (const [field, key] of Object.entries(IDENTITY_PROVIDER_METADATA[family])) {
      const value = provider.metadata?.[key];
      values[field] = value === undefined || value === null ? '' : String(value);
    }
  return values;
}

/**
 * L'objet COMPLET édité (`toJsonPatch` le compare à l'original) : seuls les champs PRÉSENTS dans le
 * formulaire sont touchés — une clé de `metadata` que la console ne connaît pas reste en place, un
 * champ vidé la retire. Un secret saisi est posé (`client_secret`, écriture seule : le backend le
 * reporte à Keycloak) ; vide, il n'apparaît pas dans le patch.
 */
export function toIdentityProviderEditPayload(entry: Record<string, unknown>, values: FormValues) {
  const next = edited(entry, values, ['name', 'description']);
  const family = identityProviderFamily(entry['type']);
  const idField = family === 'directory' ? 'bindDn' : 'clientId';
  const secretField = family === 'directory' ? 'bindCredential' : 'clientSecret';
  if (family !== 'saml' && idField in values) {
    const clientId = text(values[idField]);
    if (clientId) next['client_id'] = clientId;
    else delete next['client_id'];
  }
  if (family !== 'saml' && raw(values[secretField]) !== '') next['client_secret'] = raw(values[secretField]);
  if (family !== 'social') {
    const metadata: Record<string, unknown> = { ...((entry['metadata'] as Record<string, unknown>) ?? {}) };
    for (const [field, key] of Object.entries(IDENTITY_PROVIDER_METADATA[family])) {
      if (!(field in values)) continue;
      const skip = field === 'principalAttribute' && !usesPrincipalAttribute(values);
      const value = field === 'signingCertificate' ? raw(values[field]).trim() : text(values[field]);
      if (value && !skip) metadata[key] = value;
      else delete metadata[key];
    }
    if (Object.keys(metadata).length > 0) next['metadata'] = metadata;
    else delete next['metadata'];
  }
  return next;
}
