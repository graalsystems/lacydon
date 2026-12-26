// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import {
  grantDefaults,
  grantEnd,
  grantFields,
  grantSchema,
  groupSchema,
  IDENTITY_PROVIDER_TYPES,
  identityProviderCreateSchema,
  identityProviderDefaults,
  identityProviderEditSchema,
  identityProviderEditValues,
  identityProviderFields,
  memberCreateSchema,
  memberEditSchema,
  memberFields,
  NAME_MAX,
  PASSWORD_MIN,
  secretCreateSchema,
  secretEditSchema,
  secretFields,
  secretValueFields,
  secretRotateSchema,
  secretRotateSchemaFor,
  toGrantPayload,
  toGroupPayload,
  toIdentityProviderCreatePayload,
  toIdentityProviderEditPayload,
  tokenDefaults,
  tokenIdentitySchema,
  tokenKindFields,
  tokenKindOf,
  tokenKindSchema,
  tokenKindSchemaFor,
  tokenKindsFor,
  tokenRightsFields,
  tokenRightsSchema,
  toMemberCreatePayload,
  toMemberEditPayload,
  toSecretCreatePayload,
  toSecretEditPayload,
  toSecretRotatePatch,
  toTokenEditPayload,
  toTokenGrant,
  toTokenPayload,
} from './access-forms';

const issues = (result: {
  success: boolean;
  error?: { issues: { path: PropertyKey[]; message: string }[] };
}) => Object.fromEntries((result.error?.issues ?? []).map((issue) => [issue.path.join('.'), issue.message]));

/** Test `t`: the key, followed by the variables — enough to check WHICH message goes out. */
const t = ((key: string, options?: Record<string, unknown>) =>
  options && 'min' in options ? `${key}:${String(options['min'])}` : key) as unknown as TFunction;

describe('role grant', () => {
  const options = {
    users: [{ value: 'usr_yanis', label: 'Yanis Benali' }],
    groups: [{ value: 'grp_data_team', label: 'data-team' }],
    clients: [{ value: 'idn_agent_mcp', label: 'agent-mcp — Agent' }],
    roles: [{ value: 'rol_project_reader', label: 'Project Reader' }],
  };

  it('only the principal of the chosen type is required (and visible)', () => {
    expect(
      grantSchema.safeParse({ ...grantDefaults(), principalUser: 'usr_yanis', roleId: 'r' }).success,
    ).toBe(true);
    expect(issues(grantSchema.safeParse({ ...grantDefaults('group'), roleId: 'r' }))).toEqual({
      principalGroup: 'required',
    });
    // Both errors at once: no drip-fed discovery.
    expect(issues(grantSchema.safeParse({ ...grantDefaults('client') }))).toEqual({
      principalClient: 'required',
      roleId: 'required',
    });
    expect(issues(grantSchema.safeParse({ principalType: 'identity', roleId: 'r' }))).toEqual({
      principalType: 'required',
    });
    const fields = grantFields(t, options);
    const visible = (type: string) =>
      fields
        .filter((field) => !field.visibleWhen || field.visibleWhen({ principalType: type }))
        .map((f) => f.name);
    expect(visible('group')).toEqual(['principalType', 'principalGroup', 'roleId', 'expiry']);
    expect(visible('client')).toEqual(['principalType', 'principalClient', 'roleId', 'expiry']);
  });

  it('end date: permanent by default, a duration from now, or the end of the chosen day', () => {
    const now = new Date(2026, 0, 15, 10, 30);
    const base = { ...grantDefaults(), principalUser: 'u', roleId: 'r' };
    expect(toGrantPayload({ type: 'project', id: 'p' }, base)).not.toHaveProperty('expires_at');
    expect(grantEnd({ expiry: '1d' }, now)).toBe(new Date(2026, 0, 16, 10, 30).toISOString());
    expect(grantEnd({ expiry: '1w' }, now)).toBe(new Date(2026, 0, 22, 10, 30).toISOString());
    expect(grantEnd({ expiry: '1m' }, now)).toBe(new Date(2026, 1, 15, 10, 30).toISOString());
    expect(grantEnd({ expiry: '3m' }, now)).toBe(new Date(2026, 3, 15, 10, 30).toISOString());
    expect(grantEnd({ expiry: 'date', expiryDate: '2026-02-01' }, now)).toBe(
      new Date(2026, 1, 1, 23, 59, 59).toISOString(),
    );
    expect(toGrantPayload({ type: 'project', id: 'p' }, { ...base, expiry: '1d' }).expires_at).toBeDefined();
  });

  it('end date: a month that is shorter ends on its last day, not in the next one', () => {
    expect(grantEnd({ expiry: '1m' }, new Date(2026, 0, 31, 10))).toBe(
      new Date(2026, 1, 28, 10).toISOString(),
    );
    expect(grantEnd({ expiry: '3m' }, new Date(2027, 10, 30, 10))).toBe(
      new Date(2028, 1, 29, 10).toISOString(),
    );
  });

  it('a chosen day is required, not past, and at most five years ahead', () => {
    const base = { ...grantDefaults(), principalUser: 'u', roleId: 'r', expiry: 'date' };
    expect(issues(grantSchema.safeParse(base))).toEqual({ expiryDate: 'required' });
    expect(issues(grantSchema.safeParse({ ...base, expiryDate: '2000-01-01' }))).toEqual({
      expiryDate: 'invalid',
    });
    expect(issues(grantSchema.safeParse({ ...base, expiryDate: '2999-01-01' }))).toEqual({
      expiryDate: 'invalid',
    });
    const next = new Date().getFullYear() + 1;
    expect(grantSchema.safeParse({ ...base, expiryDate: `${next}-06-30` }).success).toBe(true);
    const date = grantFields(t, { users: [], groups: [], clients: [], roles: [] }).find(
      (field) => field.name === 'expiryDate',
    );
    expect(date?.visibleWhen?.({ expiry: 'date' })).toBe(true);
    expect(date?.visibleWhen?.({ expiry: '1d' })).toBe(false);
  });

  it('a token is targeted under the `client` type — the one the backend RBAC evaluates', () => {
    expect(
      toGrantPayload(
        { type: 'secret', id: 'sec_pg_conso' },
        { ...grantDefaults('client'), principalClient: ' idn_agent_mcp ', roleId: 'rol_project_reader' },
      ),
    ).toEqual({
      resource_type: 'secret',
      resource_id: 'sec_pg_conso',
      principal_type: 'client',
      principal_id: 'idn_agent_mcp',
      role_id: 'rol_project_reader',
    });
    expect(
      toGrantPayload(
        { type: 'project', id: 'prj_conso' },
        { ...grantDefaults(), principalUser: 'usr_yanis', roleId: 'r' },
      ).principal_type,
    ).toBe('user');
  });
});

describe('token — wizard', () => {
  it('kind: agent by default; only a known kind passes', () => {
    expect(tokenKindOf(tokenDefaults())).toBe('agent');
    expect(tokenKindSchema.safeParse({ kind: 'api' }).success).toBe(true);
    expect(issues(tokenKindSchema.safeParse({ kind: 'root' }))).toEqual({ kind: 'required' });
  });

  it('without `/identity/create`: only the API token is offered, preselected, and the agent refused', () => {
    expect(tokenKindsFor(true)).toEqual(['agent', 'api']);
    const kinds = tokenKindsFor(false);
    expect(kinds).toEqual(['api']);
    expect(tokenKindOf(tokenDefaults(kinds))).toBe('api');
    expect(tokenKindFields(t, kinds)[0]?.options?.map((option) => option.value)).toEqual(['api']);
    const schema = tokenKindSchemaFor(kinds);
    expect(schema.safeParse({ kind: 'api' }).success).toBe(true);
    expect(issues(schema.safeParse({ kind: 'agent' }))).toEqual({ kind: 'required' });
  });

  it('identity: name mandatory and bounded', () => {
    expect(tokenIdentitySchema.safeParse({ name: 'agent-mcp' }).success).toBe(true);
    expect(issues(tokenIdentitySchema.safeParse({ name: ' ' }))).toEqual({ name: 'required' });
    expect(issues(tokenIdentitySchema.safeParse({ name: 'x'.repeat(NAME_MAX + 1) }))).toEqual({
      name: 'tooLong',
    });
    expect(toTokenPayload({ name: ' agent-mcp ', description: '  ' })).toEqual({ name: 'agent-mcp' });
  });

  it('permissions: project and role required for an agent, never for an API token', () => {
    expect(issues(tokenRightsSchema.safeParse({ kind: 'agent', projectId: '', roleId: '' }))).toEqual({
      projectId: 'required',
      roleId: 'required',
    });
    expect(tokenRightsSchema.safeParse({ kind: 'api', projectId: '', roleId: '' }).success).toBe(true);
    const fields = tokenRightsFields(t, [], []);
    expect(fields.every((field) => field.visibleWhen?.({ kind: 'api' }) === false)).toBe(true);
  });

  it('the assignment that bounds an agent: `client`, on the chosen project — none for an API token', () => {
    const values = {
      ...tokenDefaults(),
      name: 'agent-mcp',
      projectId: 'prj_conso',
      roleId: 'rol_project_contributor',
    };
    expect(toTokenGrant(values, 'idn_42')).toEqual({
      resource_type: 'project',
      resource_id: 'prj_conso',
      principal_type: 'client',
      principal_id: 'idn_42',
      role_id: 'rol_project_contributor',
    });
    expect(toTokenGrant({ ...values, kind: 'api' }, 'app_42')).toBeUndefined();
    expect(toTokenGrant(values, '')).toBeUndefined();
  });

  it('definition: minimal JSON Patch, emptied description → removed', () => {
    const identity = { id: 'idn_1', type: 'internal', name: 'agent-mcp', description: 'Old.' };
    expect(
      toJsonPatch(identity, toTokenEditPayload(identity, { name: 'agent-mcp', description: '' })),
    ).toEqual([{ op: 'remove', path: '/description' }]);
  });
});

describe('secrets', () => {
  it('name: the key of a properties file — no space, no “=”, no “:”', () => {
    expect(secretCreateSchema.safeParse({ name: 'PG_CONSO_PASSWORD', value: 'x' }).success).toBe(true);
    expect(secretCreateSchema.safeParse({ name: 'db.conso-read', value: 'x' }).success).toBe(true);
    for (const name of ['PG PASSWORD', 'A=B', 'a:b', '1ABC'])
      expect(issues(secretCreateSchema.safeParse({ name, value: 'x' }))).toEqual({ name: 'invalid' });
  });

  it('value: mandatory, a single line, NEVER trimmed', () => {
    expect(issues(secretCreateSchema.safeParse({ name: 'K', value: '' }))).toEqual({ value: 'required' });
    expect(issues(secretRotateSchema.safeParse({ value: 'line1\nligne2' }))).toEqual({
      value: 'secretOneLine',
    });
    expect(secretRotateSchema.safeParse({ value: '  ' }).success).toBe(true);
    expect(toSecretCreatePayload({ name: ' K ', value: ' v ', description: '' })).toEqual({
      name: 'K',
      data: ' v ',
    });
    expect(toSecretRotatePatch({ value: ' v ' }, undefined)).toEqual([
      { op: 'replace', path: '/data', value: ' v ' },
    ]);
  });

  it('several lines: only for a value the platform opens, never for a keytab', () => {
    const value = 'line1\nline2\n';
    expect(secretRotateSchemaFor('encoded').safeParse({ value }).success).toBe(true);
    expect(issues(secretRotateSchemaFor('encoded').safeParse({ value: '' }))).toEqual({ value: 'required' });
    expect(issues(secretRotateSchemaFor('asTyped').safeParse({ value }))).toEqual({ value: 'secretOneLine' });
    expect(secretValueFields(t, 'value')[0]?.multiline).toBe(true);
    expect(secretValueFields(t, 'newValue', 'encoded')[0]?.multiline).toBe(true);
    expect(secretValueFields(t, 'newValue', 'keytab')[0]?.multiline).toBe(false);
  });

  it('the value field is masked; the definition does not have it', () => {
    expect(secretFields(t, 'create').map((field) => [field.name, field.kind])).toEqual([
      ['name', 'text'],
      ['description', 'textarea'],
      ['value', 'secret'],
    ]);
    // Creating a secret says that a value the platform reads must be typed in base64.
    expect(secretFields(t, 'create').at(-1)?.description).toBe('access.secrets.fields.createValueHelp');
    expect(secretValueFields(t, 'newValue')[0]?.description).toBe('access.secrets.fields.valueHelp');
    expect(secretFields(t, 'edit').map((field) => field.name)).toEqual(['name', 'description']);
    expect(secretEditSchema().safeParse({ name: 'K' }).success).toBe(true);
  });

  it('definition: the JSON Patch never touches `/data`', () => {
    const secret = { id: 'sec_1', name: 'K', description: 'Before.', labels: { a: 'b' } };
    expect(toJsonPatch(secret, toSecretEditPayload(secret, { name: 'K2', description: 'Before.' }))).toEqual([
      { op: 'replace', path: '/name', value: 'K2' },
    ]);
  });
});

describe('users', () => {
  const valid = {
    username: 'claire.dupont',
    firstname: 'Claire',
    lastname: 'Dupont',
    email: 'claire.dupont@energie-demo.fr',
    password: 'x'.repeat(PASSWORD_MIN),
    confirm: 'x'.repeat(PASSWORD_MIN),
  };

  it('creation: Keycloak id, address, long and confirmed password', () => {
    expect(memberCreateSchema(t).safeParse(valid).success).toBe(true);
    expect(issues(memberCreateSchema(t).safeParse({ ...valid, username: 'Claire Dupont' }))).toEqual({
      username: 'access.members.errors.username',
    });
    expect(issues(memberCreateSchema(t).safeParse({ ...valid, email: 'claire' }))).toEqual({
      email: 'access.members.errors.email',
    });
    expect(
      issues(memberCreateSchema(t).safeParse({ ...valid, password: 'court', confirm: 'court' })),
    ).toEqual({
      password: `access.members.errors.passwordLength:${PASSWORD_MIN}`,
    });
    expect(issues(memberCreateSchema(t).safeParse({ ...valid, confirm: 'another-long-thing' }))).toEqual({
      confirm: 'access.members.errors.mismatch',
    });
  });

  it('creation: the body carries the password as is, without the confirmation', () => {
    expect(toMemberCreatePayload({ ...valid, password: ' mot de passe ', description: '' })).toEqual({
      username: 'claire.dupont',
      firstname: 'Claire',
      lastname: 'Dupont',
      email: 'claire.dupont@energie-demo.fr',
      password: ' mot de passe ',
    });
    expect(
      memberFields(t, 'create')
        .filter((field) => field.kind === 'secret')
        .map((field) => field.name),
    ).toEqual(['password', 'confirm']);
  });

  it('editing: no id, no password; minimal JSON Patch', () => {
    expect(memberFields(t, 'edit').map((field) => field.name)).toEqual([
      'firstname',
      'lastname',
      'email',
      'description',
    ]);
    expect(memberEditSchema(t).safeParse({ firstname: 'C', lastname: 'D', email: 'c@d.fr' }).success).toBe(
      true,
    );
    const user = { id: 'usr_1', username: 'c.d', firstname: 'C', lastname: 'D', email: 'c@d.fr' };
    expect(
      toJsonPatch(
        user,
        toMemberEditPayload(user, { firstname: 'C', lastname: 'D', email: 'c.d@e.fr', description: 'x' }),
      ),
    ).toEqual([
      { op: 'replace', path: '/email', value: 'c.d@e.fr' },
      { op: 'add', path: '/description', value: 'x' },
    ]);
  });
});

describe('groups', () => {
  it('name mandatory; description not sent if empty', () => {
    expect(issues(groupSchema.safeParse({ name: '' }))).toEqual({ name: 'required' });
    expect(toGroupPayload({ name: ' data-team ', description: '' })).toEqual({ name: 'data-team' });
  });
});

describe('identity providers', () => {
  const valid = { name: 'Entra', type: 'microsoft', clientId: 'app-1', clientSecret: ' s ' };
  const base = { ...identityProviderDefaults(), name: 'Fournisseur' };

  it('social: client id and client secret required; secret never trimmed, no metadata', () => {
    expect(identityProviderCreateSchema.safeParse(valid).success).toBe(true);
    expect(issues(identityProviderCreateSchema.safeParse({ ...valid, type: 'bitbucket' }))).toEqual({
      type: 'required',
    });
    expect(issues(identityProviderCreateSchema.safeParse({ ...valid, clientSecret: '' }))).toEqual({
      clientSecret: 'required',
    });
    expect(toIdentityProviderCreatePayload({ ...base, ...valid, description: '' })).toEqual({
      name: 'Entra',
      type: 'microsoft',
      client_id: 'app-1',
      client_secret: ' s ',
    });
    expect(identityProviderFields(t, 'create').find((field) => field.name === 'clientSecret')?.kind).toBe(
      'secret',
    );
  });

  it('the ten backend types are offered', () => {
    expect(identityProviderFields(t, 'create').find((field) => field.name === 'type')?.options).toHaveLength(
      10,
    );
    expect(IDENTITY_PROVIDER_TYPES).toEqual(
      expect.arrayContaining([
        'oidc',
        'keycloak-oidc',
        'saml',
        'ldap',
        'active-directory',
        'linkedin-openid-connect',
      ]),
    );
  });

  it('OIDC: discovery, or authorization AND token; http(s) URLs only', () => {
    const oidc = { ...base, type: 'oidc', clientId: 'c', clientSecret: 's' };
    expect(issues(identityProviderCreateSchema.safeParse(oidc))).toEqual({ discoveryUrl: 'required' });
    expect(
      issues(identityProviderCreateSchema.safeParse({ ...oidc, authorizationUrl: 'https://i/a' })),
    ).toEqual({
      tokenUrl: 'required',
    });
    expect(issues(identityProviderCreateSchema.safeParse({ ...oidc, discoveryUrl: 'ftp://i/d' }))).toEqual({
      discoveryUrl: 'invalid',
    });
    expect(
      toIdentityProviderCreatePayload({
        ...oidc,
        discoveryUrl: ' https://i/.well-known/openid-configuration ',
        metadataUrl: 'https://saml-typed-before/',
      }),
    ).toEqual({
      name: 'Fournisseur',
      type: 'oidc',
      client_id: 'c',
      client_secret: 's',
      metadata: { discovery_url: 'https://i/.well-known/openid-configuration' },
    });
  });

  it('SAML: metadata, or SSO + entity; no client id or secret; attribute if requested', () => {
    const saml = { ...base, type: 'saml', clientId: 'oublié', clientSecret: 'oublié' };
    expect(issues(identityProviderCreateSchema.safeParse(saml))).toEqual({ metadataUrl: 'required' });
    expect(issues(identityProviderCreateSchema.safeParse({ ...saml, ssoUrl: 'https://i/sso' }))).toEqual({
      entityId: 'required',
    });
    expect(
      issues(
        identityProviderCreateSchema.safeParse({
          ...saml,
          metadataUrl: 'https://i/m',
          principalType: 'ATTRIBUTE',
        }),
      ),
    ).toEqual({ principalAttribute: 'required' });
    const payload = toIdentityProviderCreatePayload({
      ...saml,
      ssoUrl: 'https://i/sso',
      entityId: 'https://i',
      signingCertificate: '\n-----BEGIN CERTIFICATE-----\nMIIC\n-----END CERTIFICATE-----\n',
      principalType: 'SUBJECT',
      principalAttribute: 'uid',
    });
    expect(payload).toEqual({
      name: 'Fournisseur',
      type: 'saml',
      metadata: {
        sso_url: 'https://i/sso',
        entity_id: 'https://i',
        signing_certificate: '-----BEGIN CERTIFICATE-----\nMIIC\n-----END CERTIFICATE-----',
        name_id_format: 'urn:oasis:names:tc:SAML:2.0:nameid-format:persistent',
        principal_type: 'SUBJECT',
      },
    });
  });

  it('LDAP / AD: ldap(s) URL, users DN; bind DN = client_id, password = client_secret', () => {
    const ldap = { ...base, type: 'active-directory' };
    expect(issues(identityProviderCreateSchema.safeParse(ldap))).toEqual({
      connectionUrl: 'required',
      usersDn: 'required',
    });
    const filled = { ...ldap, connectionUrl: 'ldaps://ad.test:636', usersDn: 'OU=U,DC=test' };
    expect(identityProviderCreateSchema.safeParse(filled).success).toBe(true);
    expect(
      issues(identityProviderCreateSchema.safeParse({ ...filled, connectionUrl: 'https://ad.test' })),
    ).toEqual({
      connectionUrl: 'invalid',
    });
    expect(issues(identityProviderCreateSchema.safeParse({ ...filled, bindDn: 'CN=svc' }))).toEqual({
      bindCredential: 'required',
    });
    expect(
      toIdentityProviderCreatePayload({
        ...filled,
        bindDn: ' CN=svc ',
        bindCredential: ' p ',
        usernameAttribute: 'sAMAccountName',
      }),
    ).toEqual({
      name: 'Fournisseur',
      type: 'active-directory',
      client_id: 'CN=svc',
      client_secret: ' p ',
      metadata: {
        connection_url: 'ldaps://ad.test:636',
        users_dn: 'OU=U,DC=test',
        username_attribute: 'sAMAccountName',
        search_scope: 'subtree',
      },
    });
  });

  it('editing: the type is frozen, the fields of ITS family, optional secret (empty = unchanged)', () => {
    expect(identityProviderFields(t, 'edit').map((field) => field.name)).toEqual(['name', 'description']);
    expect(identityProviderFields(t, 'edit', 'google').map((field) => field.name)).toEqual([
      'name',
      'description',
      'clientId',
      'clientSecret',
    ]);
    const ldapFields = identityProviderFields(t, 'edit', 'ldap');
    expect(ldapFields.map((field) => field.name)).toContain('bindCredential');
    expect(ldapFields.find((field) => field.name === 'bindCredential')?.required).toBe(false);
    expect(ldapFields.map((field) => field.name)).not.toContain('type');

    const provider = { id: 'idp_1', type: 'google', name: 'G', client_id: 'c' };
    const values = identityProviderEditValues(provider);
    expect(identityProviderEditSchema.safeParse(values).success).toBe(true);
    expect(
      toJsonPatch(provider, toIdentityProviderEditPayload(provider, { ...values, name: 'Google' })),
    ).toEqual([{ op: 'replace', path: '/name', value: 'Google' }]);

    const directory = {
      id: 'idp_ad',
      type: 'active-directory',
      name: 'AD',
      client_id: 'CN=svc',
      metadata: { connection_url: 'ldaps://ad.test', users_dn: 'DC=test', sync_period_seconds: '3600' },
    };
    const edit = { ...identityProviderEditValues(directory), searchScope: 'one', bindCredential: 'new' };
    expect(toJsonPatch(directory, toIdentityProviderEditPayload(directory, edit))).toEqual([
      { op: 'add', path: '/metadata/search_scope', value: 'one' },
      { op: 'add', path: '/client_secret', value: 'new' },
    ]);
  });
});
