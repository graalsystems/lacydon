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
} from './catalog-db';
import { dataDb, type MockTable } from './data-db';
import { applyPatch } from './db';
import { forbiddenFor, lakeReadRefused } from './no-admin';

/**
 * MSW handlers of **catalog governance** (2026-10-19, contract 929e8437): synchronization
 * of a layer, snapshots / statistics / preview / usages of a table, search facets,
 * glossary. Statuses, codes and media types of the contract:
 *   - synchronization: `iceberg` layer only; another layer → 404 on read, 400
 *     `LAYER_NOT_SYNCHRONIZED` on write;
 *   - snapshots, statistics, preview: 400 `TABLE_WITHOUT_ENGINE` without an engine reference, 404 for
 *     a table gone from the engine (`status: dropped`);
 *   - usages: DECLARED, 501 `feature_disabled` (`catalog.usage`) — never 404 (rule 2);
 *   - glossary: 409 `GLOSSARY_TERM_ALREADY_EXISTS` on a taken name, 202 without body on deletion.
 */
const vnd = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const json = (body: JsonBodyType, resource: string, status = 200) =>
  HttpResponse.json(body, { status, headers: vnd(resource) });
const error = (status: number, code: string, message: string, reason?: string) =>
  HttpResponse.json({ code, message, ...(reason ? { reason } : {}) }, { status, headers: vnd('error') });

const TABLE = '/layers/:layer/databases/:database/tables/:table';

/** The table of a path, or the contract's error response. */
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
    // --- synchronization of a layer --------------------------------------------------------
    http.get(route('/layers/:layer/synchronization'), ({ params }) => {
      const layer = String(params['layer']);
      const found = dataDb.layer(layer);
      // The `iceberg` layer answers even before existing ("never"); another layer is not synchronized.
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

    // --- a table as seen by the engine --------------------------------------------------------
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

    // --- maintenance of a lake table ---------------------------------------------------------
    http.get(route(`${TABLE}/maintenance`), ({ params }) => {
      const table = engineTable(params);
      if (table instanceof Response) return table;
      return json(catalogueDb.maintenances(table.id), 'tablemaintenance');
    }),

    http.post(route(`${TABLE}/maintenance`), async ({ params, request }) => {
      const table = engineTable(params);
      if (table instanceof Response) return table;
      const body = (await request.json()) as {
        operations?: string[];
        retention_days?: number;
        merge_below_mb?: number;
      };
      if (!body.operations?.length) return error(400, 'BAD_REQUEST', 'Bad request', 'operations is required');
      if ((body.retention_days ?? 7) < 7)
        return error(400, 'BAD_REQUEST', 'Bad request', 'retention_days is at least 7');
      const created = catalogueDb.requestMaintenance(table.id, {
        operations: body.operations,
        retention_days: body.retention_days,
        merge_below_mb: body.merge_below_mb,
      });
      if (!created)
        return error(409, 'TABLE_MAINTENANCE_ACTIVE', 'A maintenance is already queued or running');
      return json(created, 'tablemaintenance', 202);
    }),

    http.delete(route(`${TABLE}/maintenance/:maintenance`), ({ params }) => {
      const table = engineTable(params);
      if (table instanceof Response) return table;
      const found = catalogueDb.cancelMaintenance(table.id, String(params['maintenance']));
      if (!found) return error(404, 'TABLE_MAINTENANCE_NOT_FOUND', 'No such maintenance');
      if (found.state !== 'cancelled')
        return error(409, 'TABLE_MAINTENANCE_STARTED', 'This maintenance has already started');
      return json(found, 'tablemaintenance');
    }),

    http.get(route(`${TABLE}/preview`), ({ params, request }) => {
      if (lakeReadRefused()) return forbiddenFor('/catalog/read');
      const table = engineTable(params);
      if (table instanceof Response) return table;
      const raw = new URL(request.url).searchParams.get('limit');
      const limit = raw === null ? 20 : Number(raw);
      if (!Number.isInteger(limit) || limit < 1 || limit > 100)
        return error(400, 'INVALID_PARAMETER', 'Bad request', 'limit: 1 to 100');
      return json(previewOf(table, limit), 'tablepreview');
    }),

    // Declared, not served: 501 `feature_disabled` as long as no Trino event listener feeds it.
    http.get(route(`${TABLE}/usage`), ({ params }) => {
      const layer = dataDb.layer(String(params['layer']));
      const database = layer ? dataDb.database(layer, String(params['database'])) : undefined;
      if (!database || !dataDb.table(database, String(params['table'])))
        return error(404, 'TABLE_NOT_FOUND', `Table ${String(params['table'])} doesn't exist`);
      return error(501, 'feature_disabled', 'Feature disabled', 'catalog.usage');
    }),

    // --- facets ---------------------------------------------------------------------------
    http.get(route('/tables/facets'), ({ request }) =>
      json(catalogFacets(searchParamsOf(new URL(request.url))), 'tablefacets'),
    ),

    // --- glossary --------------------------------------------------------------------------
    http.get(route('/glossary/terms'), ({ request }) => {
      const url = new URL(request.url);
      return json(
        catalogueDb.terms(url.searchParams.get('search'), boundedLimit(url, 100, 500)),
        'glossaryterm',
      );
    }),

    http.post(route('/glossary/terms'), async ({ request }) => {
      if (!(request.headers.get('Content-Type') ?? '').includes('vnd.graal.systems.v1.glossaryterm+json'))
        return error(404, 'not_found', 'Route unknown (Content-Type : glossaryterm+json).');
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
