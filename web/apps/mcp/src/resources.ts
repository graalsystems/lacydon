// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { ResourceTemplate, type McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { McpError, type ReadResourceResult, type Resource } from '@modelcontextprotocol/sdk/types.js';
import { MEDIA } from './api/media.ts';
import { catalogKey, scrubCatalog, tablePath } from './tools/catalog.ts';
import { items } from './tools/shared.ts';
import type { ContractOperation, ToolContext } from './tools/types.ts';

/**
 * The catalog as **MCP resources** (`resources/list`, `resources/read`): each table and each
 * glossary term is a Markdown document, under an Open Knowledge Format header. It is what a knowledge
 * base plugged into this server reads (ADR 0123): any reader of an MCP server's resources, without
 * this code naming any (ADR 0082).
 *
 * - **Identity**: `graal://catalog/<layer>/<database>/<table>` (the `technical_name`s) and
 *   `graal://glossary/<id>`. The list is COMPLETE or it fails: a reader removes from its base what
 *   the list no longer carries, a truncated list would erase documents there. A Spring page of more
 *   than one page is followed to the end; beyond `MAX_RESOURCES`, it is an error.
 * - **Version**: the `updated` that graal-api returns, as `annotations.lastModified`.
 * - **Permissions**: graal-api filters what the session's identity can read, as for the tools.
 * - **Masking**: neither location (`uri`, `public_uri`) nor Iceberg property comes out; the rest
 *   goes through `scrubCatalog`.
 * - **Status**: a `dropped` table or one with `deprecated` certification is `status: deprecated` (a
 *   reader no longer serves it); a `certified` certification becomes `verified` (by, on).
 */

export const MAX_RESOURCES = 5000;
const MAX_PAGES = 100;
const MIME = 'text/markdown';
/** `resources/read` of a resource that graal-api does not know (or no longer knows): the protocol's code. */
export const RESOURCE_NOT_FOUND = -32002;

/** The contract operations that the resources read (checked by `test/contract.test.ts`). */
export const RESOURCE_OPERATIONS: ContractOperation[] = [
  { method: 'GET', path: '/layers', operationId: 'findLayers' },
  { method: 'GET', path: '/layers/{layer_name}/databases', operationId: 'findDatabases' },
  {
    method: 'GET',
    path: '/layers/{layer_name}/databases/{database_name}/tables',
    operationId: 'findTables1',
  },
  {
    method: 'GET',
    path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}',
    operationId: 'findTableById',
  },
  {
    method: 'GET',
    path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields',
    operationId: 'findFields',
  },
  { method: 'GET', path: '/glossary/terms', operationId: 'findGlossaryTerms' },
  { method: 'GET', path: '/glossary/terms/{term_id}', operationId: 'findGlossaryTermById' },
];

type Loose = Record<string, unknown>;

const str = (value: unknown): string | undefined =>
  typeof value === 'string' && value !== '' ? value : undefined;
const enc = encodeURIComponent;
const TERM_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;
const keyOk = (value: string | undefined): value is string =>
  value !== undefined && catalogKey('key').safeParse(value).success;

/** All the entries of a list: an array, or each page of a Spring page. */
async function every(context: ToolContext, path: string, accept: string): Promise<Loose[]> {
  const first = await context.api.call<unknown>({ method: 'GET', path, accept });
  const head = items<Loose>(first.data);
  const all = [...head.items];
  for (let page = 1; page < head.pages; page++) {
    if (page >= MAX_PAGES) throw new Error(`${path}: more than ${MAX_PAGES} pages`);
    const next = await context.api.call<unknown>({ method: 'GET', path, query: { page }, accept });
    all.push(...items<Loose>(next.data).items);
  }
  return all;
}

const keyOf = (entry: Loose) => str(entry['technical_name']) ?? str(entry['id']);

function resource(uri: string, name: string, title: string, updated: unknown): Resource {
  return {
    uri,
    name,
    title,
    mimeType: MIME,
    ...(str(updated) ? { annotations: { lastModified: str(updated) } } : {}),
  };
}

/** Each table of each database of each layer, then each glossary term. */
export async function listCatalogResources(context: ToolContext): Promise<Resource[]> {
  const out: Resource[] = [];
  const add = (entry: Resource) => {
    if (out.length >= MAX_RESOURCES) {
      throw new Error(`more than ${MAX_RESOURCES} resources: narrow what this identity can read`);
    }
    out.push(entry);
  };
  for (const layer of await every(context, '/layers', MEDIA.layer)) {
    const l = keyOf(layer);
    if (!keyOk(l)) continue;
    for (const database of await every(context, `/layers/${enc(l)}/databases`, MEDIA.database)) {
      const d = keyOf(database);
      if (!keyOk(d)) continue;
      const tables = await every(context, `/layers/${enc(l)}/databases/${enc(d)}/tables`, MEDIA.table);
      for (const table of tables) {
        const t = keyOf(table);
        if (!keyOk(t)) continue;
        add(
          resource(
            `graal://catalog/${enc(l)}/${enc(d)}/${enc(t)}`,
            `${l}.${d}.${t}`,
            str(table['name']) ?? t,
            table['updated'],
          ),
        );
      }
    }
  }
  for (const term of await every(context, '/glossary/terms', MEDIA.glossaryterm)) {
    const id = str(term['id']);
    if (id === undefined || !TERM_ID.test(id)) continue;
    add(resource(`graal://glossary/${enc(id)}`, `glossary.${id}`, str(term['name']) ?? id, term['updated']));
  }
  return out;
}

// --- render -----------------------------------------------------------------------------------

/** An OKF header: each value in JSON, which is valid YAML (1.2), escapes included. */
function header(fields: Record<string, unknown>): string {
  const lines = Object.entries(fields)
    .filter(([, value]) => value !== undefined && !(Array.isArray(value) && value.length === 0))
    .map(([key, value]) => `${key}: ${JSON.stringify(value)}`);
  return `---\n${lines.join('\n')}\n---\n\n`;
}

const principal = (value: unknown): string | undefined => {
  if (!value || typeof value !== 'object') return str(value);
  const { type, id } = value as Loose;
  return str(type) && str(id) ? `${str(type)}:${str(id)}` : undefined;
};

const strings = (value: unknown): string[] =>
  Array.isArray(value)
    ? value
        .map((item) => str(item) ?? str((item as Loose)?.['name']))
        .filter((item): item is string => item !== undefined)
    : [];

/** A Markdown table cell: one line, without `|`. */
const cell = (value: unknown) =>
  (str(value) ?? (typeof value === 'boolean' ? (value ? 'yes' : 'no') : ''))
    .replace(/\s+/g, ' ')
    .replace(/\|/g, '\\|');

export function tableDocument(uri: string, table: Loose, fields: Loose[]): string {
  const title = str(table['name']) ?? str(table['technical_name']) ?? uri;
  const certification = (table['certification'] ?? {}) as Loose;
  const certified = certification['status'] === 'certified';
  const deprecated = table['status'] === 'dropped' || certification['status'] === 'deprecated';
  const qualified = str(table['qualified_name']);
  const metadata = (table['metadata'] ?? {}) as Loose;
  const terms = strings(table['glossary_terms']);
  const body = [
    `# ${title}`,
    '',
    str(table['description']) ?? '_No description._',
    '',
    `- Qualified name: ${qualified ? `\`${qualified}\` (\`SELECT * FROM ${qualified} LIMIT 10\`)` : 'none: not queryable'}`,
    ...(principal(table['owner']) ? [`- Owner: ${principal(table['owner'])}`] : []),
    ...(str(certification['status'])
      ? [`- Certification: ${[certification['status'], certification['note']].filter(str).join(', ')}`]
      : []),
    `- Data quality of the last run: ${str(metadata['quality_status']) ?? 'unknown'}`,
    ...(table['status'] === 'dropped' ? ['- Status: dropped from the engine, its data is not readable'] : []),
    ...(terms.length ? [`- Glossary: ${terms.join(', ')}`] : []),
    '',
    '## Columns',
    '',
    '| Column | Type | Nullable | Classification | Description |',
    '| --- | --- | --- | --- | --- |',
    ...fields
      .filter((field) => field['status'] !== 'dropped')
      .map(
        (field) =>
          `| ${cell(field['name'] ?? field['technical_name'])} | ${cell(field['trino_type'] ?? field['type'])} | ${cell(field['nullable'])} | ${cell(field['classification'])} | ${cell(field['description'])} |`,
      ),
  ];
  return (
    header({
      type: 'Table',
      title,
      ...(deprecated ? { status: 'deprecated' } : {}),
      tags: strings(table['tags']),
      owner: principal(table['owner']),
      ...(certified
        ? {
            verified: [
              {
                by: principal(certification['by']) ?? str(certification['by']) ?? 'unknown',
                at: str(certification['at']),
              },
            ],
          }
        : {}),
      sources: [{ resource: uri, title: qualified ?? title }],
    }) +
    body.join('\n') +
    '\n'
  );
}

export function termDocument(uri: string, term: Loose): string {
  const title = str(term['name']) ?? uri;
  const synonyms = strings(term['synonyms']);
  return (
    header({
      type: 'GlossaryTerm',
      title,
      owner: principal(term['owner']),
      sources: [{ resource: uri, title }],
    }) +
    [
      `# ${title}`,
      '',
      str(term['description']) ?? '_No definition._',
      ...(synonyms.length ? ['', `Synonyms: ${synonyms.join(', ')}`] : []),
    ].join('\n') +
    '\n'
  );
}

// --- read ---------------------------------------------------------------------------------

function notFound(uri: string): McpError {
  return new McpError(RESOURCE_NOT_FOUND, `Resource not found: ${uri}`);
}

async function orNotFound<T>(uri: string, read: () => Promise<T>): Promise<T> {
  try {
    return await read();
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) throw notFound(uri);
    throw error;
  }
}

const variable = (value: string | string[] | undefined): string | undefined => {
  if (typeof value !== 'string') return undefined;
  try {
    return decodeURIComponent(value);
  } catch {
    return undefined;
  }
};

export async function readTable(
  context: ToolContext,
  uri: string,
  keys: { layer?: string; database?: string; table?: string },
): Promise<ReadResourceResult> {
  if (!keyOk(keys.layer) || !keyOk(keys.database) || !keyOk(keys.table)) throw notFound(uri);
  const path = tablePath({ layer: keys.layer, database: keys.database, table: keys.table });
  return orNotFound(uri, async () => {
    const { data } = await context.api.call<Loose>({ method: 'GET', path, accept: MEDIA.table });
    const fields = await every(context, `${path}/fields`, MEDIA.field);
    const table = scrubCatalog(data ?? {}) as Loose;
    const columns = (scrubCatalog(fields) as Loose[]).sort(
      (a, b) =>
        (typeof a['position'] === 'number' ? a['position'] : 1e9) -
        (typeof b['position'] === 'number' ? b['position'] : 1e9),
    );
    return { contents: [{ uri, mimeType: MIME, text: tableDocument(uri, table, columns) }] };
  });
}

export async function readTerm(
  context: ToolContext,
  uri: string,
  id: string | undefined,
): Promise<ReadResourceResult> {
  if (id === undefined || !TERM_ID.test(id)) throw notFound(uri);
  return orNotFound(uri, async () => {
    const { data } = await context.api.call<Loose>({
      method: 'GET',
      path: `/glossary/terms/${enc(id)}`,
      accept: MEDIA.glossaryterm,
    });
    return { contents: [{ uri, mimeType: MIME, text: termDocument(uri, (data ?? {}) as Loose) }] };
  });
}

/** Registers the two templates; the list of both is built once, by the first one. */
export function registerCatalogResources(server: McpServer, context: ToolContext): void {
  server.registerResource(
    'catalog-tables',
    new ResourceTemplate('graal://catalog/{layer}/{database}/{table}', {
      list: async () => ({ resources: await listCatalogResources(context) }),
    }),
    {
      title: 'Catalog tables and glossary terms',
      description:
        'Each catalog table (columns, owner, certification, quality, how to query it) and each glossary term, ' +
        'as Markdown under an Open Knowledge Format header.',
      mimeType: MIME,
    },
    async (uri, vars) =>
      readTable(context, uri.toString(), {
        layer: variable(vars['layer']),
        database: variable(vars['database']),
        table: variable(vars['table']),
      }),
  );
  server.registerResource(
    'glossary-terms',
    new ResourceTemplate('graal://glossary/{term}', { list: undefined }),
    { title: 'Glossary terms', mimeType: MIME },
    async (uri, vars) => readTerm(context, uri.toString(), variable(vars['term'])),
  );
}
