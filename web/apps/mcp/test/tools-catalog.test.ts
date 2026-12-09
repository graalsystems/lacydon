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
 * Couche de gouvernance du catalogue (contrat 929e8437, 2026-10-19) : de la découverte à la requête
 * sans deviner — `search_catalog` → `get_table` → `preview_table` → `query_sql` —, statistiques,
 * historique, glossaire, et les cinq écritures de gouvernance. Un vrai client MCP contre le faux
 * `graal-api` (`fake-catalog.ts`, servi par MSW).
 *
 * ⚠️ Rien ici n'a été éprouvé contre le vrai backend : les routes de la gouvernance n'y sont pas
 * encore servies (contrat seul au 2026-10-19). La chaîne live est préparée dans `live-l07.test.ts`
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
  // Une écriture du catalogue ne touche aucun projet : le destinataire vient de `notifyTo`.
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

const CONSO = { layer: 'bronze', database: 'eco2mix', table: 'conso_regionale' };
const GOLD = { layer: 'gold', database: 'previsions', table: 'conso_temp_daily' };
const TEMPERATURE = { layer: 'bronze', database: 'eco2mix', table: 'temperature' };

const writes = () => seen.filter((request) => request.method !== 'GET' && request.path !== '/notifications');

describe('la chaîne de l’agent : search_catalog → get_table → preview_table → query_sql', () => {
  it('va de la découverte à la requête sans rien deviner', async () => {
    const found = await call('search_catalog', { search: 'consommation', tag: 'officiel' });
    expect(found.isError, JSON.stringify(found.payload)).toBe(false);
    expect(found.payload.tables).toHaveLength(1);
    const hit = found.payload.tables[0];
    expect(hit).toMatchObject({
      ...CONSO,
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

    const preview = await call('preview_table', { ...CONSO, limit: 5 });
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

  it('la description de query_sql renvoie au qualified_name de get_table', () => {
    const tool = TOOLS.find((item) => item.name === 'query_sql')!;
    expect(tool.description).toContain('qualified_name');
    expect(tool.description).toContain('get_table');
  });
});

describe('get_table', () => {
  it('rend colonnes, qualified_name, engine, gouvernance, qualité et statut', async () => {
    const { payload, isError } = await call('get_table', CONSO);
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ target: CONSO, quality_status: 'unknown', column_count: 4 });
    expect(payload.table).toMatchObject({
      technical_name: 'conso_regionale',
      format: 'iceberg',
      qualified_name: 'iceberg.t_energie_demo.conso_regionale',
      engine: { catalog: 'iceberg', namespace: 't_energie_demo', name: 'conso_regionale' },
      status: 'active',
      owner: { type: 'user', id: 'usr_camille' },
      tags: ['energie', 'officiel'],
      certification: { status: 'certified', note: 'Source RTE' },
      glossary_terms: [{ id: 'gls_conso', name: 'Consommation électrique' }],
    });
    const mw = payload.columns.find((column: { name: string }) => column.name === 'consommation_mw');
    expect(mw).toMatchObject({
      type: 'double',
      trino_type: 'double',
      nullable: true,
      description: 'En MW',
      classification: 'internal',
      tags: ['mesure'],
    });
    expect(payload.columns.map((column: { position: number }) => column.position)).toEqual([0, 1, 2, 3]);
    // La colonne disparue du moteur n'est pas proposée à la requête, mais elle est nommée.
    expect(payload.dropped_columns).toEqual(['ancienne_source']);
    const all = await call('get_table', { ...CONSO, include_dropped_columns: true });
    expect(all.payload.column_count).toBe(5);
    expect(all.payload.dropped_columns).toBeUndefined();
  });

  it('accepte le nom affiché ou l’id à chaque niveau (le backend ne résout que id et technical_name)', async () => {
    const byName = await call('get_table', {
      layer: 'Bronze',
      database: 'Eco2mix',
      table: 'Conso_regionale',
    });
    expect(byName.isError, JSON.stringify(byName.payload)).toBe(false);
    expect(byName.payload).toMatchObject({
      target: CONSO,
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
    // Le cas courant ne relit rien : la table, ses colonnes, et c'est tout.
    expect(seen.map((request) => request.path)).toEqual([
      '/layers/id-bronze/databases/id-eco2mix/tables/tbl_conso_regionale',
      '/layers/id-bronze/databases/id-eco2mix/tables/tbl_conso_regionale/fields',
    ]);
  });

  it('une table inconnue : 404 qui nomme ce qui existe ; un nom invalide est refusé avant le réseau', async () => {
    const missing = await call('get_table', { ...CONSO, table: 'conso_nationale' });
    expect(missing.isError).toBe(true);
    expect(missing.payload).toMatchObject({ status: 404, code: 'TABLE_NOT_FOUND' });
    expect(missing.payload.hint).toContain('conso_regionale');

    seen.length = 0;
    const invalid = await harness.client.callTool({
      name: 'get_table',
      arguments: { ...CONSO, table: '../secrets' },
    });
    expect(invalid.isError).toBe(true);
    expect(seen).toHaveLength(0);
  });

  it('une table sans référence moteur : non requêtable, et son emplacement à identifiants est masqué', async () => {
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

describe('masquage (revue sécurité du 2026-10-19)', () => {
  it('ni propriété Iceberg secrète, ni clé S3 contenant « / », ni signature d’URL présignée ne sortent', async () => {
    const conso = await call('get_table', CONSO);
    expect(conso.payload.table.properties).toMatchObject({
      'format-version': '2',
      's3.secret-access-key': '[redacted]',
    });
    const gold = await call('get_table', GOLD);
    const text = JSON.stringify([conso.payload, gold.payload]);
    for (const planted of Object.values(CATALOG_PLANTED)) expect(text).not.toContain(planted);
    expect(gold.payload.table.public_uri).toContain('X-Amz-Signature=[redacted]');
  });

  it('list_catalog masque les emplacements des tables qu’il liste', async () => {
    const { payload } = await harness.call('list_catalog', { layer: 'gold', database: 'previsions' });
    expect(payload.tables[0].uri).toContain('agent-gold:[redacted]@');
    expect(JSON.stringify(payload)).not.toContain(CATALOG_PLANTED.uriSecret);
  });

  it('get_table : une clé résolue invalide renvoyée par le backend n’est jamais rejouée dans un chemin', async () => {
    fake.respond('findLayers', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.layer+json' },
      body: [{ id: '..', technical_name: '..', name: 'Piege' }],
    });
    const { payload, isError } = await call('get_table', { ...CONSO, layer: 'Piege' });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 404, code: 'LAYER_NOT_FOUND' });
    expect(seen.some((request) => request.path.includes('/..'))).toBe(false);
  });
});

describe('search_catalog : facettes', () => {
  it('transmet chaque filtre, résout la couche par son nom affiché, et rend les compteurs', async () => {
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
    // Les compteurs portent les mêmes filtres, sans `limit` (le faux refuserait).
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

  it('cherche aussi dans les tags et le glossaire ; sans facettes, un seul appel', async () => {
    const byTag = await call('search_catalog', { search: 'meteo' });
    expect(byTag.payload.tables.map((table: { table: string }) => table.table)).toEqual(['temperature']);
    const byTerm = await call('search_catalog', { search: 'électrique' });
    expect(byTerm.payload.tables.map((table: { table: string }) => table.table)).toEqual(['conso_regionale']);
    expect(seen.filter((request) => request.path === '/tables/facets')).toHaveLength(0);
  });

  it('refuse avant le réseau un tag, un propriétaire ou une classification hors contrat', async () => {
    for (const args of [
      { tag: 'Énergie' },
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
  it('preview_table : borne 1-100 avant le réseau, cellules longues coupées', async () => {
    const { payload } = await call('preview_table', CONSO);
    expect(payload.row_count).toBe(20);
    expect(seen.find((request) => request.path.endsWith('/preview'))!.query).toEqual({ limit: '20' });
    expect(payload.columns[0]).toEqual({ name: 'code_insee_region', type: 'varchar' });
    expect(payload.cells_cut).toBe(1);
    expect(String(payload.rows[0][3]).length).toBeLessThanOrEqual(1001);

    seen.length = 0;
    for (const limit of [0, 101]) {
      const refused = await harness.client.callTool({
        name: 'preview_table',
        arguments: { ...CONSO, limit },
      });
      expect(refused.isError).toBe(true);
    }
    expect(seen).toHaveLength(0);
  });

  it('preview_table d’une table sans moteur : 400 TABLE_WITHOUT_ENGINE ; aperçu coupé : feature_disabled', async () => {
    const without = await call('preview_table', GOLD);
    expect(without.isError).toBe(true);
    expect(without.payload).toMatchObject({ status: 400, code: 'TABLE_WITHOUT_ENGINE' });
    fake.disable('previewTable');
    const disabled = await call('preview_table', CONSO);
    expect(disabled.payload.kind).toBe('feature_disabled');
  });

  it('get_table_statistics rend les métriques Iceberg de la table et de ses colonnes', async () => {
    const { payload, isError } = await call('get_table_statistics', { ...CONSO, layer: 'Bronze' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ target: CONSO, resolved_from: { layer: 'Bronze' } });
    expect(payload.statistics).toMatchObject({ record_count: 25, file_count: 3, complete: true });
    expect(payload.statistics.partition_spec[0]).toMatchObject({ source_column: 'date', transform: 'month' });
    expect(
      payload.statistics.columns.find((column: { name: string }) => column.name === 'eolien'),
    ).toMatchObject({
      null_count: 2,
    });
  });

  it('get_table_history rend les snapshots, le plus récent d’abord, bornés par limit', async () => {
    const { payload } = await call('get_table_history', { ...CONSO, limit: 2 });
    expect(payload.total).toBe(2);
    expect(payload.current_snapshot_id).toBe('7203491881442110003');
    expect(payload.snapshots[0]).toMatchObject({ operation: 'append', current: true });
    expect(payload.snapshots[0].summary).toMatchObject({ added_records: 5, total_records: 25 });
    expect(seen.find((request) => request.path.endsWith('/snapshots'))!.query).toEqual({ limit: '2' });
    const refused = await harness.client.callTool({
      name: 'get_table_history',
      arguments: { ...CONSO, limit: 501 },
    });
    expect(refused.isError).toBe(true);
  });
});

describe('glossaire', () => {
  it('list_glossary_terms filtre par search', async () => {
    const all = await call('list_glossary_terms');
    expect(all.payload.terms.map((term: { id: string }) => term.id)).toEqual(['gls_conso', 'gls_region']);
    const one = await call('list_glossary_terms', { search: 'load' });
    expect(one.payload.terms).toHaveLength(1);
    expect(one.payload.terms[0]).toMatchObject({ id: 'gls_conso', synonyms: ['conso', 'load'] });
  });

  it('get_glossary_term : par id, par nom ou synonyme ; rend les tables et colonnes rattachées', async () => {
    const byId = await call('get_glossary_term', { term: 'gls_conso' });
    expect(byId.payload.term).toMatchObject({ id: 'gls_conso', name: 'Consommation électrique' });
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
    const byName = await call('get_glossary_term', { term: 'Région INSEE' });
    expect(byName.payload.term.id).toBe('gls_region');
    const bySynonym = await call('get_glossary_term', { term: 'LOAD' });
    expect(bySynonym.payload.term.id).toBe('gls_conso');
    const missing = await call('get_glossary_term', { term: 'chiffre d’affaires' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'GLOSSARY_TERM_NOT_FOUND' });
  });
});

describe('écritures de gouvernance', () => {
  it('set_table_owner : add puis replace, rien si c’est déjà lui ; notifie', async () => {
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

  it('set_table_tags : add / remove sur l’existant, ou la liste entière ; refus des combinaisons', async () => {
    const added = await call('set_table_tags', {
      ...CONSO,
      add: ['temps_reel', 'energie'],
      remove: ['officiel'],
    });
    expect(added.payload.patch).toEqual([{ op: 'replace', path: '/tags', value: ['energie', 'temps_reel'] }]);
    expect(fakeCatalog.table('bronze.eco2mix.conso_regionale')?.tags).toEqual(['energie', 'temps_reel']);
    const replaced = await call('set_table_tags', { ...GOLD, tags: ['prevision'] });
    expect(replaced.payload.patch).toEqual([{ op: 'add', path: '/tags', value: ['prevision'] }]);
    const same = await call('set_table_tags', { ...GOLD, add: ['prevision'] });
    expect(same.payload.kind).toBe('out_of_scope');

    seen.length = 0;
    const empty = await call('set_table_tags', CONSO);
    expect(empty.isError).toBe(true);
    const both = await call('set_table_tags', { ...CONSO, tags: ['a'], add: ['b'] });
    expect(both.isError).toBe(true);
    const upper = await harness.client.callTool({
      name: 'set_table_tags',
      arguments: { ...CONSO, add: ['PII'] },
    });
    expect(upper.isError).toBe(true);
    expect(seen).toHaveLength(0);
  });

  it('set_column_classification : par nom de colonne affiché, remove pour none, refus hors liste', async () => {
    const pii = await call('set_column_classification', {
      ...CONSO,
      column: 'Code_insee_region',
      classification: 'pii',
    });
    expect(pii.isError, JSON.stringify(pii.payload)).toBe(false);
    expect(pii.payload).toMatchObject({
      target: { ...CONSO, column: 'code_insee_region' },
      resolved_from: { field: 'Code_insee_region' },
    });
    expect(pii.payload.patch).toEqual([{ op: 'replace', path: '/classification', value: 'pii' }]);
    expect(pii.payload.field.classification).toBe('pii');
    const none = await call('set_column_classification', {
      ...CONSO,
      column: 'code_insee_region',
      classification: 'none',
    });
    expect(none.payload.patch).toEqual([{ op: 'remove', path: '/classification' }]);
    const fresh = await call('set_column_classification', {
      ...CONSO,
      column: 'eolien',
      classification: 'public',
    });
    expect(fresh.payload.patch[0].op).toBe('add');
    const same = await call('set_column_classification', {
      ...CONSO,
      column: 'eolien',
      classification: 'public',
    });
    expect(same.payload.kind).toBe('out_of_scope');
    const unknown = await call('set_column_classification', {
      ...CONSO,
      column: 'inconnue',
      classification: 'pii',
    });
    expect(unknown.payload).toMatchObject({ status: 404, code: 'FIELD_NOT_FOUND' });
    const refused = await harness.client.callTool({
      name: 'set_column_classification',
      arguments: { ...CONSO, column: 'eolien', classification: 'secret' },
    });
    expect(refused.isError).toBe(true);
  });

  it('certify_table : statut et note ; by et at posés par le serveur, jamais par l’agent', async () => {
    const certified = await call('certify_table', { ...GOLD, status: 'certified', note: 'Jointure validée' });
    expect(certified.payload.patch).toEqual([
      { op: 'add', path: '/certification', value: { status: 'certified', note: 'Jointure validée' } },
    ]);
    expect(certified.payload.table.certification).toMatchObject({ status: 'certified', by: 'agent-mcp' });
    const deprecated = await call('certify_table', { ...CONSO, status: 'deprecated' });
    expect(deprecated.payload.patch[0]).toMatchObject({ op: 'replace', value: { status: 'deprecated' } });
    const same = await call('certify_table', { ...CONSO, status: 'deprecated' });
    expect(same.payload.kind).toBe('out_of_scope');
    // L'emplacement à identifiants de la table relue après patch ne sort pas non plus.
    expect(JSON.stringify(certified.payload)).not.toContain(CATALOG_PLANTED.uriSecret);
  });

  it('synchronize_catalog : la couche iceberg par défaut, une autre couche refusée par le backend', async () => {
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

  it('chaque écriture notifie avec son action ; la lecture préalable ne part pas sans la table', async () => {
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

  it('soumises à la politique de l’agent (ADR 0080) : pending_approval, puis rejeu validé, en-tête sur le seul PATCH', async () => {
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

describe('synchronize_catalog sous validation : un seul POST, avec la clé résolue', () => {
  it('nom affiché + approval_id : la validation part sur l’unique POST, jamais sur un 404', async () => {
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

describe('couverture', () => {
  it('chaque outil de la couche de gouvernance a été appelé par ce fichier', () => {
    expect(CATALOG_TOOL_NAMES.filter((name) => !exercised.has(name))).toEqual([]);
    expect(CATALOG_TOOL_NAMES).toHaveLength(12);
  });
});
