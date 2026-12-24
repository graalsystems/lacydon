// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { fake } from '../src/testing/fake-api.ts';
import { fakeAi } from '../src/testing/fake-ai.ts';
import { CATALOG_PLANTED, fakeCatalog } from '../src/testing/fake-catalog.ts';
import { FAKE_API_URL } from '../src/testing/msw.ts';
import { CATALOG_TOOL_NAMES } from '../src/tools/catalog.ts';
import { TOOLS } from '../src/tools/index.ts';
import {
  connect,
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_REALM,
  FAKE_TENANT,
  msw,
  testConfig,
  type Harness,
} from './harness.ts';

/**
 * Catalog governance layer (contract 929e8437, 2026-10-19): from discovery to query
 * without guessing — `search_catalog` → `get_table` → `preview_table` → `query_sql` —, statistics,
 * history, glossary, and the five governance writes. A real MCP client against the fake
 * `graal-api` (`fake-catalog.ts`, served by MSW).
 *
 * ⚠️ Nothing here has been exercised against the real backend: the governance routes are not
 * served there yet (contract only as of 2026-10-19). The live chain is prepared in `live-l07.test.ts`
 * (`GRAAL_MCP_LIVE_TABLE`).
 */

let harness: Harness;
const exercised = new Set<string>();

async function call(name: string, args: Record<string, unknown> = {}) {
  exercised.add(name);
  return harness.call(name, args);
}

type Seen = { method: string; path: string; query: Record<string, string>; approval: string | null };
const seen: Seen[] = [];

beforeAll(() => {
  msw.listen({ onUnhandledRequest: 'error' });
  msw.events.on('request:start', ({ request }) => {
    const url = new URL(request.url);
    if (!url.href.startsWith(FAKE_API_URL)) return;
    const prefix = new URL(FAKE_API_URL).pathname.replace(/\/$/, '');
    seen.push({
      method: request.method,
      path: decodeURIComponent(url.pathname.slice(prefix.length)),
      query: Object.fromEntries(url.searchParams),
      approval: request.headers.get('x-graal-approval'),
    });
  });
});
afterEach(() => msw.resetHandlers());
afterAll(() => {
  msw.events.removeAllListeners();
  msw.close();
});

beforeEach(async () => {
  fake.reset();
  seen.length = 0;
  // A catalog write touches no project: the recipient comes from `notifyTo`.
  harness = await connect(
    testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: FAKE_TENANT,
          realm: FAKE_REALM,
          clientId: FAKE_CLIENT_ID,
          clientSecret: FAKE_CLIENT_SECRET,
          notifyTo: ['usr_camille'],
        },
      ]),
    }),
  );
});
afterEach(async () => {
  await harness.close();
});

const CONSUMPTION_PATH = { layer: 'bronze', database: 'eco2mix', table: 'conso_regionale' };
const GOLD = { layer: 'gold', database: 'previsions', table: 'conso_temp_daily' };
const TEMPERATURE = { layer: 'bronze', database: 'eco2mix', table: 'temperature' };

const writes = () => seen.filter((request) => request.method !== 'GET' && request.path !== '/notifications');

describe('the agent’s chain: search_catalog → get_table → preview_table → query_sql', () => {
  it('goes from discovery to query without guessing anything', async () => {
    const found = await call('search_catalog', { search: 'consommation', tag: 'officiel' });
    expect(found.isError, JSON.stringify(found.payload)).toBe(false);
    expect(found.payload.tables).toHaveLength(1);
    const hit = found.payload.tables[0];
    expect(hit).toMatchObject({
      ...CONSUMPTION_PATH,
      qualified_name: 'iceberg.t_energie_demo.conso_regionale',
      certification: 'certified',
      owner: { type: 'user', id: 'usr_camille' },
    });
    expect(found.payload.next).toContain('get_table');

    const table = await call('get_table', { layer: hit.layer, database: hit.database, table: hit.table });
    expect(table.isError, JSON.stringify(table.payload)).toBe(false);
    expect(table.payload.query).toMatchObject({
      queryable: true,
      qualified_name: hit.qualified_name,
      example: `SELECT * FROM ${hit.qualified_name} LIMIT 10`,
    });

    const preview = await call('preview_table', { ...CONSUMPTION_PATH, limit: 5 });
    expect(preview.payload).toMatchObject({
      qualified_name: hit.qualified_name,
      row_count: 5,
      truncated: true,
    });

    const columns = (table.payload.columns as Array<{ name: string }>).map((column) => column.name);
    const sql = `SELECT ${columns.slice(0, 2).join(', ')} FROM ${table.payload.query.qualified_name} LIMIT 3`;
    const rows = await harness.call('query_sql', { sql });
    expect(rows.isError, JSON.stringify(rows.payload)).toBe(false);
    expect(seen.find((request) => request.path.endsWith('/queries'))).toBeDefined();
  });

  it('the query_sql description refers to the qualified_name from get_table', () => {
    const tool = TOOLS.find((item) => item.name === 'query_sql')!;
    expect(tool.description).toContain('qualified_name');
    expect(tool.description).toContain('get_table');
  });
});

describe('get_table', () => {
  it('returns columns, qualified_name, engine, governance, quality and status', async () => {
    const { payload, isError } = await call('get_table', CONSUMPTION_PATH);
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ target: CONSUMPTION_PATH, quality_status: 'unknown', column_count: 4 });
    expect(payload.table).toMatchObject({
      technical_name: 'conso_regionale',
      format: 'iceberg',
      qualified_name: 'iceberg.t_energie_demo.conso_regionale',
      engine: { catalog: 'iceberg', namespace: 't_energie_demo', name: 'conso_regionale' },
      status: 'active',
      owner: { type: 'user', id: 'usr_camille' },
      tags: ['energie', 'officiel'],
      certification: { status: 'certified', note: 'Source RTE' },
      glossary_terms: [{ id: 'gls_conso', name: 'Electricity consumption' }],
    });
    const mw = payload.columns.find((column: { name: string }) => column.name === 'consommation_mw');
    expect(mw).toMatchObject({
      type: 'double',
      trino_type: 'double',
      nullable: true,
      description: 'En MW',
      classification: 'internal',
      tags: ['measure'],
    });
    expect(payload.columns.map((column: { position: number }) => column.position)).toEqual([0, 1, 2, 3]);
    // The column gone from the engine is not offered to the query, but it is named.
    expect(payload.dropped_columns).toEqual(['old_source']);
    const all = await call('get_table', { ...CONSUMPTION_PATH, include_dropped_columns: true });
    expect(all.payload.column_count).toBe(5);
    expect(all.payload.dropped_columns).toBeUndefined();
  });

  it('accepts the display name or the id at each level (the backend only resolves id and technical_name)', async () => {
    const byName = await call('get_table', {
      layer: 'Bronze',
      database: 'Eco2mix',
      table: 'Conso_regionale',
    });
    expect(byName.isError, JSON.stringify(byName.payload)).toBe(false);
    expect(byName.payload).toMatchObject({
      target: CONSUMPTION_PATH,
      resolved_from: { layer: 'Bronze', database: 'Eco2mix' },
    });
    expect(byName.payload.table.qualified_name).toBe('iceberg.t_energie_demo.conso_regionale');

    seen.length = 0;
    const byId = await call('get_table', {
      layer: 'id-bronze',
      database: 'id-eco2mix',
      table: 'tbl_conso_regionale',
    });
    expect(byId.isError).toBe(false);
    expect(byId.payload.resolved_from).toBeUndefined();
    // The common case rereads nothing: the table, its columns, and that is all.
    expect(seen.map((request) => request.path)).toEqual([
      '/layers/id-bronze/databases/id-eco2mix/tables/tbl_conso_regionale',
      '/layers/id-bronze/databases/id-eco2mix/tables/tbl_conso_regionale/fields',
    ]);
  });

  it('an unknown table: 404 that names what exists; an invalid name is refused before the network', async () => {
    const missing = await call('get_table', { ...CONSUMPTION_PATH, table: 'conso_nationale' });
    expect(missing.isError).toBe(true);
    expect(missing.payload).toMatchObject({ status: 404, code: 'TABLE_NOT_FOUND' });
    expect(missing.payload.hint).toContain('conso_regionale');

    seen.length = 0;
    const invalid = await harness.client.callTool({
      name: 'get_table',
      arguments: { ...CONSUMPTION_PATH, table: '../secrets' },
    });
    expect(invalid.isError).toBe(true);
    expect(seen).toHaveLength(0);
  });

  it('a table without an engine reference: not queryable, and its location with credentials is masked', async () => {
    const { payload } = await call('get_table', GOLD);
    expect(payload.quality_status).toBe('passed');
    expect(payload.table.qualified_name).toBeUndefined();
    expect(payload.query).toMatchObject({ queryable: false });
    expect(payload.query.reason).toContain('qualified_name');
    const text = JSON.stringify(payload);
    expect(text).not.toContain(CATALOG_PLANTED.uriSecret);
    expect(payload.table.uri).toContain('agent-gold:[redacted]@');
  });
});

describe('masking (security review of 2026-10-19)', () => {
  it('no secret Iceberg property, S3 key containing "/", or presigned URL signature gets out', async () => {
    const consumption = await call('get_table', CONSUMPTION_PATH);
    expect(consumption.payload.table.properties).toMatchObject({
      'format-version': '2',
      's3.secret-access-key': '[redacted]',
    });
    const gold = await call('get_table', GOLD);
    const text = JSON.stringify([consumption.payload, gold.payload]);
    for (const planted of Object.values(CATALOG_PLANTED)) expect(text).not.toContain(planted);
    expect(gold.payload.table.public_uri).toContain('X-Amz-Signature=[redacted]');
  });

  it('list_catalog masks the locations of the tables it lists', async () => {
    const { payload } = await harness.call('list_catalog', { layer: 'gold', database: 'previsions' });
    expect(payload.tables[0].uri).toContain('agent-gold:[redacted]@');
    expect(JSON.stringify(payload)).not.toContain(CATALOG_PLANTED.uriSecret);
  });

  it('get_table: an invalid resolved key returned by the backend is never replayed in a path', async () => {
    fake.respond('findLayers', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.layer+json' },
      body: [{ id: '..', technical_name: '..', name: 'Piege' }],
    });
    const { payload, isError } = await call('get_table', { ...CONSUMPTION_PATH, layer: 'Piege' });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 404, code: 'LAYER_NOT_FOUND' });
    expect(seen.some((request) => request.path.includes('/..'))).toBe(false);
  });
});

describe('search_catalog : facets', () => {
  it('passes on each filter, resolves the layer by its display name, and returns the counters', async () => {
    const { payload, isError } = await call('search_catalog', {
      layer: 'Bronze',
      format: 'iceberg',
      owner: 'user:usr_camille',
      certification: 'certified',
      quality: 'unknown',
      classification: 'internal',
      column: 'mw',
      include_dropped: false,
      facets: true,
      limit: 10,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.tables.map((table: { table: string }) => table.table)).toEqual(['conso_regionale']);
    expect(payload.filters).toMatchObject({ layer: 'bronze' });
    const search = fakeCatalog.searches().at(-1)!;
    expect(search).toEqual({
      layer: 'bronze',
      format: 'iceberg',
      owner: 'user:usr_camille',
      certification: 'certified',
      quality: 'unknown',
      classification: 'internal',
      column: 'mw',
      include_dropped: 'false',
      limit: '10',
    });
    // The counters carry the same filters, without `limit` (the fake would refuse).
    const facets = seen.find((request) => request.path === '/tables/facets')!;
    expect(facets.query['limit']).toBeUndefined();
    expect(payload.matching_total).toBe(1);
    expect(payload.facets.tag).toEqual(
      expect.arrayContaining([
        { value: 'energie', count: 1 },
        { value: 'officiel', count: 1 },
      ]),
    );
  });

  it('also searches tags and glossary; without facets, a single call', async () => {
    const byTag = await call('search_catalog', { search: 'meteo' });
    expect(byTag.payload.tables.map((table: { table: string }) => table.table)).toEqual(['temperature']);
    const byTerm = await call('search_catalog', { search: 'electric' });
    expect(byTerm.payload.tables.map((table: { table: string }) => table.table)).toEqual(['conso_regionale']);
    expect(seen.filter((request) => request.path === '/tables/facets')).toHaveLength(0);
  });

  it('refuses before the network a tag, owner or classification outside the contract', async () => {
    for (const args of [
      { tag: 'Energy' },
      { owner: 'camille' },
      { classification: 'secret' },
      { limit: 201 },
    ]) {
      const result = await harness.client.callTool({ name: 'search_catalog', arguments: args });
      expect(result.isError, JSON.stringify(args)).toBe(true);
    }
    expect(seen).toHaveLength(0);
  });
});

describe('preview_table, get_table_statistics, get_table_history', () => {
  it('preview_table: 1-100 bound before the network, long cells truncated', async () => {
    const { payload } = await call('preview_table', CONSUMPTION_PATH);
    expect(payload.row_count).toBe(20);
    expect(seen.find((request) => request.path.endsWith('/preview'))!.query).toEqual({ limit: '20' });
    expect(payload.columns[0]).toEqual({ name: 'code_insee_region', type: 'varchar' });
    expect(payload.cells_cut).toBe(1);
    expect(String(payload.rows[0][3]).length).toBeLessThanOrEqual(1001);

    seen.length = 0;
    for (const limit of [0, 101]) {
      const refused = await harness.client.callTool({
        name: 'preview_table',
        arguments: { ...CONSUMPTION_PATH, limit },
      });
      expect(refused.isError).toBe(true);
    }
    expect(seen).toHaveLength(0);
  });

  it('preview_table of a table without an engine: 400 TABLE_WITHOUT_ENGINE; preview disabled: feature_disabled', async () => {
    const without = await call('preview_table', GOLD);
    expect(without.isError).toBe(true);
    expect(without.payload).toMatchObject({ status: 400, code: 'TABLE_WITHOUT_ENGINE' });
    fake.disable('previewTable');
    const disabled = await call('preview_table', CONSUMPTION_PATH);
    expect(disabled.payload.kind).toBe('feature_disabled');
  });

  it('get_table_statistics returns the Iceberg metrics of the table and its columns', async () => {
    const { payload, isError } = await call('get_table_statistics', { ...CONSUMPTION_PATH, layer: 'Bronze' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ target: CONSUMPTION_PATH, resolved_from: { layer: 'Bronze' } });
    expect(payload.statistics).toMatchObject({ record_count: 25, file_count: 3, complete: true });
    expect(payload.statistics.partition_spec[0]).toMatchObject({ source_column: 'date', transform: 'month' });
    expect(
      payload.statistics.columns.find((column: { name: string }) => column.name === 'eolien'),
    ).toMatchObject({
      null_count: 2,
    });
  });

  it('get_table_history returns the snapshots, newest first, bounded by limit', async () => {
    const { payload } = await call('get_table_history', { ...CONSUMPTION_PATH, limit: 2 });
    expect(payload.total).toBe(2);
    expect(payload.current_snapshot_id).toBe('7203491881442110003');
    expect(payload.snapshots[0]).toMatchObject({ operation: 'append', current: true });
    expect(payload.snapshots[0].summary).toMatchObject({ added_records: 5, total_records: 25 });
    expect(seen.find((request) => request.path.endsWith('/snapshots'))!.query).toEqual({ limit: '2' });
    const refused = await harness.client.callTool({
      name: 'get_table_history',
      arguments: { ...CONSUMPTION_PATH, limit: 501 },
    });
    expect(refused.isError).toBe(true);
  });
});

describe('glossary', () => {
  it('list_glossary_terms filters by search', async () => {
    const all = await call('list_glossary_terms');
    expect(all.payload.terms.map((term: { id: string }) => term.id)).toEqual(['gls_conso', 'gls_region']);
    const one = await call('list_glossary_terms', { search: 'load' });
    expect(one.payload.terms).toHaveLength(1);
    expect(one.payload.terms[0]).toMatchObject({ id: 'gls_conso', synonyms: ['conso', 'load'] });
  });

  it('get_glossary_term: by id, by name or synonym; returns the attached tables and columns', async () => {
    const byId = await call('get_glossary_term', { term: 'gls_conso' });
    expect(byId.payload.term).toMatchObject({ id: 'gls_conso', name: 'Electricity consumption' });
    expect(byId.payload.assets).toEqual([
      {
        kind: 'table',
        layer: 'bronze',
        layer_id: 'id-bronze',
        database: 'eco2mix',
        table: 'conso_regionale',
        qualified_name: 'iceberg.t_energie_demo.conso_regionale',
      },
      {
        kind: 'field',
        layer: 'bronze',
        layer_id: 'id-bronze',
        database: 'eco2mix',
        table: 'conso_regionale',
        field: 'consommation_mw',
        qualified_name: 'iceberg.t_energie_demo.conso_regionale',
      },
    ]);
    const byName = await call('get_glossary_term', { term: 'INSEE region' });
    expect(byName.payload.term.id).toBe('gls_region');
    const bySynonym = await call('get_glossary_term', { term: 'LOAD' });
    expect(bySynonym.payload.term.id).toBe('gls_conso');
    const missing = await call('get_glossary_term', { term: 'gross revenue' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'GLOSSARY_TERM_NOT_FOUND' });
  });
});

describe('governance writes', () => {
  it('set_table_owner: add then replace, nothing if it is already them; notifies', async () => {
    const first = await call('set_table_owner', { ...TEMPERATURE, owner: 'group:grp_meteo' });
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload.patch).toEqual([
      { op: 'add', path: '/owner', value: { type: 'group', id: 'grp_meteo' } },
    ]);
    expect(first.payload.table.owner).toEqual({ type: 'group', id: 'grp_meteo' });
    expect(first.payload.notified).toBe(true);
    const second = await call('set_table_owner', { ...TEMPERATURE, owner: 'user:usr_camille' });
    expect(second.payload.patch[0].op).toBe('replace');
    const patches = fakeCatalog.patches().length;
    const same = await call('set_table_owner', { ...TEMPERATURE, owner: 'user:usr_camille' });
    expect(same.payload.kind).toBe('out_of_scope');
    expect(fakeCatalog.patches()).toHaveLength(patches);
    const refused = await harness.client.callTool({
      name: 'set_table_owner',
      arguments: { ...TEMPERATURE, owner: 'camille' },
    });
    expect(refused.isError).toBe(true);
  });

  it('set_table_tags: add / remove on the existing ones, or the whole list; refusal of combinations', async () => {
    const added = await call('set_table_tags', {
      ...CONSUMPTION_PATH,
      add: ['real_time', 'energie'],
      remove: ['officiel'],
    });
    expect(added.payload.patch).toEqual([{ op: 'replace', path: '/tags', value: ['energie', 'real_time'] }]);
    expect(fakeCatalog.table('bronze.eco2mix.conso_regionale')?.tags).toEqual(['energie', 'real_time']);
    const replaced = await call('set_table_tags', { ...GOLD, tags: ['prevision'] });
    expect(replaced.payload.patch).toEqual([{ op: 'add', path: '/tags', value: ['prevision'] }]);
    const same = await call('set_table_tags', { ...GOLD, add: ['prevision'] });
    expect(same.payload.kind).toBe('out_of_scope');

    seen.length = 0;
    const empty = await call('set_table_tags', CONSUMPTION_PATH);
    expect(empty.isError).toBe(true);
    const both = await call('set_table_tags', { ...CONSUMPTION_PATH, tags: ['a'], add: ['b'] });
    expect(both.isError).toBe(true);
    const upper = await harness.client.callTool({
      name: 'set_table_tags',
      arguments: { ...CONSUMPTION_PATH, add: ['PII'] },
    });
    expect(upper.isError).toBe(true);
    expect(seen).toHaveLength(0);
  });

  it('set_column_classification: by displayed column name, remove for none, refusal outside the list', async () => {
    const pii = await call('set_column_classification', {
      ...CONSUMPTION_PATH,
      column: 'Code_insee_region',
      classification: 'pii',
    });
    expect(pii.isError, JSON.stringify(pii.payload)).toBe(false);
    expect(pii.payload).toMatchObject({
      target: { ...CONSUMPTION_PATH, column: 'code_insee_region' },
      resolved_from: { field: 'Code_insee_region' },
    });
    expect(pii.payload.patch).toEqual([{ op: 'replace', path: '/classification', value: 'pii' }]);
    expect(pii.payload.field.classification).toBe('pii');
    const none = await call('set_column_classification', {
      ...CONSUMPTION_PATH,
      column: 'code_insee_region',
      classification: 'none',
    });
    expect(none.payload.patch).toEqual([{ op: 'remove', path: '/classification' }]);
    const fresh = await call('set_column_classification', {
      ...CONSUMPTION_PATH,
      column: 'eolien',
      classification: 'public',
    });
    expect(fresh.payload.patch[0].op).toBe('add');
    const same = await call('set_column_classification', {
      ...CONSUMPTION_PATH,
      column: 'eolien',
      classification: 'public',
    });
    expect(same.payload.kind).toBe('out_of_scope');
    const unknown = await call('set_column_classification', {
      ...CONSUMPTION_PATH,
      column: 'unknown',
      classification: 'pii',
    });
    expect(unknown.payload).toMatchObject({ status: 404, code: 'FIELD_NOT_FOUND' });
    const refused = await harness.client.callTool({
      name: 'set_column_classification',
      arguments: { ...CONSUMPTION_PATH, column: 'eolien', classification: 'secret' },
    });
    expect(refused.isError).toBe(true);
  });

  it('certify_table: status and note; by and at set by the server, never by the agent', async () => {
    const certified = await call('certify_table', { ...GOLD, status: 'certified', note: 'Join validated' });
    expect(certified.payload.patch).toEqual([
      { op: 'add', path: '/certification', value: { status: 'certified', note: 'Join validated' } },
    ]);
    expect(certified.payload.table.certification).toMatchObject({ status: 'certified', by: 'agent-mcp' });
    const deprecated = await call('certify_table', { ...CONSUMPTION_PATH, status: 'deprecated' });
    expect(deprecated.payload.patch[0]).toMatchObject({ op: 'replace', value: { status: 'deprecated' } });
    const same = await call('certify_table', { ...CONSUMPTION_PATH, status: 'deprecated' });
    expect(same.payload.kind).toBe('out_of_scope');
    // The location with credentials of the table reread after the patch does not come out either.
    expect(JSON.stringify(certified.payload)).not.toContain(CATALOG_PLANTED.uriSecret);
  });

  it('synchronize_catalog: the iceberg layer by default, another layer refused by the backend', async () => {
    const { payload, isError } = await call('synchronize_catalog');
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.synchronization).toMatchObject({
      layer: 'iceberg',
      status: 'completed',
      tables_created: 1,
    });
    expect(payload.notified).toBe(true);
    expect(fakeCatalog.syncCalls()).toEqual(['iceberg']);
    const other = await call('synchronize_catalog', { layer: 'gold' });
    expect(other.payload).toMatchObject({ status: 400, code: 'LAYER_NOT_SYNCHRONIZED' });
    const unknown = await call('synchronize_catalog', { layer: 'Argent' });
    expect(unknown.payload).toMatchObject({ status: 404, code: 'LAYER_NOT_FOUND' });
  });

  it('every write notifies with its action; the preliminary read does not go out without the table', async () => {
    await call('set_table_owner', { ...TEMPERATURE, owner: 'group:grp_meteo' });
    await call('set_table_tags', { ...TEMPERATURE, add: ['officiel'] });
    await call('set_column_classification', {
      ...TEMPERATURE,
      column: 'temperature_c',
      classification: 'internal',
    });
    await call('certify_table', { ...TEMPERATURE, status: 'certified' });
    await call('synchronize_catalog');
    const actions = fake.notifications().map((item) => (item['vars'] as Record<string, string>)['action']);
    expect(actions).toEqual(
      expect.arrayContaining([
        'set_table_owner',
        'set_table_tags',
        'set_column_classification',
        'certify_table',
        'synchronize_catalog',
      ]),
    );
    expect(writes().map((request) => `${request.method} ${request.path}`)).toEqual([
      'PATCH /layers/bronze/databases/eco2mix/tables/temperature',
      'PATCH /layers/bronze/databases/eco2mix/tables/temperature',
      'PATCH /layers/bronze/databases/eco2mix/tables/temperature/fields/temperature_c',
      'PATCH /layers/bronze/databases/eco2mix/tables/temperature',
      'POST /layers/iceberg/synchronization',
    ]);
  });

  it('subject to the agent policy (ADR 0080): pending_approval, then approved replay, header on the PATCH only', async () => {
    fakeAi.requireApproval('PATCH', /^\/layers\/[^/]+\/databases\/[^/]+\/tables\/[^/]+$/, 'updateTable');
    const args = { ...TEMPERATURE, status: 'certified' };
    const first = await call('certify_table', args);
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload).toMatchObject({ status: 'pending_approval', tool: 'certify_table' });
    expect(fakeCatalog.table('bronze.eco2mix.temperature')?.certification).toBeUndefined();
    expect(fake.notifications()).toHaveLength(0);

    fakeAi.approve(first.payload.approval_id);
    seen.length = 0;
    const replay = await call('certify_table', { ...args, approval_id: first.payload.approval_id });
    expect(replay.isError, JSON.stringify(replay.payload)).toBe(false);
    expect(fakeCatalog.table('bronze.eco2mix.temperature')?.certification?.status).toBe('certified');
    expect(seen.filter((request) => request.approval).map((request) => request.method)).toEqual(['PATCH']);
  });
});

describe('synchronize_catalog under approval: a single POST, with the resolved key', () => {
  it('display name + approval_id: the approval goes on the single POST, never on a 404', async () => {
    fakeAi.requireApproval('POST', /^\/layers\/[^/]+\/synchronization$/, 'synchronizeLayer');
    const first = await call('synchronize_catalog', { layer: 'Iceberg' });
    expect(first.payload).toMatchObject({ status: 'pending_approval', tool: 'synchronize_catalog' });
    expect(fakeCatalog.syncCalls()).toEqual([]);
    fakeAi.approve(first.payload.approval_id);
    seen.length = 0;
    const replay = await call('synchronize_catalog', {
      layer: 'Iceberg',
      approval_id: first.payload.approval_id,
    });
    expect(replay.isError, JSON.stringify(replay.payload)).toBe(false);
    expect(replay.payload).toMatchObject({ layer: 'iceberg', resolved_from: { layer: 'Iceberg' } });
    const posts = seen.filter((request) => request.method === 'POST' && request.path !== '/notifications');
    expect(posts.map((request) => [request.path, request.approval])).toEqual([
      ['/layers/iceberg/synchronization', first.payload.approval_id],
    ]);
    expect(fakeCatalog.syncCalls()).toEqual(['iceberg']);
  });
});

describe('coverage', () => {
  it('every tool of the governance layer has been called by this file', () => {
    expect(CATALOG_TOOL_NAMES.filter((name) => !exercised.has(name))).toEqual([]);
    expect(CATALOG_TOOL_NAMES).toHaveLength(12);
  });
});
