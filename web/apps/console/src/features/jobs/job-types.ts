// SPDX-License-Identifier: Apache-2.0
/**
 * Registre des types de job — remplace le `job-new.component.html` de 1 390 lignes du legacy,
 * où les champs de tous les types coexistaient dans un seul `FormGroup` plat, affichés au `*ngIf`.
 *
 * Ici : **un descripteur par type du registre §0** (`docs/porting/registre-types-de-job.md`, les
 * 26 types — décision du 27/09 : tout est à terminer). Chacun porte son schéma zod, ses champs
 * déclaratifs et sa projection vers `Job.options`. Ajouter un type = ajouter une entrée ; aucun
 * écran ne change.
 *
 * **Fondé sur le contrat.** Chaque descripteur nomme le schéma `*Options` de
 * `backend/protocol/src/main/resources/merged.yaml` dont il émet les champs (`contract`), et liste
 * ce qu'il émet sans que le contrat le décrive (`contractGaps`). Depuis le lot L04 (2026-10-10), les neuf
 * types JVM, flux et Hadoop (`hive`, `apachesqoop`, `apachehadoop`, `apachemapreduce`, `beam`,
 * `spring-batch`, `spring-cloud-data-flow`, `akka-data-pipeline`, `pulsar`) ont leur schéma au
 * discriminant `Options` ; `job-types.test.ts` vérifie que chaque écart déclaré EST un écart du contrat.
 *
 * **Prouvé ou non.** `proven` vient du registre §0 (`PROVEN_JOB_TYPES`). Un type non prouvé reste
 * sélectionnable, avec le badge « bientôt » ; l'API répond `501 feature_disabled` à sa création,
 * et l'assistant l'affiche « fonction indisponible », jamais en erreur.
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

/** Valeur par défaut du legacy, conservée tant que `GET /instance-types` n'a pas répondu. */
export const DEFAULT_INSTANCE_TYPE = 'Standard_Development_D2_v1';

/**
 * Listes chargées depuis l'API par l'écran, injectées dans les descripteurs.
 * `instanceTypes` ← `GET /instance-types` · `graphs` ← `GET /graphs` (type `lowcode`) ·
 * `connections` ← `GET /projects/{projectId}/connections`, bases relationnelles seulement (type `apachesqoop`).
 */
export type JobTypeCatalogs = {
  instanceTypes: FieldOption[];
  graphs: FieldOption[];
  connections: FieldOption[];
  /** Les archives .zip de Bibliothèques (`GET /libraries`) : valeur = clé, libellé = nom (type `sas`). */
  archives?: FieldOption[];
  /** Les connexions `http` du projet (type `hadoop-assess` : ResourceManager, JobHistory, Oozie, Ranger). */
  httpConnections?: FieldOption[];
  /** Les connexions `hdfs` du projet (type `hadoop-assess` : WebHDFS). */
  hdfsConnections?: FieldOption[];
  /** Les connexions `hive-metastore` du projet (type `iceberg-migration`). */
  metastoreConnections?: FieldOption[];
  /**
   * TOUTES les connexions du projet, par leur nom : `options.connections` (« Connexions réseau », la sortie
   * réseau du run, `RunConnections` côté graal-api), champ du type `dlt` et de l'édition de tout job.
   */
  projectConnections?: FieldOption[];
};

/** Catalogues dont la valeur est l'identifiant d'une CONNEXION du projet : le Résumé la nomme (règle 21). */
const CONNECTION_CATALOGS: ReadonlySet<keyof JobTypeCatalogs> = new Set([
  'connections',
  'httpConnections',
  'hdfsConnections',
  'metastoreConnections',
  'projectConnections',
]);

export const EMPTY_CATALOGS: JobTypeCatalogs = { instanceTypes: [], graphs: [], connections: [] };

/**
 * Valeur du choix « aucun » d'un sélecteur facultatif (`emptyChoice`) : un `SelectItem` de Radix
 * refuse la valeur vide. Elle ne part jamais vers l'API (`encode` la retire).
 */
export const NO_CHOICE = '__none__';

/**
 * Modes d'exécution d'un graphe low-code. Le legacy les lisait dans `compatible_framework` du
 * `Graph` — **ce champ n'existe pas dans le schéma `Graph` du contrat actuel** (vérifié sur
 * `merged.yaml`). Liste figée en attendant que le contrat l'expose ; voir CLAUDE.md des patterns.
 * `polars` et `duckdb` (2026-10-27) : lancés dans l'image de runtime `polars-duckdb` ; tant que
 * graal-api n'a pas cette image, le lancement répond 501 `runtime-image/polars-duckdb`.
 */
export const LOWCODE_MODES = ['pyspark', 'pandas', 'polars', 'duckdb', 'java', 'flink', 'beam'] as const;

/**
 * Clé du formulaire où l'écran dépose le DAG du graphe choisi (`toDag`) avant l'envoi : c'est lui,
 * et non l'identifiant du graphe, que `LowCodeOptions.definition` porte (un objet au contrat, un
 * `JsonNode` au backend, recopié tel quel vers `/code` par le gabarit `low-code.yaml.ftl`).
 */
export const LOWCODE_DAG_KEY = 'definitionDag';

/** Groupes de la roue de sélection : 26 types ne se lisent pas en une liste. */
export const JOB_TYPE_GROUPS = ['essentials', 'data', 'distributed', 'ml', 'jvm'] as const;
export type JobTypeGroup = (typeof JOB_TYPE_GROUPS)[number];

export type JobTypeDescriptor = {
  type: JobType;
  icon: LucideIcon;
  group: JobTypeGroup;
  /** Registre §0 : prouvé de bout en bout. Faux → badge « bientôt », l'API répond 501. */
  proven: boolean;
  /** Schéma `*Options` de `merged.yaml` dont les champs sont émis, `null` si le discriminant n'a pas ce type. */
  contract: string | null;
  /** Clés d'options émises ici et absentes du contrat (à ajouter côté `backend/protocol`). */
  contractGaps: readonly string[];
  /** Schéma des champs PROPRES au type (les champs communs sont validés à part). */
  schema: ZodType;
  defaults: FormValues;
  fields: (t: TFunction, catalogs: JobTypeCatalogs) => FieldSpec[];
  /** Valeurs du formulaire → `Job.options` du contrat (discriminant `type` compris). */
  toOptions: (values: FormValues) => Record<string, unknown>;
  /** `Job.options` → valeurs du formulaire (« Dupliquer »). */
  fromOptions: (options: Record<string, unknown>) => FormValues;
  /**
   * Les options d'un job EXISTANT, lues (onglet Résumé) et éditées (onglet Définition) avec les
   * mêmes champs que l'assistant. Voir `JobTypeEditor`.
   */
  editor: (options: Record<string, unknown>) => JobTypeEditor;
};

/**
 * Édition des options d'un job existant (2026-11-04, retour de Vincent : « on ne voit pas les
 * définitions spécifiques des jobs »). Mêmes champs que l'étape Options de l'assistant, plus l'image
 * de surcharge `docker_image` et `env` (schéma `Options` commun), moins ce qui ne se relit pas :
 *   - le DAG d'un low-code (`definition`) reste celui de la création (lu, pas réédité ici) ;
 *   - un champ NON modifié repart à l'identique (valeur d'origine, octet pour octet) : un PATCH ne
 *     touche que ce que l'utilisateur a changé, et une valeur que le serveur a déjà acceptée n'est
 *     jamais re-validée par la console (motif d'image, chemin SAS…) ;
 *   - les clés du contrat qu'aucun champ n'expose (`init_steps`, `connections`, `credentials`…) sont
 *     gardées telles quelles (`unedited`), et lues seulement ;
 *   - un secret scellé relu (`enc:v1:…`, clé `password`, `secret`, `credentials`, `token`) n'est
 *     jamais affiché ni effacé : un champ secret laissé vide garde la valeur enregistrée.
 */
export type JobTypeEditor = {
  /** Valeurs initiales des champs (`fields`), `env` compris. */
  values: FormValues;
  /** Les champs éditables, sélecteurs complétés par la valeur en place si le catalogue ne l'a pas. */
  fields: (t: TFunction, catalogs: JobTypeCatalogs) => FieldSpec[];
  /** Règles des champs MODIFIÉS (un champ intact n'est jamais refusé), croisées comprises. */
  schema: ZodType;
  /** Vrai si l'un des champs du type a changé (les règles croisées propres à un type en dépendent). */
  changed: (values: FormValues) => boolean;
  /** Valeurs → `Job.options` complet : discriminant, clés non éditées et secrets scellés gardés. */
  toOptions: (values: FormValues) => Record<string, unknown>;
  /** Clés de `options` présentes et lues seulement (aucun champ ne les édite), hors `type`. */
  unedited: string[];
  /** Vrai si les connexions liées (`BINDINGS_KEY`) ont changé : leurs règles ne jugent alors que du neuf. */
  bindingsChanged: (values: FormValues) => boolean;
  /**
   * Champs dont la valeur est l'identifiant d'une connexion du projet (ou une liste d'identifiants) : le
   * Résumé les montre par leur NOM, avec un lien (règle 21), jamais l'identifiant brut.
   */
  connectionFields: string[];
  /** Le champ de `options.connections` (« Connexions réseau ») : le Résumé y ajoute les connexions liées. */
  networkField: string | undefined;
};

/**
 * Les connexions LIÉES (ADR 0109, `options.connection_bindings`) : communes à tous les types, comme `env`.
 * Le formulaire porte des LIGNES `{connection_id, role, prefix}` sous cette clé plate ; une ligne sans
 * connexion ni préfixe n'est pas émise. Le champ (`connectionBindingsField`) et les règles croisées (connexions
 * du projet, `env`) sont posés par l'écran, qui a la liste des connexions (`job-type-options.ts`).
 */
export const BINDINGS_KEY = 'connectionBindings';

/** `options` → lignes du champ. */
export const bindingRows = (options: unknown): Record<string, string>[] =>
  bindingsOf(options).map((binding) => ({ ...binding }));

/** Lignes du champ → `connection_bindings` du contrat ; `undefined` sans aucune liaison. */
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

// --- champs déclaratifs --------------------------------------------------------

/**
 * Codage d'un champ vers le contrat :
 *   `text` chaîne · `number` nombre · `lines` script (une ligne par entrée) · `list` liste de
 *   chaînes · `boolean` interrupteur (émis seulement s'il est vrai) · `record` table clé/valeur ·
 *   `file` `FileLibrary` `{type: 'file', key}` ·
 *   `files` liste de `FileLibrary` · `dag` l'objet DAG déposé par l'écran (`LOWCODE_DAG_KEY`).
 */
type Codec = 'text' | 'number' | 'boolean' | 'lines' | 'list' | 'record' | 'file' | 'files' | 'dag';

type OptionField = {
  /** Clé plate du formulaire (partagée entre types : même clé = même défaut, vérifié par test). */
  name: string;
  /** Clé de `Job.options` au contrat ; absente, le champ est composé par `compose` (ex. dépôt Git). */
  option?: string;
  kind: FieldKind;
  codec: Codec;
  required?: boolean;
  /** Valeur initiale ; les champs de même nom partagent la même. */
  initial: unknown;
  min?: number;
  rows?: number;
  placeholder?: string;
  /** Exemple traduit `jobs.fields.<placeholderKey>`, à la place de `placeholder`. */
  placeholderKey?: string;
  /** Sélecteur facultatif : premier choix « aucun » (`NO_CHOICE`), libellé `jobs.fields.<emptyChoice>`. */
  emptyChoice?: string;
  /** Clé i18n `jobs.fields.<label>` (défaut : `name`). */
  label?: string;
  /** Aide `jobs.fields.<help>` sous le champ. */
  help?: string;
  /** Sélecteur : alimenté par un catalogue de l'API, ou une liste figée (valeur = libellé). */
  catalog?: keyof JobTypeCatalogs;
  choices?: readonly string[];
  /** Libellés traduits des `choices` (clé `jobs.fields.<…>` par valeur) ; absent : la valeur elle-même. */
  choiceLabels?: Readonly<Record<string, string>>;
  /** Motif d'une valeur acceptable (message `invalid`). */
  pattern?: RegExp;
  /**
   * Champ montré seulement si la condition est vraie (`FieldSpec.visibleWhen`) : masqué, il n'est ni validé
   * ni émis — à l'édition, une valeur en place qu'un changement masque est retirée (langage d'un job beam).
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
  /** Règle(s) qui portent sur plusieurs champs (ex. maximum ≥ minimum). */
  refine?: Refinement | readonly Refinement[];
  /** Options fixes, sans champ (ex. `application_type`). */
  fixed?: Record<string, unknown>;
  /** Composition d'options sur plusieurs champs sans `option` (ex. le `GitLibrary` d'une migration). */
  compose?: (values: FormValues) => Record<string, unknown>;
  decompose?: (options: Record<string, unknown>) => FormValues;
  /** Clés de `Job.options` que `compose` écrit (l'éditeur les remplace, il garde les autres). */
  composes?: readonly string[];
  /**
   * Faux : pas de champ `docker_image` à l'édition — le type porte déjà son image (`docker` :
   * `options.image`), ou déclare lui-même `docker_image` dans ses champs (`dbt`).
   */
  imageOverride?: false;
};

const text = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0;

/**
 * Libellé `jobs.fields.<clé>` d'un champ déclaratif. La clé est calculée : le typage d'i18next
 * ne peut pas la vérifier, `job-types.test.ts` le fait (chaque clé existe en fr et en en).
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

/** Retire les clés indéfinies : un `PATCH` ne doit pas écrire `null` là où le legacy n'écrivait rien. */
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
      // Un DAG ne redevient pas un graphe : dupliquer un job low-code redemande le graphe.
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

/** Un champ déclaratif → `FieldSpec` des patterns, libellés traduits et sélecteur alimenté. */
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

/** Vrai si le champ est montré pour ces valeurs (pas de condition : toujours). */
const shown = (field: OptionField, values: FormValues): boolean =>
  !field.visibleWhen || field.visibleWhen(values);

/**
 * Clé d'option dont la valeur est un secret (scellé à l'écriture par graal-api, relu `enc:v1:…`) :
 * `password` d'un dépôt Git, `credentials` d'une image, `secret`, `token`. `password_env` n'en est pas
 * une — c'est le NOM d'un secret du job.
 */
export const SECRET_OPTION_KEY = /(?:^|_)(?:password|secret|credentials|token)$/iu;

/** Vrai si `value` porte, à une profondeur quelconque, une valeur sous une clé secrète. */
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
 * Remet dans `after` les secrets de `before` qu'il a perdus : un champ secret ne se relit jamais, donc
 * le laisser vide veut dire « garder », pas « effacer ». Seuls les objets présents des deux côtés.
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

/** Forme comparable d'une valeur de formulaire : le vide (absent, '', [], [''], {}, « aucun ») est un. */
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

/** `options.env` : les variables d'environnement (schéma `Options` commun à tous les types). */
const ENV: OptionField = { name: 'env', option: 'env', kind: 'keyvalue', codec: 'record', initial: {} };

/**
 * `options.connections` (schéma `Options` commun, `RunConnections` côté graal-api) : les connexions du projet que
 * le run peut JOINDRE — sa NetworkPolicy ne s'ouvre que vers leurs hôtes. Une liste déroulante par entrée, des
 * connexions du projet par leur nom (retour de Vincent du 2026-11-06 : un champ d'identifiants). Champ de
 * l'édition pour tous les types (comme `docker_image`) ; `dlt` le porte aussi à la création (`dltConnections`).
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
  // Le DAG d'un low-code ne se réédite pas ici (il vient d'un graphe, figé à la création).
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
        // Une valeur en place absente du catalogue (type d'instance retiré, adaptateur écrit par l'API)
        // reste proposée sous sa valeur : un sélecteur vide la ferait disparaître à l'envoi.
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
      // Un champ intact repart avec la valeur d'origine : aucune opération de PATCH pour lui.
      // Un champ qu'un changement vient de masquer est retiré (jar d'un job beam passé en Python) ;
      // masqué déjà à l'ouverture, il repart tel quel (aucune opération de PATCH pour lui).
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
      // Les liaisons intactes repartent à l'identique (aucune opération de PATCH pour elles).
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
  // Un champ conditionnel n'est jugé que montré (un jar n'est pas requis d'un pipeline Beam Python).
  const conditional = spec.fields.filter((field) => field.visibleWhen && fieldSchema(field));
  // Objet LÂCHE : une règle croisée lit aussi des champs sans schéma propre (`lines` facultatif, archive),
  // qu'un `z.object` strict retirerait avant elle. Seule la validation compte, la sortie n'est pas lue.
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

// --- briques de champs, partagées ---------------------------------------------

/** Une référence d'image : pas d'espace, un nom en minuscules, éventuellement un tag ou un digest. */
const IMAGE_REFERENCE = /^[a-z0-9][a-zA-Z0-9._\-/:@]*$/u;
/**
 * `Options.docker_image` (schéma commun) : l'image du conteneur principal, à la place de celle du type
 * (`RuntimeImageResolver` : registre autorisé exigé). Vide : l'image de runtime de la plateforme.
 * Champ de l'assistant pour dbt (projet livré DANS l'image, `project_dir`) ; de l'édition pour tous.
 */
const DOCKER_IMAGE: OptionField = {
  name: 'dockerImage',
  option: 'docker_image',
  kind: 'text',
  codec: 'text',
  initial: '',
  placeholder: 'harbor.exemple.fr/projet/runtime:1.0.0',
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
  placeholder: 'fr.exemple.Main',
};
/** Les paramètres d'un job notebook : vide → `{}`, un objet JSON → l'objet, autre chose → `null` (refusé). */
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
/** Entraînement distribué (ADR 0048) : TOUS les membres ont la taille de ce type d'instance. */
const MEMBERS = { ...INSTANCE, help: 'memberInstanceTypeHelp' };
/** GPU (F4.3) : le type d'instance doit porter des cartes, l'infrastructure déclarer ses nœuds GPU. */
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
 * Projet SAS (ADR 0052) : chemins RELATIFS au projet — ni `/` initial, ni segment `..`, ni `\\`,
 * ni `-` initial — mêmes règles que `SasPrograms.check` côté graal-api (400 `INVALID_DEFINITION`).
 */
const SAS_PROJECT_DIR = /^(?![-/])(?!.*(?:^|\/)\.\.(?:\/|$))[^\\\s][^\\]*$/u;
const SAS_PROJECT_PATH = /^(?![-/])(?!.*(?:^|\/)\.\.(?:\/|$))[^\\]+\.sas$/iu;
/** `s3://<bucket>[/<préfixe>]` : nom de bucket S3 (minuscules, 3 à 63 caractères). */
const SAS_OUTPUT = /^s3:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](?:\/\S*)?$/u;
/**
 * Job dlt (ADR 0110) : les MÊMES règles que `DltPrograms.check` côté graal-api (400 `INVALID_DEFINITION`) —
 * chemins relatifs au dépôt en `[A-Za-z0-9._/-]` sans segment `..`, module pointé, fichier `.py`, nom de pipeline.
 */
const DLT_PATH = /^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,254}$/u;
const DLT_MODULE = /^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*){0,30}$/u;
const DLT_FILE = /^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,251}\.py$/u;
const DLT_PIPELINE = /^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$/u;
/**
 * Marque posée par la duplication d'un job sas dont le dépôt avait un mot de passe : la valeur relue
 * est scellée avec la clé de L'AUTRE job (`job:<id>:git-password`), graal-api la refuserait (400) —
 * elle n'est donc jamais reprise, l'écran demande de la ressaisir. Une valeur du formulaire, pas un champ.
 */
export const SAS_PASSWORD_TO_REENTER = 'repositoryPasswordToReenter';
/**
 * Projet SAS : les archives .zip de Bibliothèques, par leur nom. Une clé déjà choisie (job dupliqué)
 * absente de la liste reste proposée, sous sa clé.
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
 * Sqoop clé en main (ADR 0071) : la connexion de données du projet qui fournit `--connect`,
 * `--username` et le mot de passe. « Aucune » garde l'ancienne syntaxe (`--connect` + `password_env`).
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

/** La connexion choisie d'un job Sqoop (valeurs du formulaire), `undefined` pour « aucune ». */
export function sqoopConnectionOf(values: FormValues): string | undefined {
  const value = trimmed(values, SQOOP_CONNECTION.name);
  return value && value !== NO_CHOICE ? value : undefined;
}

/**
 * Règles croisées d'un job Sqoop (`sqoop-connection.ts`), rapportées au champ fautif : la ligne
 * (`command`) ou le secret du mot de passe (`passwordEnv`). Le message est traduit par l'écran.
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

/** Une source d'une évaluation Hadoop : une connexion du projet, facultative (ADR 0105, lot H6). */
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

/** Un côté du comparateur (ADR 0105, H8) : la MÊME forme que `Compare.SIDE` côté graal-api. */
const COMPARE_SIDE =
  /^(?:(?:graal|hive):[A-Za-z0-9_]{1,128}\.[A-Za-z0-9_]{1,128}|(?:parquet|orc):s3a:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](?:\/[A-Za-z0-9._=/-]{0,1023})?)$/u;

const ASSESS_SOURCES = [
  'resourceManagerConnectionId',
  'jobHistoryConnectionId',
  'oozieConnectionId',
  'rangerConnectionId',
  'hdfsConnectionId',
] as const;

/** Dask et Ray : même schéma au contrat (`DaskOptions` = `RayOptions`), même formulaire. */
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

/** Propriétés `-D` d'un programme JVM (`JvmOptions.properties`). */
const PROPERTIES: OptionField = {
  name: 'properties',
  option: 'properties',
  kind: 'keyvalue',
  codec: 'record',
  initial: {},
};

/**
 * Pod JVM générique (registre §0, lot L04) : jar et classe principale (vide = `java -jar`, le manifeste),
 * propriétés `-D`, arguments dans `parameters`.
 */
const jvmFields: OptionField[] = [MAIN_LIBRARY, MAIN_CLASS, PROPERTIES, INSTANCE];

/** Le cluster Flink standalone d'un run (flink, beam sur FlinkRunner) : 0 TaskManager = mode local. */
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
 * Le cluster Spark standalone d'un run hive ou apachesqoop (ADR 0047, ADR 0105 lot H7) : 0 ou 1 exécuteur = mode
 * local (un pod), à partir de 2 le cluster du run. Champ propre (pas `numberExecutors` de spark, requis à 2) : un job
 * créé depuis la console reste local tant qu'on ne demande rien.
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
 * Job `beam` (§3.22, 2026-11-09) : `language` `java` (défaut : jar `main_library`, classe, propriétés `-D`) ou
 * `python` (`file`, relatif à /workspace, OU `module`, lancé par `python3 -m`). Mêmes règles que
 * `JobManager.checkBeamLanguage` côté graal-api (400 sinon).
 */
const BEAM_JAVA = 'java';
const BEAM_PYTHON = 'python';
/** Le langage d'un job beam relu (`BeamOptions.normalizedLanguage` : casse et espaces ignorés, vide = java). */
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

/** Le langage : une valeur du formulaire, émise par `compose` (`language: python` seulement). */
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
/** Python : le point d'entrée, un fichier OU un module (un seul des deux champs est montré, donc émis). */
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
  placeholder: 'pipelines/comptage.py',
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
  placeholder: 'pipelines.comptage',
  help: 'beamModuleHelp',
  visibleWhen: beamByModule,
};

/** `PYTHON_MODULE` de graal-api : des identifiants séparés par des points. */
const BEAM_MODULE_PATTERN = /^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*$/u;

export type BeamProblem =
  'mainLibraryRequired' | 'fileRequired' | 'fileInvalid' | 'moduleRequired' | 'moduleInvalid';

/**
 * Règles d'un job beam (valeurs du formulaire), rapportées au champ fautif ; le message est traduit par
 * l'écran (`jobs.wizard.beam.<problème>`). Les champs de l'autre langage, masqués, ne partent pas : il
 * n'y a pas à les refuser ici.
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
  // Relatif à /workspace, sans segment « .. » (même contrôle que graal-api).
  return file.startsWith('/') || file.split('/').includes('..')
    ? [{ path: BEAM_FILE.name, problem: 'fileInvalid' }]
    : [];
}

// --- les 26 descripteurs -----------------------------------------------------

const SPECS: TypeSpec[] = [
  // Les quatre historiques.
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
  // Données.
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
        // Les adaptateurs de l'image `dbt` (DbtCommands.ADAPTERS) ; duckdb depuis le 2026-11-04 (projet autonome).
        choices: ['trino', 'postgres', 'duckdb'],
      },
      { name: 'target', option: 'target', kind: 'text', codec: 'text', initial: 'dev' },
      { name: 'profile', option: 'profile', kind: 'text', codec: 'text', initial: '', help: 'profileHelp' },
      // `DbtOptions.project_dir` (2026-10-21) : le projet est livré DANS l'image (`docker_image`), pas
      // en bibliothèque. Les deux vont ensemble ; vides, le projet vient des bibliothèques du job.
      DOCKER_IMAGE,
      {
        name: 'projectDir',
        option: 'project_dir',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: '/opt/dbt/projet',
        help: 'projectDirHelp',
        pattern: /^\S*$/u,
      },
      // Mode git (#861) : `options.repository` ; `project_dir` et `profile` deviennent relatifs au dépôt.
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        initial: '',
        label: 'dbtRepositoryUrl',
        help: 'dbtRepositoryUrlHelp',
        placeholder: 'https://git.exemple.fr/data/dbt.git',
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
        // Image : chemin absolu ; dépôt git : relatif, sans « .. ».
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
      // ADR 0105, lot H7 : à partir de 2 exécuteurs, le HiveQL tourne sur le cluster Spark standalone du run.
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
      // Trois champs pour un seul `GitLibrary` (`repository`) : composés par `compose`.
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        placeholder: 'https://git.exemple.fr/data/migrations.git',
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
      // ADR 0105, lot H7 : distribué à partir de 2 exécuteurs, pour un import vers Iceberg (--hive-import) seulement.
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
        placeholder: 'conso_quotidienne',
      },
      INSTANCE,
    ],
  },
  // ADR 0105, lot H6 : lit le parc Hadoop du client (GET seulement) ; au moins une source.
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
  // ADR 0105, lot H4 : tables Hive → Iceberg ; `migrate` écrit chez le client, d'où `allow_migrate`.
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
  // ADR 0105, lot H10 : MirrorMaker 2 d'un flux Kafka (externe ou géré) vers un autre, pendant une fenêtre bornée.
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
  // ADR 0105, lot H8 : comparateur de double run (Hive du client contre Iceberg de graal), verdict aux résultats.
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
  // ADR 0105, lot H3 : distcp de répertoires HDFS vers un bucket du projet, puis vérification.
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
        placeholder: 's3a://lac-projet/hdfs',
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
  // F3.3 (lot L05) : une LECTURE exécutée par graal-api sur un entrepôt, résultat en fichier ou en table.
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
      // Facultatif avec un programme principal : exécuté AVANT lui (autoexec : %LET, OPTIONS, LIBNAME).
      { ...script('sasProgram', 'sasProgramHelp'), required: false },
      {
        name: 'sasMainProgram',
        option: 'program',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'programmes/principal.sas',
        help: 'sasMainProgramHelp',
        pattern: SAS_PROJECT_PATH,
      },
      // L'archive et le dépôt composent `archive` / `repository` (`compose`) : ils s'excluent.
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
        placeholder: 'https://git.exemple.fr/equipe/projet-sas.git',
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
        placeholder: 's3://<bucket>/rapports',
        help: 'sasOutputHelp',
        pattern: SAS_OUTPUT,
      },
      INSTANCE,
    ],
    refine: [
      // Un programme : des lignes, ou un programme principal — dans le projet (archive, dépôt) ou, sans
      // projet, dans /workspace, où arrivent les Bibliothèques du job (comme graal-api et le MCP).
      {
        check: (values) => strings(values['lines']).length > 0 || text(values['sasMainProgram']),
        path: 'lines',
      },
      // L'archive et le dépôt s'excluent (graal-api refuse les deux en 400).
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
              // Scellé par graal-api à l'écriture avec la clé du job. Seule une SAISIE part : ce formulaire
              // crée (ou duplique) un job, et un `enc:v1:…` relu appartient à un autre job.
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
        // Jamais repris (scellé pour l'autre job) : le champ reste vide, l'écran demande de le ressaisir.
        [SAS_PASSWORD_TO_REENTER]: field('password') ? true : undefined,
      });
    },
  },
  // ADR 0110 : un pipeline dlt tiré d'un dépôt git, lancé dans l'image dlt de la plateforme (aucune image du client).
  {
    type: 'dlt',
    icon: DatabaseIcon,
    group: 'data',
    contract: 'DltOptions',
    fields: [
      // Mêmes clés que le dépôt d'un projet SAS (même valeur initiale) ; pas de sous-dossier : `project_dir` en tient lieu.
      {
        name: 'repositoryUrl',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        label: 'dltRepositoryUrl',
        help: 'dltRepositoryUrlHelp',
        placeholder: 'https://git.exemple.fr/data/pipelines.git',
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
      // Un point d'entrée, et un seul (règle croisée) : `python -m <module>` ou `python <fichier>`.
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
      // La sortie réseau du run (hôte git, API lues) : les connexions `http` du projet vers ces hôtes.
      {
        name: 'dltConnections',
        option: 'connections',
        kind: 'list',
        codec: 'list',
        initial: [],
        // Choisies par leur NOM dans les connexions du projet (retour de Vincent, 2026-11-06).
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
              // Scellé par graal-api à l'écriture avec la clé du job, comme pour sas : seule une SAISIE part.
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
        // Scellé pour l'autre job : jamais repris, l'écran demande de le ressaisir (comme sas).
        [SAS_PASSWORD_TO_REENTER]: field('password') ? true : undefined,
      });
    },
  },
  // ADR 0118 : les migrations dbmate d'un dépôt git, lancées dans l'image dbmate de la plateforme (aucune image du client).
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
        placeholder: 'https://git.exemple.fr/data/base.git',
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
      // La base visée : la liaison `destination` donne DATABASE_URL ; les connexions réseau ouvrent la sortie du run.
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
    // `after` ne s'exécute qu'après `up` ou `migrate`.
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
  // Calcul distribué.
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
    // §3.22 (2026-11-09) : Java (jar, classe, -D) ou Python (un fichier OU un module) ; le langage choisit
    // les champs montrés, un champ masqué ne part pas (l'API refuse les champs de l'autre langage, 400).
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
        // Le runner Spark n'est ni dans l'image beam-java ni dans beam-python : refusé par l'API (400).
        choices: ['direct', 'flink'],
        help: 'runnerHelp',
      },
      { ...PROPERTIES, visibleWhen: beamJava },
      INSTANCE,
      // Le cluster Flink du run n'existe qu'avec le FlinkRunner (`FlinkClusterSpec`).
      { ...instance('jobManagerInstanceType', 'job_manager_instance_type'), visibleWhen: beamOnFlink },
      { ...instance('taskManagerInstanceType', 'task_manager_instance_type'), visibleWhen: beamOnFlink },
      { ...taskManagers(1, 0), visibleWhen: beamOnFlink },
    ],
    // `language` n'est émis que pour Python : un job Java reste octet pour octet celui d'avant (défaut `java`).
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
    // Un Pulsar standalone démarré par graal dans le pod du run, puis le programme de l'utilisateur.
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
  // Lot L02 (ADR 0042 §4) : un .ipynb exécuté de bout en bout par nbclient dans l'image jupyter ;
  // le notebook exécuté et son HTML partent dans un run MLflow du projet. Un chemin dans les fichiers
  // du job OU le notebook collé ; les paramètres sont un objet JSON (le champ `keyvalue` des patterns
  // ne sait pas ajouter une première paire, voir ml-forms.ts), injectés après la cellule `parameters`.
  {
    type: 'notebook',
    icon: FileCode2Icon,
    group: 'ml',
    contract: 'NotebookOptions',
    // Les motifs font aussi entrer ces champs facultatifs dans le schéma zod : sans eux, la règle
    // croisée ci-dessous ne les verrait pas (un objet zod retire les clés qu'il ne déclare pas).
    fields: [
      {
        name: 'notebook',
        option: 'notebook',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'analyse.ipynb',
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
      // Exactement l'un des deux : le chemin d'un .ipynb des fichiers du job, ou le notebook collé ;
      // et des paramètres, s'il y en a, en objet JSON.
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
  // Apprentissage : N pods indexés avec rendez-vous (registre §0).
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
  // JVM et conteneurs.
  {
    type: 'docker',
    icon: ShipIcon,
    group: 'jvm',
    contract: 'DockerOptions',
    // L'image du job EST `options.image` : pas de seconde image (`docker_image`) à l'édition.
    imageOverride: false,
    fields: [
      {
        name: 'image',
        option: 'image',
        kind: 'text',
        codec: 'text',
        required: true,
        initial: '',
        placeholder: 'harbor.exemple.fr/projet/traitement:1.0.0',
        help: 'imageHelp',
        pattern: IMAGE_REFERENCE,
      },
      {
        name: 'command',
        option: 'command',
        kind: 'text',
        codec: 'text',
        initial: '',
        placeholder: 'python -m traitement',
      },
      {
        name: 'port',
        option: 'port',
        kind: 'text',
        codec: 'text',
        initial: '',
        pattern: /^\d{1,5}$/u,
        // Aucune URL publique d'un job continu (décision B, 2026-11-26) : le Service seul, dans le cluster.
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

// --- champs communs à tous les types ----------------------------------------

/** `name` du contrat : le legacy acceptait n'importe quoi ; les ressources k8s, non. */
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
  // Un job planifié crée ses runs seul : il lui faut l'infrastructure qu'un clic sur « Exécuter »
  // aurait demandée (`CronSchedule.infrastructure_id`, 400 `MISSING_PARAMETER` sinon).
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
 * Valeurs initiales de l'assistant : les champs communs, puis ceux de TOUS les types. Les clés
 * partagées (`instanceType`, `module`, `lines`…) ont la même valeur initiale d'un type à l'autre
 * (vérifié par test) : changer de type ne perd ni ne réinitialise ce qui a été saisi.
 */
export const allJobDefaults = (): FormValues =>
  Object.assign({}, jobCommonDefaults, ...JOB_TYPES.map((type) => JOB_TYPE_REGISTRY[type].defaults));

/** Valeurs initiales complètes pour un type donné (communes + spécifiques). */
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
 * Valeurs du formulaire → corps de `POST /projects/{projectId}/jobs` (schéma `Job`).
 * `continuous` n'est jamais posé : son seul effet legacy était de basculer sur le type `docker`,
 * qui est désormais un type à part entière (registre §4.3).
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
 * `Job` du contrat → valeurs du formulaire, pour « Dupliquer ». Le nom repart vide : deux jobs
 * d'un projet ne portent pas le même, et c'est à l'utilisateur de le choisir.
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
    // Dupliquer garde les connexions liées : le préfixe est un contrat du CODE du job (ADR 0109).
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
