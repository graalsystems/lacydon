// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { PresentedToken } from '../src/auth/token.ts';
import { loadConfig, type ServerConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';

/**
 * Lot L07 **live**: the read tools for connections, catalog, lineage,
 * quality and preview, against the REAL `graal-api` and the REAL Keycloak, under the PRESENTED token
 * of a user (realm password, `graal-ui` client). Read-only: nothing is created.
 *
 * Skipped without `GRAAL_MCP_LIVE=1`. Variables (no value in git):
 * - `GRAAL_API_URL` (`http://localhost:8080/api/v1`), `GRAAL_KEYCLOAK_URL` (`http://localhost:8089`);
 * - `GRAAL_MCP_TENANT`, `GRAAL_MCP_REALM`, `GRAAL_MCP_LIVE_USER`, `GRAAL_MCP_LIVE_PASSWORD`;
 * - `GRAAL_MCP_LIVE_PROJECT_ID`: a project that carries at least one connection;
 * - `GRAAL_MCP_LIVE_RUN` (`<jobId>/<runId>`): a run that emitted OpenLineage and a quality report;
 * - `GRAAL_MCP_LIVE_PREVIEW` (`<jobId>/<previewId>`, optional): a finished preview.
 * Each tool must return a BUSINESS result (not just 200): otherwise the test fails.
 */
const LIVE = process.env['GRAAL_MCP_LIVE'] === '1';
const env = process.env;
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8080/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'graal-admin';
const REALM = env['GRAAL_MCP_REALM'] ?? 'admin';
const PROJECT = env['GRAAL_MCP_LIVE_PROJECT_ID'] ?? '';
const [RUN_JOB, RUN_ID] = (env['GRAAL_MCP_LIVE_RUN'] ?? '/').split('/');
const [PREVIEW_JOB, PREVIEW_ID] = (env['GRAAL_MCP_LIVE_PREVIEW'] ?? '/').split('/');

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

describe.skipIf(!LIVE)('lot L07 tools against the real graal-api (presented token)', () => {
  let config: ServerConfig;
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
    const missing = ['GRAAL_MCP_LIVE_USER', 'GRAAL_MCP_LIVE_PASSWORD', 'GRAAL_MCP_LIVE_PROJECT_ID'].filter(
      (name) => !env[name],
    );
    if (missing.length > 0) throw new Error(`${missing.join(', ')} missing`);
    config = loadConfig({
      GRAAL_API_URL: API,
      GRAAL_KEYCLOAK_URL: KEYCLOAK,
      GRAAL_MCP_TENANT: TENANT,
      GRAAL_MCP_REALM: REALM,
      GRAAL_MCP_CLIENT_ID: 'graal-ui',
      GRAAL_MCP_CLIENT_SECRET: 'token-presented',
    } as NodeJS.ProcessEnv);
    const server = openSession(config, new PresentedToken(await userToken(), KEYCLOAK), TENANT);
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    client = new Client({ name: 'suite-live-l07', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    close = async () => {
      await client.close();
      await server.close();
    };
  });

  afterAll(async () => {
    await close?.();
  });

  let connectionId = '';

  it('list_connections returns the connections of the project, without secrets', async () => {
    const payload = await call('list_connections', { project_id: PROJECT });
    const connections = payload.connections as Array<Record<string, unknown>>;
    expect(connections.length).toBeGreaterThan(0);
    const postgres = connections.find((c) => c['type'] === 'postgresql') ?? connections[0]!;
    connectionId = String(postgres['id']);
    expect(JSON.stringify(payload)).not.toMatch(/password/iu);
  });

  it('test_connection reaches the source and names its server', async () => {
    const payload = await call('test_connection', { project_id: PROJECT, connection_id: connectionId });
    expect(JSON.stringify(payload)).toMatch(/"ok":\s*true/u);
  });

  it('inspect_connection lists the objects then reads rows', async () => {
    const objects = await call('inspect_connection', { project_id: PROJECT, connection_id: connectionId });
    expect(JSON.stringify(objects)).toMatch(/ventes/u);
    const rows = await call('inspect_connection', {
      project_id: PROJECT,
      connection_id: connectionId,
      object: 'ventes',
      limit: 2,
    });
    expect(JSON.stringify(rows)).toMatch(/region/u);
  });

  it('search_catalog finds a table written by a run, with its quality status', async () => {
    const payload = await call('search_catalog', { search: 'sales_by_region' });
    expect(payload.total).toBeGreaterThan(0);
    expect(JSON.stringify(payload)).toMatch(/quality_status/u);
  });

  it('list_lineage_datasets then get_lineage return a graph with column lineage', async () => {
    const payload = await call('list_lineage_datasets', { search: 'sales_by_region' });
    const datasets = (payload.datasets ?? payload) as Array<{ namespace: string; name: string }>;
    expect(datasets.length).toBeGreaterThan(0);
    const graph = await call('get_lineage', { namespace: datasets[0]!.namespace, name: datasets[0]!.name });
    expect(JSON.stringify(graph)).toMatch(/sum_amount/u);
  });

  it.skipIf(!RUN_ID)('get_run_quality and get_run_lineage read the run’s artifacts again', async () => {
    const quality = await call('get_run_quality', { job_id: RUN_JOB, run_id: RUN_ID });
    expect(JSON.stringify(quality)).toMatch(/not_null/u);
    const lineage = await call('get_run_lineage', { job_id: RUN_JOB, run_id: RUN_ID });
    expect(JSON.stringify(lineage)).toMatch(/COMPLETE/u);
  });

  it.skipIf(!PREVIEW_ID)('get_preview returns the rows of a finished preview', async () => {
    const payload = await call('get_preview', { job_id: PREVIEW_JOB, preview_id: PREVIEW_ID });
    expect(JSON.stringify(payload)).toMatch(/complete/u);
  });
});
