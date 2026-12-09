// SPDX-License-Identifier: Apache-2.0
import { bearerUser, CATALOG, error, type FakeRequest, type FakeResponse } from './fake-api.ts';
import type { ExtraContext } from './fake-extra.ts';

/**
 * Routes du faux `graal-api` pour la couche de gouvernance du catalogue (contrat 929e8437,
 * 2026-10-19) : fiche de table (GET/PATCH), colonnes (liste, lecture, PATCH), recherche à facettes
 * (`GET /tables`, `GET /tables/facets`), aperçu, statistiques et snapshots d'une table moteur,
 * synchronisation d'une couche, glossaire.
 *
 * Formes : les schémas `Table1`, `Field`, `TableSearchResult`, `TableSearchFacets`, `TablePreview`,
 * `TableStatistics`, `TableSnapshot`, `CatalogSynchronization`, `GlossaryTerm`,
 * `GlossaryTermAsset` de `merged.yaml`. Refus : ceux que le contrat décrit — 404 au `code` du
 * niveau (`LAYER_NOT_FOUND`, `DATABASE_NOT_FOUND`, `TABLE_NOT_FOUND`, `FIELD_NOT_FOUND`), 400
 * `TABLE_WITHOUT_ENGINE` pour une table sans référence moteur, 400 `LAYER_NOT_SYNCHRONIZED` pour
 * une autre couche que `iceberg`, 404 `GLOSSARY_TERM_NOT_FOUND`.
 *
 * Comme le vrai, un niveau se désigne par son `id` ou son `technical_name`, JAMAIS par son `name`
 * affiché : c'est ce qui prouve que les outils résolvent un nom affiché (`withCatalogKeys`).
 *
 * La table `gold.previsions.conso_temp_daily` n'a pas de référence moteur et porte un emplacement
 * avec identifiants planté (`CATALOG_PLANTED`) : il ne doit sortir d'aucun outil.
 *
 * Chargé par `fake-extra.ts` (cycle d'import voulu, comme `fake-data.ts`) : rien n'est lu des
 * modules importés au chargement, l'état est semé à la première requête.
 */

/** Valeurs plantées dans les réponses de ce faux : aucune ne doit sortir d'un outil. */
export const CATALOG_PLANTED = {
  // Une clé secrète S3 contient souvent `/` et `+` : le masquage d'URI doit les couvrir.
  uriSecret: 'cle/secrete+emplacement-table-ne-doit-pas-sortir',
  signature: 'signature-url-presignee-ne-doit-pas-sortir',
  propertySecret: 'propriete-iceberg-secrete-ne-doit-pas-sortir',
} as const;

const NAMESPACE = 't_energie_demo';
const NOW = '2026-10-19T09:00:00Z';

type Principal = { type: 'user' | 'group'; id: string };
type Certification = { status: string; note?: string; by?: string; at?: string };
type TableGovernance = {
  description?: string;
  owner?: Principal;
  tags?: string[];
  certification?: Certification;
  glossary_terms: string[];
};
type FieldGovernance = {
  classification?: string;
  tags: string[];
  glossary_terms: string[];
  description?: string;
};
type Term = {
  id: string;
  name: string;
  description: string;
  synonyms: string[];
  owner?: Principal;
  created: string;
  updated: string;
};

type CatalogState = {
  tables: Map<string, TableGovernance>;
  fields: Map<string, FieldGovernance>;
  terms: Term[];
  patches: Array<{ path: string; body: unknown }>;
  syncCalls: string[];
  searches: Array<Record<string, string>>;
};

function seed(): CatalogState {
  const tables = new Map<string, TableGovernance>([
    [
      'bronze.eco2mix.conso_regionale',
      {
        description: 'Consommation électrique régionale, au pas de 30 minutes (RTE éCO2mix).',
        owner: { type: 'user', id: 'usr_camille' },
        tags: ['energie', 'officiel'],
        certification: { status: 'certified', note: 'Source RTE', by: 'usr_camille', at: NOW },
        glossary_terms: ['gls_conso'],
      },
    ],
    ['bronze.eco2mix.temperature', { tags: ['meteo'], glossary_terms: [] }],
    ['gold.previsions.conso_temp_daily', { glossary_terms: [] }],
  ]);
  const fields = new Map<string, FieldGovernance>([
    [
      'bronze.eco2mix.conso_regionale.code_insee_region',
      { classification: 'public', tags: [], glossary_terms: ['gls_region'] },
    ],
    [
      'bronze.eco2mix.conso_regionale.consommation_mw',
      { classification: 'internal', tags: ['mesure'], glossary_terms: ['gls_conso'], description: 'En MW' },
    ],
  ]);
  return {
    tables,
    fields,
    terms: [
      {
        id: 'gls_conso',
        name: 'Consommation électrique',
        description: 'Énergie soutirée du réseau sur un pas de temps, en MW.',
        synonyms: ['conso', 'load'],
        owner: { type: 'user', id: 'usr_camille' },
        created: NOW,
        updated: NOW,
      },
      {
        id: 'gls_region',
        name: 'Région INSEE',
        description: 'Code officiel géographique d’une région.',
        synonyms: ['code région'],
        created: NOW,
        updated: NOW,
      },
    ],
    patches: [],
    syncCalls: [],
    searches: [],
  };
}

let state: CatalogState | undefined;
const st = (): CatalogState => (state ??= seed());

export function resetCatalog(): void {
  state = undefined;
}

/** Accès des tests à l'état de ces routes. */
export const fakeCatalog = {
  patches: () => st().patches,
  syncCalls: () => st().syncCalls,
  searches: () => st().searches,
  table: (key: string) => st().tables.get(key),
  field: (key: string) => st().fields.get(key),
};

// --- modèle --------------------------------------------------------------------------------

type TableRef = { layer: string; database: string; table: string; key: string; fields: string[] };

/** Une colonne disparue du schéma moteur (gardée avec sa gouvernance, `status: dropped`). */
const DROPPED_FIELDS: Record<string, string[]> = { 'bronze.eco2mix.conso_regionale': ['ancienne_source'] };

const displayed = (key: string) => key.charAt(0).toUpperCase() + key.slice(1);

function allTables(): TableRef[] {
  const out: TableRef[] = [];
  for (const [layer, databases] of Object.entries(CATALOG)) {
    for (const [database, tables] of Object.entries(databases)) {
      for (const [table, fields] of Object.entries(tables as Record<string, readonly string[]>)) {
        out.push({ layer, database, table, key: `${layer}.${database}.${table}`, fields: [...fields] });
      }
    }
  }
  return out;
}

const hasEngine = (ref: TableRef) => ref.layer === 'bronze';
const qualifiedName = (ref: TableRef) => (hasEngine(ref) ? `iceberg.${NAMESPACE}.${ref.table}` : undefined);

/** Résolution d'un segment par `id` ou `technical_name`, comme `find*ByIdOrName` (jamais le nom affiché). */
const matches = (key: string, segment: string, ...prefixes: string[]) =>
  segment === key || prefixes.some((prefix) => segment === `${prefix}${key}`);

function findTable(layer: string, database: string, table: string): TableRef | FakeResponse {
  const tables = allTables();
  if (!tables.some((ref) => matches(ref.layer, layer, 'id-')))
    return error(404, 'LAYER_NOT_FOUND', `Layer ${layer} doesn't exist`);
  const inLayer = tables.filter((ref) => matches(ref.layer, layer, 'id-'));
  if (!inLayer.some((ref) => matches(ref.database, database, 'id-')))
    return error(404, 'DATABASE_NOT_FOUND', `Database ${database} doesn't exist`);
  const found = inLayer.find(
    (ref) => matches(ref.database, database, 'id-') && matches(ref.table, table, 'id-', 'tbl_'),
  );
  return found ?? error(404, 'TABLE_NOT_FOUND', `Table ${table} doesn't exist`);
}

const governanceOf = (ref: TableRef): TableGovernance => st().tables.get(ref.key) ?? { glossary_terms: [] };

const termRefs = (ids: string[]) =>
  ids.map((id) => ({ id, name: st().terms.find((term) => term.id === id)?.name ?? id }));

function fieldType(name: string): { type: string; trino_type: string } {
  if (name === 'date') return { type: 'date', trino_type: 'date' };
  if (name.endsWith('_mw') || name.endsWith('_c')) return { type: 'double', trino_type: 'double' };
  return { type: 'string', trino_type: 'varchar' };
}

function fieldsOf(ref: TableRef) {
  const active = ref.fields.map((name) => ({ name, dropped: false }));
  const dropped = (DROPPED_FIELDS[ref.key] ?? []).map((name) => ({ name, dropped: true }));
  return [...active, ...dropped].map(({ name, dropped: isDropped }, position) => {
    const governance = st().fields.get(`${ref.key}.${name}`) ?? { tags: [], glossary_terms: [] };
    return {
      id: `fld_${name}`,
      name,
      technical_name: name,
      ...fieldType(name),
      nullable: name !== 'code_insee_region',
      position,
      ...(governance.description ? { description: governance.description } : {}),
      ...(governance.classification ? { classification: governance.classification } : {}),
      tags: governance.tags,
      glossary_terms: termRefs(governance.glossary_terms),
      status: isDropped ? 'dropped' : 'active',
      ...(isDropped ? { dropped_at: NOW } : {}),
    };
  });
}

function qualityOf(ref: TableRef): string | undefined {
  return ref.table === 'conso_temp_daily' ? 'passed' : undefined;
}

function tableBody(ref: TableRef) {
  const governance = governanceOf(ref);
  const qualified = qualifiedName(ref);
  const quality = qualityOf(ref);
  return {
    id: `tbl_${ref.table}`,
    name: displayed(ref.table),
    technical_name: ref.table,
    type: 'managed',
    format: hasEngine(ref) ? 'iceberg' : 'parquet',
    uri: hasEngine(ref)
      ? `s3://graal-warehouse/${NAMESPACE}/${ref.table}`
      : `s3://agent-gold:${CATALOG_PLANTED.uriSecret}@minio.internal:9000/gold/${ref.database}/${ref.table}`,
    ...(hasEngine(ref)
      ? {}
      : {
          public_uri: `https://minio.internal:9000/gold/${ref.table}?X-Amz-Credential=AKIA0001&X-Amz-Signature=${CATALOG_PLANTED.signature}`,
        }),
    ...(governance.description === undefined ? {} : { description: governance.description }),
    ...(qualified
      ? {
          qualified_name: qualified,
          engine: { catalog: 'iceberg', namespace: NAMESPACE, name: ref.table },
          // Un job Spark peut poser n'importe quelle propriété de table, secrets compris.
          properties: {
            'format-version': '2',
            'write.parquet.compression-codec': 'zstd',
            's3.secret-access-key': CATALOG_PLANTED.propertySecret,
          },
        }
      : {}),
    status: 'active',
    ...(governance.owner ? { owner: governance.owner } : {}),
    stewards: [],
    ...(governance.tags === undefined ? {} : { tags: governance.tags }),
    glossary_terms: termRefs(governance.glossary_terms),
    ...(governance.certification ? { certification: governance.certification } : {}),
    metadata: quality ? { quality_status: quality, run_id: 'run_8f2c_1284' } : {},
    created: '2026-09-20T08:00:00Z',
    updated: NOW,
  };
}

const ok = (resource: string, body: unknown, status = 200): FakeResponse => ({
  status,
  headers: { 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` },
  body,
});

type Patch = { op?: string; path?: string; value?: unknown };

const TAG = /^[a-z0-9_.:-]{1,64}$/;
const CERTIFICATIONS = new Set(['certified', 'deprecated', 'none']);
const CLASSIFICATIONS = new Set(['public', 'internal', 'confidential', 'sensitive', 'pii']);

function validTags(value: unknown): value is string[] {
  return (
    Array.isArray(value) &&
    value.length <= 50 &&
    value.every((tag) => typeof tag === 'string' && TAG.test(tag))
  );
}

function validPrincipal(value: unknown): value is Principal {
  const principal = value as Principal | undefined;
  return (
    !!principal &&
    (principal.type === 'user' || principal.type === 'group') &&
    typeof principal.id === 'string' &&
    principal.id.length > 0
  );
}

/** Applique un JSON Patch sur la gouvernance d'une table, ou rend le refus du backend. */
function patchTable(ref: TableRef, request: FakeRequest): FakeResponse | undefined {
  const patch = request.body as Patch[];
  if (!Array.isArray(patch)) return error(400, 'bad_request', 'Le corps doit être un tableau JSON Patch.');
  const governance: TableGovernance = structuredClone(governanceOf(ref));
  for (const operation of patch) {
    const member = operation.path?.slice(1) as keyof TableGovernance | undefined;
    if (!member || !['description', 'owner', 'tags', 'certification'].includes(member)) {
      return error(400, 'bad_request', `Chemin refusé : ${operation.path}`);
    }
    const present = governance[member] !== undefined;
    if ((operation.op === 'replace' || operation.op === 'remove') && !present) {
      return error(400, 'bad_request', `${operation.op} sur un membre absent : ${operation.path}`);
    }
    if (operation.op === 'remove') {
      delete governance[member];
      continue;
    }
    if (operation.op !== 'add' && operation.op !== 'replace') {
      return error(400, 'bad_request', `Opération refusée : ${operation.op}`);
    }
    if (member === 'description') governance.description = String(operation.value);
    if (member === 'owner') {
      if (!validPrincipal(operation.value))
        return error(400, 'INVALID_OWNER', 'owner: {type: user|group, id}');
      governance.owner = { type: operation.value.type, id: operation.value.id };
    }
    if (member === 'tags') {
      if (!validTags(operation.value))
        return error(400, 'INVALID_TAG', 'tags: lower case, [a-z0-9_.:-], 50 at most');
      governance.tags = [...operation.value];
    }
    if (member === 'certification') {
      const value = operation.value as Certification | undefined;
      if (!value || !CERTIFICATIONS.has(value.status))
        return error(400, 'INVALID_CERTIFICATION', 'certification.status: certified, deprecated or none');
      // `by` et `at` sont posés par le serveur, jamais lus du corps.
      governance.certification = {
        status: value.status,
        ...(value.note === undefined ? {} : { note: value.note }),
        by: bearerUser(request.headers) ?? 'agent-mcp',
        at: NOW,
      };
    }
  }
  st().tables.set(ref.key, governance);
  st().patches.push({ path: request.path, body: patch });
  return undefined;
}

function patchField(ref: TableRef, name: string, request: FakeRequest): FakeResponse | undefined {
  const patch = request.body as Patch[];
  if (!Array.isArray(patch)) return error(400, 'bad_request', 'Le corps doit être un tableau JSON Patch.');
  const key = `${ref.key}.${name}`;
  const governance: FieldGovernance = structuredClone(
    st().fields.get(key) ?? { tags: [], glossary_terms: [] },
  );
  for (const operation of patch) {
    if (operation.path === '/classification') {
      const present = governance.classification !== undefined;
      if ((operation.op === 'replace' || operation.op === 'remove') && !present)
        return error(400, 'bad_request', `${operation.op} sur un membre absent : /classification`);
      if (operation.op === 'remove') delete governance.classification;
      else if (typeof operation.value !== 'string' || !CLASSIFICATIONS.has(operation.value))
        return error(
          400,
          'INVALID_CLASSIFICATION',
          'classification: public, internal, confidential, sensitive or pii',
        );
      else governance.classification = operation.value;
    } else if (operation.path === '/tags' && validTags(operation.value)) {
      governance.tags = [...operation.value];
    } else {
      return error(400, 'bad_request', `Chemin refusé : ${operation.path}`);
    }
  }
  st().fields.set(key, governance);
  st().patches.push({ path: request.path, body: patch });
  return undefined;
}

// --- recherche -------------------------------------------------------------------------------

function searchResult(ref: TableRef, search: string) {
  const governance = governanceOf(ref);
  const fields = fieldsOf(ref).filter((field) => field.status === 'active');
  return {
    layer_id: `id-${ref.layer}`,
    layer: ref.layer,
    database_id: `id-${ref.database}`,
    database: ref.database,
    table_id: `tbl_${ref.table}`,
    table: ref.table,
    ...(qualifiedName(ref) ? { qualified_name: qualifiedName(ref) } : {}),
    format: hasEngine(ref) ? 'iceberg' : 'parquet',
    status: 'active',
    ...(governance.description === undefined ? {} : { description: governance.description }),
    ...(governance.owner ? { owner: governance.owner } : {}),
    certification: governance.certification?.status ?? 'none',
    tags: governance.tags ?? [],
    classifications: [...new Set(fields.map((field) => field.classification).filter(Boolean))],
    matched_fields: search
      ? fields.filter((field) => field.name.toLowerCase().includes(search)).map((field) => field.name)
      : [],
    quality_status: qualityOf(ref) ?? 'unknown',
  };
}

/** `GET /tables` et `GET /tables/facets` : mêmes filtres, sans `limit` pour les compteurs. */
function filtered(query: URLSearchParams) {
  const search = query.get('search')?.toLowerCase() ?? '';
  return allTables()
    .map((ref) => searchResult(ref, search))
    .filter((hit) => {
      const ref = allTables().find((item) => item.table === hit.table)!;
      if (search) {
        const governance = governanceOf(ref);
        const haystack = [
          hit.table,
          hit.description ?? '',
          ...(governance.tags ?? []),
          ...termRefs(governance.glossary_terms).map((term) => term.name),
        ].map((value) => value.toLowerCase());
        if (!haystack.some((value) => value.includes(search)) && hit.matched_fields.length === 0)
          return false;
      }
      const owner = query.get('owner');
      const column = query.get('column')?.toLowerCase();
      return (
        (!query.get('layer') || hit.layer === query.get('layer')) &&
        (!query.get('format') || hit.format === query.get('format')) &&
        (!query.get('tag') || hit.tags.includes(query.get('tag')!)) &&
        (!owner || (hit.owner && `${hit.owner.type}:${hit.owner.id}` === owner)) &&
        (!query.get('certification') || hit.certification === query.get('certification')) &&
        (!query.get('quality') || hit.quality_status === query.get('quality')) &&
        (!query.get('classification') || hit.classifications.includes(query.get('classification')!)) &&
        (!column || ref.fields.some((field) => field.toLowerCase().includes(column)))
      );
    });
}

function count(values: string[]) {
  const counts = new Map<string, number>();
  for (const value of values) counts.set(value, (counts.get(value) ?? 0) + 1);
  return [...counts.entries()].map(([value, total]) => ({ value, count: total }));
}

// --- aperçu, statistiques, historique ----------------------------------------------------------

const withoutEngine = (ref: TableRef) =>
  error(400, 'TABLE_WITHOUT_ENGINE', `Table ${ref.key} has no engine reference`);

function rowsOf(ref: TableRef): unknown[][] {
  const total = ref.table === 'conso_regionale' ? 25 : 3;
  return Array.from({ length: total }, (_, index) =>
    ref.fields.map((field) => {
      if (field === 'code_insee_region') return String(11 + (index % 5));
      if (field === 'date') return `2026-10-${String(1 + (index % 28)).padStart(2, '0')}`;
      if (field === 'eolien') return index === 0 ? 'x'.repeat(1500) : `parc ${index}`;
      return 1000 + index * 12.5;
    }),
  );
}

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

const TABLE = '^\\/layers\\/([^/]+)\\/databases\\/([^/]+)\\/tables\\/([^/]+)';
const tableRoute = (suffix: string) => new RegExp(`${TABLE}${suffix}$`);

/** Résout la table, puis passe la main ; un 404 du niveau sinon. */
function onTable(
  handle: (ref: TableRef, request: FakeRequest, rest: string[]) => FakeResponse,
): Route['handle'] {
  return (request, [layer, database, table, ...rest]) => {
    const found = findTable(layer!, database!, table!);
    return 'status' in found ? found : handle(found, request, rest);
  };
}

function findField(ref: TableRef, segment: string) {
  return fieldsOf(ref).find((field) => field.name === segment || field.id === segment);
}

export const CATALOG_ROUTES: Route[] = [
  {
    method: 'GET',
    pattern: tableRoute(''),
    operationId: 'findTableById',
    handle: onTable((ref) => ok('table', tableBody(ref))),
  },
  {
    method: 'PATCH',
    pattern: tableRoute(''),
    operationId: 'updateTable',
    handle: onTable((ref, request) => patchTable(ref, request) ?? ok('table', tableBody(ref))),
  },
  {
    method: 'GET',
    pattern: tableRoute('\\/fields'),
    operationId: 'findFields',
    handle: onTable((ref) => ok('field', fieldsOf(ref))),
  },
  {
    method: 'GET',
    pattern: tableRoute('\\/fields\\/([^/]+)'),
    operationId: 'findFieldById',
    handle: onTable((ref, _request, [name]) => {
      const field = findField(ref, name!);
      return field ? ok('field', field) : error(404, 'FIELD_NOT_FOUND', `Field ${name} doesn't exist`);
    }),
  },
  {
    method: 'PATCH',
    pattern: tableRoute('\\/fields\\/([^/]+)'),
    operationId: 'updateField',
    handle: onTable((ref, request, [name]) => {
      const field = findField(ref, name!);
      if (!field) return error(404, 'FIELD_NOT_FOUND', `Field ${name} doesn't exist`);
      return patchField(ref, field.name, request) ?? ok('field', findField(ref, field.name));
    }),
  },
  {
    method: 'GET',
    pattern: tableRoute('\\/preview'),
    operationId: 'previewTable',
    handle: onTable((ref, request) => {
      if (!hasEngine(ref)) return withoutEngine(ref);
      const limit = Number(request.query.get('limit') ?? 20);
      if (!Number.isInteger(limit) || limit < 1 || limit > 100)
        return error(400, 'WRONG_TYPE_PARAMETER', 'limit: 1 to 100');
      const rows = rowsOf(ref);
      return ok('tablepreview', {
        qualified_name: qualifiedName(ref),
        limit,
        columns: ref.fields.map((name) => ({ name, type: fieldType(name).trino_type })),
        rows: rows.slice(0, limit),
        truncated: rows.length > limit,
      });
    }),
  },
  {
    method: 'GET',
    pattern: tableRoute('\\/statistics'),
    operationId: 'findTableStatistics',
    handle: onTable((ref) => {
      if (!hasEngine(ref)) return withoutEngine(ref);
      const rows = rowsOf(ref).length;
      return ok('tablestatistics', {
        snapshot_id: '7203491881442110003',
        record_count: rows,
        file_count: 3,
        delete_file_count: 0,
        total_size_bytes: 48_213,
        partition_spec: [{ name: 'date_month', source_column: 'date', transform: 'month' }],
        sort_order: [],
        columns: ref.fields.map((name, index) => ({
          name,
          field_id: index + 1,
          value_count: rows,
          null_count: name === 'eolien' ? 2 : 0,
          nan_count: 0,
          ...(fieldType(name).type === 'double'
            ? { min: '1000.0', max: String(1000 + (rows - 1) * 12.5) }
            : {}),
          size_bytes: 4_000 + index,
        })),
        files_scanned: 3,
        complete: true,
        computed_at: NOW,
      });
    }),
  },
  {
    method: 'GET',
    pattern: tableRoute('\\/snapshots'),
    operationId: 'findTableSnapshots',
    handle: onTable((ref, request) => {
      if (!hasEngine(ref)) return withoutEngine(ref);
      const limit = Number(request.query.get('limit') ?? 50);
      const snapshots = [
        {
          snapshot_id: '7203491881442110003',
          parent_id: '7203491881442110002',
          committed_at: '2026-10-18T06:00:00Z',
          operation: 'append',
          current: true,
          schema_id: 1,
          summary: { added_records: 5, total_records: 25, added_files: 1, total_files: 3 },
        },
        {
          snapshot_id: '7203491881442110002',
          parent_id: '7203491881442110001',
          committed_at: '2026-10-17T06:00:00Z',
          operation: 'append',
          current: false,
          schema_id: 1,
          summary: { added_records: 10, total_records: 20, added_files: 1, total_files: 2 },
        },
        {
          snapshot_id: '7203491881442110001',
          committed_at: '2026-10-16T06:00:00Z',
          operation: 'append',
          current: false,
          schema_id: 0,
          summary: { added_records: 10, total_records: 10, added_files: 1, total_files: 1 },
        },
      ];
      return ok('tablesnapshot', snapshots.slice(0, limit));
    }),
  },
  {
    method: 'GET',
    pattern: /^\/tables$/,
    operationId: 'searchCatalogTables',
    handle: (request) => {
      st().searches.push(Object.fromEntries(request.query));
      const limit = Number(request.query.get('limit') ?? 50);
      return ok('table', filtered(request.query).slice(0, limit));
    },
  },
  {
    method: 'GET',
    pattern: /^\/tables\/facets$/,
    operationId: 'findCatalogTableFacets',
    handle: (request) => {
      if (request.query.has('limit')) return error(400, 'bad_request', 'GET /tables/facets has no limit');
      const hits = filtered(request.query);
      return ok('tablefacets', {
        total: hits.length,
        facets: {
          layer: count(hits.map((hit) => hit.layer)),
          format: count(hits.map((hit) => hit.format)),
          tag: count(hits.flatMap((hit) => hit.tags)),
          owner: count(hits.flatMap((hit) => (hit.owner ? [`${hit.owner.type}:${hit.owner.id}`] : []))),
          certification: count(hits.map((hit) => hit.certification)),
          quality: count(hits.map((hit) => hit.quality_status)),
          classification: count(hits.flatMap((hit) => hit.classifications as string[])),
        },
      });
    },
  },
  {
    // Seule la couche `iceberg` se synchronise ; elle n'existe pas encore dans le faux : le vrai la
    // crée alors (droit sur le locataire), une autre couche répond 400, une inconnue 404.
    method: 'POST',
    pattern: /^\/layers\/([^/]+)\/synchronization$/,
    operationId: 'synchronizeLayer',
    handle: (_request, [layer]) => {
      if (layer === 'iceberg') {
        st().syncCalls.push(layer);
        return ok('catalogsync', {
          layer: 'iceberg',
          status: 'completed',
          trigger: 'manual',
          started: NOW,
          finished: NOW,
          tables_seen: 2,
          tables_created: 1,
          tables_updated: 0,
          tables_unchanged: 1,
          tables_dropped: 0,
          fields_dropped: 1,
          truncated: false,
        });
      }
      if (Object.keys(CATALOG).some((key) => matches(key, layer!, 'id-')))
        return error(400, 'LAYER_NOT_SYNCHRONIZED', `Layer ${layer} is not synchronized with an engine`);
      return error(404, 'LAYER_NOT_FOUND', `Layer ${layer} doesn't exist`);
    },
  },
  {
    method: 'GET',
    pattern: /^\/glossary\/terms$/,
    operationId: 'findGlossaryTerms',
    handle: (request) => {
      const search = request.query.get('search')?.toLowerCase();
      const limit = Number(request.query.get('limit') ?? 100);
      const terms = st()
        .terms.filter(
          (term) =>
            !search ||
            [term.name, term.description, ...term.synonyms].some((value) =>
              value.toLowerCase().includes(search),
            ),
        )
        .sort((a, b) => a.name.localeCompare(b.name));
      return ok('glossaryterm', terms.slice(0, limit));
    },
  },
  {
    method: 'GET',
    pattern: /^\/glossary\/terms\/([^/]+)$/,
    operationId: 'findGlossaryTermById',
    handle: (_request, [termId]) => {
      const term = st().terms.find((item) => item.id === termId);
      return term
        ? ok('glossaryterm', term)
        : error(404, 'GLOSSARY_TERM_NOT_FOUND', `Term ${termId} doesn't exist`);
    },
  },
  {
    method: 'GET',
    pattern: /^\/glossary\/terms\/([^/]+)\/assets$/,
    operationId: 'findGlossaryTermAssets',
    handle: (_request, [termId]) => {
      if (!st().terms.some((item) => item.id === termId))
        return error(404, 'GLOSSARY_TERM_NOT_FOUND', `Term ${termId} doesn't exist`);
      const assets: Array<Record<string, unknown>> = [];
      for (const ref of allTables()) {
        const base = {
          layer_id: `id-${ref.layer}`,
          layer: ref.layer,
          database: ref.database,
          table: ref.table,
          ...(qualifiedName(ref) ? { qualified_name: qualifiedName(ref) } : {}),
        };
        if (governanceOf(ref).glossary_terms.includes(termId!)) assets.push({ kind: 'table', ...base });
        for (const field of ref.fields) {
          if (st().fields.get(`${ref.key}.${field}`)?.glossary_terms.includes(termId!))
            assets.push({ kind: 'field', ...base, field });
        }
      }
      return ok('glossaryterm', assets);
    },
  },
];
