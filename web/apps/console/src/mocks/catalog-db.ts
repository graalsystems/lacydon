// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of **catalog governance** (2026-10-19, contract 929e8437): glossary, and reads
 * derived from the tables of `data-db.ts` — faceted search, synchronization of a layer,
 * snapshots, statistics and preview of an Iceberg table. Shapes of the backend contract, validated
 * by `handlers.contract.test.ts` (cases in `handlers.contract.catalog.ts`).
 *
 * Deterministic: snapshots, statistics and preview rows come from the table name and the frozen
 * clock of the fixtures (`NOW`) — screenshots replay identically.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { CURRENT_USER } from './db';
import {
  dataDb,
  GLOSSARY_IDS,
  type MockField,
  type MockPrincipal,
  type MockTable,
  type MockTermRef,
} from './data-db';

const at = (days: number, minutes = 0) =>
  new Date(NOW.getTime() - days * 86_400_000 - minutes * 60_000).toISOString();

// --- glossary ----------------------------------------------------------------

export type MockGlossaryTerm = {
  id: string;
  name: string;
  description?: string;
  synonyms?: string[];
  owner?: MockPrincipal;
  created: string;
  updated: string;
};

const seedGlossary = (): MockGlossaryTerm[] => [
  {
    id: GLOSSARY_IDS.consumption,
    name: 'Consommation',
    description: 'Average electrical power drawn over a period, in MW (source RTE éCO2mix).',
    synonyms: ['conso', 'request'],
    owner: { type: 'user', id: 'usr_camille' },
    created: at(30),
    updated: at(4),
  },
  {
    id: GLOSSARY_IDS.region,
    name: 'Région',
    description: 'French administrative region, identified by its INSEE code.',
    synonyms: ['region INSEE code'],
    owner: { type: 'group', id: 'grp_data_team' },
    created: at(30),
    updated: at(30),
  },
  {
    id: GLOSSARY_IDS.deliveryPoint,
    name: 'Point de livraison',
    description: 'Unique identifier of a meter connected to the grid (PDL), personal data.',
    synonyms: ['PDL', 'PRM'],
    created: at(20),
    updated: at(20),
  },
];

// --- synchronisation ------------------------------------------------------------

export type MockSynchronization = {
  layer: string;
  status: 'never' | 'running' | 'queued' | 'completed' | 'failed' | 'disabled';
  trigger?: 'manual' | 'schedule' | 'run' | 'event';
  started?: string;
  finished?: string;
  tables_seen?: number;
  tables_created?: number;
  tables_updated?: number;
  tables_unchanged?: number;
  tables_dropped?: number;
  fields_dropped?: number;
  truncated?: boolean;
  error?: string;
};

const seedSynchronization = (): MockSynchronization => ({
  layer: 'iceberg',
  status: 'completed',
  trigger: 'schedule',
  started: at(0, 46),
  finished: at(0, 45),
  tables_seen: 3,
  tables_created: 0,
  tables_updated: 1,
  tables_unchanged: 2,
  tables_dropped: 0,
  fields_dropped: 0,
  truncated: false,
});

/** A maintenance of a lake table, as the contract serves it. */
export type MockMaintenance = {
  id: string;
  operations: string[];
  retention_days?: number;
  merge_below_mb?: number;
  state: 'queued' | 'running' | 'succeeded' | 'failed' | 'cancelled';
  requested_by: string;
  requested_at: string;
};

type State = {
  glossary: MockGlossaryTerm[];
  synchronization: MockSynchronization;
  maintenances: Map<string, MockMaintenance[]>;
  sequence: number;
};
const fresh = (): State => ({
  glossary: seedGlossary(),
  synchronization: seedSynchronization(),
  maintenances: new Map(),
  sequence: 0,
});
let state = fresh();

export function resetCatalogueDb(): void {
  state = fresh();
}

const TAG = /^[a-z0-9_.:-]{1,64}$/u;

export const catalogueDb = {
  // --- maintenance of a lake table ----------------------------------------
  maintenances: (table: string): MockMaintenance[] => state.maintenances.get(table) ?? [],
  requestMaintenance: (
    table: string,
    input: Pick<MockMaintenance, 'operations' | 'retention_days' | 'merge_below_mb'>,
  ): MockMaintenance | undefined => {
    const known = state.maintenances.get(table) ?? [];
    if (known.some((m) => m.state === 'queued' || m.state === 'running')) return undefined;
    state.sequence += 1;
    const created: MockMaintenance = {
      ...input,
      id: `mnt_${String(state.sequence).padStart(4, '0')}`,
      state: 'queued',
      requested_by: 'camille',
      requested_at: new Date().toISOString(),
    };
    state.maintenances.set(table, [created, ...known]);
    return created;
  },
  cancelMaintenance: (table: string, id: string): MockMaintenance | undefined => {
    const found = (state.maintenances.get(table) ?? []).find((m) => m.id === id);
    if (found?.state === 'queued') found.state = 'cancelled';
    return found;
  },

  // --- glossary ------------------------------------------------------------
  terms: (search: string | null, limit: number) => {
    const needle = (search ?? '').toLowerCase();
    return state.glossary
      .filter(
        (term) =>
          !needle ||
          term.name.toLowerCase().includes(needle) ||
          (term.description ?? '').toLowerCase().includes(needle) ||
          (term.synonyms ?? []).some((synonym) => synonym.toLowerCase().includes(needle)),
      )
      .sort((a, b) => a.name.localeCompare(b.name))
      .slice(0, limit);
  },
  term: (id: string) => state.glossary.find((term) => term.id === id),
  nameTaken: (name: string, except?: string) =>
    state.glossary.some((term) => term.id !== except && term.name.toLowerCase() === name.toLowerCase()),
  createTerm: (input: Partial<MockGlossaryTerm>): MockGlossaryTerm => {
    const now = new Date().toISOString();
    state.sequence += 1;
    const term: MockGlossaryTerm = {
      id: `gls_${String(state.sequence).padStart(4, '0')}`,
      name: String(input.name ?? '').trim(),
      ...(input.description ? { description: input.description } : {}),
      ...(input.synonyms?.length ? { synonyms: input.synonyms } : {}),
      ...(input.owner ? { owner: input.owner } : {}),
      created: now,
      updated: now,
    };
    state.glossary.push(term);
    return term;
  },
  deleteTerm: (id: string) => {
    state.glossary = state.glossary.filter((term) => term.id !== id);
    // "Its links to tables and columns go with it."
    const unlink = (entry: { glossary_terms?: MockTermRef[] }) => {
      if (!entry.glossary_terms) return;
      entry.glossary_terms = entry.glossary_terms.filter((ref) => ref.id !== id);
      if (entry.glossary_terms.length === 0) delete entry.glossary_terms;
    };
    dataDb.allTables().forEach(unlink);
    dataDb.allFields().forEach(unlink);
  },
  /** The tables and columns that carry the term (`GlossaryTermAsset`). */
  assets: (id: string) => {
    const layers = new Map(dataDb.layers().map((layer) => [layer.technical_name, layer.id]));
    const carries = (entry: { glossary_terms?: MockTermRef[] }) =>
      (entry.glossary_terms ?? []).some((ref) => ref.id === id);
    const tables = dataDb.allTables();
    const qualifiedOf = (layer: string, database: string, table: string) =>
      tables.find(
        (item) => item.layer === layer && item.database === database && item.technical_name === table,
      )?.qualified_name;
    return [
      ...tables.filter(carries).map((table) => ({
        kind: 'table' as const,
        layer_id: layers.get(table.layer) ?? table.layer,
        layer: table.layer,
        database: table.database,
        table: table.technical_name,
        ...(table.qualified_name ? { qualified_name: table.qualified_name } : {}),
      })),
      ...dataDb
        .allFields()
        .filter(carries)
        .map((field) => {
          const qualifiedName = qualifiedOf(field.layer, field.database, field.table);
          return {
            kind: 'field' as const,
            layer_id: layers.get(field.layer) ?? field.layer,
            layer: field.layer,
            database: field.database,
            table: field.table,
            field: field.technical_name,
            ...(qualifiedName ? { qualified_name: qualifiedName } : {}),
          };
        }),
    ];
  },

  /**
   * After a JSON Patch on a table or a column: what the server sets itself — the term NAMES
   * (the client writes the ids), `by`/`at` of a certification that changes status.
   * Returns an error code if the write is refused.
   */
  normalize: (
    entry: MockTable | MockField,
    before: { certification?: MockTable['certification'] },
  ): { code: string; reason: string } | undefined => {
    if (entry.tags) {
      if (entry.tags.length > 50 || entry.tags.some((tag) => !TAG.test(tag)))
        return {
          code: 'INVALID_TAG',
          reason: 'tags: lower case, [a-z0-9_.:-], 64 characters, 50 tags at most',
        };
    }
    if (entry.glossary_terms) {
      const refs: MockTermRef[] = [];
      for (const ref of entry.glossary_terms) {
        const term = state.glossary.find((item) => item.id === ref.id);
        if (!term)
          return { code: 'GLOSSARY_TERM_NOT_FOUND', reason: `Glossary term ${ref.id} doesn't exist` };
        if (!refs.some((item) => item.id === term.id)) refs.push({ id: term.id, name: term.name });
      }
      entry.glossary_terms = refs;
    }
    const table = entry as MockTable;
    if (table.certification && table.certification.status !== before.certification?.status) {
      table.certification.by = CURRENT_USER.username ?? 'camille.martin';
      table.certification.at = new Date().toISOString();
    }
    return undefined;
  },

  // --- synchronisation ------------------------------------------------------
  synchronization: () => state.synchronization,
  synchronize: (): MockSynchronization => {
    const tables = dataDb.allTables().filter((table) => table.layer === 'iceberg');
    const now = new Date().toISOString();
    state.synchronization = {
      layer: 'iceberg',
      status: 'completed',
      trigger: 'manual',
      started: now,
      finished: now,
      tables_seen: tables.filter((table) => table.status !== 'dropped').length,
      tables_created: 0,
      tables_updated: 0,
      tables_unchanged: tables.filter((table) => table.status !== 'dropped').length,
      tables_dropped: 0,
      fields_dropped: 0,
      truncated: false,
    };
    return state.synchronization;
  },
};

// --- search and facets --------------------------------------------------------------

export const FACETS = [
  'layer',
  'format',
  'tag',
  'owner',
  'certification',
  'quality',
  'classification',
] as const;
type Facet = (typeof FACETS)[number];
export type SearchParams = Partial<Record<Facet | 'search' | 'column', string>> & {
  include_dropped?: boolean;
};

export function searchParamsOf(url: URL): SearchParams {
  const params: SearchParams = {};
  for (const key of ['search', 'column', ...FACETS] as const) {
    const value = url.searchParams.get(key);
    if (value) params[key] = value;
  }
  if (url.searchParams.get('include_dropped') === 'true') params.include_dropped = true;
  return params;
}

const principalKey = (principal: MockPrincipal | undefined) =>
  principal ? `${principal.type}:${principal.id}` : undefined;
const qualityOf = (table: MockTable) => table.metadata?.['quality_status'] ?? 'unknown';
const certificationOf = (table: MockTable) => table.certification?.status ?? 'none';

type Candidate = { table: MockTable; fields: MockField[]; matched: string[] };

function candidates(params: SearchParams): Candidate[] {
  const needle = (params.search ?? '').toLowerCase();
  const column = (params.column ?? '').toLowerCase();
  const fieldsOf = (table: MockTable) =>
    dataDb
      .allFields()
      .filter(
        (field) =>
          field.layer === table.layer &&
          field.database === table.database &&
          field.table === table.technical_name,
      );
  return dataDb
    .allTables()
    .map((table): Candidate => {
      const fields = fieldsOf(table);
      const matched = fields
        .map((field) => field.technical_name)
        .filter(
          (name) =>
            (needle && name.toLowerCase().includes(needle)) ||
            (column && name.toLowerCase().includes(column)),
        );
      return { table, fields, matched: [...new Set(matched)] };
    })
    .filter(({ table, fields, matched }) => {
      if (!params.include_dropped && table.status === 'dropped') return false;
      if (
        needle &&
        !(
          table.technical_name.toLowerCase().includes(needle) ||
          (table.description ?? '').toLowerCase().includes(needle) ||
          (table.tags ?? []).some((tag) => tag.includes(needle)) ||
          (table.glossary_terms ?? []).some((term) => term.name.toLowerCase().includes(needle)) ||
          matched.length > 0
        )
      )
        return false;
      if (column && !fields.some((field) => field.technical_name.toLowerCase().includes(column)))
        return false;
      if (params.layer && table.layer !== params.layer) return false;
      if (params.format && table.format !== params.format) return false;
      if (params.tag && !(table.tags ?? []).includes(params.tag)) return false;
      if (params.owner && principalKey(table.owner) !== params.owner) return false;
      if (params.certification && certificationOf(table) !== params.certification) return false;
      if (params.quality && qualityOf(table) !== params.quality) return false;
      if (params.classification && !fields.some((field) => field.classification === params.classification))
        return false;
      return true;
    });
}

/** `TableSearchResult` of a table. */
function toResult({ table, fields, matched }: Candidate) {
  const layerId = dataDb.layers().find((layer) => layer.technical_name === table.layer)?.id ?? table.layer;
  const layer = dataDb.layer(table.layer);
  const databaseId = layer ? dataDb.database(layer, table.database)?.id : undefined;
  const classifications = [
    ...new Set(fields.map((field) => field.classification).filter(Boolean)),
  ] as string[];
  return {
    layer_id: layerId,
    layer: table.layer,
    database: table.database,
    table: table.technical_name,
    ...(table.description ? { description: table.description } : {}),
    matched_fields: matched,
    ...(table.metadata?.['quality_status'] ? { quality_status: table.metadata['quality_status'] } : {}),
    table_id: table.id,
    ...(databaseId ? { database_id: databaseId } : {}),
    ...(table.qualified_name ? { qualified_name: table.qualified_name } : {}),
    ...(table.format ? { format: table.format } : {}),
    status: table.status ?? 'active',
    ...(table.owner ? { owner: table.owner } : {}),
    certification: certificationOf(table),
    tags: table.tags ?? [],
    classifications,
  };
}

export function searchCatalog(params: SearchParams, limit: number) {
  return candidates(params).slice(0, limit).map(toResult);
}

export function catalogFacets(params: SearchParams) {
  const found = candidates(params);
  const count = (values: (string | undefined)[][]) => {
    const counts = new Map<string, number>();
    for (const list of values)
      for (const value of new Set(list.filter((item): item is string => Boolean(item))))
        counts.set(value, (counts.get(value) ?? 0) + 1);
    return [...counts.entries()]
      .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
      .map(([value, total]) => ({ value, count: total }));
  };
  return {
    total: found.length,
    facets: {
      layer: count(found.map(({ table }) => [table.layer])),
      format: count(found.map(({ table }) => [table.format])),
      tag: count(found.map(({ table }) => table.tags ?? [])),
      owner: count(found.map(({ table }) => [principalKey(table.owner)])),
      certification: count(found.map(({ table }) => [certificationOf(table)])),
      quality: count(found.map(({ table }) => [qualityOf(table)])),
      classification: count(found.map(({ fields }) => fields.map((field) => field.classification))),
    },
  };
}

// --- engine: snapshots, statistics, preview -------------------------------------------------

/** Number of commits of each Iceberg table of the seed (at least one). */
const COMMITS: Record<string, number> = {
  conso_temperature: 6,
  temperature_quotidienne: 3,
  meter_readings: 2,
};
const ROWS_PER_COMMIT: Record<string, number> = {
  conso_temperature: 48,
  temperature_quotidienne: 1_460,
  meter_readings: 120_000,
};
const BYTES_PER_ROW = 38;

/** A snapshot id: a 64-bit integer, as a string (like the contract). */
const snapshotId = (table: string, index: number) =>
  String(5_830_000_000_000_000_000n + BigInt(table.length) * 1_000_003n + BigInt(index) * 7_919n);

export function snapshotsOf(table: MockTable, limit: number) {
  const name = table.technical_name;
  const commits = COMMITS[name] ?? 1;
  const perCommit = ROWS_PER_COMMIT[name] ?? 100;
  let total = 0;
  let files = 0;
  const list = Array.from({ length: commits }, (_, index) => {
    // The 4th commit of conso_temperature rewrites a corrected month: `overwrite`, 4 rows replaced.
    const overwrite = name === 'conso_temperature' && index === 3;
    const added = overwrite ? 4 : perCommit;
    const deleted = overwrite ? 4 : 0;
    total += added - deleted;
    files += overwrite ? 0 : 2;
    return {
      snapshot_id: snapshotId(name, index),
      ...(index > 0 ? { parent_id: snapshotId(name, index - 1) } : {}),
      committed_at: at(commits - index - 1, 45 + index * 3),
      operation: overwrite ? 'overwrite' : 'append',
      current: index === commits - 1,
      schema_id: 0,
      summary: {
        added_records: added,
        deleted_records: deleted,
        total_records: total,
        added_files: overwrite ? 1 : 2,
        deleted_files: overwrite ? 1 : 0,
        total_files: files,
        added_size_bytes: added * BYTES_PER_ROW,
        removed_size_bytes: deleted * BYTES_PER_ROW,
        total_size_bytes: total * BYTES_PER_ROW + files * 1_024,
      },
    };
  });
  return list.reverse().slice(0, limit);
}

export function statisticsOf(table: MockTable) {
  const current = snapshotsOf(table, 1)[0]!;
  const fields = dataDb
    .allFields()
    .filter(
      (field) =>
        field.layer === table.layer &&
        field.database === table.database &&
        field.table === table.technical_name &&
        field.status !== 'dropped',
    )
    .sort((a, b) => (a.position ?? 0) - (b.position ?? 0));
  const rows = current.summary.total_records;
  const range: Record<string, [string, string]> = {
    code_insee_region: ['11', '84'],
    region: ['Bretagne', 'Île-de-France'],
    annee: ['2019', '2026'],
    month: ['1', '12'],
    consommation_mw: ['2810.5', '9874.25'],
    tmoy: ['-1.8', '24.6'],
    date: ['2019-01-01', '2026-08-30'],
    tmin: ['-9.4', '21.7'],
    tmax: ['2.1', '38.9'],
    date_releve: ['2026-01-01T00:00:00Z', '2026-10-18T23:30:00Z'],
    index_kwh: ['0', '184220'],
  };
  return {
    snapshot_id: current.snapshot_id,
    record_count: rows,
    file_count: current.summary.total_files,
    delete_file_count: 0,
    total_size_bytes: current.summary.total_size_bytes,
    partition_spec:
      table.technical_name === 'conso_temperature'
        ? [
            { name: 'annee', source_column: 'annee', transform: 'identity' },
            { name: 'code_insee_region_bucket', source_column: 'code_insee_region', transform: 'bucket[4]' },
          ]
        : table.technical_name === 'meter_readings'
          ? [{ name: 'date_releve_day', source_column: 'date_releve', transform: 'day' }]
          : [],
    sort_order:
      table.technical_name === 'conso_temperature'
        ? [
            {
              source_column: 'mois',
              transform: 'identity',
              direction: 'asc' as const,
              null_order: 'nulls-last' as const,
            },
          ]
        : [],
    columns: fields
      .map((field, index) => {
        const bounds = range[field.technical_name];
        const nullable = field.nullable !== false;
        return {
          name: field.technical_name,
          field_id: index + 1,
          value_count: rows,
          null_count: nullable ? Math.round(rows * 0.004) : 0,
          nan_count: field.type === 'double' ? 0 : undefined,
          ...(field.technical_name === 'code_insee_region' ? { distinct_count: 13 } : {}),
          ...(bounds ? { min: bounds[0], max: bounds[1] } : {}),
          size_bytes: rows * 6 + index * 97,
        };
      })
      .map((column) => {
        // `nan_count` makes sense only for a floating-point column: absent otherwise (no `undefined` in the JSON).
        const copy: Record<string, unknown> = { ...column };
        if (copy['nan_count'] === undefined) delete copy['nan_count'];
        return copy;
      }),
    files_scanned: current.summary.total_files,
    complete: true,
    computed_at: at(0, 44),
  };
}

const REGIONS: [string, string][] = [
  ['53', 'Bretagne'],
  ['44', 'Grand Est'],
  ['11', 'Île-de-France'],
  ['76', 'Occitanie'],
];

/** `TablePreview`: columns with Trino types, deterministic rows, contract `limit` (1 to 100). */
export function previewOf(table: MockTable, limit: number) {
  const fields = dataDb
    .allFields()
    .filter(
      (field) =>
        field.layer === table.layer &&
        field.database === table.database &&
        field.table === table.technical_name &&
        field.status !== 'dropped',
    )
    .sort((a, b) => (a.position ?? 0) - (b.position ?? 0));
  const total = table.technical_name === 'conso_temperature' ? 48 : 12;
  const value = (field: MockField, row: number): unknown => {
    const [code, region] = REGIONS[row % REGIONS.length]!;
    switch (field.technical_name) {
      case 'code_insee_region':
        return code;
      case 'region':
        return region;
      case 'annee':
        return 2025;
      case 'mois':
        return Math.floor(row / REGIONS.length) + 1;
      case 'consommation_mw':
        return Math.round((5_210.5 + row * 97.25) * 100) / 100;
      case 'tmoy':
        return Math.round((12.4 + (row % 7) * 0.8) * 10) / 10;
      case 'tmin':
        return Math.round((4.1 + (row % 5) * 0.6) * 10) / 10;
      case 'tmax':
        return Math.round((16.3 + (row % 5) * 0.9) * 10) / 10;
      case 'date':
        return `2025-01-${String((row % 28) + 1).padStart(2, '0')}`;
      case 'point_delivery':
        return `0912345678${String(row).padStart(4, '0')}`;
      case 'date_releve':
        return `2026-10-18 0${row % 10}:30:00.000000 UTC`;
      case 'index_kwh':
        return 18_400 + row * 37;
      default:
        return field.nullable === false ? '' : null;
    }
  };
  const count = Math.min(limit, total);
  return {
    qualified_name: table.qualified_name ?? table.technical_name,
    limit,
    columns: fields.map((field) => ({ name: field.technical_name, type: field.trino_type ?? field.type })),
    rows: Array.from({ length: count }, (_, row) => fields.map((field) => value(field, row))),
    truncated: total > count,
  };
}
