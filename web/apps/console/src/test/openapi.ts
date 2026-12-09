// SPDX-License-Identifier: Apache-2.0
import { parse } from 'yaml';
// Le contrat qui fait foi est celui du backend (`backend/protocol`), PAS la copie figée de
// `packages/api/contract/` (elle a déjà divergé : `compatible_framework`, `vars`). `?raw` : Vite
// lit le fichier en texte, sans types Node dans la console.
import commonSource from '../../../../../backend/protocol/src/main/resources/common-v100.yaml?raw';
import mergedSource from '../../../../../backend/protocol/src/main/resources/merged.yaml?raw';

/**
 * Validateur du sous-ensemble d'OpenAPI 3.0 qu'emploie `merged.yaml` : `type`, `properties`,
 * `items`, `required`, `enum`, `format: date-time`, `additionalProperties`, `allOf`, `oneOf`,
 * `anyOf`, `discriminator`, `nullable`, et les `$ref` locaux ou vers `common-v100.yaml`.
 *
 * Écrit à la main plutôt qu'avec ajv : ajv ne lit pas l'OpenAPI 3.0 (`nullable`, `discriminator`,
 * `$ref` inter-fichiers) sans deux dépendances de plus, pour 150 lignes de logique.
 *
 * Deux choix, faits pour attraper un mock qui **invente** :
 *   1. **Strict sur les propriétés** : une clé absente du schéma est une violation, sauf si le
 *      schéma déclare `additionalProperties`. OpenAPI tolère les clés en trop par défaut ; un mock
 *      qui en ajoute fait croire à l'écran qu'une donnée existe, et c'est précisément ce qu'on
 *      veut voir tomber.
 *   2. **Une seule tolérance, nommée** : un schéma réduit à `{type: object}` — ni propriétés, ni
 *      `additionalProperties` — est la traduction, par le générateur, d'un `Object` Java : valeur
 *      d'une `Map<String, Object>` (`metadata`, `vars`) ou `Patch.value`. Le backend y met des
 *      nombres, des chaînes, des booléens. Une telle valeur est acceptée quel que soit son type.
 *
 * Les clés en trop se jugent au niveau qui COMPOSE le schéma (`allOf`, branche de discriminant) :
 * `JobPage` = `allOf: [Page, {content}]`, et `content` n'est pas « en trop » pour `Page` seul.
 */
export type Schema = {
  type?: string;
  format?: string;
  properties?: Record<string, Schema>;
  items?: Schema;
  required?: string[];
  enum?: unknown[];
  nullable?: boolean;
  additionalProperties?: boolean | Schema;
  allOf?: Schema[];
  oneOf?: Schema[];
  anyOf?: Schema[];
  discriminator?: { propertyName: string; mapping?: Record<string, string> };
  $ref?: string;
};

type Operation = {
  operationId?: string;
  parameters?: { name?: string; in?: string; required?: boolean }[];
  requestBody?: { content?: Record<string, { schema?: Schema }> };
  responses?: Record<string, { content?: Record<string, { schema?: Schema }> }>;
};
type Document = {
  paths?: Record<string, Record<string, Operation>>;
  components?: { schemas?: Record<string, Schema> };
};

const DOCS: Record<string, Document> = {
  merged: parse(mergedSource) as Document,
  common: parse(commonSource) as Document,
};

export const contract = DOCS['merged']!;

const METHODS = ['get', 'post', 'put', 'patch', 'delete'] as const;

/** `{jobId}` et `:jobId` s'écrivent tous deux `{}` : seule la forme du chemin compte. */
const shape = (path: string) => path.replace(/\{[^}]+\}/gu, '{}').replace(/:[A-Za-z_]+/gu, '{}');

export type ContractOperation = { path: string; method: string; operation: Operation };

/**
 * Opération du contrat pour une méthode et un chemin concret ou gabarit (`/jobs/abc/runs` ou
 * `/jobs/:jobId/runs`). Les chemins du contrat qui portent une query (`/code?download`) sont
 * comparés sur leur partie chemin, et préférés quand la requête porte ce marqueur.
 */
export function findOperation(method: string, path: string, query = ''): ContractOperation | undefined {
  const verb = method.toLowerCase();
  const wanted = path.split('/').filter(Boolean);
  const candidates: ContractOperation[] = [];
  for (const [template, item] of Object.entries(contract.paths ?? {})) {
    const operation = item[verb];
    if (!operation || !METHODS.includes(verb as (typeof METHODS)[number])) continue;
    const [templatePath, marker] = template.split('?', 2);
    const parts = (templatePath ?? '').split('/').filter(Boolean);
    if (parts.length !== wanted.length) continue;
    const matches = parts.every((part, index) => {
      const segment = wanted[index] ?? '';
      return /^\{[^}]+\}$/u.test(part) || /^:[A-Za-z_]+$/u.test(segment) || part === segment;
    });
    if (!matches) continue;
    if (marker && !new URLSearchParams(query).has(marker.split('=')[0] ?? '')) continue;
    candidates.push({ path: template, method: verb, operation });
  }
  // Un segment littéral l'emporte sur un paramètre (`/tenants/me` avant `/tenants/{tenantId}`).
  candidates.sort((a, b) => literalCount(b.path) - literalCount(a.path) || (b.path.includes('?') ? 1 : -1));
  return candidates[0];
}

const literalCount = (template: string) =>
  (template.split('?')[0] ?? '').split('/').filter((part) => part && !part.startsWith('{')).length;

export const sameShape = (a: string, b: string) =>
  shape(a.split('?')[0] ?? '') === shape(b.split('?')[0] ?? '');

function resolve(schema: Schema, doc: string): { schema: Schema; doc: string } {
  let current = schema;
  let where = doc;
  const seen = new Set<string>();
  while (current.$ref) {
    const [file, pointer] = current.$ref.split('#', 2);
    if (file) where = file.startsWith('common') ? 'common' : 'merged';
    const key = `${where}#${pointer ?? ''}`;
    if (seen.has(key)) throw new Error(`$ref circulaire : ${key}`);
    seen.add(key);
    const name = (pointer ?? '').split('/').pop() ?? '';
    const target = DOCS[where]?.components?.schemas?.[name];
    if (!target) throw new Error(`$ref introuvable : ${current.$ref} (depuis ${doc})`);
    current = target;
  }
  return { schema: current, doc: where };
}

/** `{type: object}` seul, sans propriétés : la traduction d'un `Object` Java. Voir l'en-tête. */
const isJavaObject = (schema: Schema) =>
  schema.type === 'object' && !schema.properties && schema.additionalProperties === undefined && !schema.$ref;

const ISO_DATE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/u;

/** Propriétés connues d'un schéma, `allOf` et branche de discriminant compris. */
function knownProperties(
  schema: Schema,
  doc: string,
  value: Record<string, unknown>,
  expanded: Set<Schema> = new Set(),
): Set<string> {
  const { schema: resolved, doc: where } = resolve(schema, doc);
  const names = new Set(Object.keys(resolved.properties ?? {}));
  for (const part of resolved.allOf ?? [])
    for (const name of knownProperties(part, where, value, expanded)) names.add(name);
  const branch = expanded.has(resolved) ? undefined : discriminated(resolved, where, value);
  if (branch) {
    expanded.add(resolved);
    for (const name of knownProperties(branch.schema, branch.doc, value, expanded)) names.add(name);
  }
  return names;
}

function discriminated(
  schema: Schema,
  doc: string,
  value: Record<string, unknown>,
): { schema: Schema; doc: string } | undefined {
  const discriminator = schema.discriminator;
  if (!discriminator?.mapping) return undefined;
  const tag = value[discriminator.propertyName];
  const ref = typeof tag === 'string' ? discriminator.mapping[tag] : undefined;
  return ref ? resolve({ $ref: ref }, doc) : undefined;
}

function hasAdditional(schema: Schema, doc: string): boolean {
  const { schema: resolved, doc: where } = resolve(schema, doc);
  if (resolved.additionalProperties !== undefined && resolved.additionalProperties !== false) return true;
  return (resolved.allOf ?? []).some((part) => hasAdditional(part, where));
}

/**
 * `expanded` : schémas dont le discriminant a déjà été suivi sur CETTE valeur. Une branche
 * (`CronSchedule`) hérite de son parent par `allOf: [Schedule]`, qui porte le même discriminant :
 * sans ce garde, parent et branche se renvoient la valeur à l'infini.
 */
export function validate(
  value: unknown,
  schema: Schema,
  path = '$',
  doc = 'merged',
  expanded: Set<Schema> = new Set(),
  checkExtras = true,
): string[] {
  const { schema: resolved, doc: where } = resolve(schema, doc);
  const errors: string[] = [];
  if (isJavaObject(resolved)) return errors;

  if (value === null) {
    return resolved.nullable ? [] : [`${path} : null non autorisé (le contrat ne déclare pas nullable)`];
  }
  if (resolved.enum && !resolved.enum.includes(value)) {
    errors.push(`${path} : ${JSON.stringify(value)} hors de l'énumération ${JSON.stringify(resolved.enum)}`);
  }
  for (const part of resolved.allOf ?? [])
    errors.push(...validate(value, part, path, where, expanded, false));
  if (resolved.oneOf || resolved.anyOf) {
    const branches = resolved.oneOf ?? resolved.anyOf ?? [];
    const ok = branches.filter((branch) => validate(value, branch, path, where).length === 0).length;
    if (ok === 0)
      errors.push(`${path} : aucune branche de ${resolved.oneOf ? 'oneOf' : 'anyOf'} ne correspond`);
  }

  const type = resolved.type ?? (resolved.properties ? 'object' : undefined);
  switch (type) {
    case 'string':
      if (typeof value !== 'string') errors.push(`${path} : chaîne attendue, ${typeof value} reçu`);
      else if (resolved.format === 'date-time' && !ISO_DATE_TIME.test(value))
        errors.push(`${path} : date-time ISO 8601 attendue, « ${value} » reçu`);
      break;
    case 'integer':
      if (!Number.isInteger(value)) errors.push(`${path} : entier attendu, ${JSON.stringify(value)} reçu`);
      break;
    case 'number':
      if (typeof value !== 'number') errors.push(`${path} : nombre attendu, ${typeof value} reçu`);
      break;
    case 'boolean':
      if (typeof value !== 'boolean') errors.push(`${path} : booléen attendu, ${typeof value} reçu`);
      break;
    case 'array':
      if (!Array.isArray(value)) errors.push(`${path} : tableau attendu, ${typeof value} reçu`);
      else if (resolved.items)
        value.forEach((item, index) =>
          errors.push(...validate(item, resolved.items!, `${path}[${index}]`, where)),
        );
      break;
    case 'object': {
      if (typeof value !== 'object' || Array.isArray(value)) {
        errors.push(`${path} : objet attendu, ${Array.isArray(value) ? 'tableau' : typeof value} reçu`);
        break;
      }
      const record = value as Record<string, unknown>;
      for (const name of resolved.required ?? [])
        if (!(name in record)) errors.push(`${path}.${name} : requis par le contrat, absent`);
      for (const [name, property] of Object.entries(resolved.properties ?? {}))
        if (name in record) errors.push(...validate(record[name], property, `${path}.${name}`, where));
      const branch = expanded.has(resolved) ? undefined : discriminated(resolved, where, record);
      if (branch) {
        expanded.add(resolved);
        errors.push(...validate(record, branch.schema, path, branch.doc, expanded, false));
      }
      const known = knownProperties(resolved, where, record);
      const extra = Object.keys(record).filter((name) => !known.has(name));
      const additional = resolved.additionalProperties;
      if (additional && typeof additional === 'object') {
        for (const name of extra)
          errors.push(...validate(record[name], additional, `${path}.${name}`, where));
      } else if (checkExtras && !hasAdditional(resolved, where)) {
        for (const name of extra)
          errors.push(`${path}.${name} : propriété absente du schéma (le mock l'invente)`);
      }
      break;
    }
    default:
      break;
  }
  return errors;
}

const bare = (mediaType: string) => (mediaType.split(';')[0] ?? '').trim();

/** Schéma de la réponse `status` / `mediaType` d'une opération, ou la raison de son absence. */
export function responseSchema(
  operation: Operation,
  status: number,
  mediaType: string,
): { schema?: Schema; declared: string[]; problem?: string } {
  // Règle 2 du dépôt : une fonction coupée répond 501 `feature_disabled` sur N'IMPORTE quelle
  // opération. C'est une convention transverse, que le contrat ne répète pas opération par
  // opération : le corps est alors le schéma `Error` commun.
  if (status === 501) {
    return bare(mediaType) === 'application/vnd.graal.systems.v1.error+json'
      ? { declared: [bare(mediaType)], schema: { $ref: 'common-v100.yaml#/components/schemas/Error' } }
      : { declared: [], problem: `un 501 doit porter le média type error, « ${bare(mediaType)} » reçu` };
  }
  // Écart connu du contrat, pas du mock : les créations du backend répondent 201
  // (`ServerResponse.created(...)`, ex. `JobHandler#createRunForJob`) là où le contrat déclare 200.
  // On valide alors le corps contre le schéma du 200.
  const declaredStatus =
    status === 201 && !operation.responses?.['201'] && operation.responses?.['200'] ? '200' : String(status);
  const response = operation.responses?.[declaredStatus] ?? operation.responses?.['default'];
  if (!response) return { declared: [], problem: `statut ${status} absent du contrat` };
  const content = response.content ?? {};
  const declared = Object.keys(content).map(bare);
  const entry = Object.entries(content).find(([type]) => bare(type) === bare(mediaType));
  if (!entry)
    return {
      declared,
      problem: `média type « ${bare(mediaType)} » non déclaré (${declared.join(', ') || 'aucun corps'})`,
    };
  return { declared, ...(entry[1].schema ? { schema: entry[1].schema } : {}) };
}

/** Schéma du corps de requête d'une opération pour un média type donné. */
export function requestSchema(operation: Operation, mediaType: string): Schema | undefined {
  const content = operation.requestBody?.content ?? {};
  const entry = Object.entries(content).find(([type]) => bare(type) === bare(mediaType));
  return entry?.[1].schema;
}

/** Paramètres de query que le contrat déclare `required` et que la requête n'envoie pas. */
export function missingRequiredQuery(operation: Operation, query: string): string[] {
  const sent = new URLSearchParams(query);
  return (operation.parameters ?? [])
    .filter((parameter) => parameter.in === 'query' && parameter.required && parameter.name)
    .map((parameter) => parameter.name!)
    .filter((name) => !sent.has(name));
}
