// SPDX-License-Identifier: Apache-2.0
/**
 * Registry of job types — replaces the legacy's 1,390-line `job-new.component.html`,
 * where the fields of all types coexisted in a single flat `FormGroup`, shown with `*ngIf`.
 *
 * Here: **one descriptor per type of registry §0** (`docs/porting/job-type-register.md`, the
 * 26 types — decision of 27/09: everything is to be finished). Each carries its zod schema, its declarative
 * fields and its projection to `Job.options`. Adding a type = adding an entry; no
 * screen changes.
 *
 * **Based on the contract.** Each descriptor names the `*Options` schema of
 * `backend/protocol/src/main/resources/merged.yaml` whose fields it emits (`contract`), and lists
 * what it emits without the contract describing it (`contractGaps`). Since lot L04 (2026-10-10), the nine
 * JVM, stream and Hadoop types (`hive`, `apachesqoop`, `apachehadoop`, `apachemapreduce`, `beam`,
 * `spring-batch`, `spring-cloud-data-flow`, `akka-data-pipeline`, `pulsar`) have their schema under the
 * `Options` discriminant; `job-types.test.ts` checks that each declared gap IS a gap of the contract.
 *
 * **Proven or not.** `proven` comes from registry §0 (`PROVEN_JOB_TYPES`). An unproven type stays
 * selectable, with the "coming soon" badge; the API answers `501 feature_disabled` at its creation,
 * and the wizard displays it as "feature unavailable", never as an error.
 */
import type { TFunction } from 'i18next';
import {
  BlocksIcon,
  BoxIcon,
  BrainCircuitIcon,
  CoffeeIcon,
  CpuIcon,
  DatabaseZapIcon,
  DatabaseIcon,
  FileCode2Icon,
  FlameIcon,
  GitBranchIcon,
  HardDriveUploadIcon,
  HammerIcon,
  LayersIcon,
  NetworkIcon,
  RadioTowerIcon,
  ScanSearchIcon,
  SnowflakeIcon,
  GitCompareArrowsIcon,
  RepeatIcon,
  ScrollTextIcon,
  ShipIcon,
  SigmaIcon,
  SquareFunctionIcon,
  TerminalIcon,
  TreesIcon,
  WavesIcon,
  WindIcon,
  WorkflowIcon,
  ZapIcon,
  type LucideIcon,
} from 'lucide-react';
import { z, type ZodType } from 'zod';
import {
  labelsField,
  labelsSchema,
  validateCron,
  type FieldKind,
  type FieldOption,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import { bindingsOf, type ConnectionBinding } from './connection-bindings';
import { sqoopConnectionProblems, type SqoopConnectionProblem } from './sqoop-connection';
import { JOB_TYPES, PROVEN_JOB_TYPES, type JobType } from './types';

export { JOB_TYPES };

/** Legacy default value, kept as long as `GET /instance-types` has not answered. */
export const DEFAULT_INSTANCE_TYPE = 'Standard_Development_D2_v1';

/**
 * Lists loaded from the API by the screen, injected into the descriptors.
 * `instanceTypes` ← `GET /instance-types` · `graphs` ← `GET /graphs` (type `lowcode`) ·
 * `connections` ← `GET /projects/{projectId}/connections`, relational databases only (type `apachesqoop`).
 */
export type JobTypeCatalogs = {
  instanceTypes: FieldOption[];
  graphs: FieldOption[];
  connections: FieldOption[];
  /** The .zip archives of Libraries (`GET /libraries`): value = key, label = name (type `sas`). */
  archives?: FieldOption[];
  /** The project's `http` connections (type `hadoop-assess`: ResourceManager, JobHistory, Oozie, Ranger). */
  httpConnections?: FieldOption[];
  /** The project's `hdfs` connections (type `hadoop-assess`: WebHDFS). */
  hdfsConnections?: FieldOption[];
  /** The project's `hive-metastore` connections (type `iceberg-migration`). */
  metastoreConnections?: FieldOption[];
  /**
   * ALL the project's connections, by their name: `options.connections` ("Network connections", the run's
   * network egress, `RunConnections` on the graal-api side), field of type `dlt` and of the editing of any job.
   */
  projectConnections?: FieldOption[];
};

/** Catalogs whose value is the id of a project CONNECTION: the Summary names it (rule 21). */
const CONNECTION_CATALOGS: ReadonlySet<keyof JobTypeCatalogs> = new Set([
  'connections',
  'httpConnections',
  'hdfsConnections',
  'metastoreConnections',
  'projectConnections',
]);

export const EMPTY_CATALOGS: JobTypeCatalogs = { instanceTypes: [], graphs: [], connections: [] };

/**
 * Value of the "none" choice of an optional selector (`emptyChoice`): a Radix `SelectItem`
 * rejects the empty value. It never goes to the API (`encode` removes it).
 */
export const NO_CHOICE = '__none__';

/**
 * Execution modes of a low-code graph. The legacy read them in `compatible_framework` of the
 * `Graph` — **this field does not exist in the `Graph` schema of the current contract** (checked on
 * `merged.yaml`). Frozen list until the contract exposes it; see the patterns' CLAUDE.md.
 * `polars` and `duckdb` (2026-10-27): launched in the `polars-duckdb` runtime image; as long as
 * graal-api does not have this image, the launch answers 501 `runtime-image/polars-duckdb`.
 */
export const LOWCODE_MODES = ['pyspark', 'pandas', 'polars', 'duckdb', 'java', 'flink', 'beam'] as const;

/**
 * Form key where the screen puts the DAG of the chosen graph (`toDag`) before sending: it is this,
 * and not the graph id, that `LowCodeOptions.definition` carries (an object in the contract, a
 * `JsonNode` in the backend, copied as is to `/code` by the `low-code.yaml.ftl` template).
 */
export const LOWCODE_DAG_KEY = 'definitionDag';

/** Groups of the selection wheel: 26 types do not read as one list. */
export const JOB_TYPE_GROUPS = ['essentials', 'data', 'distributed', 'ml', 'jvm'] as const;
export type JobTypeGroup = (typeof JOB_TYPE_GROUPS)[number];

export type JobTypeDescriptor = {
  type: JobType;
  icon: LucideIcon;
  group: JobTypeGroup;
  /** Registry §0: proven end to end. False → "coming soon" badge, the API answers 501. */
  proven: boolean;
  /** `*Options` schema of `merged.yaml` whose fields are emitted, `null` if the discriminant does not have this type. */
  contract: string | null;
  /** Option keys emitted here and absent from the contract (to add on the `backend/protocol` side). */
  contractGaps: readonly string[];
  /** Schema of the fields SPECIFIC to the type (the common fields are validated separately). */
  schema: ZodType;
  defaults: FormValues;
  fields: (t: TFunction, catalogs: JobTypeCatalogs) => FieldSpec[];
  /** Form values → the contract's `Job.options` (discriminant `type` included). */
  toOptions: (values: FormValues) => Record<string, unknown>;
  /** `Job.options` → form values ("Duplicate"). */
  fromOptions: (options: Record<string, unknown>) => FormValues;
  /**
   * The options of an EXISTING job, read (Summary tab) and edited (Definition tab) with the
   * same fields as the wizard. See `JobTypeEditor`.
   */
  editor: (options: Record<string, unknown>) => JobTypeEditor;
};

/**
 * Editing the options of an existing job (2026-11-04, Vincent's feedback: "the jobs' specific
 * definitions are not visible"). Same fields as the wizard's Options step, plus the override
 * image `docker_image` and `env` (common `Options` schema), minus what cannot be read back:
 *   - the DAG of a low-code job (`definition`) stays the one from creation (read, not edited again here);
 *   - an UNMODIFIED field is sent back identically (original value, byte for byte): a PATCH only
 *     touches what the user changed, and a value the server has already accepted is never
 *     re-validated by the console (image pattern, SAS path…);
 *   - the contract keys no field exposes (`init_steps`, `connections`, `credentials`…) are
 *     kept as is (`unedited`), and only read;
 *   - a sealed secret read back (`enc:v1:…`, key `password`, `secret`, `credentials`, `token`) is never
 *     displayed or erased: a secret field left empty keeps the saved value.
 */
export type JobTypeEditor = {
  /** Initial values of the fields (`fields`), `env` included. */
  values: FormValues;
  /** The editable fields, selectors completed with the current value if the catalog does not have it. */
  fields: (t: TFunction, catalogs: JobTypeCatalogs) => FieldSpec[];
  /** Rules of the MODIFIED fields (an untouched field is never rejected), cross rules included. */
  schema: ZodType;
  /** True if one of the type's fields has changed (the type-specific cross rules depend on it). */
  changed: (values: FormValues) => boolean;
  /** Values → complete `Job.options`: discriminant, unedited keys and sealed secrets kept. */
  toOptions: (values: FormValues) => Record<string, unknown>;
  /** Keys of `options` present and only read (no field edits them), except `type`. */
  unedited: string[];
  /** True if the bound connections (`BINDINGS_KEY`) have changed: their rules then only judge new content. */
  bindingsChanged: (values: FormValues) => boolean;
  /**
   * Fields whose value is the id of a project connection (or a list of ids): the
   * Summary shows them by their NAME, with a link (rule 21), never the raw id.
   */
  connectionFields: string[];
  /** The `options.connections` field ("Network connections"): the Summary adds the bound connections to it. */
  networkField: string | undefined;
};

/**
 * The BOUND connections (ADR 0109, `options.connection_bindings`): common to all types, like `env`.
 * The form carries `{connection_id, role, prefix}` ROWS under this flat key; a row without
 * connection or prefix is not emitted. The field (`connectionBindingsField`) and the cross rules (project
 * connections, `env`) are set by the screen, which has the connection list (`job-type-options.ts`).
 */
export const BINDINGS_KEY = 'connectionBindings';

/** `options` → field rows. */
export const bindingRows = (options: unknown): Record<string, string>[] =>
  bindingsOf(options).map((binding) => ({ ...binding }));

/** Field rows → the contract's `connection_bindings`; `undefined` without any binding. */
export function encodeBindings(value: unknown): ConnectionBinding[] | undefined {
  if (!Array.isArray(value)) return undefined;
  const bindings = value
    .filter((row): row is Record<string, unknown> => typeof row === 'object' && row !== null)
    .map((row) => ({
      connection_id: typeof row['connection_id'] === 'string' ? row['connection_id'].trim() : '',
      role: (typeof row['role'] === 'string' ? row['role'] : '') as ConnectionBinding['role'],
      prefix: typeof row['prefix'] === 'string' ? row['prefix'].trim() : '',
    }))
    .filter((binding) => binding.connection_id !== '' || binding.prefix !== '');
  return bindings.length > 0 ? bindings : undefined;
}

// --- declarative fields --------------------------------------------------------

/**
 * Encoding of a field to the contract:
 *   `text` string · `number` number · `lines` script (one line per entry) · `list` list of
 *   strings · `boolean` switch (emitted only if true) · `record` key/value table ·
 *   `file` `FileLibrary` `{type: 'file', key}` ·
 *   `files` list of `FileLibrary` · `dag` the DAG object put by the screen (`LOWCODE_DAG_KEY`).
 */
type Codec = 'text' | 'number' | 'boolean' | 'lines' | 'list' | 'record' | 'file' | 'files' | 'dag';

type OptionField = {
  /** Flat form key (shared between types: same key = same default, checked by test). */
  name: string;
  /** Key of `Job.options` in the contract; if absent, the field is composed by `compose` (e.g. Git repository). */
  option?: string;
  kind: FieldKind;
  codec: Codec;
  required?: boolean;
  /** Initial value; fields with the same name share the same one. */
  initial: unknown;
  min?: number;
  rows?: number;
  placeholder?: string;
  /** Translated example `jobs.fields.<placeholderKey>`, instead of `placeholder`. */
  placeholderKey?: string;
  /** Optional selector: first choice "none" (`NO_CHOICE`), label `jobs.fields.<emptyChoice>`. */
  emptyChoice?: string;
  /** i18n key `jobs.fields.<label>` (default: `name`). */
  label?: string;
  /** Help `jobs.fields.<help>` under the field. */
  help?: string;
  /** Selector: fed by an API catalog, or a frozen list (value = label). */
  catalog?: keyof JobTypeCatalogs;
  choices?: readonly string[];
  /** Translated labels of the `choices` (key `jobs.fields.<…>` per value); absent: the value itself. */
  choiceLabels?: Readonly<Record<string, string>>;
  /** Pattern of an acceptable value (`invalid` message). */
  pattern?: RegExp;
  /**
   * Field shown only if the condition is true (`FieldSpec.visibleWhen`): hidden, it is neither validated
   * nor emitted — when editing, a current value that a change hides is removed (language of a beam job).
   */
  visibleWhen?: (values: FormValues) => boolean;
};

type Refinement = { check: (values: FormValues) => boolean; path: string };

type TypeSpec = {
  type: JobType;
  icon: LucideIcon;
  group: JobTypeGroup;
  contract: string | null;
  contractGaps?: readonly string[];
  fields: OptionField[];
  /** Rule(s) that bear on several fields (e.g. maximum ≥ minimum). */
  refine?: Refinement | readonly Refinement[];
  /** Fixed options, without a field (e.g. `application_type`). */
  fixed?: Record<string, unknown>;
  /** Composition of options over several fields without `option` (e.g. the `GitLibrary` of a migration). */
  compose?: (values: FormValues) => Record<string, unknown>;
  decompose?: (options: Record<string, unknown>) => FormValues;
  /** Keys of `Job.options` that `compose` writes (the editor replaces them, it keeps the others). */
  composes?: readonly string[];
  /**
   * False: no `docker_image` field when editing — the type already carries its image (`docker`:
   * `options.image`), or declares `docker_image` itself in its fields (`dbt`).
   */
  imageOverride?: false;
};

const text = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0;

/**
 * Label `jobs.fields.<key>` of a declarative field. The key is computed: i18next's typing
 * cannot check it, `job-types.test.ts` does (each key exists in fr and in en).
 */
const fieldText = (t: TFunction, key: string): string =>
  (t as unknown as (path: string) => string)(`jobs.fields.${key}`);

export const requiredText = z.custom<string>(text, 'required');

const trimmed = (values: FormValues, key: string): string | undefined => {
  const value = values[key];
  return text(value) ? value.trim() : undefined;
};

const strings = (value: unknown): string[] =>
  Array.isArray(value) ? value.map(String).filter((item) => item.trim() !== '') : [];

/** Removes undefined keys: a `PATCH` must not write `null` where the legacy wrote nothing. */
const compact = (source: Record<string, unknown>): Record<string, unknown> =>
  Object.fromEntries(Object.entries(source).filter(([, value]) => value !== undefined));

function encode(field: OptionField, values: FormValues): unknown {
  const value = values[field.name];
  switch (field.codec) {
    case 'text':
      return field.emptyChoice && value === NO_CHOICE ? undefined : trimmed(values, field.name);
    case 'number':
      return typeof value === 'number' && Number.isFinite(value) ? value : undefined;
    case 'boolean':
      return value === true ? true : undefined;
    case 'lines':
    case 'list': {
      const items = strings(value);
      return items.length > 0 ? items : undefined;
    }
    case 'record': {
      if (typeof value !== 'object' || value === null || Array.isArray(value)) return undefined;
      const entries = Object.entries(value as Record<string, unknown>).filter(([key]) => key.trim() !== '');
      return entries.length > 0 ? Object.fromEntries(entries.map(([k, v]) => [k, String(v)])) : undefined;
    }
    case 'file': {
      const key = trimmed(values, field.name);
      return key ? { type: 'file', key } : undefined;
    }
    case 'files': {
      const keys = strings(value);
      return keys.length > 0 ? keys.map((key) => ({ type: 'file', key })) : undefined;
    }
    case 'dag': {
      const dag = values[LOWCODE_DAG_KEY];
      return typeof dag === 'object' && dag !== null ? dag : undefined;
    }
  }
}

function decode(field: OptionField, raw: unknown): unknown {
  switch (field.codec) {
    case 'text':
      return typeof raw === 'string' ? raw : undefined;
    case 'number':
      return typeof raw === 'number' ? raw : undefined;
    case 'boolean':
      return raw === true ? true : undefined;
    case 'lines':
    case 'list':
      return Array.isArray(raw) ? raw.map(String) : undefined;
    case 'record':
      return typeof raw === 'object' && raw !== null && !Array.isArray(raw)
        ? Object.fromEntries(Object.entries(raw as Record<string, unknown>).map(([k, v]) => [k, String(v)]))
        : undefined;
    case 'file':
      return typeof raw === 'object' && raw !== null ? (raw as { key?: unknown }).key : undefined;
    case 'files':
      return Array.isArray(raw)
        ? raw.map((item) => String((item as { key?: unknown } | null)?.key ?? '')).filter(Boolean)
        : undefined;
    case 'dag':
      // A DAG does not become a graph again: duplicating a low-code job asks for the graph again.
      return undefined;
  }
}

function fieldSchema(field: OptionField): ZodType | undefined {
  if (field.codec === 'number') {
    const min = field.min ?? 0;
    const valid = (value: unknown) => typeof value === 'number' && Number.isInteger(value) && value >= min;
    return field.required
      ? z.custom<number>(valid, 'positive')
      : z.custom<unknown>((value) => value === undefined || value === '' || valid(value), 'positive');
  }
  if (field.codec === 'lines' || field.codec === 'list' || field.codec === 'files') {
    return field.required ? z.custom<string[]>((value) => strings(value).length > 0, 'required') : undefined;
  }
  if (field.required && field.pattern) {
    const pattern = field.pattern;
    return z
      .custom<string>(text, 'required')
      .refine((value) => pattern.test(value.trim()), { message: 'invalid' });
  }
  if (field.required) return requiredText;
  if (field.pattern) {
    const pattern = field.pattern;
    return z.custom<unknown>((value) => !text(value) || pattern.test(value.trim()), 'invalid');
  }
  return undefined;
}

function refinementsOf(spec: TypeSpec): readonly Refinement[] {
  return spec.refine ? (Array.isArray(spec.refine) ? spec.refine : [spec.refine as Refinement]) : [];
}

/** A declarative field → the patterns' `FieldSpec`, translated labels and fed selector. */
function toFieldSpec(field: OptionField, t: TFunction, catalogs: JobTypeCatalogs): FieldSpec {
  const listed: FieldOption[] | undefined = field.catalog
    ? field.catalog === 'instanceTypes'
      ? instanceTypeOptions(catalogs)
      : (catalogs[field.catalog] ?? [])
    : field.choices?.map((choice) => {
        const key = field.choiceLabels?.[choice];
        return { value: choice, label: key ? fieldText(t, key) : choice };
      });
  const options =
    listed && field.emptyChoice
      ? [{ value: NO_CHOICE, label: fieldText(t, field.emptyChoice) }, ...listed]
      : listed;
  const placeholder = field.placeholderKey ? fieldText(t, field.placeholderKey) : field.placeholder;
  return {
    name: field.name,
    kind: field.kind,
    label: fieldText(t, field.label ?? field.name),
    ...(field.help ? { description: fieldText(t, field.help) } : {}),
    ...(field.required ? { required: true } : {}),
    ...(placeholder ? { placeholder } : {}),
    ...(field.min !== undefined ? { min: field.min } : {}),
    ...(field.rows !== undefined ? { rows: field.rows } : {}),
    ...(options ? { options } : {}),
    ...(field.visibleWhen ? { visibleWhen: field.visibleWhen } : {}),
  };
}

/** True if the field is shown for these values (no condition: always). */
const shown = (field: OptionField, values: FormValues): boolean =>
  !field.visibleWhen || field.visibleWhen(values);

/**
 * Option key whose value is a secret (sealed on write by graal-api, read back `enc:v1:…`):
 * `password` of a Git repository, `credentials` of an image, `secret`, `token`. `password_env` is not
 * one — it is the NAME of a job secret.
 */
export const SECRET_OPTION_KEY = /(?:^|_)(?:password|secret|credentials|token)$/iu;

/** True if `value` carries, at any depth, a value under a secret key. */
export function holdsSecret(value: unknown): boolean {
  if (Array.isArray(value)) return value.some(holdsSecret);
  if (typeof value !== 'object' || value === null) return false;
  return Object.entries(value as Record<string, unknown>).some(
    ([key, item]) =>
      (SECRET_OPTION_KEY.test(key) && item !== undefined && item !== null && item !== '') ||
      holdsSecret(item),
  );
}

const isPlainObject = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

/**
 * Puts back into `after` the secrets of `before` that it has lost: a secret field is never read back, so
 * leaving it empty means "keep", not "erase". Only the objects present on both sides.
 */
function keepSealedSecrets(before: unknown, after: Record<string, unknown>): Record<string, unknown> {
  if (!isPlainObject(before)) return after;
  const kept: Record<string, unknown> = { ...after };
  for (const [key, value] of Object.entries(before)) {
    if (SECRET_OPTION_KEY.test(key) && typeof value === 'string' && !(key in kept)) kept[key] = value;
    else if (isPlainObject(value) && isPlainObject(kept[key]))
      kept[key] = keepSealedSecrets(value, kept[key] as Record<string, unknown>);
  }
  return kept;
}

/** Comparable shape of a form value: empty (absent, '', [], [''], {}, "none") is a single one. */
function canonical(value: unknown): string {
  if (value === undefined || value === null || value === NO_CHOICE) return '';
  if (typeof value === 'string') return value.trim();
  if (Array.isArray(value)) {
    const items = value.map(String).filter((item) => item.trim() !== '');
    return items.length > 0 ? JSON.stringify(items) : '';
  }
  if (typeof value === 'object') {
    const entries = Object.entries(value as Record<string, unknown>).filter(([key]) => key.trim() !== '');
    return entries.length > 0 ? JSON.stringify(entries) : '';
  }
  return JSON.stringify(value);
}

/** `options.env`: the environment variables (`Options` schema common to all types). */
const ENV: OptionField = { name: 'env', option: 'env', kind: 'keyvalue', codec: 'record', initial: {} };

/**
 * `options.connections` (common `Options` schema, `RunConnections` on the graal-api side): the project connections
 * the run can REACH — its NetworkPolicy only opens to their hosts. One dropdown per entry, of the
 * project's connections by their name (Vincent's feedback of 2026-11-06: a field of ids). An editing
 * field for all types (like `docker_image`); `dlt` also carries it at creation (`dltConnections`).
 */
const NETWORK_CONNECTIONS: OptionField = {
  name: 'networkConnections',
  option: 'connections',
  kind: 'list',
  codec: 'list',
  initial: [],
  catalog: 'projectConnections',
  help: 'networkConnectionsHelp',
};

function editorOf(spec: TypeSpec, options: Record<string, unknown>): JobTypeEditor {
  // A low-code DAG is not edited again here (it comes from a graph, frozen at creation).
  const own = spec.fields.filter((field) => field.codec !== 'dag');
  const declared = new Set(own.flatMap((field) => (field.option ? [field.option] : [])));
  const fields = [
    ...own,
    ...(spec.imageOverride === false || declared.has('docker_image') ? [] : [DOCKER_IMAGE]),
    ...(declared.has('connections') ? [] : [NETWORK_CONNECTIONS]),
  ];
  const owned = new Set([
    'type',
    'env',
    'connection_bindings',
    ...fields.flatMap((field) => (field.option ? [field.option] : [])),
    ...(spec.composes ?? []),
    ...Object.keys(spec.fixed ?? {}),
  ]);
  const initial: FormValues = compact({
    ...Object.fromEntries(
      [...fields, ENV].flatMap((field) =>
        field.option ? [[field.name, decode(field, options[field.option])]] : [],
      ),
    ),
    ...spec.decompose?.(options),
  });
  for (const field of fields) {
    if (field.emptyChoice && initial[field.name] === undefined) initial[field.name] = NO_CHOICE;
  }
  if (initial[ENV.name] === undefined) initial[ENV.name] = {};
  initial[BINDINGS_KEY] = bindingRows(options);
  const bindingsChanged = (values: FormValues) =>
    JSON.stringify(encodeBindings(values[BINDINGS_KEY]) ?? []) !==
    JSON.stringify(encodeBindings(initial[BINDINGS_KEY]) ?? []);

  const changedField = (values: FormValues, field: OptionField) =>
    canonical(values[field.name]) !== canonical(initial[field.name]);
  const changed = (values: FormValues) => fields.some((field) => changedField(values, field));
  const refinements = refinementsOf(spec);

  const schema = z.custom<FormValues>().superRefine((values, context) => {
    for (const field of fields) {
      if (!changedField(values, field) || !shown(field, values)) continue;
      const result = fieldSchema(field)?.safeParse(values[field.name]);
      if (result && !result.success)
        context.addIssue({
          code: 'custom',
          path: [field.name],
          message: result.error.issues[0]?.message ?? 'invalid',
        });
    }
    if (!changed(values)) return;
    for (const rule of refinements) {
      if (!rule.check(values)) context.addIssue({ code: 'custom', path: [rule.path], message: 'invalid' });
    }
  });

  return {
    values: initial,
    changed,
    schema,
    unedited: Object.keys(options).filter((key) => !owned.has(key)),
    bindingsChanged,
    connectionFields: fields.flatMap((field) =>
      field.catalog && CONNECTION_CATALOGS.has(field.catalog) ? [field.name] : [],
    ),
    networkField: fields.find((field) => field.option === 'connections')?.name,
    fields: (t, catalogs) =>
      fields.map((field) => {
        const described = toFieldSpec(field, t, catalogs);
        const current = initial[field.name];
        // A current value absent from the catalog (instance type withdrawn, adapter written through the API)
        // is still offered under its value: an empty selector would make it disappear on sending.
        if (
          described.options &&
          typeof current === 'string' &&
          current !== '' &&
          !described.options.some((option) => option.value === current)
        )
          return { ...described, options: [...described.options, { value: current, label: current }] };
        if (field.kind === 'secret' && holdsSecret(options))
          return { ...described, description: fieldText(t, 'secretKept') };
        return described;
      }),
    toOptions: (values) => {
      const kept = Object.fromEntries(Object.entries(options).filter(([key]) => !owned.has(key)));
      // An untouched field goes back with the original value: no PATCH operation for it.
      // A field that a change has just hidden is removed (jar of a beam job switched to Python);
      // already hidden at opening, it goes back as is (no PATCH operation for it).
      const encoded = Object.fromEntries(
        [...fields, ENV].flatMap((field) =>
          field.option
            ? [
                [
                  field.option,
                  !shown(field, values)
                    ? shown(field, initial)
                      ? undefined
                      : options[field.option]
                    : changedField(values, field)
                      ? encode(field, values)
                      : options[field.option],
                ],
              ]
            : [],
        ),
      );
      const composedChanged = fields.some((field) => !field.option && changedField(values, field));
      const composed = composedChanged
        ? (spec.compose?.(values) ?? {})
        : Object.fromEntries((spec.composes ?? []).map((key) => [key, options[key]]));
      // Untouched bindings go back identically (no PATCH operation for them).
      const connection_bindings = bindingsChanged(values)
        ? encodeBindings(values[BINDINGS_KEY])
        : options['connection_bindings'];
      return keepSealedSecrets(
        options,
        compact({ ...kept, ...encoded, connection_bindings, ...composed, ...spec.fixed, type: spec.type }),
      );
    },
  };
}

function describe(spec: TypeSpec): JobTypeDescriptor {
  const shape = Object.fromEntries(
    spec.fields.flatMap((field) => {
      const schema = field.visibleWhen ? undefined : fieldSchema(field);
      return schema ? [[field.name, schema] as const] : [];
    }),
  );
  // A conditional field is only judged when shown (a jar is not required of a Python Beam pipeline).
  const conditional = spec.fields.filter((field) => field.visibleWhen && fieldSchema(field));
  // LOOSE object: a cross rule also reads fields without a schema of their own (optional `lines`, archive),
  // which a strict `z.object` would strip before it. Only the validation counts, the output is not read.
  let schema: ZodType = z.looseObject(shape).superRefine((values, context) => {
    for (const field of conditional) {
      if (!shown(field, values)) continue;
      const result = fieldSchema(field)?.safeParse(values[field.name]);
      if (result && !result.success)
        context.addIssue({
          code: 'custom',
          path: [field.name],
          message: result.error.issues[0]?.message ?? 'invalid',
        });
    }
  });
  for (const rule of refinementsOf(spec)) {
    schema = schema.refine((values) => rule.check(values as FormValues), {
      path: [rule.path],
      message: 'invalid',
    });
  }

  return {
    type: spec.type,
    icon: spec.icon,
    group: spec.group,
    proven: PROVEN_JOB_TYPES.includes(spec.type),
    contract: spec.contract,
    contractGaps: spec.contractGaps ?? [],
    schema,
    defaults: Object.fromEntries(spec.fields.map((field) => [field.name, field.initial])),
    fields: (t, catalogs) => spec.fields.map((field) => toFieldSpec(field, t, catalogs)),
    toOptions: (values) =>
      compact({
        type: spec.type,
        ...spec.fixed,
        ...Object.fromEntries(
          spec.fields.flatMap((field) =>
            field.option && shown(field, values) ? [[field.option, encode(field, values)]] : [],
          ),
        ),
        ...spec.compose?.(values),
      }),
    fromOptions: (options) =>
      compact({
        ...Object.fromEntries(
          spec.fields.flatMap((field) =>
            field.option ? [[field.name, decode(field, options[field.option])]] : [],
          ),
        ),
        ...spec.decompose?.(options),
      }),
    editor: (options) => editorOf(spec, options),
  };
}

const instanceTypeOptions = (catalogs: JobTypeCatalogs): FieldOption[] =>
  catalogs.instanceTypes.length > 0
    ? catalogs.instanceTypes
    : [{ value: DEFAULT_INSTANCE_TYPE, label: DEFAULT_INSTANCE_TYPE }];

// --- field building blocks, shared --------------------------------------------

/** An image reference: no space, a lowercase name, possibly a tag or a digest. */
const IMAGE_REFERENCE = /^[a-z0-9][a-zA-Z0-9._\-/:@]*$/u;
/**
 * `Options.docker_image` (common schema): the image of the main container, in place of the type's
 * (`RuntimeImageResolver`: authorized registry required). Empty: the platform's runtime image.
 * A wizard field for dbt (project shipped INSIDE the image, `project_dir`); an editing field for all.
 */
const DOCKER_IMAGE: OptionField = {
  name: 'dockerImage',
  option: 'docker_image',
  kind: 'text',
  codec: 'text',
  initial: '',
  placeholder: 'harbor.example.com/project/runtime:1.0.0',
  help: 'dockerImageHelp',
  pattern: IMAGE_REFERENCE,
};

const instance = (name: string, option: string): OptionField => ({
  name,
  option,
  kind: 'select',
  codec: 'text',
  required: true,
  initial: DEFAULT_INSTANCE_TYPE,
  catalog: 'instanceTypes',
});
const count = (name: string, option: string, initial: number): OptionField => ({
  name,
  option,
  kind: 'number',
  codec: 'number',
  required: true,
  min: 1,
  initial,
});
const INSTANCE = instance('instanceType', 'instance_type');
const MODULE: OptionField = {
  name: 'module',
  option: 'module',
  kind: 'text',
  codec: 'text',
  required: true,
  initial: '',
  placeholder: 'main',
  help: 'moduleHelp',
};
const MAIN_LIBRARY: OptionField = {
  name: 'mainLibrary',
  option: 'main_library',
  kind: 'text',
  codec: 'file',
  required: true,
  initial: '',
  help: 'mainLibraryHelp',
};
const MAIN_CLASS: OptionField = {
  name: 'mainClassName',
  option: 'main_class_name',
  kind: 'text',
  codec: 'text',
  initial: '',
  placeholder: 'com.example.Main',
};
/** The parameters of a notebook job: empty → `{}`, a JSON object → the object, anything else → `null` (rejected). */
function notebookParameters(values: FormValues): Record<string, unknown> | null {
  const raw = trimmed(values, 'notebookParameters');
  if (!raw) return {};
  try {
    const parsed: unknown = JSON.parse(raw);
    return typeof parsed === 'object' && parsed !== null && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null;
  } catch {
    return null;
  }
}
const REPLICAS = count('numberReplicas', 'number_replicas', 2);
/** Distributed training (ADR 0048): ALL members have the size of this instance type. */
const MEMBERS = { ...INSTANCE, help: 'memberInstanceTypeHelp' };
/** GPU (F4.3): the instance type must carry cards, the infrastructure must declare its GPU nodes. */
const GPU: OptionField = {
  name: 'gpu',
  option: 'gpu',
  kind: 'switch',
  codec: 'boolean',
  initial: false,
  help: 'gpuHelp',
};
const script = (label: string, help: string): OptionField => ({
  name: 'lines',
  option: 'lines',
  kind: 'script',
  codec: 'lines',
  required: true,
  initial: [''],
  rows: 10,
  label,
  help,
});
const command = (placeholder: string, help: string): OptionField => ({
  name: 'command',
  option: 'command',
  kind: 'text',
  codec: 'text',
  required: true,
  initial: '',
  placeholder,
  help,
});

/**
 * SAS project (ADR 0052): paths RELATIVE to the project — no leading `/`, no `..` segment, no `\\`,
 * no leading `-` — same rules as `SasPrograms.check` on the graal-api side (400 `INVALID_DEFINITION`).
 */
const SAS_PROJECT_DIR = /^(?![-/])(?!.*(?:^|\/)\.\.(?:\/|$))[^\\\s][^\\]*$/u;
const SAS_PROJECT_PATH = /^(?![-/])(?!.*(?:^|\/)\.\.(?:\/|$))[^\\]+\.sas$/iu;
/** `s3://<bucket>[/<prefix>]`: S3 bucket name (lowercase, 3 to 63 characters). */
const SAS_OUTPUT = /^s3:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](?:\/\S*)?$/u;
/**
 * dlt job (ADR 0110): the SAME rules as `DltPrograms.check` on the graal-api side (400 `INVALID_DEFINITION`) —
 * repository-relative paths in `[A-Za-z0-9._/-]` without a `..` segment, dotted module, `.py` file, pipeline name.
 */
const DLT_PATH = /^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,254}$/u;
const DLT_MODULE = /^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*){0,30}$/u;
const DLT_FILE = /^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,251}\.py$/u;
const DLT_PIPELINE = /^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$/u;
/**
 * Mark set by duplicating a sas job whose repository had a password: the value read back
 * is sealed with the key of THE OTHER job (`job:<id>:git-password`), graal-api would reject it (400) —
 * so it is never reused, the screen asks to type it again. A form value, not a field.
 */
export const SAS_PASSWORD_TO_REENTER = 'repositoryPasswordToReenter';
/**
 * SAS project: the .zip archives of Libraries, by their name. A key already chosen (duplicated job)
 * absent from the list is still offered, under its key.
 */
export function archiveOptions(libraries: FieldOption[], chosen: unknown): FieldOption[] {
  const zips = libraries.filter((item) => /\.zip$/iu.test(item.label));
  return typeof chosen === 'string' &&
    chosen !== '' &&
    chosen !== NO_CHOICE &&
    !zips.some((item) => item.value === chosen)
    ? [...zips, { value: chosen, label: chosen }]
    : zips;
}

const sasArchiveKey = (values: FormValues): string | undefined => {
  const key = trimmed(values, 'sasArchive');
  return key && key !== NO_CHOICE ? key : undefined;
};

/**
 * Turnkey Sqoop (ADR 0071): the project's data connection that provides `--connect`,
 * `--username` and the password. "None" keeps the old syntax (`--connect` + `password_env`).
 */
const SQOOP_CONNECTION: OptionField = {
  name: 'connectionId',
  option: 'connection_id',
  kind: 'select',
  codec: 'text',
  initial: NO_CHOICE,
  catalog: 'connections',
  emptyChoice: 'sqoopNoConnection',
  label: 'sqoopConnection',
  help: 'sqoopConnectionHelp',
};

/** The chosen connection of a Sqoop job (form values), `undefined` for "none". */
export function sqoopConnectionOf(values: FormValues): string | undefined {
  const value = trimmed(values, SQOOP_CONNECTION.name);
  return value && value !== NO_CHOICE ? value : undefined;
}

/**
 * Cross rules of a Sqoop job (`sqoop-connection.ts`), reported on the faulty field: the command line
 * (`command`) or the password secret (`passwordEnv`). The message is translated by the screen.
 */
export function sqoopFormProblems(values: FormValues): { path: string; problem: SqoopConnectionProblem }[] {
  return sqoopConnectionProblems({
    command: values['command'],
    connection_id: sqoopConnectionOf(values),
    password_env: values['passwordEnv'],
  }).map((problem) => ({
    path: problem === 'passwordEnvWithConnection' ? 'passwordEnv' : 'command',
    problem,
  }));
}

/** A source of a Hadoop assessment: a project connection, optional (ADR 0105, lot H6). */
const assessSource = (
  name: string,
  option: string,
  catalog: 'httpConnections' | 'hdfsConnections',
): OptionField => ({
  name,
  option,
  kind: 'select',
  codec: 'text',
  initial: NO_CHOICE,
  catalog,
  emptyChoice: 'assessNoSource',
  help: catalog === 'httpConnections' ? 'assessHttpSourceHelp' : 'assessHdfsSourceHelp',
});

/** One side of the comparator (ADR 0105, H8): the SAME shape as `Compare.SIDE` on the graal-api side. */
const COMPARE_SIDE =
  /^(?:(?:graal|hive):[A-Za-z0-9_]{1,128}\.[A-Za-z0-9_]{1,128}|(?:parquet|orc):s3a:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](?:\/[A-Za-z0-9._=/-]{0,1023})?)$/u;

const ASSESS_SOURCES = [
  'resourceManagerConnectionId',
  'jobHistoryConnectionId',
  'oozieConnectionId',
  'rangerConnectionId',
  'hdfsConnectionId',
] as const;

/** Dask and Ray: same schema in the contract (`DaskOptions` = `RayOptions`), same form. */
const clusterFields: OptionField[] = [
  { name: 'packageName', option: 'package_name', kind: 'text', codec: 'text', initial: '' },
  {
    name: 'moduleName',
    option: 'module_name',
    kind: 'text',
    codec: 'text',
    required: true,
    initial: '',
    placeholder: 'pipeline.main',
  },
  { name: 'functionName', option: 'function_name', kind: 'text', codec: 'text', initial: '' },
  count('numberWorkers', 'number_workers', 1),
  count('numberWorkersMax', 'number_workers_max', 2),
  instance('driverInstanceType', 'driver_instance_type'),
  instance('workerInstanceType', 'worker_instance_type'),
];
const workersMax = {
  check: (values: FormValues) =>
    typeof values['numberWorkers'] !== 'number' ||
    typeof values['numberWorkersMax'] !== 'number' ||
    values['numberWorkersMax'] >= values['numberWorkers'],
  path: 'numberWorkersMax',
};

/** `-D` properties of a JVM program (`JvmOptions.properties`). */
const PROPERTIES: OptionField = {
  name: 'properties',
  option: 'properties',
  kind: 'keyvalue',
  codec: 'record',
  initial: {},
};

/**
 * Generic JVM pod (registry §0, lot L04): jar and main class (empty = `java -jar`, the manifest),
 * `-D` properties, arguments in `parameters`.
 */
const jvmFields: OptionField[] = [MAIN_LIBRARY, MAIN_CLASS, PROPERTIES, INSTANCE];

/** The standalone Flink cluster of a run (flink, beam on FlinkRunner): 0 TaskManagers = local mode. */
const taskManagers = (initial: number, min: number): OptionField => ({
  name: 'numberTaskManagers',
  option: 'number_task_managers',
  kind: 'number',
  codec: 'number',
  min,
  initial,
  help: 'numberTaskManagersHelp',
});

/**
 * The standalone Spark cluster of a hive or apachesqoop run (ADR 0047, ADR 0105 lot H7): 0 or 1 executor =
 * local mode (one pod), from 2 the run's cluster. A field of its own (not spark's `numberExecutors`, required at 2):
 * a job created from the console stays local as long as nothing is asked.
 */
const SPARK_EXECUTORS: OptionField = {
  name: 'sparkExecutors',
  option: 'number_executors',
  kind: 'number',
  codec: 'number',
  min: 0,
  initial: 0,
  help: 'sparkExecutorsHelp',
};

/**
 * `beam` job (§3.22, 2026-11-09): `language` `java` (default: `main_library` jar, class, `-D` properties) or
 * `python` (`file`, relative to /workspace, OR `module`, launched by `python3 -m`). Same rules as
 * `JobManager.checkBeamLanguage` on the graal-api side (400 otherwise).
 */
const BEAM_JAVA = 'java';
const BEAM_PYTHON = 'python';
/** The language of a beam job read back (`BeamOptions.normalizedLanguage`: case and spaces ignored, empty = java). */
const beamLanguageOf = (raw: unknown): string => {
  const value = typeof raw === 'string' ? raw.trim().toLowerCase() : '';
  return value === '' ? BEAM_JAVA : value;
};
const beamPython = (values: FormValues): boolean => values['beamLanguage'] === BEAM_PYTHON;
const beamJava = (values: FormValues): boolean => !beamPython(values);
const beamByModule = (values: FormValues): boolean =>
  beamPython(values) && values['beamEntryPoint'] === 'module';
const beamByFile = (values: FormValues): boolean => beamPython(values) && !beamByModule(values);
const beamOnFlink = (values: FormValues): boolean => values['runner'] === 'flink';

/** The language: a form value, emitted by `compose` (`language: python` only). */
const BEAM_LANGUAGE: OptionField = {
  name: 'beamLanguage',
  kind: 'select',
  codec: 'text',
  required: true,
  initial: BEAM_JAVA,
  choices: [BEAM_JAVA, BEAM_PYTHON],
  choiceLabels: { [BEAM_JAVA]: 'beamLanguageJava', [BEAM_PYTHON]: 'beamLanguagePython' },
  help: 'beamLanguageHelp',
};
/** Python: the entry point, a file OR a module (only one of the two fields is shown, hence emitted). */
const BEAM_ENTRY_POINT: OptionField = {
  name: 'beamEntryPoint',
  kind: 'select',
  codec: 'text',
  required: true,
  initial: 'file',
  choices: ['file', 'module'],
  choiceLabels: { file: 'beamEntryPointFile', module: 'beamEntryPointModule' },
  visibleWhen: beamPython,
};
const BEAM_FILE: OptionField = {
  name: 'beamFile',
  option: 'file',
  kind: 'text',
  codec: 'text',
  required: true,
  initial: '',
  placeholder: 'pipelines/count.py',
  help: 'beamFileHelp',
  visibleWhen: beamByFile,
};
const BEAM_MODULE: OptionField = {
  name: 'beamModule',
  option: 'module',
  kind: 'text',
  codec: 'text',
  required: true,
  initial: '',
  placeholder: 'pipelines.count',
  help: 'beamModuleHelp',
  visibleWhen: beamByModule,
};

/** `PYTHON_MODULE` of graal-api: identifiers separated by dots. */
const BEAM_MODULE_PATTERN = /^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*$/u;

export type BeamProblem =
  'mainLibraryRequired' | 'fileRequired' | 'fileInvalid' | 'moduleRequired' | 'moduleInvalid';

/**
 * Rules of a beam job (form values), reported on the faulty field; the message is translated by
 * the screen (`jobs.wizard.beam.<problem>`). The fields of the other language, hidden, are not sent: there
 * is nothing to reject here.
 */
export function beamFormProblems(values: FormValues): { path: string; problem: BeamProblem }[] {
  if (beamJava(values))
    return trimmed(values, 'mainLibrary') ? [] : [{ path: 'mainLibrary', problem: 'mainLibraryRequired' }];
  if (beamByModule(values)) {
    const module = trimmed(values, BEAM_MODULE.name);
    if (!module) return [{ path: BEAM_MODULE.name, problem: 'moduleRequired' }];
    return BEAM_MODULE_PATTERN.test(module) ? [] : [{ path: BEAM_MODULE.name, problem: 'moduleInvalid' }];
  }
  const file = trimmed(values, BEAM_FILE.name);
  if (!file) return [{ path: BEAM_FILE.name, problem: 'fileRequired' }];
  // Relative to /workspace, without a ".." segment (same check as graal-api).
  return file.startsWith('/') || file.split('/').includes('..')
    ? [{ path: BEAM_FILE.name, problem: 'fileInvalid' }]
    : [];
}

// --- the 26 descriptors ------------------------------------------------------

const SPECS: TypeSpec[] = [
  // The four original ones.
  {
    type: 'python',
    icon: FileCode2Icon,
    group: 'essentials',
    contract: 'PythonOptions',
    fields: [MODULE, INSTANCE],
  },
  {
    type: 'bash',
    icon: TerminalIcon,
    group: 'essentials',
    contract: 'BashOptions',
    fields: [script('lines', 'linesHelp'), INSTANCE],
  },
  {
    type: 'spark',
    icon: FlameIcon,
    group: 'essentials',
    contract: 'SparkOptions',
    fields: [
      MAIN_LIBRARY,
      MAIN_CLASS,
      { name: 'pyFiles', option: 'py_files', kind: 'list', codec: 'files', initial: [] },
      { name: 'conf', option: 'conf', kind: 'keyvalue', codec: 'record', initial: {} },
      instance('driverInstanceType', 'driver_instance_type'),
      instance('executorInstanceType', 'executor_instance_type'),
      count('numberExecutors', 'number_executors', 2),
    ],
  },
  {
    type: 'lowcode',
    icon: WorkflowIcon,
    group: 'essentials',
    contract: 'LowCodeOptions',
    fields: [
      {
        name: 'definition',
        option: 'definition',
        kind: 'select',
        codec: 'dag',
        required: true,
        initial: '',
        catalog: 'graphs',
        help: 'definitionHelp',
      },
      {
        name: 'mode',
        option: 'mode',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: LOWCODE_MODES[0],
        choices: LOWCODE_MODES,
      },
      instance('executorInstanceType', 'executor_instance_type'),
      count('numberExecutors', 'number_executors', 2),
    ],
  },
  // Data.
  {
    type: 'dbt',
    icon: LayersIcon,
    group: 'data',
    contract: 'DbtOptions',
    fields: [
      command('dbt build --select marts', 'dbtCommandHelp'),
      {
        name: 'adapter',
        option: 'adapter',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: 'trino',
        // The adapters of the `dbt` image (DbtCommands.ADAPTERS); duckdb since 2026-11-04 (standalone project).
        choices: ['trino', 'postgres', 'duckdb'],
      },
      { name: 'target', option: 'target', kind: 'text', codec: 'text', initial: 'dev' },
      { name: 'profile', option: 'profile', kind: 'text', codec: 'text', initial: '', help: 'profileHelp' },
      // `DbtOptions.project_dir` (2026-10-21): the project is shipped INSIDE the image (`docker_image`), not
      // as a library. The two go together; empty, the project comes from the job's libraries.
      DOCKER_IMAGE,
      {
        name: 'projectDir',
        option: 'project_dir',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: '/opt/dbt/project',
        help: 'projectDirHelp',
        pattern: /^\S*$/u,
      },
      // git mode (#861): `options.repository`; `project_dir` and `profile` become relative to the repository.
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'dbtRepositoryUrl',
        help: 'dbtRepositoryUrlHelp',
        placeholder: 'https://git.example.com/data/dbt.git',
        pattern: /^https:\/\/\S+$/u,
      },
      {
        name: 'repositoryRevision',
        kind: 'text',
        codec: 'text',
        initial: 'main',
        label: 'sasRepositoryRevision',
      },
      {
        name: 'repositoryUsername',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryUsername',
      },
      {
        name: 'repositoryPassword',
        kind: 'secret',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryPassword',
        help: 'sasRepositoryPasswordHelp',
      },
      INSTANCE,
    ],
    refine: [
      {
        // Image: absolute path; git repository: relative, without "..".
        check: (values) => {
          const dir = trimmed(values, 'projectDir');
          if (!dir) return true;
          return trimmed(values, 'repositoryUrl')
            ? !dir.startsWith('/') && !dir.split('/').includes('..')
            : dir.startsWith('/');
        },
        path: 'projectDir',
      },
    ],
    composes: ['repository'],
    compose: (values) => {
      const url = trimmed(values, 'repositoryUrl');
      return {
        repository: url
          ? compact({
              type: 'git',
              url,
              revision: trimmed(values, 'repositoryRevision'),
              username: trimmed(values, 'repositoryUsername'),
              password: trimmed(values, 'repositoryPassword'),
            })
          : undefined,
      };
    },
    decompose: (options) => {
      const repository = (options['repository'] ?? {}) as Record<string, unknown>;
      const field = (key: string) =>
        typeof repository[key] === 'string' ? (repository[key] as string) : undefined;
      return compact({
        repositoryUrl: field('url'),
        repositoryRevision: field('revision'),
        repositoryUsername: field('username'),
        [SAS_PASSWORD_TO_REENTER]: field('password') ? true : undefined,
      });
    },
  },
  {
    type: 'hive',
    icon: DatabaseZapIcon,
    group: 'data',
    contract: 'HiveOptions',
    fields: [
      script('hiveQuery', 'hiveQueryHelp'),
      { name: 'conf', option: 'conf', kind: 'keyvalue', codec: 'record', initial: {} },
      INSTANCE,
      // ADR 0105, lot H7: from 2 executors, the HiveQL runs on the run's standalone Spark cluster.
      instance('executorInstanceType', 'executor_instance_type'),
      SPARK_EXECUTORS,
    ],
  },
  {
    type: 'database-migration',
    icon: GitBranchIcon,
    group: 'data',
    contract: 'DatabaseMigrationOptions',
    fields: [
      {
        name: 'datawarehouseId',
        option: 'datawarehouse_id',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        help: 'datawarehouseIdHelp',
      },
      // Three fields for a single `GitLibrary` (`repository`): composed by `compose`.
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        placeholder: 'https://git.example.com/data/migrations.git',
        pattern: /^(https:\/\/|ssh:\/\/|git@)\S+$/u,
      },
      { name: 'repositoryPath', kind: 'text', codec: 'text', initial: '', placeholder: 'changelog.yaml' },
      { name: 'repositoryRevision', kind: 'text', codec: 'text', initial: 'main' },
      INSTANCE,
    ],
    composes: ['repository'],
    compose: (values) => {
      const url = trimmed(values, 'repositoryUrl');
      if (!url) return {};
      return {
        repository: compact({
          type: 'git',
          url,
          path: trimmed(values, 'repositoryPath'),
          revision: trimmed(values, 'repositoryRevision'),
        }),
      };
    },
    decompose: (options) => {
      const repository = (options['repository'] ?? {}) as Record<string, unknown>;
      return compact({
        repositoryUrl: typeof repository['url'] === 'string' ? repository['url'] : undefined,
        repositoryPath: typeof repository['path'] === 'string' ? repository['path'] : undefined,
        repositoryRevision: typeof repository['revision'] === 'string' ? repository['revision'] : undefined,
      });
    },
  },
  {
    type: 'apachesqoop',
    icon: ZapIcon,
    group: 'data',
    contract: 'SqoopOptions',
    fields: [
      SQOOP_CONNECTION,
      { ...command('', 'sqoopCommandHelp'), placeholderKey: 'sqoopCommandPlaceholder' },
      {
        name: 'passwordEnv',
        option: 'password_env',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'PG_PASSWORD',
        help: 'passwordEnvHelp',
        pattern: /^[A-Za-z_][A-Za-z0-9_]*$/u,
      },
      INSTANCE,
      // ADR 0105, lot H7: distributed from 2 executors, for an import into Iceberg (--hive-import) only.
      instance('executorInstanceType', 'executor_instance_type'),
      SPARK_EXECUTORS,
    ],
  },
  {
    type: 'knime',
    icon: BlocksIcon,
    group: 'data',
    contract: 'KnimeOptions',
    fields: [
      {
        name: 'workflow',
        option: 'workflow',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        help: 'knimeWorkflowHelp',
      },
      {
        name: 'archive',
        option: 'archive',
        kind: 'text',
        codec: 'file',
        required: true,
        initial: '',
        help: 'archiveHelp',
      },
      { name: 'preferences', option: 'preferences', kind: 'list', codec: 'list', initial: [] },
      INSTANCE,
    ],
  },
  {
    type: 'airflow',
    icon: WindIcon,
    group: 'data',
    contract: 'AirflowOptions',
    fields: [
      {
        name: 'dagId',
        option: 'dag_id',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        placeholder: 'conso_daily',
      },
      INSTANCE,
    ],
  },
  // ADR 0105, lot H6: reads the customer's Hadoop fleet (GET only); at least one source.
  {
    type: 'hadoop-assess',
    icon: ScanSearchIcon,
    group: 'data',
    contract: 'HadoopAssessOptions',
    fields: [
      assessSource('resourceManagerConnectionId', 'resource_manager_connection_id', 'httpConnections'),
      assessSource('jobHistoryConnectionId', 'job_history_connection_id', 'httpConnections'),
      assessSource('oozieConnectionId', 'oozie_connection_id', 'httpConnections'),
      assessSource('rangerConnectionId', 'ranger_connection_id', 'httpConnections'),
      assessSource('hdfsConnectionId', 'hdfs_connection_id', 'hdfsConnections'),
      {
        name: 'hdfsPaths',
        option: 'hdfs_paths',
        kind: 'list',
        codec: 'list',
        initial: [],
        help: 'hdfsPathsHelp',
      },
      { ...count('windowDays', 'window_days', 30), help: 'windowDaysHelp' },
      { ...count('maxApplications', 'max_applications', 1000), help: 'maxApplicationsHelp' },
      INSTANCE,
    ],
    refine: {
      check: (values) =>
        ASSESS_SOURCES.some((name) => {
          const value = values[name];
          return typeof value === 'string' && value !== '' && value !== NO_CHOICE;
        }),
      path: 'resourceManagerConnectionId',
    },
  },
  // ADR 0105, lot H4: Hive tables → Iceberg; `migrate` writes on the customer's side, hence `allow_migrate`.
  {
    type: 'iceberg-migration',
    icon: SnowflakeIcon,
    group: 'data',
    contract: 'IcebergMigrationOptions',
    fields: [
      {
        name: 'migrationMetastoreConnectionId',
        option: 'metastore_connection_id',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: '',
        catalog: 'metastoreConnections',
        label: 'metastoreConnectionId',
        help: 'migrationMetastoreHelp',
      },
      {
        name: 'migrationHdfsConnectionId',
        option: 'hdfs_connection_id',
        kind: 'select',
        codec: 'text',
        initial: NO_CHOICE,
        catalog: 'hdfsConnections',
        emptyChoice: 'assessNoSource',
        label: 'hdfsConnectionId',
        help: 'migrationHdfsHelp',
      },
      {
        name: 'migrationTables',
        option: 'tables',
        kind: 'list',
        codec: 'list',
        required: true,
        initial: [],
        help: 'migrationTablesHelp',
      },
      {
        name: 'migrationAction',
        option: 'action',
        kind: 'select',
        codec: 'text',
        initial: 'copy',
        choices: ['copy', 'snapshot', 'add_files', 'migrate'],
        help: 'migrationActionHelp',
      },
      {
        name: 'migrationAllowMigrate',
        option: 'allow_migrate',
        kind: 'switch',
        codec: 'boolean',
        initial: false,
        help: 'migrationAllowMigrateHelp',
      },
      INSTANCE,
    ],
    refine: {
      check: (values) => values['migrationAction'] !== 'migrate' || values['migrationAllowMigrate'] === true,
      path: 'migrationAllowMigrate',
    },
  },
  // ADR 0105, lot H10: MirrorMaker 2 from one Kafka stream (external or managed) to another, during a bounded
  // window.
  {
    type: 'kafka-mirror',
    icon: RepeatIcon,
    group: 'data',
    contract: 'KafkaMirrorOptions',
    fields: [
      {
        name: 'mirrorSourceStreamId',
        option: 'source_stream_id',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        help: 'mirrorStreamHelp',
      },
      {
        name: 'mirrorTargetStreamId',
        option: 'target_stream_id',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        help: 'mirrorStreamHelp',
      },
      {
        name: 'mirrorTopics',
        option: 'topics',
        kind: 'list',
        codec: 'list',
        required: true,
        initial: [],
        help: 'mirrorTopicsHelp',
      },
      {
        name: 'mirrorSourcePasswordEnv',
        option: 'source_password_env',
        kind: 'text',
        codec: 'text',
        initial: '',
        pattern: /^[A-Za-z_][A-Za-z0-9_]{0,127}$/u,
        help: 'mirrorPasswordEnvHelp',
      },
      {
        name: 'mirrorTargetPasswordEnv',
        option: 'target_password_env',
        kind: 'text',
        codec: 'text',
        initial: '',
        pattern: /^[A-Za-z_][A-Za-z0-9_]{0,127}$/u,
        help: 'mirrorPasswordEnvHelp',
      },
      INSTANCE,
    ],
  },
  // ADR 0105, lot H8: double-run comparator (the customer's Hive against graal's Iceberg), verdict in the results.
  {
    type: 'compare',
    icon: GitCompareArrowsIcon,
    group: 'data',
    contract: 'CompareOptions',
    fields: [
      {
        name: 'compareLeft',
        option: 'left',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        pattern: COMPARE_SIDE,
        help: 'compareSideHelp',
      },
      {
        name: 'compareRight',
        option: 'right',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        pattern: COMPARE_SIDE,
        help: 'compareSideHelp',
      },
      {
        name: 'compareKeys',
        option: 'keys',
        kind: 'list',
        codec: 'list',
        initial: [],
        help: 'compareKeysHelp',
      },
      {
        name: 'compareMetastoreConnectionId',
        option: 'metastore_connection_id',
        kind: 'select',
        codec: 'text',
        initial: NO_CHOICE,
        catalog: 'metastoreConnections',
        emptyChoice: 'assessNoSource',
        label: 'metastoreConnectionId',
        help: 'compareMetastoreHelp',
      },
      {
        name: 'compareHdfsConnectionId',
        option: 'hdfs_connection_id',
        kind: 'select',
        codec: 'text',
        initial: NO_CHOICE,
        catalog: 'hdfsConnections',
        emptyChoice: 'assessNoSource',
        label: 'hdfsConnectionId',
        help: 'compareHdfsHelp',
      },
      {
        name: 'compareFailOnDifference',
        option: 'fail_on_difference',
        kind: 'switch',
        codec: 'boolean',
        initial: false,
        help: 'compareFailOnDifferenceHelp',
      },
      INSTANCE,
    ],
    refine: {
      check: (values) => {
        const hive = [values['compareLeft'], values['compareRight']].some(
          (side) => typeof side === 'string' && side.startsWith('hive:'),
        );
        const metastore = values['compareMetastoreConnectionId'];
        return !hive || (typeof metastore === 'string' && metastore !== '' && metastore !== NO_CHOICE);
      },
      path: 'compareMetastoreConnectionId',
    },
  },
  // ADR 0105, lot H3: distcp of HDFS directories to a project bucket, then verification.
  {
    type: 'hdfs-copy',
    icon: HardDriveUploadIcon,
    group: 'data',
    contract: 'HdfsCopyOptions',
    fields: [
      {
        name: 'copyHdfsConnectionId',
        option: 'hdfs_connection_id',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: '',
        catalog: 'hdfsConnections',
        label: 'hdfsConnectionId',
        help: 'copyHdfsConnectionHelp',
      },
      {
        name: 'copySources',
        option: 'sources',
        kind: 'list',
        codec: 'list',
        required: true,
        initial: [],
        help: 'copySourcesHelp',
      },
      {
        name: 'copyTarget',
        option: 'target',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        placeholder: 's3a://lake-project/hdfs',
        pattern: /^s3a:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](\/\S*)?$/u,
        help: 'copyTargetHelp',
      },
      {
        name: 'copyOverwrite',
        option: 'overwrite',
        kind: 'switch',
        codec: 'boolean',
        initial: false,
        help: 'copyOverwriteHelp',
      },
      {
        name: 'copyVerify',
        option: 'verify',
        kind: 'switch',
        codec: 'boolean',
        initial: true,
        help: 'copyVerifyHelp',
      },
      INSTANCE,
    ],
  },
  // F3.3 (lot L05): a READ executed by graal-api on a warehouse, result as a file or a table.
  {
    type: 'sql',
    icon: DatabaseIcon,
    group: 'data',
    contract: 'SqlOptions',
    fields: [
      {
        name: 'datawarehouseId',
        option: 'datawarehouse_id',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        help: 'sqlDatawarehouseIdHelp',
      },
      {
        name: 'statement',
        option: 'statement',
        kind: 'textarea',
        codec: 'text',
        required: true,
        initial: '',
        rows: 8,
        placeholder: 'SELECT region, count(*) FROM conso GROUP BY region',
        help: 'statementHelp',
      },
      {
        name: 'output',
        option: 'output',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: 'file',
        choices: ['file', 'table'],
      },
      {
        name: 'table',
        option: 'table',
        kind: 'text',
        codec: 'text',
        initial: '',
        pattern: /^[a-z_][a-z0-9_]{0,62}$/,
        help: 'sqlTableHelp',
      },
      {
        name: 'sqlMode',
        option: 'mode',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: 'create',
        choices: ['create', 'replace'],
        label: 'sqlMode',
      },
      {
        name: 'format',
        option: 'format',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: 'csv',
        choices: ['csv', 'json'],
      },
      { name: 'path', option: 'path', kind: 'text', codec: 'text', initial: '', help: 'sqlPathHelp' },
    ],
    refine: {
      check: (values) =>
        values['output'] !== 'table' ||
        (typeof values['table'] === 'string' && values['table'].trim() !== ''),
      path: 'table',
    },
  },
  {
    type: 'sas',
    icon: ScrollTextIcon,
    group: 'data',
    contract: 'SASOptions',
    fields: [
      // Optional with a main program: executed BEFORE it (autoexec: %LET, OPTIONS, LIBNAME).
      { ...script('sasProgram', 'sasProgramHelp'), required: false },
      {
        name: 'sasMainProgram',
        option: 'program',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'programs/principal.sas',
        help: 'sasMainProgramHelp',
        pattern: SAS_PROJECT_PATH,
      },
      // The archive and the repository compose `archive` / `repository` (`compose`): they are exclusive.
      {
        name: 'sasArchive',
        kind: 'select',
        codec: 'text',
        initial: '',
        catalog: 'archives',
        emptyChoice: 'none',
        help: 'sasArchiveHelp',
      },
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryUrl',
        help: 'sasRepositoryUrlHelp',
        placeholder: 'https://git.example.com/team/sas-project.git',
        pattern: /^https:\/\/\S+$/u,
      },
      {
        name: 'repositoryRevision',
        kind: 'text',
        codec: 'text',
        initial: 'main',
        label: 'sasRepositoryRevision',
      },
      {
        name: 'repositoryPath',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryPath',
        placeholder: 'sas',
        pattern: SAS_PROJECT_DIR,
      },
      {
        name: 'repositoryUsername',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryUsername',
      },
      {
        name: 'repositoryPassword',
        kind: 'secret',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryPassword',
        help: 'sasRepositoryPasswordHelp',
      },
      {
        name: 'sasOutput',
        option: 'output',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 's3://<bucket>/reports',
        help: 'sasOutputHelp',
        pattern: SAS_OUTPUT,
      },
      INSTANCE,
    ],
    refine: [
      // A program: lines, or a main program — in the project (archive, repository) or, without a
      // project, in /workspace, where the job's Libraries arrive (like graal-api and the MCP).
      {
        check: (values) => strings(values['lines']).length > 0 || text(values['sasMainProgram']),
        path: 'lines',
      },
      // The archive and the repository are exclusive (graal-api rejects both with a 400).
      { check: (values) => !(sasArchiveKey(values) && trimmed(values, 'repositoryUrl')), path: 'sasArchive' },
    ],
    composes: ['archive', 'repository'],
    compose: (values) => {
      const archive = sasArchiveKey(values);
      const url = trimmed(values, 'repositoryUrl');
      return {
        archive: archive ? { type: 'file', key: archive } : undefined,
        repository: url
          ? compact({
              type: 'git',
              url,
              revision: trimmed(values, 'repositoryRevision'),
              path: trimmed(values, 'repositoryPath'),
              username: trimmed(values, 'repositoryUsername'),
              // Sealed by graal-api on write with the job's key. Only TYPED input is sent: this form
              // creates (or duplicates) a job, and an `enc:v1:…` read back belongs to another job.
              password: trimmed(values, 'repositoryPassword'),
            })
          : undefined,
      };
    },
    decompose: (options) => {
      const archive = (options['archive'] ?? {}) as Record<string, unknown>;
      const repository = (options['repository'] ?? {}) as Record<string, unknown>;
      const field = (key: string) =>
        typeof repository[key] === 'string' ? (repository[key] as string) : undefined;
      return compact({
        sasArchive: typeof archive['key'] === 'string' ? archive['key'] : undefined,
        repositoryUrl: field('url'),
        repositoryRevision: field('revision'),
        repositoryPath: field('path'),
        repositoryUsername: field('username'),
        // Never reused (sealed for the other job): the field stays empty, the screen asks to type it again.
        [SAS_PASSWORD_TO_REENTER]: field('password') ? true : undefined,
      });
    },
  },
  // ADR 0110: a dlt pipeline pulled from a git repository, launched in the platform's dlt image (no customer image).
  {
    type: 'dlt',
    icon: DatabaseIcon,
    group: 'data',
    contract: 'DltOptions',
    fields: [
      // Same keys as the repository of a SAS project (same initial value); no subfolder: `project_dir` stands in for it.
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        label: 'dltRepositoryUrl',
        help: 'dltRepositoryUrlHelp',
        placeholder: 'https://git.example.com/data/pipelines.git',
        pattern: /^https:\/\/\S+$/u,
      },
      {
        name: 'repositoryRevision',
        kind: 'text',
        codec: 'text',
        initial: 'main',
        label: 'sasRepositoryRevision',
      },
      {
        name: 'repositoryUsername',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryUsername',
      },
      {
        name: 'repositoryPassword',
        kind: 'secret',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryPassword',
        help: 'sasRepositoryPasswordHelp',
      },
      {
        name: 'dltProjectDir',
        option: 'project_dir',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'extract',
        help: 'dltProjectDirHelp',
        pattern: DLT_PATH,
      },
      {
        name: 'dltPythonPath',
        option: 'python_path',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'extract/src',
        help: 'dltPythonPathHelp',
        pattern: DLT_PATH,
      },
      // One entry point, and only one (cross rule): `python -m <module>` or `python <file>`.
      {
        name: 'dltModule',
        option: 'module',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'pipelines.entra',
        help: 'dltModuleHelp',
        pattern: DLT_MODULE,
      },
      {
        name: 'dltFile',
        option: 'file',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'entra_pipeline.py',
        help: 'dltFileHelp',
        pattern: DLT_FILE,
      },
      {
        name: 'dltPipelineName',
        option: 'pipeline_name',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'entra',
        help: 'dltPipelineNameHelp',
        pattern: DLT_PIPELINE,
      },
      // The run's network egress (git host, APIs read): the project's `http` connections to these hosts.
      {
        name: 'dltConnections',
        option: 'connections',
        kind: 'list',
        codec: 'list',
        initial: [],
        // Chosen by their NAME among the project's connections (Vincent's feedback, 2026-11-06).
        catalog: 'projectConnections',
        help: 'dltConnectionsHelp',
      },
      INSTANCE,
    ],
    refine: {
      check: (values) => Boolean(trimmed(values, 'dltModule')) !== Boolean(trimmed(values, 'dltFile')),
      path: 'dltModule',
    },
    composes: ['repository'],
    compose: (values) => {
      const url = trimmed(values, 'repositoryUrl');
      return {
        repository: url
          ? compact({
              type: 'git',
              url,
              revision: trimmed(values, 'repositoryRevision'),
              username: trimmed(values, 'repositoryUsername'),
              // Sealed by graal-api on write with the job's key, as for sas: only TYPED input is sent.
              password: trimmed(values, 'repositoryPassword'),
            })
          : undefined,
      };
    },
    decompose: (options) => {
      const repository = (options['repository'] ?? {}) as Record<string, unknown>;
      const field = (key: string) =>
        typeof repository[key] === 'string' ? (repository[key] as string) : undefined;
      return compact({
        repositoryUrl: field('url'),
        repositoryRevision: field('revision'),
        repositoryUsername: field('username'),
        // Sealed for the other job: never reused, the screen asks to type it again (like sas).
        [SAS_PASSWORD_TO_REENTER]: field('password') ? true : undefined,
      });
    },
  },
  // ADR 0118: the dbmate migrations of a git repository, launched in the platform's dbmate image (no customer image).
  {
    type: 'dbmate',
    icon: DatabaseIcon,
    group: 'data',
    contract: 'DbmateOptions',
    fields: [
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        label: 'dbmateRepositoryUrl',
        help: 'dbmateRepositoryUrlHelp',
        placeholder: 'https://git.example.com/data/base.git',
        pattern: /^https:\/\/\S+$/u,
      },
      {
        name: 'repositoryRevision',
        kind: 'text',
        codec: 'text',
        initial: 'main',
        label: 'sasRepositoryRevision',
      },
      {
        name: 'repositoryUsername',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryUsername',
      },
      {
        name: 'repositoryPassword',
        kind: 'secret',
        codec: 'text',
        initial: '',
        label: 'sasRepositoryPassword',
        help: 'sasRepositoryPasswordHelp',
      },
      {
        name: 'dbmateMigrationsDir',
        option: 'migrations_dir',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'db/migrations',
        help: 'dbmateMigrationsDirHelp',
        pattern: DLT_PATH,
      },
      {
        name: 'dbmateCommand',
        option: 'command',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: 'up',
        choices: ['up', 'migrate', 'status', 'rollback'],
        choiceLabels: {
          up: 'dbmateCommandUp',
          migrate: 'dbmateCommandMigrate',
          status: 'dbmateCommandStatus',
          rollback: 'dbmateCommandRollback',
        },
      },
      {
        name: 'dbmateAfter',
        option: 'after',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'database/scripts/apply_role_passwords.py',
        help: 'dbmateAfterHelp',
        pattern: DLT_FILE,
      },
      {
        name: 'dbmatePythonPath',
        option: 'python_path',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'database/scripts',
        help: 'dbmatePythonPathHelp',
        pattern: DLT_PATH,
      },
      // The target database: the `destination` binding gives DATABASE_URL; the network connections open the run's
      // egress.
      {
        name: 'dbmateConnections',
        option: 'connections',
        kind: 'list',
        codec: 'list',
        initial: [],
        catalog: 'projectConnections',
        help: 'dbmateConnectionsHelp',
      },
      INSTANCE,
    ],
    // `after` only executes after `up` or `migrate`.
    refine: {
      check: (values) =>
        !trimmed(values, 'dbmateAfter') ||
        !['status', 'rollback'].includes(trimmed(values, 'dbmateCommand') ?? 'up'),
      path: 'dbmateAfter',
    },
    composes: ['repository'],
    compose: (values) => {
      const url = trimmed(values, 'repositoryUrl');
      return {
        repository: url
          ? compact({
              type: 'git',
              url,
              revision: trimmed(values, 'repositoryRevision'),
              username: trimmed(values, 'repositoryUsername'),
              password: trimmed(values, 'repositoryPassword'),
            })
          : undefined,
      };
    },
    decompose: (options) => {
      const repository = (options['repository'] ?? {}) as Record<string, unknown>;
      const field = (key: string) =>
        typeof repository[key] === 'string' ? (repository[key] as string) : undefined;
      return compact({
        repositoryUrl: field('url'),
        repositoryRevision: field('revision'),
        repositoryUsername: field('username'),
        [SAS_PASSWORD_TO_REENTER]: field('password') ? true : undefined,
      });
    },
  },
  // Distributed compute.
  {
    type: 'dask',
    icon: SigmaIcon,
    group: 'distributed',
    contract: 'DaskOptions',
    fields: clusterFields,
    refine: workersMax,
  },
  {
    type: 'ray',
    icon: NetworkIcon,
    group: 'distributed',
    contract: 'RayOptions',
    fields: clusterFields,
    refine: workersMax,
  },
  {
    type: 'flink',
    icon: WavesIcon,
    group: 'distributed',
    contract: 'FlinkOptions',
    fields: [
      MAIN_LIBRARY,
      MAIN_CLASS,
      { name: 'conf', option: 'conf', kind: 'keyvalue', codec: 'record', initial: {}, label: 'flinkConf' },
      INSTANCE,
      instance('jobManagerInstanceType', 'job_manager_instance_type'),
      instance('taskManagerInstanceType', 'task_manager_instance_type'),
      taskManagers(1, 0),
    ],
  },
  {
    type: 'beam',
    icon: SquareFunctionIcon,
    group: 'distributed',
    contract: 'BeamOptions',
    // §3.22 (2026-11-09): Java (jar, class, -D) or Python (a file OR a module); the language chooses
    // the fields shown, a hidden field is not sent (the API rejects the other language's fields, 400).
    fields: [
      BEAM_LANGUAGE,
      { ...MAIN_LIBRARY, visibleWhen: beamJava },
      { ...MAIN_CLASS, visibleWhen: beamJava },
      BEAM_ENTRY_POINT,
      BEAM_FILE,
      BEAM_MODULE,
      {
        name: 'runner',
        option: 'runner',
        kind: 'select',
        codec: 'text',
        required: true,
        initial: 'direct',
        // The Spark runner is in neither the beam-java nor the beam-python image: rejected by the API (400).
        choices: ['direct', 'flink'],
        help: 'runnerHelp',
      },
      { ...PROPERTIES, visibleWhen: beamJava },
      INSTANCE,
      // The run's Flink cluster only exists with the FlinkRunner (`FlinkClusterSpec`).
      { ...instance('jobManagerInstanceType', 'job_manager_instance_type'), visibleWhen: beamOnFlink },
      { ...instance('taskManagerInstanceType', 'task_manager_instance_type'), visibleWhen: beamOnFlink },
      { ...taskManagers(1, 0), visibleWhen: beamOnFlink },
    ],
    // `language` is only emitted for Python: a Java job stays byte for byte as before (default `java`).
    composes: ['language'],
    compose: (values) => (beamPython(values) ? { language: BEAM_PYTHON } : {}),
    decompose: (options) => {
      const python = beamLanguageOf(options['language']) === BEAM_PYTHON;
      return {
        [BEAM_LANGUAGE.name]: python ? BEAM_PYTHON : BEAM_JAVA,
        [BEAM_ENTRY_POINT.name]: text(options['module']) && !text(options['file']) ? 'module' : 'file',
      };
    },
  },
  {
    type: 'pulsar',
    icon: RadioTowerIcon,
    group: 'distributed',
    // A standalone Pulsar started by graal in the run's pod, then the user's program.
    contract: 'PulsarJobOptions',
    fields: [
      MAIN_LIBRARY,
      MAIN_CLASS,
      { name: 'topics', option: 'topics', kind: 'list', codec: 'list', initial: [], help: 'topicsHelp' },
      PROPERTIES,
      INSTANCE,
    ],
  },
  {
    type: 'apachehadoop',
    icon: TreesIcon,
    group: 'distributed',
    contract: 'ApacheHadoopOptions',
    fields: jvmFields,
  },
  {
    type: 'apachemapreduce',
    icon: HammerIcon,
    group: 'distributed',
    contract: 'MapReduceOptions',
    fields: jvmFields,
  },
  // Lot L02 (ADR 0042 §4): a .ipynb executed end to end by nbclient in the jupyter image;
  // the executed notebook and its HTML go into an MLflow run of the project. A path in the job's
  // files OR the pasted notebook; the parameters are a JSON object (the patterns' `keyvalue` field
  // cannot add a first pair, see ml-forms.ts), injected after the `parameters` cell.
  {
    type: 'notebook',
    icon: FileCode2Icon,
    group: 'ml',
    contract: 'NotebookOptions',
    // The patterns also bring these optional fields into the zod schema: without them, the cross
    // rule below would not see them (a zod object strips the keys it does not declare).
    fields: [
      {
        name: 'notebook',
        option: 'notebook',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'analysis.ipynb',
        help: 'notebookHelp',
        pattern: /\.ipynb$/u,
      },
      {
        name: 'notebookSource',
        option: 'source',
        kind: 'textarea',
        codec: 'text',
        initial: '',
        rows: 6,
        help: 'notebookSourceHelp',
        pattern: /^\{[\s\S]*\}$/u,
      },
      {
        name: 'notebookParameters',
        kind: 'textarea',
        codec: 'text',
        initial: '',
        rows: 3,
        placeholder: '{"n": 7}',
        help: 'notebookParametersHelp',
        pattern: /^\{[\s\S]*\}$/u,
      },
      { name: 'kernel', option: 'kernel', kind: 'text', codec: 'text', initial: '', placeholder: 'python3' },
      {
        name: 'cellTimeoutSeconds',
        option: 'cell_timeout_seconds',
        kind: 'number',
        codec: 'number',
        initial: 600,
        min: 1,
      },
      {
        name: 'experiment',
        option: 'experiment',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'notebooks',
      },
      INSTANCE,
    ],
    refine: {
      // Exactly one of the two: the path of a .ipynb in the job's files, or the pasted notebook;
      // and parameters, if any, as a JSON object.
      check: (values) =>
        Boolean(trimmed(values, 'notebook')) !== Boolean(trimmed(values, 'notebookSource')) &&
        notebookParameters(values) !== null,
      path: 'notebook',
    },
    composes: ['parameters'],
    compose: (values) => {
      const parameters = notebookParameters(values);
      return parameters && Object.keys(parameters).length > 0 ? { parameters } : {};
    },
    decompose: (options) => ({
      notebookParameters:
        typeof options['parameters'] === 'object' && options['parameters'] !== null
          ? JSON.stringify(options['parameters'])
          : '',
    }),
  },
  // Training: N indexed pods with rendezvous (registry §0).
  {
    type: 'tensorflow',
    icon: BrainCircuitIcon,
    group: 'ml',
    contract: 'TensorflowOptions',
    fields: [MODULE, REPLICAS, MEMBERS, GPU],
  },
  {
    type: 'pytorch',
    icon: CpuIcon,
    group: 'ml',
    contract: 'PyTorchOptions',
    fields: [MODULE, REPLICAS, MEMBERS, GPU],
  },
  {
    type: 'mxnet',
    icon: BrainCircuitIcon,
    group: 'ml',
    contract: 'MXNetOptions',
    fields: [MODULE, REPLICAS, MEMBERS],
  },
  {
    type: 'xgboost',
    icon: TreesIcon,
    group: 'ml',
    contract: 'XgboostOptions',
    fields: [MODULE, REPLICAS, MEMBERS, GPU],
  },
  // JVM and containers.
  {
    type: 'docker',
    icon: ShipIcon,
    group: 'jvm',
    contract: 'DockerOptions',
    // The job's image IS `options.image`: no second image (`docker_image`) when editing.
    imageOverride: false,
    fields: [
      {
        name: 'image',
        option: 'image',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        placeholder: 'harbor.example.com/project/processing:1.0.0',
        help: 'imageHelp',
        pattern: IMAGE_REFERENCE,
      },
      {
        name: 'command',
        option: 'command',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'python -m processing',
      },
      {
        name: 'port',
        option: 'port',
        kind: 'text',
        codec: 'text',
        initial: '',
        pattern: /^\d{1,5}$/u,
        // No public URL for a continuous job (decision B, 2026-11-26): the Service only, inside the cluster.
        help: 'dockerPortHelp',
      },
      INSTANCE,
    ],
  },
  {
    type: 'spring-batch',
    icon: CoffeeIcon,
    group: 'jvm',
    contract: 'SpringBatchOptions',
    fields: jvmFields,
  },
  {
    type: 'spring-cloud-data-flow',
    icon: CoffeeIcon,
    group: 'jvm',
    contract: 'SpringCloudDataFlowOptions',
    fields: [
      MAIN_LIBRARY,
      MAIN_CLASS,
      {
        name: 'taskName',
        option: 'task_name',
        kind: 'text',
        codec: 'text',
        initial: '',
        help: 'taskNameHelp',
      },
      PROPERTIES,
      INSTANCE,
    ],
  },
  {
    type: 'akka-data-pipeline',
    icon: BoxIcon,
    group: 'jvm',
    contract: 'PekkoOptions',
    fields: jvmFields,
  },
];

export const JOB_TYPE_REGISTRY = Object.fromEntries(
  SPECS.map((spec) => [spec.type, describe(spec)]),
) as Record<JobType, JobTypeDescriptor>;

// --- fields common to all types -----------------------------------------------

/** `name` of the contract: the legacy accepted anything; k8s resources do not. */
export const jobBasicsSchema = z.object({
  name: z.custom<string>(
    (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
    'invalidName',
  ),
  labels: labelsSchema,
});

export const jobScheduleSchema = z
  .object({
    scheduleType: z.custom<string>((value) => value === 'once' || value === 'cron', 'required'),
    cronExpression: z.unknown().optional(),
    infrastructureId: z.unknown().optional(),
  })
  .refine(
    (values) =>
      values.scheduleType !== 'cron' ||
      (typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null),
    { path: ['cronExpression'], message: 'invalidCron' },
  )
  // A scheduled job creates its runs on its own: it needs the infrastructure that a click on "Run"
  // would have asked for (`CronSchedule.infrastructure_id`, 400 `MISSING_PARAMETER` otherwise).
  .refine((values) => values.scheduleType !== 'cron' || text(values.infrastructureId), {
    path: ['infrastructureId'],
    message: 'required',
  });

export const jobAdvancedSchema = z.object({
  timeoutSeconds: z.custom<number>((value) => typeof value === 'number' && value > 0, 'positive'),
  maxRetries: z.custom<number>((value) => typeof value === 'number' && value >= 0, 'positive'),
});

export const jobBasicsFields = (t: TFunction): FieldSpec[] => [
  { name: 'name', kind: 'text', label: t('jobs.fields.name'), required: true, placeholder: 'conso-daily' },
  { name: 'description', kind: 'text', label: t('jobs.fields.description') },
  labelsField(t, t('jobs.fields.labels')),
  { name: 'env', kind: 'keyvalue', label: t('jobs.fields.env') },
  { name: 'parameters', kind: 'list', label: t('jobs.fields.parameters') },
];

export const jobScheduleFields = (t: TFunction, infrastructures: FieldOption[] = []): FieldSpec[] => [
  {
    name: 'scheduleType',
    kind: 'select',
    label: t('jobs.fields.scheduleType'),
    required: true,
    options: [
      { value: 'once', label: t('jobs.fields.scheduleOnce') },
      { value: 'cron', label: t('jobs.fields.scheduleCron') },
    ],
  },
  {
    name: 'cronExpression',
    kind: 'cron',
    label: t('jobs.fields.cronExpression'),
    required: true,
    visibleWhen: (values) => values['scheduleType'] === 'cron',
  },
  {
    name: 'infrastructureId',
    kind: 'select',
    label: t('jobs.fields.infrastructureId'),
    description: t('jobs.fields.infrastructureIdHelp'),
    required: true,
    options: infrastructures,
    visibleWhen: (values) => values['scheduleType'] === 'cron',
  },
];

export const jobAdvancedFields = (
  t: TFunction,
  identities: FieldOption[] = [],
  libraries: FieldOption[] = [],
): FieldSpec[] => [
  { name: 'timeoutSeconds', kind: 'number', label: t('jobs.fields.timeoutSeconds'), required: true, min: 1 },
  { name: 'maxRetries', kind: 'number', label: t('jobs.fields.maxRetries'), required: true, min: 0 },
  {
    name: 'identityId',
    kind: 'select',
    label: t('jobs.fields.identityId'),
    description: t('jobs.fields.identityIdHelp'),
    options: identities,
  },
  { name: 'secrets', kind: 'list', label: t('jobs.fields.secrets') },
  {
    name: 'libraries',
    kind: 'list',
    label: t('jobs.fields.libraries'),
    description: t('jobs.fields.librariesHelp'),
    ...(libraries.length > 0 ? { options: libraries } : {}),
  },
];

export const jobCommonDefaults: FormValues = {
  name: '',
  description: '',
  labels: {},
  env: {},
  parameters: [],
  scheduleType: 'once',
  cronExpression: '',
  infrastructureId: '',
  timeoutSeconds: 3600,
  maxRetries: 0,
  identityId: '',
  secrets: [],
  libraries: [],
  [BINDINGS_KEY]: [],
};

/**
 * Initial values of the wizard: the common fields, then those of ALL types. Shared
 * keys (`instanceType`, `module`, `lines`…) have the same initial value from one type to another
 * (checked by test): changing type neither loses nor resets what has been typed.
 */
export const allJobDefaults = (): FormValues =>
  Object.assign({}, jobCommonDefaults, ...JOB_TYPES.map((type) => JOB_TYPE_REGISTRY[type].defaults));

/** Complete initial values for a given type (common + specific). */
export const jobDefaults = (type: JobType): FormValues => ({
  ...jobCommonDefaults,
  ...JOB_TYPE_REGISTRY[type].defaults,
  type,
});

const record = (values: FormValues, key: string): Record<string, string> | undefined => {
  const value = values[key];
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return undefined;
  const entries = Object.entries(value as Record<string, unknown>).filter(([k]) => k.trim() !== '');
  return entries.length > 0 ? Object.fromEntries(entries.map(([k, v]) => [k, String(v)])) : undefined;
};
const list = (values: FormValues, key: string): string[] | undefined => {
  const items = strings(values[key]);
  return items.length > 0 ? items : undefined;
};
const num = (values: FormValues, key: string): number | undefined =>
  typeof values[key] === 'number' ? (values[key] as number) : undefined;

/**
 * Form values → body of `POST /projects/{projectId}/jobs` (`Job` schema).
 * `continuous` is never set: its only legacy effect was to switch to the `docker` type,
 * which is now a type in its own right (registry §4.3).
 */
export function toJobPayload(projectId: string, values: FormValues): Record<string, unknown> {
  const type: JobType = JOB_TYPES.find((candidate) => candidate === values['type']) ?? 'python';
  const descriptor = JOB_TYPE_REGISTRY[type];
  const env = record(values, 'env');
  const bindings = encodeBindings(values[BINDINGS_KEY]);
  const options = {
    ...descriptor.toOptions(values),
    ...(env ? { env } : {}),
    ...(bindings ? { connection_bindings: bindings } : {}),
  };
  const schedule =
    values['scheduleType'] === 'cron'
      ? compact({
          type: 'cron',
          cron_expression: trimmed(values, 'cronExpression'),
          timezone: 'Europe/Paris',
          infrastructure_id: trimmed(values, 'infrastructureId'),
        })
      : { type: 'once' };
  const libraries = list(values, 'libraries');

  return compact({
    name: trimmed(values, 'name'),
    description: trimmed(values, 'description'),
    project_id: projectId,
    identity_id: trimmed(values, 'identityId'),
    labels: record(values, 'labels'),
    parameters: list(values, 'parameters'),
    secrets: list(values, 'secrets'),
    libraries: libraries?.map((key) => ({ type: 'file', key })),
    timeout_seconds: num(values, 'timeoutSeconds'),
    max_retries: num(values, 'maxRetries'),
    options,
    schedule,
  });
}

/**
 * The contract's `Job` → form values, for "Duplicate". The name starts empty again: two jobs
 * of a project do not carry the same one, and it is up to the user to choose it.
 */
export function fromJob(job: Record<string, unknown>): FormValues {
  const options = (job['options'] ?? {}) as Record<string, unknown>;
  const type = JOB_TYPES.find((candidate) => candidate === options['type']);
  const schedule = (job['schedule'] ?? {}) as Record<string, unknown>;
  const libraries = Array.isArray(job['libraries'])
    ? (job['libraries'] as { key?: unknown }[]).map((item) => String(item?.key ?? '')).filter(Boolean)
    : [];
  return compact({
    ...(type ? JOB_TYPE_REGISTRY[type].fromOptions(options) : {}),
    type,
    name: '',
    description: typeof job['description'] === 'string' ? job['description'] : undefined,
    labels: job['labels'],
    env: options['env'],
    // Duplicating keeps the bound connections: the prefix is a contract of the job's CODE (ADR 0109).
    [BINDINGS_KEY]: bindingRows(options),
    parameters: job['parameters'],
    secrets: job['secrets'],
    libraries,
    identityId: job['identity_id'],
    timeoutSeconds: job['timeout_seconds'],
    maxRetries: job['max_retries'],
    scheduleType: schedule['type'] === 'cron' ? 'cron' : 'once',
    cronExpression: schedule['cron_expression'],
    infrastructureId: schedule['infrastructure_id'],
  });
}
