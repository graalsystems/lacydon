// SPDX-License-Identifier: Apache-2.0
import { createPublicKey, randomBytes } from 'node:crypto';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import { type Authority, authority, clientCertificate } from './pkinit.ts';

/**
 * Un faux graal-api pour la CLI : le lookup `tenant → realm`, l'`env.js` de la console, les deux routes
 * `me/*` du lot KG2b (signées comme graal-api, `pkinit.ts`) et, faute d'un vrai Keycloak, un fournisseur
 * OIDC minimal (découverte, device flow, rafraîchissement, révocation).
 *
 * Avec `keycloakUrl`, le jeton présenté est vérifié par le `userinfo` du VRAI Keycloak, et doit venir
 * du client `graal-cli` (`azp`), comme le fait `TenantBasedReactiveAuthenticationManagerResolver#isCliPath`.
 */
export type Failure = { status: number; code?: string; reason?: string; retryAfter?: number; times?: number };

export type FakeApiOptions = {
  tenant?: string;
  /** Realm Keycloak du locataire. */
  realm?: string;
  /** Realm Kerberos du KDC géré. */
  kerberosRealm?: string;
  /** `host:port` rendu dans `kdc` et le `krb5.conf`. */
  kdc?: string;
  /** Clé racine du KDC (hex) ; aléatoire par défaut. */
  root?: string;
  /** Le certificat de l'autorité tel que le KDC l'a construit ; sinon construit ici (même clé). */
  caPem?: string;
  proxyUrl?: string;
  username?: string;
  keycloakUrl?: string;
  host?: string;
  port?: number;
  failures?: Partial<
    Record<'realm' | 'client-config' | 'certificate' | 'device' | 'refresh' | 'revoke', Failure>
  >;
  /** `apiUrl` servi par env.js (défaut `/api/v1`). */
  envApiUrl?: string;
  /** Durée de vie (s) des jetons d'accès du faux fournisseur. */
  accessTtl?: number;
};

export type Recorded = { method: string; path: string; headers: IncomingMessage['headers']; body: string };

export type FakeApi = {
  url: string;
  oidcBaseUrl: string;
  authority: Authority;
  requests: Recorded[];
  revoked: string[];
  options: Required<Pick<FakeApiOptions, 'tenant' | 'realm' | 'kerberosRealm' | 'kdc' | 'username'>>;
  close: () => Promise<void>;
};

/** Le krb5.conf de `KerberosUserSso.krb5Conf`, mot pour mot. */
export function krb5Conf(realm: string, kdc: string): string {
  const aes = 'aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96';
  return [
    '# Rendered by graal (managed KDC of the tenant, ADR 0114). Replace @GRAAL_PKINIT_ANCHORS@ by the absolute path of ca_pem.',
    '[libdefaults]',
    `    default_realm = ${realm}`,
    '    dns_lookup_kdc = false',
    '    dns_lookup_realm = false',
    '    dns_canonicalize_hostname = false',
    '    rdns = false',
    '    udp_preference_limit = 1',
    '    allow_weak_crypto = false',
    `    default_tkt_enctypes = ${aes}`,
    `    default_tgs_enctypes = ${aes}`,
    `    permitted_enctypes = ${aes}`,
    '',
    '[realms]',
    `    ${realm} = {`,
    `        kdc = ${kdc}`,
    '        pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@',
    '        pkinit_eku_checking = kpKDC',
    '    }',
    '',
  ].join('\n');
}

const USER_NAME = /^[a-z][a-z0-9._-]{0,63}$/;
const RESERVED = new Set(['krbtgt', 'kadmin', 'kiprop', 'changepw', 'history']);

/** `String#trim` de Java : seuls les caractères ≤ U+0020 tombent (le `trim` de JavaScript retire aussi U+00A0…). */
const javaTrim = (value: string) => {
  let start = 0;
  let end = value.length;
  while (start < end && value.charCodeAt(start) <= 0x20) start++;
  while (end > start && value.charCodeAt(end - 1) <= 0x20) end--;
  return value.slice(start, end);
};

/**
 * `KerberosUserSso#normalise` (backend, lot KG2b), mot pour mot : minuscules (ROOT), accents retirés (NFD), le seul `@`
 * d'une adresse en `-` ; tout autre caractère hors `[a-z0-9._-]`, un second `@`, un nom réservé ou hors
 * `^[a-z][a-z0-9._-]{0,63}$` : refusé (`undefined`). `dev/smoke/sso-spnego.sh --kinit` confronte le principal obtenu à la
 * classe Java compilée depuis `backend/`.
 */
export function normalise(username: string | undefined): string | undefined {
  if (username === undefined) return undefined;
  const folded = javaTrim(username)
    .normalize('NFD')
    .replace(/\p{M}+/gu, '')
    .toLowerCase();
  if ([...folded].filter((c) => c === '@').length > 1) return undefined;
  const name = folded.replace('@', '-');
  if (/[^a-z0-9._-]/.test(name)) return undefined;
  if (!USER_NAME.test(name) || RESERVED.has(name)) return undefined;
  return name;
}

const jwt = (payload: Record<string, unknown>) =>
  `${Buffer.from('{"alg":"none"}').toString('base64url')}.${Buffer.from(JSON.stringify(payload)).toString('base64url')}.sig`;

const payloadOf = (token: string): Record<string, unknown> => {
  try {
    return JSON.parse(Buffer.from(token.split('.')[1] ?? '', 'base64url').toString('utf8')) as Record<
      string,
      unknown
    >;
  } catch {
    return {};
  }
};

function send(res: ServerResponse, status: number, body: unknown, headers: Record<string, string> = {}) {
  const text = typeof body === 'string' ? body : JSON.stringify(body);
  res.writeHead(status, {
    'Content-Type':
      typeof body === 'string'
        ? 'application/javascript'
        : status >= 400 && !headers['X-Oidc']
          ? 'application/vnd.graal.systems.v1.error+json'
          : 'application/json',
    ...headers,
  });
  res.end(text);
}

export async function startFakeApi(input: FakeApiOptions = {}): Promise<FakeApi> {
  const options = {
    tenant: input.tenant ?? 'acme',
    realm: input.realm ?? 'acme-realm',
    kerberosRealm: input.kerberosRealm ?? 'ACME.GRAAL.TEST',
    kdc: input.kdc ?? 'kdc-acme.graal-run.svc.cluster.local:88',
    username: input.username ?? 'carole',
  };
  const root = input.root ?? randomBytes(32).toString('hex');
  const ca = authority(root, options.kerberosRealm, input.caPem);
  const requests: Recorded[] = [];
  const revoked: string[] = [];
  const failures = { ...input.failures };
  const devices = new Map<string, number>();
  let base = '';

  const fail = (key: keyof NonNullable<FakeApiOptions['failures']>, res: ServerResponse): boolean => {
    const failure = failures[key];
    if (!failure) return false;
    if (failure.times !== undefined) {
      if (failure.times <= 0) return false;
      failure.times--;
    }
    const headers: Record<string, string> = {};
    if (failure.retryAfter !== undefined) headers['Retry-After'] = String(failure.retryAfter);
    send(
      res,
      failure.status,
      {
        code: failure.code ?? 'UNKNOWN',
        message: 'refused by the fake',
        reason: failure.reason,
        traceId: 'f00d',
      },
      headers,
    );
    return true;
  };

  const issuer = () =>
    input.keycloakUrl ? `${input.keycloakUrl}/realms/${options.realm}` : `${base}/kc/realms/${options.realm}`;
  /** Le principal de l'utilisateur AUTHENTIFIÉ, comme `ManagedKdcManager#candidateName` : `normalise(preferred_username)`. */
  const principal = (user: string) => {
    const name = normalise(user);
    return name === undefined ? undefined : `${name}@${options.kerberosRealm}`;
  };

  const tokens = () => {
    const access = jwt({
      iss: issuer(),
      azp: 'graal-cli',
      sub: `sub-${options.username}`,
      preferred_username: options.username,
      exp: Math.floor(Date.now() / 1000) + (input.accessTtl ?? 300),
      nonce: randomBytes(4).toString('hex'),
    });
    return {
      access_token: access,
      expires_in: input.accessTtl ?? 300,
      refresh_token: `refresh-${randomBytes(8).toString('hex')}`,
      refresh_expires_in: 1800,
      token_type: 'Bearer',
    };
  };

  /** Le jeton est-il un jeton d'utilisateur de `graal-cli` pour ce realm ? (401 sinon, comme graal-api). */
  const authorized = async (req: IncomingMessage): Promise<string | undefined> => {
    const header = req.headers['authorization'];
    if (!header?.startsWith('Bearer ')) return undefined;
    const token = header.slice('Bearer '.length);
    const claims = payloadOf(token);
    if (claims['azp'] !== 'graal-cli' || claims['iss'] !== issuer()) return undefined;
    if (!input.keycloakUrl)
      return typeof claims['preferred_username'] === 'string' ? claims['preferred_username'] : undefined;
    const info = await fetch(`${issuer()}/protocol/openid-connect/userinfo`, {
      headers: { Authorization: header },
    });
    if (info.status !== 200) return undefined;
    const user = (await info.json()) as { preferred_username?: string };
    return user.preferred_username;
  };

  const server = createServer((req, res) => {
    let body = '';
    req.setEncoding('utf8');
    req.on('data', (chunk: string) => (body += chunk));
    req.on('end', () => {
      void (async () => {
        const url = new URL(req.url ?? '/', 'http://fake');
        requests.push({
          method: req.method ?? '',
          path: `${url.pathname}${url.search}`,
          headers: req.headers,
          body,
        });
        const path = url.pathname;
        const form = new URLSearchParams(body);
        const oidc = `/kc/realms/${options.realm}`;

        if (req.method === 'GET' && path === '/env.js') {
          return send(
            res,
            200,
            `window.__GRAAL_ENV__ = {\n  apiUrl: '${input.envApiUrl ?? '/api/v1'}',\n  oidcBaseUrl: '${input.keycloakUrl ?? `${base}/kc`}',\n  oidcClientId: 'graal-ui',\n};\n`,
          );
        }
        if (
          req.method === 'GET' &&
          path === `/api/v1/tenants/${options.tenant}` &&
          url.search === '?attribute=realm'
        ) {
          if (fail('realm', res)) return;
          return send(res, 200, { id: options.tenant, realm: options.realm });
        }
        if (req.method === 'GET' && path.startsWith('/api/v1/tenants/')) {
          return send(res, 404, { code: 'TENANT_NOT_FOUND' });
        }
        if (!input.keycloakUrl && path === `${oidc}/.well-known/openid-configuration`) {
          return send(res, 200, {
            issuer: issuer(),
            device_authorization_endpoint: `${issuer()}/protocol/openid-connect/auth/device`,
            token_endpoint: `${issuer()}/protocol/openid-connect/token`,
            revocation_endpoint: `${issuer()}/protocol/openid-connect/revoke`,
          });
        }
        if (!input.keycloakUrl && path === `${oidc}/protocol/openid-connect/auth/device`) {
          if (failures.device) {
            return send(
              res,
              failures.device.status,
              { error: failures.device.code ?? 'unauthorized_client' },
              { 'X-Oidc': '1' },
            );
          }
          const code = randomBytes(8).toString('hex');
          devices.set(code, 0);
          return send(res, 200, {
            device_code: code,
            user_code: 'ABCD-EFGH',
            verification_uri: `${issuer()}/device`,
            verification_uri_complete: `${issuer()}/device?user_code=ABCD-EFGH`,
            expires_in: 300,
            interval: 1,
          });
        }
        if (!input.keycloakUrl && path === `${oidc}/protocol/openid-connect/token`) {
          const grant = form.get('grant_type');
          if (form.get('client_id') !== 'graal-cli')
            return send(res, 401, { error: 'invalid_client' }, { 'X-Oidc': '1' });
          if (grant === 'urn:ietf:params:oauth:grant-type:device_code') {
            const polls = devices.get(form.get('device_code') ?? '');
            if (polls === undefined) return send(res, 400, { error: 'expired_token' }, { 'X-Oidc': '1' });
            devices.set(form.get('device_code') ?? '', polls + 1);
            if (polls === 0) return send(res, 400, { error: 'authorization_pending' }, { 'X-Oidc': '1' });
            return send(res, 200, tokens());
          }
          if (grant === 'refresh_token') {
            if (failures.refresh || revoked.includes(form.get('refresh_token') ?? '')) {
              return send(res, 400, { error: 'invalid_grant' }, { 'X-Oidc': '1' });
            }
            return send(res, 200, tokens());
          }
          return send(res, 400, { error: 'unsupported_grant_type' }, { 'X-Oidc': '1' });
        }
        if (!input.keycloakUrl && path === `${oidc}/protocol/openid-connect/revoke`) {
          if (failures.revoke)
            return send(res, failures.revoke.status, { error: 'server_error' }, { 'X-Oidc': '1' });
          revoked.push(form.get('token') ?? '');
          return send(res, 200, {});
        }

        if (
          path === '/api/v1/kerberos/kdc/me/client-config' ||
          path === '/api/v1/kerberos/kdc/me/certificate'
        ) {
          const user = await authorized(req);
          if (!user) return send(res, 401, { code: 'UNAUTHORIZED' });
          if (req.headers['x-tenant'] !== options.tenant) return send(res, 401, { code: 'UNAUTHORIZED' });
          const userPrincipal = principal(user);
          if (!userPrincipal) return send(res, 400, { code: 'KERBEROS_USER_NAME_INVALID' });
          if (req.method === 'GET' && path.endsWith('/client-config')) {
            if (fail('client-config', res)) return;
            const conf: Record<string, string> = {
              realm: options.kerberosRealm,
              kdc: options.kdc,
              ca_pem: ca.certificatePem,
              krb5_conf: krb5Conf(options.kerberosRealm, options.kdc),
              principal: userPrincipal,
            };
            if (input.proxyUrl) conf['proxy_url'] = input.proxyUrl;
            return send(res, 200, conf);
          }
          if (req.method === 'POST' && path.endsWith('/certificate')) {
            if (fail('certificate', res)) return;
            let spki: Buffer;
            try {
              const pem = (JSON.parse(body) as { public_key?: string }).public_key ?? '';
              const key = createPublicKey(pem);
              if (key.asymmetricKeyType !== 'ec' || key.asymmetricKeyDetails?.namedCurve !== 'prime256v1')
                throw new Error();
              spki = Buffer.from(key.export({ type: 'spki', format: 'der' }) as Buffer);
            } catch {
              return send(res, 400, { code: 'KERBEROS_PUBLIC_KEY_INVALID' });
            }
            const name = userPrincipal.split('@')[0]!;
            const issued = clientCertificate(ca, name, spki);
            return send(res, 200, {
              principal: userPrincipal,
              certificate_pem: issued.pem,
              not_after: issued.notAfter.toISOString(),
            });
          }
        }
        return send(res, 404, { code: 'NOT_FOUND' });
      })().catch((error: unknown) => send(res, 500, { code: 'UNKNOWN', message: String(error) }));
    });
  });

  await new Promise<void>((resolve) => server.listen(input.port ?? 0, input.host ?? '127.0.0.1', resolve));
  const address = server.address() as AddressInfo;
  base = `http://${input.host ?? '127.0.0.1'}:${address.port}`;
  return {
    url: base,
    oidcBaseUrl: input.keycloakUrl ?? `${base}/kc`,
    authority: ca,
    requests,
    revoked,
    options,
    close: () => new Promise((resolve) => server.close(() => resolve())),
  };
}
