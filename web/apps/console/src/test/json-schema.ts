// SPDX-License-Identifier: Apache-2.0
/**
 * Validator of the subset of JSON Schema emitted by pydantic 2 (`model_json_schema()`):
 * `$ref` to `#/$defs/…`, `type` (including `null`), `properties`, `required`, `items`, `enum`,
 * `const`, `anyOf`, `oneOf` + `discriminator` (`propertyName`, `mapping`), `minItems`,
 * `maxItems`, `additionalProperties`.
 *
 * Used to validate the output of `toDag` against the snapshot of the low-code engine schema
 * (`features/editor/fixtures/lowcode-dag.schema.json`), without Python or any extra dependency.
 *
 * **Strict on properties**, like `test/openapi.ts`: pydantic IGNORES an unknown key
 * (`extra='ignore'`), so a typo (`partitionBy` for `partition_by`) would get through the
 * engine and produce wrong code without a word. Here, it is a violation.
 */
export type JsonSchema = {
  $ref?: string;
  $defs?: Record<string, JsonSchema>;
  type?: string | string[];
  properties?: Record<string, JsonSchema>;
  required?: string[];
  items?: JsonSchema;
  enum?: unknown[];
  const?: unknown;
  anyOf?: JsonSchema[];
  oneOf?: JsonSchema[];
  discriminator?: { propertyName: string; mapping?: Record<string, string> };
  minItems?: number;
  maxItems?: number;
  additionalProperties?: boolean | JsonSchema;
};

function resolve(schema: JsonSchema, root: JsonSchema): JsonSchema {
  let current = schema;
  const seen = new Set<string>();
  while (current.$ref) {
    if (seen.has(current.$ref)) throw new Error(`$ref circulaire : ${current.$ref}`);
    seen.add(current.$ref);
    const name = current.$ref.replace(/^#\/\$defs\//u, '');
    const target = root.$defs?.[name];
    if (!target) throw new Error(`$ref notfound : ${current.$ref}`);
    current = target;
  }
  return current;
}

const typeOf = (value: unknown): string => {
  if (value === null) return 'null';
  if (Array.isArray(value)) return 'array';
  if (typeof value === 'number') return Number.isInteger(value) ? 'integer' : 'number';
  return typeof value;
};

const matchesType = (value: unknown, type: string): boolean => {
  const actual = typeOf(value);
  return actual === type || (type === 'number' && actual === 'integer');
};

export function validateJsonSchema(
  value: unknown,
  schema: JsonSchema,
  root: JsonSchema = schema,
  path = '$',
): string[] {
  const resolved = resolve(schema, root);
  const errors: string[] = [];

  if (resolved.const !== undefined && value !== resolved.const)
    errors.push(`${path}: ${JSON.stringify(resolved.const)} expected, got ${JSON.stringify(value)}`);
  if (resolved.enum && !resolved.enum.includes(value))
    errors.push(`${path}: ${JSON.stringify(value)} not in ${JSON.stringify(resolved.enum)}`);

  if (resolved.discriminator?.mapping && typeOf(value) === 'object') {
    const tag = (value as Record<string, unknown>)[resolved.discriminator.propertyName];
    const ref = typeof tag === 'string' ? resolved.discriminator.mapping[tag] : undefined;
    if (!ref) {
      errors.push(
        `${path}.${resolved.discriminator.propertyName}: ${JSON.stringify(tag)} not in ` +
          JSON.stringify(Object.keys(resolved.discriminator.mapping)),
      );
      return errors;
    }
    return [...errors, ...validateJsonSchema(value, { $ref: ref }, root, path)];
  }

  const branches = resolved.anyOf ?? resolved.oneOf;
  if (branches) {
    const outcomes = branches.map((branch) => validateJsonSchema(value, branch, root, path));
    const passing = outcomes.filter((outcome) => outcome.length === 0).length;
    if (passing === 0) {
      // The closest branch says the most useful things.
      const closest = [...outcomes].sort((a, b) => a.length - b.length)[0] ?? [];
      errors.push(`${path}: no branch matches (closest: ${closest.join(' ; ')})`);
    } else if (resolved.oneOf && passing > 1) {
      errors.push(`${path}: ${passing} oneOf branches match`);
    }
  }

  if (resolved.type) {
    const types = Array.isArray(resolved.type) ? resolved.type : [resolved.type];
    if (!types.some((type) => matchesType(value, type))) {
      errors.push(`${path}: ${types.join('|')} expected, got ${typeOf(value)}`);
      return errors;
    }
  }

  if (Array.isArray(value)) {
    if (resolved.minItems !== undefined && value.length < resolved.minItems)
      errors.push(`${path}: at least ${resolved.minItems} item(s)`);
    if (resolved.maxItems !== undefined && value.length > resolved.maxItems)
      errors.push(`${path}: at most ${resolved.maxItems} item(s)`);
    if (resolved.items)
      value.forEach((item, index) =>
        errors.push(...validateJsonSchema(item, resolved.items!, root, `${path}[${index}]`)),
      );
  } else if (typeOf(value) === 'object' && (resolved.properties || resolved.additionalProperties)) {
    const record = value as Record<string, unknown>;
    for (const name of resolved.required ?? [])
      if (!(name in record)) errors.push(`${path}.${name}: required, missing`);
    for (const [name, item] of Object.entries(record)) {
      const property = resolved.properties?.[name];
      if (property) errors.push(...validateJsonSchema(item, property, root, `${path}.${name}`));
      else if (typeof resolved.additionalProperties === 'object')
        errors.push(...validateJsonSchema(item, resolved.additionalProperties, root, `${path}.${name}`));
      else if (resolved.additionalProperties !== true)
        errors.push(`${path}.${name}: property unknown to the engine (pydantic would silently ignore it)`);
    }
  }
  return errors;
}
