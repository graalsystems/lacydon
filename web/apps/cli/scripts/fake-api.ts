// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';
import { startFakeApi } from '../test/support/fake-api.ts';

/**
 * The fake graal-api, as a standalone process, for `scripts/live-proof.sh` (`node scripts/fake-api.ts`).
 * Settings through variables (no secret with a real value: the root key is that of a throwaway KDC):
 *   FAKE_PORT, FAKE_HOST, FAKE_TENANT, FAKE_REALM, FAKE_KRB_REALM, FAKE_KDC, FAKE_ROOT_FILE, FAKE_CA_FILE,
 *   FAKE_PROXY_URL, FAKE_USERNAME, FAKE_KEYCLOAK_URL
 */
const env = process.env;
const options: Parameters<typeof startFakeApi>[0] = {
  host: env['FAKE_HOST'] ?? '127.0.0.1',
  port: Number(env['FAKE_PORT'] ?? '8080'),
};
if (env['FAKE_TENANT']) options.tenant = env['FAKE_TENANT'];
if (env['FAKE_REALM']) options.realm = env['FAKE_REALM'];
if (env['FAKE_KRB_REALM']) options.kerberosRealm = env['FAKE_KRB_REALM'];
if (env['FAKE_KDC']) options.kdc = env['FAKE_KDC'];
if (env['FAKE_ROOT_FILE']) options.root = readFileSync(env['FAKE_ROOT_FILE'], 'utf8').trim();
if (env['FAKE_CA_FILE']) options.caPem = readFileSync(env['FAKE_CA_FILE'], 'utf8');
if (env['FAKE_PROXY_URL']) options.proxyUrl = env['FAKE_PROXY_URL'];
if (env['FAKE_USERNAME']) options.username = env['FAKE_USERNAME'];
if (env['FAKE_KEYCLOAK_URL']) options.keycloakUrl = env['FAKE_KEYCLOAK_URL'];

const api = await startFakeApi(options);
process.stderr.write(`fake graal-api on ${api.url} (OIDC ${api.oidcBaseUrl})\n`);
