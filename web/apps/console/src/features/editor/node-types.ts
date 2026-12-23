// SPDX-License-Identifier: Apache-2.0
import {
  ArrowDownAZIcon,
  ArrowDownToLineIcon,
  BracesIcon,
  CalculatorIcon,
  CalendarIcon,
  CalendarSearchIcon,
  ChartColumnIcon,
  CombineIcon,
  CopyCheckIcon,
  CopyMinusIcon,
  DatabaseIcon,
  DatabaseZapIcon,
  DicesIcon,
  FileJsonIcon,
  FileSpreadsheetIcon,
  FilterIcon,
  FilterXIcon,
  GlobeIcon,
  Grid3x3Icon,
  HardDriveDownloadIcon,
  HardDriveUploadIcon,
  LayersIcon,
  NetworkIcon,
  ListChecksIcon,
  ListEndIcon,
  ListOrderedIcon,
  PencilLineIcon,
  RegexIcon,
  Rows3Icon,
  ScanSearchIcon,
  ScissorsIcon,
  ServerCogIcon,
  ServerIcon,
  SigmaIcon,
  SnowflakeIcon,
  SparklesIcon,
  SplitIcon,
  TableIcon,
  TablePropertiesIcon,
  Table2Icon,
  TrashIcon,
  TypeIcon,
  WandIcon,
  type LucideIcon,
} from 'lucide-react';
import type { FieldSpec } from '@/components/patterns';

/**
 * Registry of the low-code editor nodes — **frozen here, for lack of a contract**.
 *
 * The `Graph` schema of `merged.yaml` has no field for nodes: no type catalog, no
 * parameters, not even `nodes`/`edges`. The legacy stored everything in `metadata.flow`, and the
 * palette lived in `low-code-ui`, a separate front end. This registry takes up the eight types the
 * console knew (i18n `editor.nodes.*` keys), plus, since 2026-09-28, one box per
 * preparation task of the engine (`lowcode/src/etl/dag/schemas/transforms.py` and the tasks
 * `order`, `distinct`, `rename`, `drop` which had none): this is a deliberate product choice,
 * not a reading of the contract. The day the contract exposes a catalog, this file disappears.
 *
 * Lot L07 (2026-10-11): the engine's connectors and `expect` task each have their box —
 * SQL read and write (five DBMSs), SFTP, HDFS, REST API, SAS, JSON, Iceberg, PostgreSQL CDC,
 * quality checks. Their conversion lives in `connectors.ts` (and `quality.ts` for `expect`).
 *
 * Same shape as `features/jobs/job-types.ts`: a registry, `FieldSpec`s, no `<input>`.
 */
export type NodeKind = 'source' | 'transform' | 'sink';

/**
 * Known parameters of a node. Closed union, not `string`: this is what guarantees that a
 * parameter always has its translated label (`editor.fields.<key>`) — a `t()` on a computed
 * key only compiles if the key is in the i18n catalog.
 */
export const NODE_PARAM_KEYS = [
  'path',
  'format',
  'structure',
  'condition',
  'columns',
  'on',
  'how',
  'groupBy',
  'aggregations',
  'mode',
  'partitionBy',
  // Preparation nodes (2026-09-28): one key per engine parameter.
  'sortBy',
  'oldName',
  'newName',
  'distinct',
  'n',
  'fraction',
  'seed',
  'output',
  'expression',
  'casts',
  'values',
  'index',
  'pivotColumn',
  'valueColumn',
  'aggregation',
  'pivotValues',
  'idColumns',
  'valueColumns',
  'variableColumn',
  'function',
  'orderBy',
  'column',
  'separator',
  'operation',
  'part',
  // Connectors and quality checks (lot L07, 2026-10-11).
  'dbms',
  'host',
  'port',
  'database',
  'schema',
  'table',
  'user',
  'password',
  'privateKey',
  'token',
  'sslMode',
  'hostKey',
  'encoding',
  'lines',
  'namenode',
  'httpPort',
  'rpcPort',
  'kerberos',
  'servicePrincipal',
  'baseUrl',
  'query',
  'recordsPath',
  'pagination',
  'pageParam',
  'pageStart',
  'sizeParam',
  'pageSize',
  'cursorPath',
  'maxPages',
  'auth',
  'header',
  'namespace',
  'keys',
  'slot',
  'publication',
  'create',
  'checks',
  // "Functions" lot (2026-10-27): sliding windows, ordered deduplication,
  // regular expressions, date parsing, discretization.
  'offset',
  'size',
  'pattern',
  'group',
  'replacement',
  'dateFormat',
  'edges',
  'labels',
  // Managed non-SQL stores (ADR 0120, 2026-11-14): the connector only carries the id of a project connection.
  'connection',
  'neo4jMode',
  'label',
  'relationship',
  'fromLabel',
  'fromKey',
  'toLabel',
  'toKey',
  'properties',
  'key',
  'sourceColumn',
  'targetColumn',
  'createConstraint',
  'collection',
  'indexName',
  'fields',
  'withVectors',
  'limit',
  'idColumn',
  'vectorColumn',
  'dimension',
  'distance',
  'metric',
  'vectorIndex',
  'replicationFactor',
  'payload',
  'writeMode',
  'batchSize',
] as const;
export type NodeParamKey = (typeof NODE_PARAM_KEYS)[number];
export type NodeParams = Partial<Record<NodeParamKey, string>>;

export const isNodeParamKey = (value: string): value is NodeParamKey =>
  (NODE_PARAM_KEYS as readonly string[]).includes(value);

export type NodeTypeId =
  | 'readS3'
  | 'readSql'
  | 'filter'
  | 'select'
  | 'join'
  | 'aggregate'
  | 'writeParquet'
  | 'writeTable'
  // Data preparation (2026-09-28): the engine tasks that had no box.
  | 'sort'
  | 'distinct'
  | 'rename'
  | 'drop'
  | 'union'
  | 'limit'
  | 'sample'
  | 'compute'
  | 'cast'
  | 'fillNull'
  | 'dropNull'
  | 'pivot'
  | 'unpivot'
  | 'window'
  | 'explode'
  | 'string'
  | 'datePart'
  // Connectors and quality checks (lot L07, 2026-10-11).
  | 'readSftp'
  | 'writeSftp'
  | 'readHdfs'
  | 'writeHdfs'
  | 'readHttp'
  | 'readSas'
  | 'readJson'
  | 'writeJson'
  | 'readIceberg'
  | 'writeIceberg'
  | 'readCdc'
  | 'expect'
  // Lot "functions" (2026-10-27).
  | 'deduplicate'
  | 'regex'
  | 'dateParse'
  | 'bin'
  // Managed non-SQL stores (ADR 0120, 2026-11-14): read and write per engine.
  | 'readNeo4j'
  | 'writeNeo4j'
  | 'readQdrant'
  | 'writeQdrant'
  | 'readMilvus'
  | 'writeMilvus'
  | 'readOpenSearch'
  | 'writeOpenSearch';

export type NodeTypeDescriptor = {
  id: NodeTypeId;
  kind: NodeKind;
  icon: LucideIcon;
  /** Parameters of the node, described — never rendered by hand. `t` comes from the screen. */
  fields: (t: (key: string) => string) => FieldSpec[];
  defaults: NodeParams;
};

const text = (
  name: NodeParamKey,
  t: (key: string) => string,
  wide = false,
  extra: Pick<FieldSpec, 'description' | 'placeholder'> = {},
): FieldSpec => ({
  name,
  kind: 'text',
  label: t(`editor.fields.${name}`),
  ...(wide ? { wide: true } : {}),
  ...extra,
});

/** Drop-down list: each value is an engine value, its label is translated. */
const choice = (name: NodeParamKey, t: (key: string) => string, values: readonly string[]): FieldSpec => ({
  name,
  kind: 'select',
  label: t(`editor.fields.${name}`),
  options: values.map((value) => ({ value, label: t(`editor.choices.${name}.${value}`) })),
});

/**
 * Drop-down list whose values are read as is (a date format `JJ/MM/AAAA`
 * has nothing to translate); the field help says what it means.
 */
const literalChoice = (
  name: NodeParamKey,
  t: (key: string) => string,
  values: readonly string[],
): FieldSpec => ({
  name,
  kind: 'select',
  label: t(`editor.fields.${name}`),
  description: t(`editor.fields.${name}Help`),
  options: values.map((value) => ({ value, label: value })),
});

/** Text field with its help (`editor.fields.<key>Help`): the expected syntax is stated. */
const helped = (name: NodeParamKey, t: (key: string) => string, placeholder: string, wide = true) =>
  text(name, t, wide, { description: t(`editor.fields.${name}Help`), placeholder });

export const WINDOW_FUNCTIONS = [
  'row_number',
  'rank',
  'dense_rank',
  'cumulative_sum',
  // 2026-10-27: offsets and sliding windows (in rows).
  'lag',
  'lead',
  'rolling_sum',
  'rolling_mean',
] as const;
/** Window functions that read a column; those that take an offset; a size. */
export const WINDOW_WITH_COLUMN = ['cumulative_sum', 'lag', 'lead', 'rolling_sum', 'rolling_mean'] as const;
export const WINDOW_WITH_OFFSET = ['lag', 'lead'] as const;
export const WINDOW_WITH_SIZE = ['rolling_sum', 'rolling_mean'] as const;
export const REGEX_OPERATIONS = ['extract', 'replace'] as const;
/** The engine's `DateFormat` (`schemas/enums.py`): closed list, displayed as is. */
export const DATE_FORMATS = [
  'DD/MM/YYYY',
  'DD-MM-YYYY',
  'DD.MM.YYYY',
  'MM/DD/YYYY',
  'YYYY-MM-DD',
  'YYYYMMDD',
  'DD/MM/YYYY HH:MM:SS',
  'YYYY-MM-DD HH:MM:SS',
  'YYYY-MM-DDTHH:MM:SS',
] as const;
export const PIVOT_AGGREGATIONS = ['sum', 'mean', 'min', 'max', 'count'] as const;
export const STRING_OPERATIONS = ['upper', 'lower', 'trim'] as const;
export const DATE_PARTS = ['year', 'quarter', 'month', 'day'] as const;
export const NULL_HANDLING = ['any', 'all'] as const;
export const YES_NO = ['false', 'true'] as const;

// Closed values of the engine (lot L07): `schemas/enums.py` and `codegen.py`.
/** The five DBMSs of `SQL_URL_PATTERN`: `<dbms>://<host>`. */
export const DBMS = ['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle'] as const;
export type Dbms = (typeof DBMS)[number];
/** `SslMode`; `default` = field absent from the DAG (driver default), never emitted. */
export const SSL_CHOICES = ['default', 'disable', 'require', 'verify'] as const;
export const SQL_WRITE_MODES = ['overwrite', 'append'] as const;
export const ICEBERG_WRITE_MODES = ['append', 'overwrite', 'merge'] as const;
/** Formats of a remote file (SFTP, HDFS): read, then write (`sas7bdat` is read-only). */
export const READ_FORMATS = ['csv', 'parquet', 'json', 'sas7bdat'] as const;
export const WRITE_FORMATS = ['csv', 'parquet', 'json'] as const;
/** `SasEncoding`. */
export const SAS_ENCODINGS = ['infer', 'utf-8', 'latin-1', 'cp1252'] as const;
export const PAGINATIONS = ['none', 'page', 'offset', 'cursor', 'link'] as const;
export const HTTP_AUTHS = ['none', 'bearer', 'basic', 'header'] as const;

const SECRET_PLACEHOLDER = '${secret:identifier}';

/** Secret reference: the field carries `${secret:<id>}`, never a value (debt 34). */
const secretRef = (name: NodeParamKey, t: (key: string) => string): FieldSpec =>
  text(name, t, true, { description: t(`editor.fields.${name}Help`), placeholder: SECRET_PLACEHOLDER });

/** Field visible only for certain values of another field. */
const when = (field: FieldSpec, name: NodeParamKey, values: readonly string[]): FieldSpec => ({
  ...field,
  visibleWhen: (current) => values.includes(String(current[name] ?? '')),
});

const structureField = (t: (key: string) => string) =>
  text('structure', t, true, {
    description: t('editor.fields.structureHelp'),
    placeholder: 'id:int64, nom:str, amount:double',
  });

/** SQL database: the fields of both a read and a write (`sql` connector, `jdbc` object). */
const sqlFields = (t: (key: string) => string): FieldSpec[] => [
  choice('dbms', t, DBMS),
  text('host', t, true, { placeholder: 'pg.example.internal' }),
  helped('port', t, '5432', false),
  helped('database', t, 'conso', false),
  helped('schema', t, 'public', false),
  text('table', t),
  text('user', t),
  secretRef('password', t),
  choice('sslMode', t, SSL_CHOICES),
];
const SQL_DEFAULTS: NodeParams = {
  dbms: 'postgresql',
  host: '',
  port: '',
  database: '',
  schema: '',
  table: '',
  user: '',
  password: '',
  sslMode: 'default',
};

/** SFTP: the host key fingerprint is mandatory, password OR private key. */
const sftpFields = (t: (key: string) => string): FieldSpec[] => [
  text('host', t, true, { placeholder: 'sftp.example.com' }),
  text('port', t),
  text('user', t),
  secretRef('password', t),
  secretRef('privateKey', t),
  helped('hostKey', t, 'SHA256:…'),
];
const SFTP_DEFAULTS: NodeParams = {
  host: '',
  port: '22',
  user: '',
  password: '',
  privateKey: '',
  hostKey: '',
};

const hdfsFields = (t: (key: string) => string): FieldSpec[] => [
  text('namenode', t, true, { placeholder: 'namenode.example.internal' }),
  text('httpPort', t),
  text('rpcPort', t),
  { ...choice('kerberos', t, YES_NO), description: t('editor.fields.kerberosHelp') },
  when(helped('user', t, 'hdfs', false), 'kerberos', ['false', '']),
  when(helped('servicePrincipal', t, 'nn/_HOST@EXAMPLE.COM'), 'kerberos', ['true']),
];
const HDFS_DEFAULTS: NodeParams = {
  namenode: '',
  httpPort: '9870',
  rpcPort: '8020',
  kerberos: 'false',
  user: '',
  servicePrincipal: '',
};

/** Path and format of a remote file; `encoding` for SAS, `lines` for JSON. */
const remoteFile = (t: (key: string) => string, formats: readonly string[]): FieldSpec[] => [
  helped('path', t, '/depot/normales.csv'),
  choice('format', t, formats),
  when(choice('encoding', t, SAS_ENCODINGS), 'format', ['sas7bdat']),
  when(choice('lines', t, YES_NO), 'format', ['json']),
];
const REMOTE_FILE_DEFAULTS: NodeParams = { path: '', format: 'csv', encoding: 'infer', lines: 'true' };

/** CDC `table`: `schema.table` (or `table`, `public` schema). */
const cdcTable = (t: (key: string) => string): FieldSpec =>
  text('table', t, false, { description: t('editor.fields.cdcTableHelp'), placeholder: 'public.clients' });

// ── Managed non-SQL stores (ADR 0120 §4): closed values of the engine (`schemas/enums.py`). ──
export const NEO4J_MODES = ['nodes', 'relationships'] as const;
export const QDRANT_DISTANCES = ['Cosine', 'Euclid', 'Dot'] as const;
export const QDRANT_WRITE_MODES = ['upsert', 'overwrite'] as const;
export const MILVUS_METRICS = ['COSINE', 'L2', 'IP'] as const;
export const MILVUS_INDEXES = ['AUTOINDEX', 'HNSW'] as const;
export const MILVUS_WRITE_MODES = ['upsert', 'insert', 'overwrite'] as const;
export const OPENSEARCH_WRITE_MODES = ['index', 'create', 'upsert'] as const;
/** Milvus read: `limit` ≤ 16,384 (the server's query window, `MILVUS_MAX_QUERY`). */
export const MILVUS_MAX_QUERY = 16_384;

/** The id (UUID) of a project connection — filled by the panel's "Connection", never a host or a secret. */
const connectionField = (t: (key: string) => string): FieldSpec =>
  text('connection', t, true, {
    description: t('editor.fields.connectionHelp'),
    placeholder: '00000000-0000-4000-8000-000000000000',
  });
const vectorStructure = (t: (key: string) => string) =>
  text('structure', t, true, {
    description: t('editor.fields.vectorStructureHelp'),
    placeholder: 'id:str, titre:str, vector:vector',
  });
const neo4jRelationship = (t: (key: string) => string): FieldSpec[] =>
  (['relationship', 'fromLabel', 'fromKey', 'toLabel', 'toKey'] as const).map((name) =>
    when(text(name, t), 'neo4jMode', ['relationships']),
  );
const writeModes = (t: (key: string) => string, values: readonly string[]): FieldSpec =>
  choice('writeMode', t, values);
const numberText = (name: NodeParamKey, t: (key: string) => string, placeholder: string) =>
  text(name, t, false, { description: t(`editor.fields.${name}Help`), placeholder });

const paginated = (field: FieldSpec, values: readonly string[]) => when(field, 'pagination', values);
const authenticated = (field: FieldSpec, values: readonly string[]) => when(field, 'auth', values);

export const NODE_TYPES: Record<NodeTypeId, NodeTypeDescriptor> = {
  readS3: {
    id: 'readS3',
    kind: 'source',
    icon: DatabaseIcon,
    // `structure`: columns and types of the source (the engine's `FileParams.structure`). The
    // catalog has no screen yet (C12): it is typed here, `column:type` separated by
    // commas, and `toDag` maps it to the engine's `SparkTypes`.
    fields: (t) => [
      text('path', t, true),
      text('format', t),
      text('structure', t, true, {
        description: t('editor.fields.structureHelp'),
        placeholder: 'code_insee_region:str, date:str, consommation:double',
      }),
    ],
    defaults: { path: 's3://', format: 'csv', structure: '' },
  },
  // SQL read (lot L07): five DBMSs, optional port, `ssl_mode`. The password is a
  // `${secret:<id>}` reference; the panel's "Connection" prefills these fields.
  readSql: {
    id: 'readSql',
    kind: 'source',
    icon: Table2Icon,
    fields: (t) => [...sqlFields(t), structureField(t)],
    defaults: { ...SQL_DEFAULTS, structure: '' },
  },
  filter: {
    id: 'filter',
    kind: 'transform',
    icon: FilterIcon,
    fields: (t) => [text('condition', t, true)],
    defaults: { condition: '' },
  },
  select: {
    id: 'select',
    kind: 'transform',
    icon: TablePropertiesIcon,
    fields: (t) => [text('columns', t, true)],
    defaults: { columns: '' },
  },
  join: {
    id: 'join',
    kind: 'transform',
    icon: CombineIcon,
    fields: (t) => [text('on', t, true), text('how', t)],
    defaults: { on: '', how: 'inner' },
  },
  aggregate: {
    id: 'aggregate',
    kind: 'transform',
    icon: SigmaIcon,
    fields: (t) => [text('groupBy', t, true), text('aggregations', t, true)],
    defaults: { groupBy: '', aggregations: '' },
  },
  writeParquet: {
    id: 'writeParquet',
    kind: 'sink',
    icon: ArrowDownToLineIcon,
    fields: (t) => [text('path', t, true), text('partitionBy', t), text('mode', t)],
    defaults: { path: 's3://', partitionBy: '', mode: 'overwrite' },
  },
  // SQL write: same fields as the read, and `mode` (overwrite or append).
  writeTable: {
    id: 'writeTable',
    kind: 'sink',
    icon: TableIcon,
    fields: (t) => [...sqlFields(t), choice('mode', t, SQL_WRITE_MODES)],
    defaults: { ...SQL_DEFAULTS, mode: 'overwrite' },
  },
  sort: {
    id: 'sort',
    kind: 'transform',
    icon: ArrowDownAZIcon,
    fields: (t) => [helped('sortBy', t, 'date desc, region')],
    defaults: { sortBy: '' },
  },
  distinct: {
    id: 'distinct',
    kind: 'transform',
    icon: CopyMinusIcon,
    fields: (t) => [helped('columns', t, 'region, date')],
    defaults: { columns: '' },
  },
  rename: {
    id: 'rename',
    kind: 'transform',
    icon: PencilLineIcon,
    fields: (t) => [text('oldName', t), text('newName', t)],
    defaults: { oldName: '', newName: '' },
  },
  drop: {
    id: 'drop',
    kind: 'transform',
    icon: TrashIcon,
    fields: (t) => [text('columns', t, true)],
    defaults: { columns: '' },
  },
  union: {
    id: 'union',
    kind: 'transform',
    icon: LayersIcon,
    fields: (t) => [choice('distinct', t, YES_NO)],
    defaults: { distinct: 'false' },
  },
  limit: {
    id: 'limit',
    kind: 'transform',
    icon: ListEndIcon,
    fields: (t) => [text('n', t)],
    defaults: { n: '100' },
  },
  sample: {
    id: 'sample',
    kind: 'transform',
    icon: DicesIcon,
    fields: (t) => [helped('fraction', t, '0.1', false), text('seed', t)],
    defaults: { fraction: '0.1', seed: '' },
  },
  compute: {
    id: 'compute',
    kind: 'transform',
    icon: CalculatorIcon,
    fields: (t) => [text('output', t, true), helped('expression', t, 'qte * (price + 1)')],
    defaults: { output: '', expression: '' },
  },
  cast: {
    id: 'cast',
    kind: 'transform',
    icon: TypeIcon,
    fields: (t) => [helped('casts', t, 'price:double, annee:int32')],
    defaults: { casts: '' },
  },
  fillNull: {
    id: 'fillNull',
    kind: 'transform',
    icon: WandIcon,
    fields: (t) => [helped('values', t, "qte = 0, comment = 'none'")],
    defaults: { values: '' },
  },
  dropNull: {
    id: 'dropNull',
    kind: 'transform',
    icon: FilterXIcon,
    fields: (t) => [text('columns', t, true), choice('how', t, NULL_HANDLING)],
    defaults: { columns: '', how: 'any' },
  },
  pivot: {
    id: 'pivot',
    kind: 'transform',
    icon: Grid3x3Icon,
    fields: (t) => [
      text('index', t, true),
      text('pivotColumn', t),
      text('valueColumn', t),
      choice('aggregation', t, PIVOT_AGGREGATIONS),
      helped('pivotValues', t, 'eolien, solaire, hydraulique'),
    ],
    defaults: { index: '', pivotColumn: '', valueColumn: '', aggregation: 'sum', pivotValues: '' },
  },
  unpivot: {
    id: 'unpivot',
    kind: 'transform',
    icon: Rows3Icon,
    fields: (t) => [
      text('idColumns', t, true),
      text('valueColumns', t, true),
      text('variableColumn', t),
      text('valueColumn', t),
    ],
    defaults: { idColumns: '', valueColumns: '', variableColumn: 'variable', valueColumn: 'value' },
  },
  window: {
    id: 'window',
    kind: 'transform',
    icon: ListOrderedIcon,
    fields: (t) => [
      choice('function', t, WINDOW_FUNCTIONS),
      text('partitionBy', t, true),
      helped('orderBy', t, 'date asc'),
      when(
        { ...text('column', t), description: t('editor.fields.columnHelp') },
        'function',
        WINDOW_WITH_COLUMN,
      ),
      when(helped('offset', t, '1', false), 'function', WINDOW_WITH_OFFSET),
      when(helped('size', t, '7', false), 'function', WINDOW_WITH_SIZE),
      text('output', t),
    ],
    defaults: {
      function: 'row_number',
      partitionBy: '',
      orderBy: '',
      column: '',
      offset: '1',
      size: '3',
      output: 'rank',
    },
  },
  explode: {
    id: 'explode',
    kind: 'transform',
    icon: SplitIcon,
    fields: (t) => [text('column', t), helped('separator', t, ',', false)],
    defaults: { column: '', separator: ',' },
  },
  string: {
    id: 'string',
    kind: 'transform',
    icon: ScissorsIcon,
    fields: (t) => [
      text('column', t),
      choice('operation', t, STRING_OPERATIONS),
      helped('output', t, '', false),
    ],
    defaults: { column: '', operation: 'upper', output: '' },
  },
  datePart: {
    id: 'datePart',
    kind: 'transform',
    icon: CalendarIcon,
    fields: (t) => [text('column', t), choice('part', t, DATE_PARTS), text('output', t)],
    defaults: { column: '', part: 'year', output: 'annee' },
  },
  // Lot "functions" (2026-10-27) : `lowcode/src/etl/dag/schemas/transforms.py`.
  deduplicate: {
    id: 'deduplicate',
    kind: 'transform',
    icon: CopyCheckIcon,
    // Own labels and help texts: `keys` and `orderBy` also serve Iceberg and the window.
    fields: (t) => [
      {
        ...text('keys', t, true, {
          description: t('editor.fields.deduplicateKeysHelp'),
          placeholder: 'client_id',
        }),
        label: t('editor.fields.deduplicateKeys'),
      },
      {
        ...text('orderBy', t, true, {
          description: t('editor.fields.deduplicateOrderHelp'),
          placeholder: 'date_maj desc',
        }),
        label: t('editor.fields.deduplicateOrder'),
      },
    ],
    defaults: { keys: '', orderBy: '' },
  },
  regex: {
    id: 'regex',
    kind: 'transform',
    icon: RegexIcon,
    fields: (t) => [
      text('column', t),
      choice('operation', t, REGEX_OPERATIONS),
      helped('pattern', t, '([0-9]{5})'),
      when(helped('group', t, '1', false), 'operation', ['extract']),
      when(helped('replacement', t, '', false), 'operation', ['replace']),
      helped('output', t, '', false),
    ],
    defaults: { column: '', operation: 'extract', pattern: '', group: '1', replacement: '', output: '' },
  },
  dateParse: {
    id: 'dateParse',
    kind: 'transform',
    icon: CalendarSearchIcon,
    fields: (t) => [
      text('column', t),
      literalChoice('dateFormat', t, DATE_FORMATS),
      helped('output', t, '', false),
    ],
    defaults: { column: '', dateFormat: 'DD/MM/YYYY', output: '' },
  },
  bin: {
    id: 'bin',
    kind: 'transform',
    icon: ChartColumnIcon,
    fields: (t) => [
      text('column', t),
      helped('edges', t, '0, 18, 65, 120'),
      helped('labels', t, 'mineur, active, senior'),
      text('output', t),
    ],
    defaults: { column: '', edges: '', labels: '', output: 'slice' },
  },
  readSftp: {
    id: 'readSftp',
    kind: 'source',
    icon: ServerIcon,
    fields: (t) => [...sftpFields(t), ...remoteFile(t, READ_FORMATS), structureField(t)],
    defaults: { ...SFTP_DEFAULTS, ...REMOTE_FILE_DEFAULTS, structure: '' },
  },
  writeSftp: {
    id: 'writeSftp',
    kind: 'sink',
    icon: ServerCogIcon,
    fields: (t) => [...sftpFields(t), ...remoteFile(t, WRITE_FORMATS)],
    defaults: { ...SFTP_DEFAULTS, ...REMOTE_FILE_DEFAULTS },
  },
  readHdfs: {
    id: 'readHdfs',
    kind: 'source',
    icon: HardDriveDownloadIcon,
    fields: (t) => [...hdfsFields(t), ...remoteFile(t, READ_FORMATS), structureField(t)],
    defaults: { ...HDFS_DEFAULTS, ...REMOTE_FILE_DEFAULTS, structure: '' },
  },
  writeHdfs: {
    id: 'writeHdfs',
    kind: 'sink',
    icon: HardDriveUploadIcon,
    fields: (t) => [...hdfsFields(t), ...remoteFile(t, WRITE_FORMATS)],
    defaults: { ...HDFS_DEFAULTS, ...REMOTE_FILE_DEFAULTS },
  },
  // REST API (read only): closed base_url, path, pagination, authentication by secret.
  readHttp: {
    id: 'readHttp',
    kind: 'source',
    icon: GlobeIcon,
    fields: (t) => [
      helped('baseUrl', t, 'https://api.example.com'),
      text('path', t, true, { placeholder: '/v1/measurements' }),
      helped('query', t, 'lang=fr&region=bretagne'),
      helped('recordsPath', t, 'data.items', false),
      text('maxPages', t),
      choice('pagination', t, PAGINATIONS),
      paginated(text('pageParam', t), ['page', 'offset', 'cursor']),
      paginated(helped('pageStart', t, '1', false), ['page']),
      paginated(text('sizeParam', t), ['page', 'offset']),
      paginated(text('pageSize', t), ['page', 'offset']),
      paginated(helped('cursorPath', t, 'meta.next', false), ['cursor']),
      choice('auth', t, HTTP_AUTHS),
      authenticated(helped('header', t, 'X-Api-Key', false), ['header']),
      authenticated(text('user', t), ['basic']),
      authenticated(secretRef('password', t), ['basic']),
      authenticated(secretRef('token', t), ['bearer', 'header']),
      structureField(t),
    ],
    defaults: {
      baseUrl: '',
      path: '/',
      query: '',
      recordsPath: '',
      maxPages: '100',
      pagination: 'none',
      pageParam: 'page',
      pageStart: '',
      sizeParam: '',
      pageSize: '',
      cursorPath: '',
      auth: 'none',
      header: '',
      user: '',
      password: '',
      token: '',
      structure: '',
    },
  },
  // S3 or local files of new formats; SFTP and HDFS read them through their own box.
  readSas: {
    id: 'readSas',
    kind: 'source',
    icon: FileSpreadsheetIcon,
    fields: (t) => [
      text('path', t, true, { placeholder: 's3://bucket/raw/survey.sas7bdat' }),
      choice('encoding', t, SAS_ENCODINGS),
      structureField(t),
    ],
    defaults: { path: 's3://', encoding: 'infer', structure: '' },
  },
  readJson: {
    id: 'readJson',
    kind: 'source',
    icon: FileJsonIcon,
    fields: (t) => [
      text('path', t, true, { placeholder: 's3://bucket/raw/events.jsonl' }),
      choice('lines', t, YES_NO),
      structureField(t),
    ],
    defaults: { path: 's3://', lines: 'true', structure: '' },
  },
  writeJson: {
    id: 'writeJson',
    kind: 'sink',
    icon: BracesIcon,
    fields: (t) => [
      text('path', t, true, { placeholder: 's3://bucket/curated/events' }),
      choice('lines', t, YES_NO),
    ],
    defaults: { path: 's3://', lines: 'true' },
  },
  // Iceberg: the tenant's table, through graal-api's REST facade (catalog outside the DAG).
  readIceberg: {
    id: 'readIceberg',
    kind: 'source',
    icon: SnowflakeIcon,
    fields: (t) => [text('table', t), helped('namespace', t, 't_energie_demo', false), structureField(t)],
    defaults: { table: '', namespace: '', structure: '' },
  },
  writeIceberg: {
    id: 'writeIceberg',
    kind: 'sink',
    icon: DatabaseIcon,
    fields: (t) => [
      text('table', t),
      helped('namespace', t, 't_energie_demo', false),
      choice('mode', t, ICEBERG_WRITE_MODES),
      when(helped('keys', t, 'id'), 'mode', ['merge']),
    ],
    defaults: { table: '', namespace: '', mode: 'append', keys: '' },
  },
  // PostgreSQL CDC: bounded logical replication of ONE table (micro-batch), columns `_op`, `_lsn`…
  readCdc: {
    id: 'readCdc',
    kind: 'source',
    icon: DatabaseZapIcon,
    fields: (t) => [
      text('host', t, true, { placeholder: 'pg.example.internal' }),
      helped('port', t, '5432', false),
      text('database', t),
      text('user', t),
      secretRef('password', t),
      cdcTable(t),
      text('slot', t),
      text('publication', t),
      choice('create', t, YES_NO),
      structureField(t),
    ],
    defaults: {
      host: '',
      port: '',
      database: '',
      user: '',
      password: '',
      table: '',
      slot: 'graal_slot',
      publication: 'graal_pub',
      create: 'true',
      structure: '',
    },
  },
  // Managed non-SQL stores (ADR 0120 §4): CLOSED forms (no Cypher, no DSL), the connector only carries
  // the id of the project connection; graal-api binds it to the job (`LOWCODE_CONN_<ID>_*`). Conversion:
  // `connectors.ts#datastoreTask`, reverse path `from-dag-connectors.ts`.
  readNeo4j: {
    id: 'readNeo4j',
    kind: 'source',
    icon: NetworkIcon,
    fields: (t) => [
      connectionField(t),
      text('database', t, false, { placeholder: 'neo4j' }),
      choice('neo4jMode', t, NEO4J_MODES),
      when(text('label', t), 'neo4jMode', ['nodes', '']),
      ...neo4jRelationship(t),
      helped('properties', t, 'id, nom'),
      numberText('limit', t, '1000'),
      structureField(t),
    ],
    defaults: {
      connection: '',
      database: 'neo4j',
      neo4jMode: 'nodes',
      label: '',
      relationship: '',
      fromLabel: '',
      fromKey: '',
      toLabel: '',
      toKey: '',
      properties: '',
      limit: '',
      structure: '',
    },
  },
  writeNeo4j: {
    id: 'writeNeo4j',
    kind: 'sink',
    icon: NetworkIcon,
    fields: (t) => [
      connectionField(t),
      text('database', t, false, { placeholder: 'neo4j' }),
      choice('neo4jMode', t, NEO4J_MODES),
      when(text('label', t), 'neo4jMode', ['nodes', '']),
      when(helped('key', t, 'id', false), 'neo4jMode', ['nodes', '']),
      ...neo4jRelationship(t),
      when(helped('sourceColumn', t, 'source', false), 'neo4jMode', ['relationships']),
      when(helped('targetColumn', t, 'target', false), 'neo4jMode', ['relationships']),
      helped('properties', t, 'nom, ville'),
      numberText('batchSize', t, '1000'),
      { ...choice('createConstraint', t, YES_NO), description: t('editor.fields.createConstraintHelp') },
    ],
    defaults: {
      connection: '',
      database: 'neo4j',
      neo4jMode: 'nodes',
      label: '',
      key: '',
      relationship: '',
      fromLabel: '',
      fromKey: '',
      toLabel: '',
      toKey: '',
      sourceColumn: '',
      targetColumn: '',
      properties: '',
      batchSize: '',
      createConstraint: 'false',
    },
  },
  readQdrant: {
    id: 'readQdrant',
    kind: 'source',
    icon: SparklesIcon,
    fields: (t) => [
      connectionField(t),
      text('collection', t),
      choice('withVectors', t, YES_NO),
      helped('fields', t, 'titre, meta.lang'),
      helped('condition', t, "lang == 'fr'"),
      numberText('limit', t, '1000'),
      text('idColumn', t),
      when(text('vectorColumn', t), 'withVectors', ['true']),
      vectorStructure(t),
    ],
    defaults: {
      connection: '',
      collection: '',
      withVectors: 'false',
      fields: '',
      condition: '',
      limit: '',
      idColumn: 'id',
      vectorColumn: 'vector',
      structure: '',
    },
  },
  writeQdrant: {
    id: 'writeQdrant',
    kind: 'sink',
    icon: SparklesIcon,
    fields: (t) => [
      connectionField(t),
      text('collection', t),
      text('idColumn', t),
      text('vectorColumn', t),
      numberText('dimension', t, '384'),
      literalChoice('distance', t, QDRANT_DISTANCES),
      numberText('replicationFactor', t, '2'),
      writeModes(t, QDRANT_WRITE_MODES),
      helped('payload', t, 'titre, lang'),
      numberText('batchSize', t, '256'),
    ],
    defaults: {
      connection: '',
      collection: '',
      idColumn: 'id',
      vectorColumn: 'vector',
      dimension: '',
      distance: 'Cosine',
      replicationFactor: '',
      writeMode: 'upsert',
      payload: '',
      batchSize: '',
    },
  },
  readMilvus: {
    id: 'readMilvus',
    kind: 'source',
    icon: SparklesIcon,
    fields: (t) => [
      connectionField(t),
      text('collection', t),
      helped('fields', t, 'id, titre'),
      helped('condition', t, "lang == 'fr'"),
      numberText('limit', t, '10000'),
      vectorStructure(t),
    ],
    defaults: { connection: '', collection: '', fields: '', condition: '', limit: '10000', structure: '' },
  },
  writeMilvus: {
    id: 'writeMilvus',
    kind: 'sink',
    icon: SparklesIcon,
    fields: (t) => [
      connectionField(t),
      text('collection', t),
      text('idColumn', t),
      text('vectorColumn', t),
      numberText('dimension', t, '384'),
      literalChoice('metric', t, MILVUS_METRICS),
      literalChoice('vectorIndex', t, MILVUS_INDEXES),
      writeModes(t, MILVUS_WRITE_MODES),
      numberText('batchSize', t, '500'),
    ],
    defaults: {
      connection: '',
      collection: '',
      idColumn: 'id',
      vectorColumn: 'vector',
      dimension: '',
      metric: 'COSINE',
      vectorIndex: 'AUTOINDEX',
      writeMode: 'upsert',
      batchSize: '',
    },
  },
  readOpenSearch: {
    id: 'readOpenSearch',
    kind: 'source',
    icon: ScanSearchIcon,
    fields: (t) => [
      connectionField(t),
      helped('indexName', t, 'documents', false),
      helped('fields', t, 'titre, meta.lang'),
      helped('condition', t, "lang == 'fr'"),
      numberText('limit', t, '1000'),
      helped('idColumn', t, 'doc_id', false),
      vectorStructure(t),
    ],
    defaults: {
      connection: '',
      indexName: '',
      fields: '',
      condition: '',
      limit: '',
      idColumn: '',
      structure: '',
    },
  },
  writeOpenSearch: {
    id: 'writeOpenSearch',
    kind: 'sink',
    icon: ScanSearchIcon,
    fields: (t) => [
      connectionField(t),
      helped('indexName', t, 'documents', false),
      helped('idColumn', t, 'id', false),
      writeModes(t, OPENSEARCH_WRITE_MODES),
      helped('vectorColumn', t, 'vector', false),
      numberText('dimension', t, '384'),
      numberText('batchSize', t, '500'),
    ],
    defaults: {
      connection: '',
      indexName: '',
      idColumn: '',
      writeMode: 'index',
      vectorColumn: '',
      dimension: '',
      batchSize: '',
    },
  },
  // Quality checks (`expect`): pass-through, one check per line (syntax: `quality.ts`).
  expect: {
    id: 'expect',
    kind: 'transform',
    icon: ListChecksIcon,
    fields: (t) => [
      {
        name: 'checks',
        kind: 'textarea',
        label: t('editor.fields.checks'),
        description: t('editor.fields.checksHelp'),
        placeholder:
          "not_null(id)\nunique(id)\nbetween(amount, min=0)\nregex(code, '^[0-9]{5}$', severity=warning)",
        rows: 6,
        wide: true,
      },
    ],
    defaults: { checks: '' },
  },
};

export const NODE_TYPE_IDS = Object.keys(NODE_TYPES) as NodeTypeId[];

export const isNodeTypeId = (value: unknown): value is NodeTypeId =>
  typeof value === 'string' && value in NODE_TYPES;

/**
 * The export languages offered by the "Export" button (`POST /code?download`). Polars and
 * DuckDB (2026-10-27): code generated and checked by the engine; a low-code job in these modes runs
 * in the `polars-duckdb` image (501 `runtime-image/polars-duckdb` as long as it is not set up).
 */
export const EXPORT_LANGUAGES = ['pyspark', 'pandas', 'polars', 'duckdb'] as const;
export type ExportLanguage = (typeof EXPORT_LANGUAGES)[number];
