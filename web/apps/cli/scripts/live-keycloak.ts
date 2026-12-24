// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';

/**
 * Test bench of `scripts/live-proof.sh` against a REAL Keycloak (the image of `CliClientDeviceFlowLiveTest`):
 *
 *   node scripts/live-keycloak.ts setup               realm, user carole, graal-cli client
 *                                                    (the `CliClient` representation, word for word)
 *   node scripts/live-keycloak.ts approve <file>      reads the address and code that `graal login` writes to
 *                                                    stderr, signs in and CONSENTS as a
 *                                                    browser would (Keycloak HTML forms)
 *   node scripts/live-keycloak.ts refused <session>   is the refresh token of a session
 *                                                    refused (after `graal logout`)?
 *
 * Variables: KC_URL, KC_REALM, KC_ADMIN_SECRET_FILE, KC_USER_SECRET_FILE — throwaway, created by live-proof.sh.
 */
const env = process.env;
const KC = env['KC_URL'] ?? 'http://kc:8080';
const REALM = env['KC_REALM'] ?? 'acme-realm';
const log = (line: string) => process.stderr.write(`[keycloak] ${line}\n`);
/** A throwaway secret of the bench, read from the file named by the variable (never passed in clear text). */
const need = (name: string) => {
  const file = env[name];
  if (!file) throw new Error(`${name} is required`);
  return readFileSync(file, 'utf8').trim();
};

async function adminToken(): Promise<string> {
  const response = await fetch(`${KC}/realms/master/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'admin-cli',
      username: 'admin',
      password: need('KC_ADMIN_SECRET_FILE'),
    }),
  });
  if (response.status !== 200) throw new Error(`admin token: HTTP ${response.status}`);
  return ((await response.json()) as { access_token: string }).access_token;
}

async function admin(token: string, method: string, path: string, body: unknown): Promise<void> {
  const response = await fetch(`${KC}/admin/realms${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  if (response.status !== 201 && response.status !== 204) {
    throw new Error(`${method} ${path}: HTTP ${response.status} ${await response.text()}`);
  }
}

async function setup(): Promise<void> {
  const token = await adminToken();
  await admin(token, 'POST', '', { realm: REALM, enabled: true });
  await admin(token, 'POST', `/${REALM}/users`, {
    username: 'carole',
    email: 'carole@acme.graal.test',
    firstName: 'Carole',
    lastName: 'Kerberos',
    enabled: true,
    emailVerified: true,
    credentials: [{ type: 'password', value: need('KC_USER_SECRET_FILE'), temporary: false }],
  });
  // CliClient.representation("graal-cli") + applyFlows (backend, lot KG2b).
  await admin(token, 'POST', `/${REALM}/clients`, {
    clientId: 'graal-cli',
    name: 'graal CLI',
    description: 'graal login (device flow): users’ Kerberos tickets through SSO',
    enabled: true,
    protocol: 'openid-connect',
    notBefore: 0,
    defaultClientScopes: ['acr', 'basic', 'email', 'profile', 'roles', 'web-origins'],
    optionalClientScopes: [],
    redirectUris: [],
    webOrigins: [],
    publicClient: true,
    bearerOnly: false,
    standardFlowEnabled: false,
    implicitFlowEnabled: false,
    directAccessGrantsEnabled: false,
    serviceAccountsEnabled: false,
    authorizationServicesEnabled: false,
    consentRequired: true,
    attributes: {
      'oauth2.device.authorization.grant.enabled': 'true',
      'oidc.ciba.grant.enabled': 'false',
      'use.refresh.tokens': 'true',
      'client_credentials.use_refresh_token': 'false',
      'oauth2.device.code.lifespan': '300',
      'client.session.idle.timeout': '1800',
      'client.session.max.lifespan': '28800',
      'display.on.consent.screen': 'true',
      'consent.screen.text': 'graal CLI: obtain Kerberos tickets in your name (8 h at most)',
    },
  });
  log(`realm ${REALM}, user carole, client graal-cli (device flow only, consent required)`);
}

const unescape = (s: string) =>
  s
    .replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>');

async function approve(file: string): Promise<void> {
  let text = '';
  for (let i = 0; i < 120 && !/enter the code: \S+/.test(text); i++) {
    await new Promise((resolve) => setTimeout(resolve, 250));
    try {
      text = readFileSync(file, 'utf8');
    } catch {
      text = '';
    }
  }
  // Like a user clicking the complete link (it carries the code), the way CliClientDeviceFlowLiveTest does.
  const address = /open directly: (\S+)\)/.exec(text)?.[1] ?? /open (\S+)/.exec(text)?.[1];
  const userCode = /enter the code: (\S+)/.exec(text)?.[1];
  if (!address || !userCode) throw new Error('graal login printed no address or code');
  log(`graal login asks to open ${address} with code ${userCode}`);

  const jar = new Map<string, string>();
  const send = async (url: string, init: RequestInit = {}) => {
    const headers = new Headers(init.headers);
    if (jar.size) headers.set('Cookie', [...jar].map(([k, v]) => `${k}=${v}`).join('; '));
    const response = await fetch(url, { ...init, headers, redirect: 'manual' });
    for (const cookie of response.headers.getSetCookie()) {
      const [pair] = cookie.split(';');
      const index = pair!.indexOf('=');
      jar.set(pair!.slice(0, index), pair!.slice(index + 1));
    }
    return response;
  };
  let url = address;
  let response = await send(url);
  let consent = false;
  for (let step = 0; step < 10; step++) {
    while (response.status === 302 || response.status === 303) {
      url = new URL(response.headers.get('location')!, url).toString();
      response = await send(url);
    }
    const page = await response.text();
    const form = /<form[^>]*action="([^"]+)"[^>]*>([\s\S]*?)<\/form>/i.exec(page);
    if (env['KC_DEBUG'])
      log(`step ${step}: ${response.status} ${url} form=${Boolean(form)} ${page.slice(0, 4000)}`);
    if (!form) {
      if (/success|device-login-success|You may now close|can close/i.test(page) || step > 0) break;
      throw new Error(`no form on ${url} (HTTP ${response.status})`);
    }
    const fields = new URLSearchParams();
    for (const input of form[2]!.match(/<input[^>]*>/gi) ?? []) {
      const name = /name="([^"]*)"/.exec(input)?.[1];
      const value = /value="([^"]*)"/.exec(input)?.[1] ?? '';
      if (name) fields.set(name, unescape(value));
    }
    if (fields.has('username')) {
      fields.set('username', 'carole');
      fields.set('password', need('KC_USER_SECRET_FILE'));
      log('sign-in form: carole');
    }
    if (fields.has('device_user_code') && !fields.get('device_user_code'))
      fields.set('device_user_code', userCode);
    if (/name="accept"/.test(page)) {
      consent = consent || page.includes('Kerberos tickets');
      fields.set('accept', 'Yes');
      log(
        `consent screen${page.includes('Kerberos tickets') ? ' (“… Kerberos tickets in your name”)' : ''}: accepted`,
      );
    }
    url = new URL(unescape(form[1]!), url).toString();
    response = await send(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: fields.toString(),
    });
  }
  if (!consent) throw new Error('no consent screen was shown');
  log('device approved');
}

async function refused(sessionFile: string): Promise<void> {
  const session = JSON.parse(readFileSync(sessionFile, 'utf8')) as {
    tokenEndpoint: string;
    refreshToken: string;
  };
  const response = await fetch(session.tokenEndpoint, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'refresh_token',
      client_id: 'graal-cli',
      refresh_token: session.refreshToken,
    }),
  });
  const body = (await response.json()) as { error?: string };
  if (response.status === 200) throw new Error('the revoked refresh token still works');
  log(`old refresh token refused after graal logout: HTTP ${response.status} ${body.error ?? ''}`);
}

const [command, argument] = process.argv.slice(2);
if (command === 'setup') await setup();
else if (command === 'approve' && argument) await approve(argument);
else if (command === 'refused' && argument) await refused(argument);
else throw new Error('usage: live-keycloak.ts setup | approve <file> | refused <session.json>');
