// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { JsonPatchOperation } from '@graal/api';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import type { ContractRoleAssignment } from '@/api/contract';
import type { TokenKind } from './access-api';
import { keepingCurrent } from '@/components/patterns';
import { encodeSecretValue, secretWriting, type SecretWriting } from './secret-encoding';

/**
 * Forms of the **Access and governance** area (lot L4): token (wizard), role grant,
 * secret (creation, definition, value replacement), user, group, identity
 * provider. Pure: zod schemas, `FieldSpec` and encoding to the contract, tested by
 * `access-forms.test.ts`. Generic messages are keys of `patterns.form.errors`
 * (`required`, `invalid`, `tooLong`); field-specific messages arrive already translated.
 *
 * A secret value (value of a secret, password, `client_secret`) is NEVER trimmed: a
 * leading space may be part of it.
 */
export const NAME_MAX = 128;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const raw = (value: unknown) => (typeof value === 'string' ? value : '');
const nonEmpty = (value: unknown): value is string => text(value) !== '';

const requiredName = z
  .custom<string>(nonEmpty, 'required')
  .refine((value) => text(value).length <= NAME_MAX, 'tooLong');
const optional = z.unknown().optional();

/** Adds `description` to the body only if it is not empty. */
const withDescription = (values: FormValues) => {
  const description = text(values['description']);
  return description ? { description } : {};
};

/**
 * COMPLETE edited object (`toJsonPatch` compares with the original): unedited keys stay, an emptied
 * field is removed — never set to `''`.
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

// --- role grant (assignment) -----------------------------------------------

/**
 * Principal types that can be targeted from the console. `client` is a machine token (identity or
 * Application): it is the type the backend RBAC evaluates for a `client_credentials` token
 * (measured in workstream 11). `identity` grants no permission, so we do not offer it.
 */
export const GRANT_PRINCIPAL_TYPES = ['user', 'group', 'client'] as const;
export type GrantPrincipalType = (typeof GRANT_PRINCIPAL_TYPES)[number];

const PRINCIPAL_FIELD: Record<GrantPrincipalType, string> = {
  user: 'principalUser',
  group: 'principalGroup',
  client: 'principalClient',
};

/** How long a grant lasts (ADR 0134): permanent, a duration from now, or up to the end of a chosen day. */
export const GRANT_EXPIRIES = ['none', '1d', '1w', '1m', '3m', 'date'] as const;
export type GrantExpiry = (typeof GRANT_EXPIRIES)[number];
export const EXPIRY_MAX_YEARS = 5;

/** The last second of the chosen day, on the clock of the person who chose it; undefined if unreadable. */
function endOfDay(day: string): Date | undefined {
  const [, year, month, date] = /^(\d{4})-(\d{2})-(\d{2})$/.exec(day) ?? [];
  if (!year) return undefined;
  return new Date(Number(year), Number(month) - 1, Number(date), 23, 59, 59);
}

/** The same day `months` later, or the last day of that month: `setMonth` alone spills into the next one. */
function addMonths(date: Date, months: number): void {
  const day = date.getDate();
  date.setMonth(date.getMonth() + months, 1);
  const last = new Date(date.getFullYear(), date.getMonth() + 1, 0).getDate();
  date.setDate(Math.min(day, last));
}

/** `expires_at` of the grant, or undefined for a permanent one. */
export function grantEnd(values: FormValues, now = new Date()): string | undefined {
  const end = new Date(now);
  switch (values['expiry']) {
    case '1d':
      end.setDate(end.getDate() + 1);
      break;
    case '1w':
      end.setDate(end.getDate() + 7);
      break;
    case '1m':
      addMonths(end, 1);
      break;
    case '3m':
      addMonths(end, 3);
      break;
    case 'date':
      return endOfDay(text(values['expiryDate']))?.toISOString();
    default:
      return undefined;
  }
  return end.toISOString();
}

/** A chosen day is not over and is within the bound the API accepts. */
function validDay(day: string, now = new Date()): boolean {
  const end = endOfDay(day);
  const limit = new Date(now);
  limit.setFullYear(limit.getFullYear() + EXPIRY_MAX_YEARS);
  return end !== undefined && end > now && end <= limit;
}

/**
 * Everything is checked in ONE refinement: zod does not refine an object one of whose fields already failed, and
 * the user would otherwise discover the principal error only after choosing the role.
 */
export const grantSchema = z
  .object({
    principalType: optional,
    principalUser: optional,
    principalGroup: optional,
    principalClient: optional,
    roleId: optional,
    expiry: optional,
    expiryDate: optional,
  })
  .superRefine((values, context) => {
    if (values.expiry === 'date') {
      if (!nonEmpty(values.expiryDate))
        context.addIssue({ code: 'custom', path: ['expiryDate'], message: 'required' });
      else if (!validDay(text(values.expiryDate)))
        context.addIssue({ code: 'custom', path: ['expiryDate'], message: 'invalid' });
    }
    const type = GRANT_PRINCIPAL_TYPES.find((candidate) => candidate === values.principalType);
    if (!type) context.addIssue({ code: 'custom', path: ['principalType'], message: 'required' });
    else if (!nonEmpty(values[PRINCIPAL_FIELD[type] as keyof typeof values]))
      context.addIssue({ code: 'custom', path: [PRINCIPAL_FIELD[type]], message: 'required' });
    if (!nonEmpty(values.roleId)) context.addIssue({ code: 'custom', path: ['roleId'], message: 'required' });
  });

export function grantDefaults(principalType: GrantPrincipalType = 'user'): FormValues {
  return {
    principalType,
    principalUser: '',
    principalGroup: '',
    principalClient: '',
    roleId: '',
    expiry: 'none',
    expiryDate: '',
  };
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
    {
      name: 'expiry',
      kind: 'select',
      label: t('access.grant.expiry'),
      description: t('access.grant.expiryHelp'),
      options: GRANT_EXPIRIES.map((value) => ({ value, label: t(`access.grant.expiries.${value}`) })),
    },
    {
      name: 'expiryDate',
      kind: 'date',
      label: t('access.grant.expiryDate'),
      required: true,
      visibleWhen: (values) => values['expiry'] === 'date',
    },
  ];
}

/** Grant values → contract `RoleAssignment` body (`POST /assignments`). */
export function toGrantPayload(
  resource: { type: string; id: string },
  values: FormValues,
): ContractRoleAssignment {
  const type = GRANT_PRINCIPAL_TYPES.find((candidate) => candidate === values['principalType']) ?? 'user';
  const expiresAt = grantEnd(values);
  return {
    ...(expiresAt ? { expires_at: expiresAt } : {}),
    resource_type: resource.type,
    resource_id: resource.id,
    principal_type: type,
    principal_id: text(values[PRINCIPAL_FIELD[type]]),
    role_id: text(values['roleId']),
  };
}

// --- token (wizard) --------------------------------------------------------------

export const TOKEN_KINDS = ['agent', 'api'] as const satisfies readonly TokenKind[];

/**
 * Kinds a user can create. A personal API token is open to ANY user:
 * `ApplicationManager#createApplication` checks no permission, it attaches the Application to its
 * creator (and the legacy offered it to everyone, user menu › "Personal access tokens"). An agent
 * token creates a TENANT identity: it requires `/identity/create`. Without it, the wizard only
 * offers the API token — it does not close.
 */
export function tokenKindsFor(canCreateAgent: boolean): readonly TokenKind[] {
  return canCreateAgent ? TOKEN_KINDS : ['api'];
}

/** Only an OFFERED kind passes: an agent is not accepted when it is not offered. */
export const tokenKindSchemaFor = (kinds: readonly TokenKind[]) =>
  z.object({
    kind: z.custom<TokenKind>((value) => kinds.some((kind) => kind === value), 'required'),
  });

export const tokenKindSchema = tokenKindSchemaFor(TOKEN_KINDS);

export const tokenIdentitySchema = z.object({ name: requiredName, description: optional });

/** An agent token has NO permission without an assignment: project and role are required for it alone. */
export const tokenRightsSchema = z
  .object({ kind: z.enum(TOKEN_KINDS).optional(), projectId: optional, roleId: optional })
  .superRefine((values, context) => {
    if (values.kind !== 'agent') return;
    for (const field of ['projectId', 'roleId'] as const)
      if (!nonEmpty(values[field])) context.addIssue({ code: 'custom', path: [field], message: 'required' });
  });

/** The first offered kind is preselected: the agent when permitted, otherwise the API token. */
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

/** `Identity` / `Application` body: both only carry `name` and `description` at creation. */
export function toTokenPayload(values: FormValues): { name: string; description?: string } {
  return { name: text(values['name']), ...withDescription(values) };
}

/**
 * The assignment that bounds an agent token to a project: `principal_type = client`,
 * `principal_id` = the Keycloak client id (the identity's `id`). None for an API token.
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

/** Definition of an agent token (`PATCH /identities/{id}`): name and description. */
export const tokenEditSchema = tokenIdentitySchema;
export const toTokenEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['name', 'description']);

// --- secrets ------------------------------------------------------------------------

/**
 * The name of a secret is the KEY a job reads (`unseal.properties.ftl`: `${secret.name}=${secret.data}`):
 * no space, no `=`, no `:`, otherwise the properties file is wrong.
 */
export const SECRET_NAME = /^[A-Za-z_][A-Za-z0-9_.-]*$/u;
/** One line per secret in this same file: a multi-line value would break it. */
const SINGLE_LINE = /^[^\r\n]*$/u;

const secretName = requiredName.refine((value) => SECRET_NAME.test(text(value)), 'invalid');
const filledValue = z.custom<string>((value) => raw(value) !== '', 'required');
const secretValue = filledValue.refine((value) => SINGLE_LINE.test(raw(value)), 'secretOneLine');

export const secretCreateSchema = z.object({ name: secretName, description: optional, value: secretValue });
export const secretEditSchema = (current?: string) =>
  z.object({ name: keepingCurrent(current, secretName), description: optional });
export const secretRotateSchema = z.object({ value: secretValue });
/** A value that the platform opens is encoded whole: it may hold several lines (a private key). */
export const secretRotateSchemaFor = (writing: SecretWriting) =>
  writing === 'encoded' ? z.object({ value: filledValue }) : secretRotateSchema;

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

export function secretValueFields(
  t: TFunction,
  label: 'value' | 'newValue',
  writing: SecretWriting = 'asTyped',
): FieldSpec[] {
  return [
    {
      name: 'value',
      kind: 'secret',
      label: t(`access.secrets.fields.${label}`),
      // At creation the secret carries no label: nothing but a job reads it as typed.
      description: t(`access.secrets.fields.${label === 'value' ? 'createValueHelp' : 'valueHelp'}`),
      required: true,
      wide: true,
      // Never for a keytab: `base64` cuts its output in lines, which must be removed.
      multiline: writing !== 'keytab',
    },
  ];
}

/** Creation: the value goes in `data`, as typed (never trimmed). */
export function toSecretCreatePayload(values: FormValues): {
  name: string;
  data: string;
  description?: string;
} {
  return { name: text(values['name']), data: raw(values['value']), ...withDescription(values) };
}

export const toSecretEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['name', 'description']);

/**
 * Replace the value: a single `replace /data`. The old value is never read. Encoded when the labels
 * of the secret say the platform opens it (`secretWriting`).
 */
export const toSecretRotatePatch = (
  values: FormValues,
  labels: Record<string, string> | undefined,
): JsonPatchOperation[] => {
  const value = raw(values['value']);
  return [
    {
      op: 'replace',
      path: '/data',
      value: secretWriting(labels) === 'encoded' ? encodeSecretValue(value) : value,
    },
  ];
};

// --- users -------------------------------------------------------------------

/** Keycloak login: lowercase, digits, `.`, `_`, `-` (Keycloak lowercases logins). */
export const USERNAME = /^[a-z0-9][a-z0-9._-]{1,62}$/u;
const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/u;
/** Minimum length of an initial password (ANSSI recommendation: 12 characters and more). */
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
      placeholder: 'first.last@example.com',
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

// --- groups ------------------------------------------------------------------------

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

// --- identity providers --------------------------------------------------------

/**
 * Provider types the backend can create in the tenant's Keycloak realm (F8.8,
 * 2026-10-10, `IdentityProviderTypes.java`) — and what each one requires:
 *
 * | Family      | Types                                               | Requires                                                                |
 * | ----------- | --------------------------------------------------- | ----------------------------------------------------------------------- |
 * | `social`    | google, github, gitlab, microsoft, linkedin-oidc    | `client_id`, `client_secret`                                            |
 * | `oidc`      | oidc, keycloak-oidc                                 | both, and `discovery_url` OR `authorization_url` + `token_url`          |
 * | `saml`      | saml                                                | `metadata_url` OR `sso_url` + `entity_id`                               |
 * | `directory` | ldap, active-directory (read-only federation)       | `connection_url` (ldap:// or ldaps://), `users_dn`; bind DN and password TOGETHER or not at all |
 *
 * The type-specific configuration goes in `metadata`, under the EXACT backend keys (an unknown
 * key is refused with 400 `IDENTITY_PROVIDER_INVALID`); `client_id` carries the OIDC client
 * id or the bind DN, `client_secret` the client secret or the bind password (write
 * only, never read back). Bitbucket (legacy list) is no longer offered: the backend refuses it.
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

/** Form field → `metadata` key, per family (EXACT backend keys). */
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

/** Absolute URL of one of the given schemes, without credentials (like `IdentityProviderTypes#urls`). */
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
 * The schema of a provider. When EDITING, secrets are not required (empty = keep the current
 * one, the backend never reads it back) and a type outside the list (provider from before F8.8) passes: it is not
 * changed in place.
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
        // Bind DN and password go TOGETHER (without them: anonymous bind). When editing, the current
        // password is not known to the console: only a password without a DN is refused.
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

/** Initial values of the creation form: all fields of all families. */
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
 * The form fields. When editing, the type is frozen (the backend refuses to change it): only
 * the fields of ITS family are offered, secrets optional (empty = unchanged).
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
          // A secret is not read back: empty = keep the current one.
          ...(field.kind === 'secret' ? { required: false, description: f('secretKeepHelp') } : {}),
          // The rest of the family stays conditional (SAML attribute according to the chosen identifier).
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

/** Probe value: `principalAttribute` belongs to the SAML family whatever the identifier. */
const EDIT_PROBE = { principalType: 'ATTRIBUTE' };

function identityProviderSpecificFields(
  t: TFunction,
  f: (key: IdentityProviderFieldKey) => string,
): FieldSpec[] {
  return [
    // Social and OIDC: the application declared at the provider.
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
    // Generic OIDC: discovery, or both URLs.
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
    // SAML 2.0: the IdP descriptor, or its SSO endpoint and its entity.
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
    // LDAP / Active Directory: user federation, read-only.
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
 * The body of `POST /identity-providers`: only the fields of the chosen type's family are sent
 * (a field typed then hidden by a type change does not leak into `metadata`, where it would be
 * refused), under the exact backend keys; an empty value is not sent. A secret is
 * NEVER trimmed; a certificate keeps its line breaks.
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

/** Initial values of editing: name, description, frozen type, and the current configuration. */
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
    // SAML has neither client id nor client secret.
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
 * The COMPLETE edited object (`toJsonPatch` compares it with the original): only the fields PRESENT in the
 * form are touched — a `metadata` key the console does not know stays in place, an
 * emptied field removes it. A typed secret is set (`client_secret`, write only: the backend
 * forwards it to Keycloak); empty, it does not appear in the patch.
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
