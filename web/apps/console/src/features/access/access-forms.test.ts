// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import {
  grantDefaults,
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
  secretRotateSchema,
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

/** `t` d'essai : la clé, suivie des variables — assez pour vérifier QUEL message part. */
const t = ((key: string, options?: Record<string, unknown>) =>
  options && 'min' in options ? `${key}:${String(options['min'])}` : key) as unknown as TFunction;

describe('octroi d’un rôle', () => {
  const options = {
    users: [{ value: 'usr_yanis', label: 'Yanis Benali' }],
    groups: [{ value: 'grp_data_team', label: 'data-team' }],
    clients: [{ value: 'idn_agent_mcp', label: 'agent-mcp — Agent' }],
    roles: [{ value: 'rol_project_reader', label: 'Project Reader' }],
  };

  it('seul le principal du type choisi est exigé (et visible)', () => {
    expect(
      grantSchema.safeParse({ ...grantDefaults(), principalUser: 'usr_yanis', roleId: 'r' }).success,
    ).toBe(true);
    expect(issues(grantSchema.safeParse({ ...grantDefaults('group'), roleId: 'r' }))).toEqual({
      principalGroup: 'required',
    });
    // Les deux erreurs d'un coup : pas de découverte au compte-gouttes.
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
    expect(visible('group')).toEqual(['principalType', 'principalGroup', 'roleId']);
    expect(visible('client')).toEqual(['principalType', 'principalClient', 'roleId']);
  });

  it('un jeton est visé sous le type `client` — celui qu’évalue le RBAC du backend', () => {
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

describe('jeton — assistant', () => {
  it('sorte : agent par défaut ; seule une sorte connue passe', () => {
    expect(tokenKindOf(tokenDefaults())).toBe('agent');
    expect(tokenKindSchema.safeParse({ kind: 'api' }).success).toBe(true);
    expect(issues(tokenKindSchema.safeParse({ kind: 'root' }))).toEqual({ kind: 'required' });
  });

  it('sans `/identity/create` : seul le jeton API est offert, présélectionné, et l’agent refusé', () => {
    expect(tokenKindsFor(true)).toEqual(['agent', 'api']);
    const kinds = tokenKindsFor(false);
    expect(kinds).toEqual(['api']);
    expect(tokenKindOf(tokenDefaults(kinds))).toBe('api');
    expect(tokenKindFields(t, kinds)[0]?.options?.map((option) => option.value)).toEqual(['api']);
    const schema = tokenKindSchemaFor(kinds);
    expect(schema.safeParse({ kind: 'api' }).success).toBe(true);
    expect(issues(schema.safeParse({ kind: 'agent' }))).toEqual({ kind: 'required' });
  });

  it('identité : nom obligatoire et borné', () => {
    expect(tokenIdentitySchema.safeParse({ name: 'agent-mcp' }).success).toBe(true);
    expect(issues(tokenIdentitySchema.safeParse({ name: ' ' }))).toEqual({ name: 'required' });
    expect(issues(tokenIdentitySchema.safeParse({ name: 'x'.repeat(NAME_MAX + 1) }))).toEqual({
      name: 'tooLong',
    });
    expect(toTokenPayload({ name: ' agent-mcp ', description: '  ' })).toEqual({ name: 'agent-mcp' });
  });

  it('droits : projet et rôle exigés pour un agent, jamais pour un jeton API', () => {
    expect(issues(tokenRightsSchema.safeParse({ kind: 'agent', projectId: '', roleId: '' }))).toEqual({
      projectId: 'required',
      roleId: 'required',
    });
    expect(tokenRightsSchema.safeParse({ kind: 'api', projectId: '', roleId: '' }).success).toBe(true);
    const fields = tokenRightsFields(t, [], []);
    expect(fields.every((field) => field.visibleWhen?.({ kind: 'api' }) === false)).toBe(true);
  });

  it('l’affectation qui borne un agent : `client`, sur le projet choisi — aucune pour un jeton API', () => {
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

  it('définition : JSON Patch minimal, description vidée → retirée', () => {
    const identity = { id: 'idn_1', type: 'internal', name: 'agent-mcp', description: 'Ancien.' };
    expect(
      toJsonPatch(identity, toTokenEditPayload(identity, { name: 'agent-mcp', description: '' })),
    ).toEqual([{ op: 'remove', path: '/description' }]);
  });
});

describe('secrets', () => {
  it('nom : la clé d’un fichier de propriétés — ni espace, ni « = », ni « : »', () => {
    expect(secretCreateSchema.safeParse({ name: 'PG_CONSO_PASSWORD', value: 'x' }).success).toBe(true);
    expect(secretCreateSchema.safeParse({ name: 'db.conso-lecture', value: 'x' }).success).toBe(true);
    for (const name of ['PG PASSWORD', 'A=B', 'a:b', '1ABC'])
      expect(issues(secretCreateSchema.safeParse({ name, value: 'x' }))).toEqual({ name: 'invalid' });
  });

  it('valeur : obligatoire, une seule ligne, JAMAIS rognée', () => {
    expect(issues(secretCreateSchema.safeParse({ name: 'K', value: '' }))).toEqual({ value: 'required' });
    expect(issues(secretRotateSchema.safeParse({ value: 'ligne1\nligne2' }))).toEqual({ value: 'invalid' });
    expect(secretRotateSchema.safeParse({ value: '  ' }).success).toBe(true);
    expect(toSecretCreatePayload({ name: ' K ', value: ' v ', description: '' })).toEqual({
      name: 'K',
      data: ' v ',
    });
    expect(toSecretRotatePatch({ value: ' v ' })).toEqual([{ op: 'replace', path: '/data', value: ' v ' }]);
  });

  it('le champ valeur est masqué ; la définition ne l’a pas', () => {
    expect(secretFields(t, 'create').map((field) => [field.name, field.kind])).toEqual([
      ['name', 'text'],
      ['description', 'textarea'],
      ['value', 'secret'],
    ]);
    expect(secretFields(t, 'edit').map((field) => field.name)).toEqual(['name', 'description']);
    expect(secretEditSchema.safeParse({ name: 'K' }).success).toBe(true);
  });

  it('définition : le JSON Patch ne touche jamais `/data`', () => {
    const secret = { id: 'sec_1', name: 'K', description: 'Avant.', labels: { a: 'b' } };
    expect(toJsonPatch(secret, toSecretEditPayload(secret, { name: 'K2', description: 'Avant.' }))).toEqual([
      { op: 'replace', path: '/name', value: 'K2' },
    ]);
  });
});

describe('utilisateurs', () => {
  const valid = {
    username: 'claire.dupont',
    firstname: 'Claire',
    lastname: 'Dupont',
    email: 'claire.dupont@energie-demo.fr',
    password: 'x'.repeat(PASSWORD_MIN),
    confirm: 'x'.repeat(PASSWORD_MIN),
  };

  it('création : identifiant Keycloak, adresse, mot de passe long et confirmé', () => {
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
    expect(issues(memberCreateSchema(t).safeParse({ ...valid, confirm: 'autre-chose-longue' }))).toEqual({
      confirm: 'access.members.errors.mismatch',
    });
  });

  it('création : le corps porte le mot de passe tel quel, sans la confirmation', () => {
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

  it('édition : ni identifiant, ni mot de passe ; JSON Patch minimal', () => {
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

describe('groupes', () => {
  it('nom obligatoire ; description non envoyée si vide', () => {
    expect(issues(groupSchema.safeParse({ name: '' }))).toEqual({ name: 'required' });
    expect(toGroupPayload({ name: ' data-team ', description: '' })).toEqual({ name: 'data-team' });
  });
});

describe('fournisseurs d’identité', () => {
  const valid = { name: 'Entra', type: 'microsoft', clientId: 'app-1', clientSecret: ' s ' };
  const base = { ...identityProviderDefaults(), name: 'Fournisseur' };

  it('social : identifiant et secret client exigés ; secret jamais rogné, aucune metadata', () => {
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

  it('les dix types du backend sont proposés', () => {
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

  it('OIDC : la découverte, ou l’autorisation ET le jeton ; URL http(s) seulement', () => {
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
        metadataUrl: 'https://saml-saisi-avant/',
      }),
    ).toEqual({
      name: 'Fournisseur',
      type: 'oidc',
      client_id: 'c',
      client_secret: 's',
      metadata: { discovery_url: 'https://i/.well-known/openid-configuration' },
    });
  });

  it('SAML : métadonnées, ou SSO + entité ; ni identifiant ni secret client ; attribut si demandé', () => {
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

  it('LDAP / AD : URL ldap(s), DN des utilisateurs ; DN de liaison = client_id, mot de passe = client_secret', () => {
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

  it('édition : le type est figé, les champs de SA famille, secret facultatif (vide = inchangé)', () => {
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
    const edit = { ...identityProviderEditValues(directory), searchScope: 'one', bindCredential: 'nouveau' };
    expect(toJsonPatch(directory, toIdentityProviderEditPayload(directory, edit))).toEqual([
      { op: 'add', path: '/metadata/search_scope', value: 'one' },
      { op: 'add', path: '/client_secret', value: 'nouveau' },
    ]);
  });
});
