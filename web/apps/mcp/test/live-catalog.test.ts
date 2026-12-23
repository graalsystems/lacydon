// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { PresentedToken } from '../src/auth/token.ts';
import { loadConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';

/**
 * The catalog chain of an agent **live**: `search_catalog` → `get_table` → `preview_table` →
 * `query_sql`, against the REAL `graal-api` and the REAL Keycloak, under the PRESENTED token of a
 * user (realm password, `graal-ui` client). Read-only: nothing is created.
 *
 * Green on dev on 2026-10-23 (graal-api f5143c7f, `claire` in `energie-demo`, table
 * `summary_day_region_2024`, `GRAAL_API_URL=https://app.dev.graal.systems/api/v1`):
 *
 *   GRAAL_MCP_LIVE_TABLE=<technical_name of an Iceberg table> pnpm -C web/apps/mcp test:live:catalogue
 *
 * Skipped without `GRAAL_MCP_LIVE=1` (set by the script) AND `GRAAL_MCP_LIVE_TABLE`. Variables (no
 * value in git): `GRAAL_API_URL`, `GRAAL_KEYCLOAK_URL`, `GRAAL_MCP_TENANT`, `GRAAL_MCP_REALM`,
 * `GRAAL_MCP_LIVE_USER`, `GRAAL_MCP_LIVE_PASSWORD` (same defaults as `live-l07.test.ts`). The user
 * must be able to read the table's layer (`/catalog/read`) AND the Trino warehouse (`/datawarehouse/read`).
 * Each step must return a BUSINESS result (not just 200): otherwise the test fails.
 */
const env = process.env;
const TABLE = env['GRAAL_MCP_LIVE_TABLE'] ?? '';
const LIVE = env['GRAAL_MCP_LIVE'] === '1' && TABLE !== '';
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8080/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'graal-admin';
const REALM = env['GRAAL_MCP_REALM'] ?? 'admin';

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- tool payloads: free-form JSON
type Payload = any;

async function userToken(): Promise<string> {
  const response = await fetch(`${KEYCLOAK}/realms/${REALM}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'graal-ui',
      username: env['GRAAL_MCP_LIVE_USER'] ?? '',
      password: env['GRAAL_MCP_LIVE_PASSWORD'] ?? '',
    }),
  });
  if (!response.ok) throw new Error(`user token refused (HTTP ${response.status})`);
  return ((await response.json()) as { access_token: string }).access_token;
}

describe.skipIf(!LIVE)('catalog chain against the real graal-api (presented token)', () => {
  let client: Client;
  let close: () => Promise<void>;

  async function call(name: string, args: Record<string, unknown> = {}): Promise<Payload> {
    const result = await client.callTool({ name, arguments: args });
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    const payload = text ? JSON.parse(text) : undefined;
    if (result.isError) {
      throw new Error(
        `${name}: HTTP ${payload?.status ?? '?'} ${payload?.code ?? ''} ${payload?.message ?? text}`,
      );
    }
    return payload;
  }

  beforeAll(async () => {
    const missing = ['GRAAL_MCP_LIVE_USER', 'GRAAL_MCP_LIVE_PASSWORD'].filter((name) => !env[name]);
    if (missing.length > 0) throw new Error(`${missing.join(', ')} missing`);
    const config = loadConfig({
      GRAAL_API_URL: API,
      GRAAL_KEYCLOAK_URL: KEYCLOAK,
      GRAAL_MCP_TENANT: TENANT,
      GRAAL_MCP_REALM: REALM,
      GRAAL_MCP_CLIENT_ID: 'graal-ui',
      GRAAL_MCP_CLIENT_SECRET: 'token-presented',
    } as NodeJS.ProcessEnv);
    const server = openSession(config, new PresentedToken(await userToken(), KEYCLOAK), TENANT);
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    client = new Client({ name: 'suite-live-catalogue', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    close = async () => {
      await client.close();
      await server.close();
    };
  });

  afterAll(async () => {
    await close?.();
  });

  it('search_catalog → get_table → preview_table → query_sql, without guessing anything', async () => {
    const found = await call('search_catalog', { search: TABLE, facets: true });
    const hit = (found.tables as Array<Record<string, string>>).find((table) => table['table'] === TABLE);
    expect(hit, `no table "${TABLE}" in search_catalog: ${JSON.stringify(found)}`).toBeDefined();
    expect(found.facets).toBeDefined();

    const table = await call('get_table', { layer: hit!['layer'], database: hit!['database'], table: TABLE });
    expect(table.query.queryable, JSON.stringify(table.query)).toBe(true);
    expect(table.table.qualified_name).toBe(table.query.qualified_name);
    expect(table.columns.length).toBeGreaterThan(0);

    const preview = await call('preview_table', {
      layer: hit!['layer'],
      database: hit!['database'],
      table: TABLE,
      limit: 3,
    });
    expect(preview.columns.length).toBe(table.columns.length);
    expect(preview.row_count).toBeGreaterThan(0);

    const column = table.columns[0].name as string;
    const rows = await call('query_sql', {
      sql: `SELECT ${column} FROM ${table.query.qualified_name} LIMIT 3`,
    });
    expect(rows.columns[0].name).toBe(column);
    expect(rows.row_count).toBeGreaterThan(0);
    // Preview and query go through Trino: cold (dev, 2026-10-23), it exceeds the default 20 s.
  }, 120_000);

  it('get_table_statistics and get_table_history read the Iceberg metadata of the same table', async () => {
    const found = await call('search_catalog', { search: TABLE });
    const hit = (found.tables as Array<Record<string, string>>).find((table) => table['table'] === TABLE)!;
    const keys = { layer: hit['layer'], database: hit['database'], table: TABLE };
    const statistics = await call('get_table_statistics', keys);
    expect(statistics.statistics.record_count).toBeGreaterThan(0);
    const history = await call('get_table_history', { ...keys, limit: 5 });
    expect(history.snapshots.length).toBeGreaterThan(0);
  });
});
