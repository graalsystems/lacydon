// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { runtimeEnv } from '@/lib/env';
import {
  catalogFacets,
  catalogueDb,
  previewOf,
  searchParamsOf,
  snapshotsOf,
  statisticsOf,
  type MockGlossaryTerm,
} from './catalogue-db';
import { dataDb, type MockTable } from './data-db';
import { applyPatch } from './db';

/**
 * Handlers MSW de la **gouvernance du catalogue** (2026-10-19, contrat 929e8437) : synchronisation
 * d'une couche, snapshots / statistiques / aperçu / usages d'une table, facettes de recherche,
 * glossaire. Statuts, codes et médias types du contrat :
 *   - synchronisation : couche `iceberg` seulement ; une autre couche → 404 en lecture, 400
 *     `LAYER_NOT_SYNCHRONIZED` en écriture ;
 *   - snapshots, statistiques, aperçu : 400 `TABLE_WITHOUT_ENGINE` sans référence moteur, 404 pour
 *     une table disparue du moteur (`status: dropped`) ;
 *   - usages : DÉCLARÉS, 501 `feature_disabled` (`catalog.usage`) — jamais 404 (règle 2) ;
 *   - glossaire : 409 `GLOSSARY_TERM_ALREADY_EXISTS` sur un nom pris, 202 sans corps à la suppression.
 */
const vnd = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const json = (body: JsonBodyType, resource: string, status = 200) =>
  HttpResponse.json(body, { status, headers: vnd(resource) });
const error = (status: number, code: string, message: string, reason?: string) =>
  HttpResponse.json({ code, message, ...(reason ? { reason } : {}) }, { status, headers: vnd('error') });

const TABLE = '/layers/:layer/databases/:database/tables/:table';

/** La table d'un chemin, ou la réponse d'erreur du contrat. */
function engineTable(params: Record<string, unknown>): MockTable | Response {
  const layer = dataDb.layer(String(params['layer']));
  const database = layer ? dataDb.database(layer, String(params['database'])) : undefined;
  const table = database ? dataDb.table(database, String(params['table'])) : undefined;
  if (!table) return error(404, 'TABLE_NOT_FOUND', `Table ${String(params['table'])} doesn't exist`);
  if (!table.engine)
    return error(
      400,
      'TABLE_WITHOUT_ENGINE',
      'Bad request',
      `Table ${table.technical_name} has no engine reference`,
    );
  if (table.status === 'dropped')
    return error(
      404,
      'TABLE_NOT_FOUND',
      `Table ${table.qualified_name ?? table.technical_name} is gone from the engine`,
    );
  return table;
}

const boundedLimit = (url: URL, fallback: number, max: number) =>
  Math.min(Math.max(Number(url.searchParams.get('limit') ?? fallback) || fallback, 1), max);

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

export function catalogueHandlers() {
  return [
    // --- synchronisation d'une couche ------------------------------------------------------
    http.get(route('/layers/:layer/synchronization'), ({ params }) => {
      const layer = String(params['layer']);
      const found = dataDb.layer(layer);
      // La couche `iceberg` répond même avant d'exister (« never ») ; une autre couche n'est pas synchronisée.
      if ((found?.technical_name ?? layer) === 'iceberg')
        return json(catalogueDb.synchronization(), 'catalogsync');
      if (!found) return error(404, 'LAYER_NOT_FOUND', `Layer ${layer} doesn't exist`);
      return error(404, 'LAYER_NOT_SYNCHRONIZED', `Layer ${layer} is not synchronized`);
    }),

    http.post(route('/layers/:layer/synchronization'), ({ params }) => {
      const layer = String(params['layer']);
      const found = dataDb.layer(layer);
      if (!found && layer !== 'iceberg') return error(404, 'LAYER_NOT_FOUND', `Layer ${layer} doesn't exist`);
      if ((found?.technical_name ?? layer) !== 'iceberg')
        return error(400, 'LAYER_NOT_SYNCHRONIZED', 'Bad request', `Layer ${layer} is not synchronized`);
      return json(catalogueDb.synchronize(), 'catalogsync');
    }),

    // --- une table vue du moteur --------------------------------------------------------------
    http.get(route(`${TABLE}/snapshots`), ({ params, request }) => {
      const table = engineTable(params);
      if (table instanceof Response) return table;
      return json(snapshotsOf(table, boundedLimit(new URL(request.url), 50, 500)), 'tablesnapshot');
    }),

    http.get(route(`${TABLE}/statistics`), ({ params }) => {
      const table = engineTable(params);
      if (table instanceof Response) return table;
      return json(statisticsOf(table), 'tablestatistics');
    }),

    http.get(route(`${TABLE}/preview`), ({ params, request }) => {
      const table = engineTable(params);
      if (table instanceof Response) return table;
      const raw = new URL(request.url).searchParams.get('limit');
      const limit = raw === null ? 20 : Number(raw);
      if (!Number.isInteger(limit) || limit < 1 || limit > 100)
        return error(400, 'INVALID_PARAMETER', 'Bad request', 'limit: 1 to 100');
      return json(previewOf(table, limit), 'tablepreview');
    }),

    // Déclaré, pas servi : 501 `feature_disabled` tant qu'aucun event listener Trino ne l'alimente.
    http.get(route(`${TABLE}/usage`), ({ params }) => {
      const layer = dataDb.layer(String(params['layer']));
      const database = layer ? dataDb.database(layer, String(params['database'])) : undefined;
      if (!database || !dataDb.table(database, String(params['table'])))
        return error(404, 'TABLE_NOT_FOUND', `Table ${String(params['table'])} doesn't exist`);
      return error(501, 'feature_disabled', 'Feature disabled', 'catalog.usage');
    }),

    // --- facettes ---------------------------------------------------------------------------
    http.get(route('/tables/facets'), ({ request }) =>
      json(catalogFacets(searchParamsOf(new URL(request.url))), 'tablefacets'),
    ),

    // --- glossaire --------------------------------------------------------------------------
    http.get(route('/glossary/terms'), ({ request }) => {
      const url = new URL(request.url);
      return json(
        catalogueDb.terms(url.searchParams.get('search'), boundedLimit(url, 100, 500)),
        'glossaryterm',
      );
    }),

    http.post(route('/glossary/terms'), async ({ request }) => {
      if (!(request.headers.get('Content-Type') ?? '').includes('vnd.graal.systems.v1.glossaryterm+json'))
        return error(404, 'not_found', 'Route inconnue (Content-Type : glossaryterm+json).');
      const input = (await request.json()) as Partial<MockGlossaryTerm>;
      const name = text(input.name);
      if (!name) return error(400, 'MISSING_PARAMETER', 'Missing parameter: name');
      if (catalogueDb.nameTaken(name))
        return error(409, 'GLOSSARY_TERM_ALREADY_EXISTS', `Glossary term ${name} already exists`);
      return json(catalogueDb.createTerm({ ...input, name }), 'glossaryterm', 201);
    }),

    http.get(route('/glossary/terms/:termId'), ({ params }) => {
      const term = catalogueDb.term(String(params['termId']));
      if (!term)
        return error(
          404,
          'GLOSSARY_TERM_NOT_FOUND',
          `Glossary term ${String(params['termId'])} doesn't exist`,
        );
      return json(term, 'glossaryterm');
    }),

    http.patch(route('/glossary/terms/:termId'), async ({ params, request }) => {
      const term = catalogueDb.term(String(params['termId']));
      if (!term)
        return error(
          404,
          'GLOSSARY_TERM_NOT_FOUND',
          `Glossary term ${String(params['termId'])} doesn't exist`,
        );
      const copy = structuredClone(term);
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      for (const operation of operations) applyPatch(copy as unknown as Record<string, unknown>, operation);
      copy.updated = new Date().toISOString();
      const name = text(copy.name);
      if (!name) return error(400, 'MISSING_PARAMETER', 'Missing parameter: name');
      if (catalogueDb.nameTaken(name, term.id))
        return error(409, 'GLOSSARY_TERM_ALREADY_EXISTS', `Glossary term ${name} already exists`);
      Object.assign(term, copy, { name });
      for (const key of Object.keys(term)) if (!(key in copy)) delete (term as Record<string, unknown>)[key];
      return json(term, 'glossaryterm');
    }),

    http.delete(route('/glossary/terms/:termId'), ({ params }) => {
      const id = String(params['termId']);
      if (!catalogueDb.term(id))
        return error(404, 'GLOSSARY_TERM_NOT_FOUND', `Glossary term ${id} doesn't exist`);
      catalogueDb.deleteTerm(id);
      return new HttpResponse(null, { status: 202 });
    }),

    http.get(route('/glossary/terms/:termId/assets'), ({ params }) => {
      const id = String(params['termId']);
      if (!catalogueDb.term(id))
        return error(404, 'GLOSSARY_TERM_NOT_FOUND', `Glossary term ${id} doesn't exist`);
      return json(catalogueDb.assets(id), 'glossaryterm');
    }),
  ];
}
