// SPDX-License-Identifier: Apache-2.0
import { parse } from 'yaml';
// The authoritative contract is the backend's (`backend/protocol`), NOT the frozen copy in
// `packages/api/contract/` (it has already diverged: `compatible_framework`, `vars`). `?raw`: Vite
// reads the file as text, with no Node types in the console.
import commonSource from '../../../../../backend/protocol/src/main/resources/common-v100.yaml?raw';
import mergedSource from '../../../../../backend/protocol/src/main/resources/merged.yaml?raw';

/**
 * Validator of the subset of OpenAPI 3.0 used by `merged.yaml`: `type`, `properties`,
 * `items`, `required`, `enum`, `format: date-time`, `additionalProperties`, `allOf`, `oneOf`,
 * `anyOf`, `discriminator`, `nullable`, and `$ref`s that are local or point to `common-v100.yaml`.
 *
 * Written by hand rather than with ajv: ajv does not read OpenAPI 3.0 (`nullable`, `discriminator`,
 * cross-file `$ref`) without two more dependencies, for 150 lines of logic.
 *
 * Two choices, made to catch a mock that **invents**:
 *   1. **Strict on properties**: a key absent from the schema is a violation, unless the
 *      schema declares `additionalProperties`. OpenAPI tolerates extra keys by default; a mock
 *      that adds some makes the screen believe a piece of data exists, and that is precisely what
 *      we want to see fail.
 *   2. **A single, explicit tolerance**: a schema reduced to `{type: object}` — neither properties nor
 *      `additionalProperties` — is the generator's translation of a Java `Object`: the value
 *      of a `Map<String, Object>` (`metadata`, `vars`) or `Patch.value`. The backend puts
 *      numbers, strings and booleans in it. Such a value is accepted whatever its type.
 *
 * Extra keys are judged at the level that COMPOSES the schema (`allOf`, discriminator branch):
 * `JobPage` = `allOf: [Page, {content}]`, and `content` is not "extra" for `Page` alone.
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

/** `{jobId}` and `:jobId` are both written `{}`: only the shape of the path counts. */
const shape = (path: string) => path.replace(/\{[^}]+\}/gu, '{}').replace(/:[A-Za-z_]+/gu, '{}');

export type ContractOperation = { path: string; method: string; operation: Operation };

/**
 * Contract operation for a method and a concrete or template path (`/jobs/abc/runs` or
 * `/jobs/:jobId/runs`). Contract paths that carry a query (`/code?download`) are compared on
 * their path part, and preferred when the request carries that marker.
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
  // A literal segment wins over a parameter (`/tenants/me` before `/tenants/{tenantId}`).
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
    if (!target) throw new Error(`$ref not found: ${current.$ref} (from ${doc})`);
    current = target;
  }
  return { schema: current, doc: where };
}

/** `{type: object}` alone, without properties: the translation of a Java `Object`. See the header. */
const isJavaObject = (schema: Schema) =>
  schema.type === 'object' && !schema.properties && schema.additionalProperties === undefined && !schema.$ref;

const ISO_DATE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/u;

/** Known properties of a schema, `allOf` and discriminator branch included. */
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
 * `expanded`: schemas whose discriminator has already been followed on THIS value. A branch
 * (`CronSchedule`) inherits from its parent through `allOf: [Schedule]`, which carries the same discriminator:
 * without this guard, parent and branch pass the value back and forth forever.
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
    return resolved.nullable ? [] : [`${path}: null not allowed (the contract does not declare nullable)`];
  }
  if (resolved.enum && !resolved.enum.includes(value)) {
    errors.push(`${path}: ${JSON.stringify(value)} outside the enum ${JSON.stringify(resolved.enum)}`);
  }
  for (const part of resolved.allOf ?? [])
    errors.push(...validate(value, part, path, where, expanded, false));
  if (resolved.oneOf || resolved.anyOf) {
    const branches = resolved.oneOf ?? resolved.anyOf ?? [];
    const ok = branches.filter((branch) => validate(value, branch, path, where).length === 0).length;
    if (ok === 0) errors.push(`${path}: no branch of ${resolved.oneOf ? 'oneOf' : 'anyOf'} matches`);
  }

  const type = resolved.type ?? (resolved.properties ? 'object' : undefined);
  switch (type) {
    case 'string':
      if (typeof value !== 'string') errors.push(`${path}: string expected, got ${typeof value}`);
      else if (resolved.format === 'date-time' && !ISO_DATE_TIME.test(value))
        errors.push(`${path}: ISO 8601 date-time expected, got "${value}"`);
      break;
    case 'integer':
      if (!Number.isInteger(value)) errors.push(`${path}: integer expected, got ${JSON.stringify(value)}`);
      break;
    case 'number':
      if (typeof value !== 'number') errors.push(`${path}: number expected, got ${typeof value}`);
      break;
    case 'boolean':
      if (typeof value !== 'boolean') errors.push(`${path}: boolean expected, got ${typeof value}`);
      break;
    case 'array':
      if (!Array.isArray(value)) errors.push(`${path}: array expected, got ${typeof value}`);
      else if (resolved.items)
        value.forEach((item, index) =>
          errors.push(...validate(item, resolved.items!, `${path}[${index}]`, where)),
        );
      break;
    case 'object': {
      if (typeof value !== 'object' || Array.isArray(value)) {
        errors.push(`${path}: object expected, got ${Array.isArray(value) ? 'array' : typeof value}`);
        break;
      }
      const record = value as Record<string, unknown>;
      for (const name of resolved.required ?? [])
        if (!(name in record)) errors.push(`${path}.${name}: required by the contract, missing`);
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
          errors.push(`${path}.${name}: property absent from the schema (the mock invents it)`);
      }
      break;
    }
    default:
      break;
  }
  return errors;
}

const bare = (mediaType: string) => (mediaType.split(';')[0] ?? '').trim();

/** Response schema of an operation for `status` / `mediaType`, or the reason why there is none. */
export function responseSchema(
  operation: Operation,
  status: number,
  mediaType: string,
): { schema?: Schema; declared: string[]; problem?: string } {
  // Repository rule 2: a disabled feature answers 501 `feature_disabled` on ANY
  // operation. It is a cross-cutting convention, which the contract does not repeat operation by
  // operation: the body is then the common `Error` schema.
  if (status === 501) {
    return bare(mediaType) === 'application/vnd.graal.systems.v1.error+json'
      ? { declared: [bare(mediaType)], schema: { $ref: 'common-v100.yaml#/components/schemas/Error' } }
      : { declared: [], problem: `a 501 must carry the error media type, got "${bare(mediaType)}"` };
  }
  // Known gap in the contract, not in the mock: the backend's creations answer 201
  // (`ServerResponse.created(...)`, e.g. `JobHandler#createRunForJob`) where the contract declares 200.
  // The body is then validated against the 200 schema.
  const declaredStatus =
    status === 201 && !operation.responses?.['201'] && operation.responses?.['200'] ? '200' : String(status);
  const response = operation.responses?.[declaredStatus] ?? operation.responses?.['default'];
  if (!response) return { declared: [], problem: `status ${status} absent from the contract` };
  const content = response.content ?? {};
  const declared = Object.keys(content).map(bare);
  const entry = Object.entries(content).find(([type]) => bare(type) === bare(mediaType));
  if (!entry)
    return {
      declared,
      problem: `media type "${bare(mediaType)}" not declared (${declared.join(', ') || 'no body'})`,
    };
  return { declared, ...(entry[1].schema ? { schema: entry[1].schema } : {}) };
}

/** Schema of an operation's request body for a given media type. */
export function requestSchema(operation: Operation, mediaType: string): Schema | undefined {
  const content = operation.requestBody?.content ?? {};
  const entry = Object.entries(content).find(([type]) => bare(type) === bare(mediaType));
  return entry?.[1].schema;
}

/** Query parameters that the contract declares `required` and that the request does not send. */
export function missingRequiredQuery(operation: Operation, query: string): string[] {
  const sent = new URLSearchParams(query);
  return (operation.parameters ?? [])
    .filter((parameter) => parameter.in === 'query' && parameter.required && parameter.name)
    .map((parameter) => parameter.name!)
    .filter((name) => !sent.has(name));
}
