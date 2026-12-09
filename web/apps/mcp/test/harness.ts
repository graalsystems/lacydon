// SPDX-License-Identifier: Apache-2.0
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { setupServer } from 'msw/node';
import { TokenProvider } from '../src/auth/token.ts';
import { loadConfig, type ServerConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';
import { FAKE_API_URL, FAKE_KEYCLOAK_URL, fakeHandlers } from '../src/testing/msw.ts';
import {
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_PROJECT,
  FAKE_REALM,
  FAKE_TENANT,
} from '../src/testing/fake-api.ts';

/** Banc d'essai : MSW intercepte le faux graal-api, un client MCP réel parle au serveur en mémoire. */

export const msw = setupServer(...fakeHandlers());

export function testConfig(overrides: Partial<NodeJS.ProcessEnv> = {}): ServerConfig {
  return loadConfig({
    GRAAL_API_URL: FAKE_API_URL,
    GRAAL_KEYCLOAK_URL: FAKE_KEYCLOAK_URL,
    GRAAL_MCP_TENANTS: JSON.stringify([
      {
        tenant: FAKE_TENANT,
        realm: FAKE_REALM,
        clientId: FAKE_CLIENT_ID,
        clientSecret: FAKE_CLIENT_SECRET,
      },
    ]),
    ...overrides,
  } as NodeJS.ProcessEnv);
}

export type Harness = {
  client: Client;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- les résultats d'outils sont du JSON libre, assertés sur place
  call: (name: string, args?: Record<string, unknown>) => Promise<{ payload: any; isError: boolean }>;
  close: () => Promise<void>;
};

export async function connect(config: ServerConfig = testConfig(), tenant?: string): Promise<Harness> {
  const tokens = new TokenProvider(config);
  const server = openSession(config, tokens, tenant);
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  const client = new Client({ name: 'test-agent', version: '0.0.0' });
  await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);

  return {
    client,
    async call(name, args = {}) {
      const result = await client.callTool({ name, arguments: args });
      const first = (result.content as Array<{ type: string; text?: string }>)[0];
      const text = first?.text ?? '';
      return { payload: text ? JSON.parse(text) : undefined, isError: result.isError === true };
    },
    async close() {
      await client.close();
      await server.close();
    },
  };
}

export {
  FAKE_PROJECT,
  FAKE_TENANT,
  FAKE_REALM,
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_API_URL,
  FAKE_KEYCLOAK_URL,
};
