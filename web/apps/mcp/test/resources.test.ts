// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { http, HttpResponse } from 'msw';
import { parse } from 'yaml';
import { fake } from '../src/testing/fake-api.ts';
import { CATALOG_PLANTED } from '../src/testing/fake-catalog.ts';
import { FAKE_API_URL } from '../src/testing/msw.ts';
import { MAX_RESOURCES, RESOURCE_NOT_FOUND } from '../src/resources.ts';
import { connect, msw, type Harness } from './harness.ts';

/**
 * Le catalogue et le glossaire en ressources MCP (ADR 0123), contre le faux graal-api : la liste est
 * complète, chaque document porte son en-tête OKF, rien de secret ne sort, une ressource inconnue
 * répond le code du protocole (-32002) et une liste qui ne tient pas échoue au lieu de se tronquer.
 */

let harness: Harness;

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());
beforeEach(async () => {
  fake.reset();
  harness = await connect();
});
afterEach(async () => harness.close());

/** L'en-tête et le corps d'un document Markdown. */
function split(text: string): { header: Record<string, unknown>; body: string } {
  const match = /^---\n([\s\S]*?)\n---\n\n([\s\S]*)$/u.exec(text);
  expect(match, 'un en-tête OKF ouvre le document').not.toBeNull();
  return { header: parse(match![1]!) as Record<string, unknown>, body: match![2]! };
}

async function read(uri: string): Promise<string> {
  const { contents } = await harness.client.readResource({ uri });
  expect(contents).toHaveLength(1);
  expect(contents[0]!.mimeType).toBe('text/markdown');
  return String((contents[0] as { text: string }).text);
}

describe('resources/list', () => {
  it('annonce la capacité et liste chaque table puis chaque terme, par technical_name', async () => {
    expect(harness.client.getServerCapabilities()?.resources).toBeDefined();
    const { resources } = await harness.client.listResources();
    expect(resources.map((r) => r.uri)).toEqual([
      'graal://catalog/bronze/eco2mix/conso_regionale',
      'graal://catalog/bronze/eco2mix/temperature',
      'graal://catalog/gold/previsions/conso_temp_daily',
      'graal://glossary/gls_conso',
      'graal://glossary/gls_region',
    ]);
    const conso = resources[0]!;
    expect(conso.name).toBe('bronze.eco2mix.conso_regionale');
    expect(conso.title).toBe('Conso_regionale');
    expect(conso.mimeType).toBe('text/markdown');
    expect(resources[3]!.annotations?.lastModified).toBe('2026-10-19T09:00:00Z');
    expect(JSON.stringify(resources)).not.toContain(CATALOG_PLANTED.uriSecret);
  });

  it('une page Spring est suivie jusqu’à la dernière', async () => {
    const terms = Array.from({ length: 5 }, (_, n) => ({
      id: `gls_${n}`,
      name: `Terme ${n}`,
      updated: '2026-11-19T08:00:00Z',
    }));
    const asked: string[] = [];
    msw.use(
      http.get(`${FAKE_API_URL}/glossary/terms`, ({ request }) => {
        const page = Number(new URL(request.url).searchParams.get('page') ?? '0');
        asked.push(String(page));
        const content = terms.slice(page * 2, page * 2 + 2);
        return HttpResponse.json({ content, totalElements: 5, totalPages: 3, number: page, size: 2 });
      }),
    );
    const { resources } = await harness.client.listResources();
    expect(resources.filter((r) => r.uri.startsWith('graal://glossary/'))).toHaveLength(5);
    expect(asked).toEqual(['0', '1', '2']);
  });

  it('au-delà de MAX_RESOURCES, la liste échoue : jamais une liste tronquée', async () => {
    const many = Array.from({ length: MAX_RESOURCES + 1 }, (_, n) => ({ id: `gls_${n}`, name: `T${n}` }));
    msw.use(http.get(`${FAKE_API_URL}/glossary/terms`, () => HttpResponse.json(many)));
    await expect(harness.client.listResources()).rejects.toThrow(/more than 5000 resources/);
  });
});

describe('resources/read', () => {
  it('une table : en-tête OKF (type, statut, vérifiée, sources), colonnes, comment la requêter', async () => {
    const uri = 'graal://catalog/bronze/eco2mix/conso_regionale';
    const { header, body } = split(await read(uri));
    expect(header['type']).toBe('Table');
    expect(header['title']).toBe('Conso_regionale');
    expect(header['status']).toBeUndefined();
    expect(header['tags']).toEqual(['energie', 'officiel']);
    expect(header['owner']).toBe('user:usr_camille');
    expect(header['verified']).toEqual([{ by: 'usr_camille', at: '2026-10-19T09:00:00Z' }]);
    expect(header['sources']).toEqual([{ resource: uri, title: expect.stringContaining('conso_regionale') }]);
    expect(body).toContain('Consommation électrique régionale');
    expect(body).toMatch(/\| consommation_mw \| .* \| internal \| En MW \|/u);
    expect(body).toContain('SELECT * FROM');
    for (const planted of Object.values(CATALOG_PLANTED)) expect(body).not.toContain(planted);
  });

  it('une table certifiée « deprecated » est `status: deprecated` : un lecteur ne la sert plus', async () => {
    const certified = await harness.call('certify_table', {
      layer: 'bronze',
      database: 'eco2mix',
      table: 'temperature',
      status: 'deprecated',
      note: 'remplacée',
    });
    expect(certified.isError, JSON.stringify(certified.payload)).toBe(false);
    const { header } = split(await read('graal://catalog/bronze/eco2mix/temperature'));
    expect(header['status']).toBe('deprecated');
    expect(header['verified']).toBeUndefined();
  });

  it('un terme du glossaire : sa définition et ses synonymes', async () => {
    const { header, body } = split(await read('graal://glossary/gls_conso'));
    expect(header).toMatchObject({ type: 'GlossaryTerm', title: 'Consommation électrique' });
    expect(body).toContain('Énergie soutirée du réseau');
    expect(body).toContain('Synonyms: conso, load');
  });

  it.each([
    'graal://catalog/bronze/eco2mix/absente',
    'graal://catalog/nulle/part/ici',
    'graal://catalog/bronze/eco2mix/a%2Fb',
    'graal://glossary/gls_absent',
  ])('%s : -32002, la ressource n’existe pas', async (uri) => {
    await expect(harness.client.readResource({ uri })).rejects.toMatchObject({ code: RESOURCE_NOT_FOUND });
  });

  it('un chemin qui remonte (`..`) ne correspond à aucune ressource : refusé', async () => {
    await expect(harness.client.readResource({ uri: 'graal://catalog/bronze/eco2mix/..' })).rejects.toThrow(
      /not found/,
    );
  });
});
