// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { bindingVariables, connectionBindingProblems } from '@/features/jobs/connection-bindings';
import {
  connectionDefaults,
  connectionFields,
  connectionSchema,
  connectionValues,
  toConnectionEditPayload,
  toConnectionPayload,
  type ConnectionCatalogs,
} from './connection-forms';
import type { ContractConnection } from './connection-api';

const t = ((key: string) => key) as unknown as TFunction;
const CATALOGS: ConnectionCatalogs = {
  buckets: [],
  secrets: [
    {
      id: 'sec_oauth',
      name: 'API_SECRET',
      host: 'login.example.fr:443',
      apiHost: 'api.example.fr:443',
    },
    { id: 'sec_other_api', name: 'AUTRE', host: 'login.example.fr:443', apiHost: 'autre.example.fr:443' },
    { id: 'sec_no_api', name: 'ANCIEN', host: 'login.example.fr:443' },
  ],
};
const issues = (values: Record<string, unknown>, mode: 'create' | 'edit' = 'create') => {
  const result = connectionSchema(t, CATALOGS, mode).safeParse(values);
  return result.success
    ? {}
    : Object.fromEntries(result.error.issues.map((issue) => [issue.path.join('.'), issue.message]));
};

const CLIENT = {
  ...connectionDefaults('http'),
  name: 'api-interne',
  baseUrl: 'https://api.example.fr',
  authType: 'oauth2-client-credentials',
  tokenUrl: 'https://login.example.fr/oauth2/token',
  clientId: 'app-graal',
  scope: 'api://x/.default  offline',
  secretMode: 'existing',
  secretId: 'sec_oauth',
};
const JWT = {
  ...CLIENT,
  name: 'api-google',
  authType: 'oauth2-jwt-bearer',
  clientId: '',
  tokenSubject: 'agent@example.fr',
};

describe('connexions http OAuth (ADR 0112) — validation', () => {
  it('un formulaire client_credentials complet est valide', () => {
    expect(issues(CLIENT)).toEqual({});
    expect(issues(JWT)).toEqual({});
  });

  it('l’URL de base et le point de jeton sont en https', () => {
    expect(issues({ ...CLIENT, baseUrl: 'http://api.example.fr' })).toMatchObject({
      baseUrl: 'connections.errors.baseUrlHttps',
    });
    expect(issues({ ...CLIENT, tokenUrl: 'http://login.example.fr/t' })).toMatchObject({
      tokenUrl: 'connections.errors.tokenUrl',
    });
    expect(issues({ ...CLIENT, tokenUrl: 'https://login.example.fr/a/../t' })).toMatchObject({
      tokenUrl: 'connections.errors.tokenUrl',
    });
    expect(issues({ ...CLIENT, tokenUrl: 'https://login.example.fr:70000/t' })).toMatchObject({
      tokenUrl: 'connections.errors.tokenUrl',
    });
    expect(issues({ ...CLIENT, tokenUrl: '' })).toMatchObject({ tokenUrl: 'required' });
  });

  it('client_id requis en client_credentials, facultatif en jwt-bearer ; scope requis en jwt-bearer', () => {
    expect(issues({ ...CLIENT, clientId: '' })).toMatchObject({ clientId: 'required' });
    expect(issues({ ...CLIENT, clientId: 'a b' })).toMatchObject({ clientId: 'connections.errors.oauthId' });
    expect(issues({ ...JWT, clientId: '' })).toEqual({});
    expect(issues({ ...JWT, scope: '' })).toMatchObject({ scope: 'required' });
    expect(issues({ ...CLIENT, scope: 'a"b' })).toMatchObject({ scope: 'connections.errors.scopeToken' });
    expect(issues({ ...CLIENT, scope: 'x'.repeat(1025) })).toMatchObject({
      scope: 'connections.errors.scopeLength',
    });
  });

  it('un secret choisi doit porter les DEUX labels', () => {
    expect(issues({ ...CLIENT, secretId: 'sec_other_api' })).toMatchObject({
      secretId: 'connections.errors.secretApiHost',
    });
    expect(issues({ ...CLIENT, secretId: 'sec_no_api' })).toMatchObject({
      secretId: 'connections.errors.secretApiHost',
    });
    expect(issues({ ...CLIENT, tokenUrl: 'https://autre-login.example.fr/t' })).toMatchObject({
      secretId: 'connections.errors.secretHost',
    });
  });

  it('un nouveau secret : ligne unique en client_credentials, JSON avec private_key en jwt-bearer', () => {
    const fresh = { ...CLIENT, secretMode: 'new', secretName: 'API_SECRET', secretId: '' };
    expect(issues({ ...fresh, secretValue: 'ligne1\nligne2' })).toMatchObject({
      secretValue: 'connections.errors.clientSecretLines',
    });
    expect(issues({ ...fresh, secretValue: 'abc' })).toEqual({});
    const jwt = { ...JWT, secretMode: 'new', secretName: 'API_KEY', secretId: '' };
    expect(issues({ ...jwt, secretKey: '{pas du json' })).toMatchObject({
      secretKey: 'connections.errors.keyFileJson',
    });
    expect(issues({ ...jwt, secretKey: '{"client_email":"a@b"}' })).toMatchObject({
      secretKey: 'connections.errors.keyFileNoKey',
    });
    expect(issues({ ...jwt, secretKey: '{"private_key":"x"}' })).toEqual({});
  });
});

describe('connexions http OAuth — charge utile', () => {
  it('les champs OAuth partent, le scope est normalisé, rien d’un autre mode', () => {
    const { connection } = toConnectionPayload(CLIENT, 'prj');
    expect(connection).toMatchObject({
      type: 'http',
      auth_type: 'oauth2-client-credentials',
      token_url: 'https://login.example.fr/oauth2/token',
      client_id: 'app-graal',
      scope: 'api://x/.default offline',
      secret_id: 'sec_oauth',
    });
    expect(connection).not.toHaveProperty('token_subject');
    expect(toConnectionPayload(JWT, 'prj').connection).toMatchObject({ token_subject: 'agent@example.fr' });
    expect(toConnectionPayload(JWT, 'prj').connection).not.toHaveProperty('client_id');
    expect(toConnectionPayload({ ...CLIENT, authType: 'none' }, 'prj').connection).not.toHaveProperty(
      'token_url',
    );
  });

  it('le secret créé ici porte les labels du point de jeton ET de l’API', () => {
    const payload = toConnectionPayload(
      { ...CLIENT, secretMode: 'new', secretName: 'API_SECRET', secretValue: 'abc', secretId: '' },
      'prj_conso',
    );
    expect(payload.secret).toMatchObject({
      name: 'API_SECRET',
      data: 'abc',
      labels: {
        'graal.systems/project': 'prj_conso',
        'lowcode-host': 'login.example.fr:443',
        'lowcode-api-host': 'api.example.fr:443',
      },
    });
    const jwt = toConnectionPayload(
      { ...JWT, secretMode: 'new', secretName: 'API_KEY', secretKey: '{"private_key":"x"}', secretId: '' },
      'prj_conso',
    );
    expect(jwt.secret).toMatchObject({ data: '{"private_key":"x"}' });
  });

  it('les champs suivent le mode', () => {
    const names = (values: Record<string, unknown>) =>
      connectionFields(t, CATALOGS, 'create')
        .filter((field) => field.visibleWhen?.(values) ?? true)
        .map((field) => field.name);
    expect(names(CLIENT)).toEqual(expect.arrayContaining(['tokenUrl', 'clientId', 'scope']));
    expect(names(CLIENT)).not.toContain('tokenSubject');
    expect(names(JWT)).toContain('tokenSubject');
    expect(names({ ...CLIENT, authType: 'none' })).not.toContain('tokenUrl');
  });

  it('relue puis modifiée : le scope se remplace en JSON Patch', () => {
    const stored: ContractConnection = {
      id: 'cnx',
      name: 'api-interne',
      type: 'http',
      project_id: 'prj',
      base_url: 'https://api.example.fr',
      auth_type: 'oauth2-client-credentials',
      token_url: 'https://login.example.fr/oauth2/token',
      client_id: 'app-graal',
      scope: 'a',
      secret_id: 'sec_oauth',
    };
    const values = connectionValues(stored);
    expect(toJsonPatch(stored, toConnectionEditPayload(stored, values))).toEqual([]);
    expect(toJsonPatch(stored, toConnectionEditPayload(stored, { ...values, scope: 'a b' }))).toEqual([
      { op: 'replace', path: '/scope', value: 'a b' },
    ]);
  });
});

describe('liaisons d’un job — connexion OAuth', () => {
  it('les variables de run sont le jeton, l’en-tête et l’échéance', () => {
    const names = bindingVariables('http', 'API', 'oauth2-client-credentials').map((v) => v.name);
    expect(names).toEqual(expect.arrayContaining(['API_TOKEN', 'API_AUTH_HEADER', 'API_TOKEN_EXPIRES_AT']));
    expect(bindingVariables('http', 'API', 'none').map((v) => v.name)).not.toContain('API_TOKEN_EXPIRES_AT');
  });

  it('TOKEN_FILE est réservé : une variable d’environnement du job de ce nom collisionne', () => {
    const issuesOf = connectionBindingProblems([{ connection_id: 'c', role: 'source', prefix: 'API' }], {
      connections: [{ id: 'c', type: 'http', auth_type: 'oauth2-jwt-bearer' }],
      env: { API_TOKEN_FILE: '1' },
    });
    expect(issuesOf).toHaveLength(1);
  });
});
