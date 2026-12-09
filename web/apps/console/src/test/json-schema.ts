// SPDX-License-Identifier: Apache-2.0
/**
 * Validateur du sous-ensemble de JSON Schema qu'émet pydantic 2 (`model_json_schema()`) :
 * `$ref` vers `#/$defs/…`, `type` (dont `null`), `properties`, `required`, `items`, `enum`,
 * `const`, `anyOf`, `oneOf` + `discriminator` (`propertyName`, `mapping`), `minItems`,
 * `maxItems`, `additionalProperties`.
 *
 * Sert à valider la sortie de `toDag` contre l'instantané du schéma du moteur low-code
 * (`features/editor/fixtures/lowcode-dag.schema.json`), sans Python ni dépendance de plus.
 *
 * **Strict sur les propriétés**, comme `test/openapi.ts` : pydantic IGNORE une clé inconnue
 * (`extra='ignore'`), donc une faute de frappe (`partitionBy` pour `partition_by`) passerait le
 * moteur et produirait un code faux sans un mot. Ici, elle est une violation.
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
    if (!target) throw new Error(`$ref introuvable : ${current.$ref}`);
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
    errors.push(`${path} : ${JSON.stringify(resolved.const)} attendu, ${JSON.stringify(value)} reçu`);
  if (resolved.enum && !resolved.enum.includes(value))
    errors.push(`${path} : ${JSON.stringify(value)} hors de ${JSON.stringify(resolved.enum)}`);

  if (resolved.discriminator?.mapping && typeOf(value) === 'object') {
    const tag = (value as Record<string, unknown>)[resolved.discriminator.propertyName];
    const ref = typeof tag === 'string' ? resolved.discriminator.mapping[tag] : undefined;
    if (!ref) {
      errors.push(
        `${path}.${resolved.discriminator.propertyName} : ${JSON.stringify(tag)} hors de ` +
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
      // La branche la plus proche dit le plus de choses utiles.
      const closest = [...outcomes].sort((a, b) => a.length - b.length)[0] ?? [];
      errors.push(`${path} : aucune branche ne correspond (la plus proche : ${closest.join(' ; ')})`);
    } else if (resolved.oneOf && passing > 1) {
      errors.push(`${path} : ${passing} branches de oneOf correspondent`);
    }
  }

  if (resolved.type) {
    const types = Array.isArray(resolved.type) ? resolved.type : [resolved.type];
    if (!types.some((type) => matchesType(value, type))) {
      errors.push(`${path} : ${types.join('|')} attendu, ${typeOf(value)} reçu`);
      return errors;
    }
  }

  if (Array.isArray(value)) {
    if (resolved.minItems !== undefined && value.length < resolved.minItems)
      errors.push(`${path} : au moins ${resolved.minItems} élément(s)`);
    if (resolved.maxItems !== undefined && value.length > resolved.maxItems)
      errors.push(`${path} : au plus ${resolved.maxItems} élément(s)`);
    if (resolved.items)
      value.forEach((item, index) =>
        errors.push(...validateJsonSchema(item, resolved.items!, root, `${path}[${index}]`)),
      );
  } else if (typeOf(value) === 'object' && (resolved.properties || resolved.additionalProperties)) {
    const record = value as Record<string, unknown>;
    for (const name of resolved.required ?? [])
      if (!(name in record)) errors.push(`${path}.${name} : requis, absent`);
    for (const [name, item] of Object.entries(record)) {
      const property = resolved.properties?.[name];
      if (property) errors.push(...validateJsonSchema(item, property, root, `${path}.${name}`));
      else if (typeof resolved.additionalProperties === 'object')
        errors.push(...validateJsonSchema(item, resolved.additionalProperties, root, `${path}.${name}`));
      else if (resolved.additionalProperties !== true)
        errors.push(`${path}.${name} : propriété inconnue du moteur (pydantic l'ignorerait en silence)`);
    }
  }
  return errors;
}
