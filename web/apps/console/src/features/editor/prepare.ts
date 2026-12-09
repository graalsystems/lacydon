// SPDX-License-Identifier: Apache-2.0
import {
  column,
  DagConversionError,
  list,
  requireColumns,
  unquote,
  type LowCodeColumn,
  type LowCodeTaskType,
  type Schema,
  type ColumnType,
  toColumnType,
} from './dag';
import {
  DATE_FORMATS,
  WINDOW_WITH_COLUMN,
  WINDOW_WITH_OFFSET,
  WINDOW_WITH_SIZE,
  type NodeParams,
  type NodeTypeId,
} from './node-types';

/**
 * Boîtes de préparation de données (2026-09-28) : les champs texte d'un nœud → les paramètres
 * d'une tâche du moteur (`lowcode/src/etl/dag/schemas/transforms.py`), et le schéma de sortie.
 *
 * Même règle que `toDag` : ce que le moteur refuserait est refusé ici, en nommant le nœud, et le
 * schéma est propagé comme le fait `SchemaVisitor` (`visitors/visitor_schema.py`) — c'est ce qui
 * permet de vérifier les colonnes des nœuds suivants. Une entrée sans schéma (lecture sans
 * `structure`) est refusée (`missingStructure`), comme le fait le moteur.
 *
 * Aucune valeur n'est interprétée comme du code : l'expression d'une colonne calculée devient un
 * ARBRE (`{type: 'multiply', left, right}`), que le moteur traduit dans chaque langage.
 */
export type PreparedTask = {
  type: LowCodeTaskType;
  params: Record<string, unknown>;
  schema: Schema;
};

const NUMERIC: ColumnType[] = ['int32', 'int64', 'double'];
const WIDE_INT: ColumnType[] = ['int64'];

const isNumeric = (type: ColumnType) => NUMERIC.includes(type);

/** Type d'une somme ou d'un produit : `double` s'il y a un décimal, sinon l'entier le plus large. */
const numericResult = (...types: ColumnType[]): ColumnType =>
  types.includes('double') ? 'double' : types.some((type) => WIDE_INT.includes(type)) ? 'int64' : 'int32';

const required = (nodeId: string, name: string, value: string | undefined): string => {
  const trimmed = (value ?? '').trim();
  if (!trimmed) throw new DagConversionError(nodeId, 'missingParam', name);
  return trimmed;
};

const columns = (nodeId: string, value: string | undefined, name: string, allowEmpty = false): string[] => {
  const names = list(value).map((item) => column(nodeId, item));
  if (names.length === 0 && !allowEmpty) throw new DagConversionError(nodeId, 'missingParam', name);
  const seen = new Set<string>();
  for (const item of names) {
    if (seen.has(item)) throw new DagConversionError(nodeId, 'badColumn', item);
    seen.add(item);
  }
  return names;
};

function integer(nodeId: string, value: string | undefined, min: number, max: number): number {
  const text = (value ?? '').trim();
  const parsed = Number(text);
  if (!/^\d+$/u.test(text) || parsed < min || parsed > max)
    throw new DagConversionError(nodeId, 'badNumber', text);
  return parsed;
}

/** `date desc, region` → `[{name, direction}]`. */
function order(
  nodeId: string,
  value: string | undefined,
  name: string,
): { name: string; direction: string }[] {
  const items = list(value).map((item) => {
    const [columnName, direction = 'asc', ...rest] = item.split(/\s+/u);
    const normalized = direction.toLowerCase();
    if (rest.length > 0 || (normalized !== 'asc' && normalized !== 'desc'))
      throw new DagConversionError(nodeId, 'badOrder', item);
    return { name: column(nodeId, columnName ?? ''), direction: normalized };
  });
  if (items.length === 0) throw new DagConversionError(nodeId, 'missingParam', name);
  return items;
}

/** Littéral saisi : nombre, `true`/`false`, sinon texte (guillemets retirés). */
function scalar(value: string): string | number | boolean {
  const text = value.trim();
  if (/^(['"]).*\1$/u.test(text)) return unquote(text);
  if (/^-?\d+(\.\d+)?$/u.test(text)) return Number(text);
  if (text === 'true' || text === 'false') return text === 'true';
  return text;
}

const accepts = (type: ColumnType, value: string | number | boolean): boolean =>
  typeof value === 'boolean'
    ? type === 'bool'
    : typeof value === 'number'
      ? Number.isInteger(value)
        ? isNumeric(type)
        : type === 'double'
      : type === 'str';

// ── Expression d'une colonne calculée ─────────────────────────────────────────

export type Expression =
  | { type: 'column'; name: string }
  | { type: 'literal'; value: number }
  | { type: 'add' | 'subtract' | 'multiply' | 'divide'; left: Expression; right: Expression };

const OPERATORS: Record<string, 'add' | 'subtract' | 'multiply' | 'divide'> = {
  '+': 'add',
  '-': 'subtract',
  '*': 'multiply',
  '/': 'divide',
};

/**
 * `qte * (prix + 1)` → arbre. Grammaire : colonnes, nombres, `+ - * /`, parenthèses ; `*` et `/`
 * avant `+` et `-`, de gauche à droite. Rien d'autre : pas de fonction, pas de texte.
 */
export function parseExpression(nodeId: string, source: string | undefined): Expression {
  const text = (source ?? '').trim();
  const tokens = text.match(/\d+(?:\.\d+)?|[\p{L}_][\p{L}\p{N}_]*|[-+*/()]|\S/gu) ?? [];
  let index = 0;
  const fail = (): never => {
    throw new DagConversionError(nodeId, 'badExpression', text);
  };
  const peek = () => tokens[index];
  const primary = (): Expression => {
    const token = tokens[index++];
    if (token === undefined) return fail();
    if (token === '(') {
      const inner = sum();
      if (tokens[index++] !== ')') fail();
      return inner;
    }
    if (token === '-' && /^\d/u.test(peek() ?? ''))
      return { type: 'literal', value: -Number(tokens[index++]) };
    if (/^\d/u.test(token)) return { type: 'literal', value: Number(token) };
    if (/^[\p{L}_]/u.test(token)) return { type: 'column', name: column(nodeId, token) };
    return fail();
  };
  const product = (): Expression => {
    let left = primary();
    while (peek() === '*' || peek() === '/') {
      const operator = OPERATORS[tokens[index++]!]!;
      left = { type: operator, left, right: primary() };
    }
    return left;
  };
  const sum = (): Expression => {
    let left = product();
    while (peek() === '+' || peek() === '-') {
      const operator = OPERATORS[tokens[index++]!]!;
      left = { type: operator, left, right: product() };
    }
    return left;
  };
  if (tokens.length === 0) fail();
  const tree = sum();
  if (index !== tokens.length) fail();
  return tree;
}

function expressionType(nodeId: string, types: Map<string, ColumnType>, expression: Expression): ColumnType {
  if (expression.type === 'column') {
    const type = types.get(expression.name);
    if (!type) throw new DagConversionError(nodeId, 'unknownColumn', expression.name);
    if (!isNumeric(type)) throw new DagConversionError(nodeId, 'badType', expression.name);
    return type;
  }
  if (expression.type === 'literal') return Number.isInteger(expression.value) ? 'int32' : 'double';
  const left = expressionType(nodeId, types, expression.left);
  const right = expressionType(nodeId, types, expression.right);
  return expression.type === 'divide' ? 'double' : numericResult(left, right);
}

// ── Les nœuds ─────────────────────────────────────────────────────────────────

/** Ajoute la colonne, ou remplace son type à sa place. */
function put(schema: LowCodeColumn[], name: string, type: ColumnType): LowCodeColumn[] {
  return schema.some((item) => item.name === name)
    ? schema.map((item) => (item.name === name ? { name, type } : item))
    : [...schema, { name, type }];
}

/** Colonnes vérifiées si le schéma est connu. */
function check(nodeId: string, schema: Schema, names: string[]): void {
  if (schema) requireColumns(nodeId, schema, names);
}

function typeOf(nodeId: string, schema: LowCodeColumn[], name: string): ColumnType {
  const found = schema.find((item) => item.name === name);
  if (!found) throw new DagConversionError(nodeId, 'unknownColumn', name);
  return found.type;
}

function requireText(nodeId: string, schema: Schema, name: string): void {
  if (schema && typeOf(nodeId, schema, name) !== 'str') throw new DagConversionError(nodeId, 'badType', name);
}

export function prepareTask(
  nodeId: string,
  nodeType: NodeTypeId,
  params: NodeParams,
  inputs: Schema[],
): PreparedTask {
  // Le moteur refuse une tâche de préparation dont l'entrée n'a pas de schéma
  // (`SchemaVisitor.input_schema`) : la console aussi, en le disant.
  if (inputs.some((input) => input === undefined)) throw new DagConversionError(nodeId, 'missingStructure');
  const schema = inputs[0];
  switch (nodeType) {
    case 'sort': {
      const items = order(nodeId, params.sortBy, 'sortBy');
      check(
        nodeId,
        schema,
        items.map((item) => item.name),
      );
      return { type: 'order', params: { columns: items }, schema };
    }
    case 'distinct': {
      const names = columns(nodeId, params.columns, 'columns', true);
      check(nodeId, schema, names);
      return { type: 'distinct', params: names.length > 0 ? { columns: names } : {}, schema };
    }
    case 'rename': {
      const oldName = column(nodeId, required(nodeId, 'oldName', params.oldName));
      const newName = column(nodeId, required(nodeId, 'newName', params.newName));
      check(nodeId, schema, [oldName]);
      return {
        type: 'rename',
        params: { old_name: oldName, new_name: newName },
        schema: schema?.map((item) => (item.name === oldName ? { ...item, name: newName } : item)),
      };
    }
    case 'drop': {
      const names = columns(nodeId, params.columns, 'columns');
      check(nodeId, schema, names);
      return {
        type: 'drop',
        params: { columns: names },
        schema: schema?.filter((item) => !names.includes(item.name)),
      };
    }
    case 'select': {
      const names = columns(nodeId, params.columns, 'columns');
      check(nodeId, schema, names);
      return {
        type: 'select',
        params: { columns: names },
        schema: schema ? names.map((name) => ({ name, type: typeOf(nodeId, schema, name) })) : undefined,
      };
    }
    case 'union': {
      if (inputs.length > 16) throw new DagConversionError(nodeId, 'tooManyInputs');
      const known = inputs.filter((item): item is LowCodeColumn[] => item !== undefined);
      const first = known[0];
      for (const other of known.slice(1)) {
        const names = (items: LowCodeColumn[]) =>
          items
            .map((item) => item.name)
            .sort()
            .join(',');
        if (names(other) !== names(first!)) throw new DagConversionError(nodeId, 'badUnion');
      }
      return {
        type: 'union',
        params: { distinct: params.distinct === 'true' },
        schema: known.length === inputs.length ? first : undefined,
      };
    }
    case 'limit':
      return { type: 'limit', params: { n: integer(nodeId, params.n, 0, 1_000_000_000) }, schema };
    case 'sample': {
      const text = (params.fraction ?? '').trim().replace(',', '.');
      const fraction = Number(text);
      if (!/^\d+(\.\d+)?$/u.test(text) || !(fraction > 0 && fraction <= 1))
        throw new DagConversionError(nodeId, 'badNumber', params.fraction ?? '');
      const seed = (params.seed ?? '').trim();
      return {
        type: 'sample',
        params: { fraction, ...(seed ? { seed: integer(nodeId, seed, 0, 2 ** 31 - 1) } : {}) },
        schema,
      };
    }
    case 'compute': {
      const output = column(nodeId, required(nodeId, 'output', params.output));
      const expression = parseExpression(nodeId, params.expression);
      if (!schema) throw new DagConversionError(nodeId, 'missingStructure');
      const types = new Map(schema.map((item) => [item.name, item.type]));
      const result = expressionType(nodeId, types, expression);
      return { type: 'compute', params: { column: output, expression }, schema: put(schema, output, result) };
    }
    case 'cast': {
      const casts = list(params.casts).map((pair) => {
        const [name, type, ...rest] = pair.split(':').map((part) => part.trim());
        const target = toColumnType(type ?? '');
        if (!name || !target || rest.length > 0) throw new DagConversionError(nodeId, 'badType', pair);
        return { name: column(nodeId, name), type: target };
      });
      if (casts.length === 0) throw new DagConversionError(nodeId, 'missingParam', 'casts');
      check(
        nodeId,
        schema,
        casts.map((item) => item.name),
      );
      return {
        type: 'cast',
        params: { columns: casts },
        schema: schema
          ? casts.reduce((current, item) => put(current, item.name, item.type), schema)
          : undefined,
      };
    }
    case 'fillNull': {
      const values: Record<string, string | number | boolean> = {};
      for (const pair of list(params.values)) {
        const at = pair.indexOf('=');
        if (at < 1) throw new DagConversionError(nodeId, 'badValue', pair);
        const name = column(nodeId, pair.slice(0, at).trim());
        const value = scalar(pair.slice(at + 1));
        if (schema && !accepts(typeOf(nodeId, schema, name), value))
          throw new DagConversionError(nodeId, 'badValue', pair);
        values[name] = value;
      }
      if (Object.keys(values).length === 0) throw new DagConversionError(nodeId, 'missingParam', 'values');
      return { type: 'fill_null', params: { values }, schema };
    }
    case 'dropNull': {
      const names = columns(nodeId, params.columns, 'columns');
      check(nodeId, schema, names);
      return {
        type: 'drop_null',
        params: { columns: names, how: params.how === 'all' ? 'all' : 'any' },
        schema,
      };
    }
    case 'pivot': {
      const index = columns(nodeId, params.index, 'index');
      const pivotColumn = column(nodeId, required(nodeId, 'pivotColumn', params.pivotColumn));
      const valueColumn = column(nodeId, required(nodeId, 'valueColumn', params.valueColumn));
      const aggregation = params.aggregation ?? 'sum';
      const values = list(params.pivotValues).map(unquote);
      if (values.length === 0) throw new DagConversionError(nodeId, 'missingParam', 'pivotValues');
      if (!schema) throw new DagConversionError(nodeId, 'missingStructure');
      requireColumns(nodeId, schema, [...index, pivotColumn, valueColumn]);
      requireText(nodeId, schema, pivotColumn);
      const valueType = typeOf(nodeId, schema, valueColumn);
      if (aggregation !== 'count' && !isNumeric(valueType))
        throw new DagConversionError(nodeId, 'badType', valueColumn);
      const result: ColumnType =
        aggregation === 'count'
          ? 'int64'
          : aggregation === 'mean'
            ? 'double'
            : aggregation === 'sum'
              ? numericResult(valueType, 'int64')
              : valueType;
      return {
        type: 'pivot',
        params: {
          index,
          pivot_column: pivotColumn,
          value_column: valueColumn,
          aggregation,
          pivot_values: values,
        },
        schema: [
          ...index.map((name) => ({ name, type: typeOf(nodeId, schema, name) })),
          ...values.map((name) => ({ name, type: result })),
        ],
      };
    }
    case 'unpivot': {
      const ids = columns(nodeId, params.idColumns, 'idColumns', true);
      const values = columns(nodeId, params.valueColumns, 'valueColumns');
      const variable = column(nodeId, required(nodeId, 'variableColumn', params.variableColumn));
      const value = column(nodeId, required(nodeId, 'valueColumn', params.valueColumn));
      if (!schema) throw new DagConversionError(nodeId, 'missingStructure');
      requireColumns(nodeId, schema, [...ids, ...values]);
      const types = values.map((name) => typeOf(nodeId, schema, name));
      const numeric = types.every(isNumeric);
      if (!numeric && new Set(types).size > 1)
        throw new DagConversionError(nodeId, 'badType', values.join(', '));
      return {
        type: 'unpivot',
        params: { id_columns: ids, value_columns: values, variable_column: variable, value_column: value },
        schema: [
          ...ids.map((name) => ({ name, type: typeOf(nodeId, schema, name) })),
          { name: variable, type: 'str' },
          { name: value, type: numeric ? numericResult(...types) : types[0]! },
        ],
      };
    }
    case 'window': {
      const fn = params.function ?? 'row_number';
      const partitionBy = columns(nodeId, params.partitionBy, 'partitionBy', true);
      const orderBy = order(nodeId, params.orderBy, 'orderBy');
      const output = column(nodeId, required(nodeId, 'output', params.output));
      const reads = (WINDOW_WITH_COLUMN as readonly string[]).includes(fn);
      const target = reads ? column(nodeId, required(nodeId, 'column', params.column)) : undefined;
      // `offset` (lag, lead) : défaut 1 ; `size` (fenêtre glissante) : obligatoire. Bornes du
      // moteur : 1 à 1 000 lignes (`MAX_WINDOW_ROWS`).
      const offset = (WINDOW_WITH_OFFSET as readonly string[]).includes(fn)
        ? integer(nodeId, params.offset?.trim() || '1', 1, 1000)
        : undefined;
      const size = (WINDOW_WITH_SIZE as readonly string[]).includes(fn)
        ? integer(nodeId, required(nodeId, 'size', params.size), 1, 1000)
        : undefined;
      check(nodeId, schema, [...partitionBy, ...orderBy.map((item) => item.name)]);
      let result: ColumnType = 'int32';
      if (target) {
        if (!schema) throw new DagConversionError(nodeId, 'missingStructure');
        const type = typeOf(nodeId, schema, target);
        if (fn === 'lag' || fn === 'lead') result = type;
        else if (!isNumeric(type)) throw new DagConversionError(nodeId, 'badType', target);
        else result = fn === 'rolling_mean' ? 'double' : numericResult(type, 'int64');
      }
      return {
        type: 'window',
        params: {
          function: fn,
          partition_by: partitionBy,
          order_by: orderBy,
          ...(target ? { column: target } : {}),
          ...(offset !== undefined ? { offset } : {}),
          ...(size !== undefined ? { size } : {}),
          output,
        },
        schema: schema ? put(schema, output, result) : undefined,
      };
    }
    case 'explode': {
      const name = column(nodeId, required(nodeId, 'column', params.column));
      const separator = params.separator ?? '';
      if (separator.length === 0) throw new DagConversionError(nodeId, 'missingParam', 'separator');
      requireText(nodeId, schema, name);
      return { type: 'explode', params: { column: name, separator }, schema };
    }
    case 'string': {
      const name = column(nodeId, required(nodeId, 'column', params.column));
      const output = (params.output ?? '').trim();
      if (output) column(nodeId, output);
      requireText(nodeId, schema, name);
      return {
        type: 'string',
        params: { column: name, operation: params.operation ?? 'upper', ...(output ? { output } : {}) },
        schema: schema ? put(schema, output || name, 'str') : undefined,
      };
    }
    case 'datePart': {
      const name = column(nodeId, required(nodeId, 'column', params.column));
      const output = column(nodeId, required(nodeId, 'output', params.output));
      requireText(nodeId, schema, name);
      return {
        type: 'date_part',
        params: { column: name, part: params.part ?? 'year', output },
        schema: schema ? put(schema, output, 'int32') : undefined,
      };
    }
    // ── Lot « fonctions » (2026-10-27) ──────────────────────────────────────
    case 'deduplicate': {
      const keys = columns(nodeId, params.keys, 'keys');
      const orderBy = order(nodeId, params.orderBy, 'orderBy');
      for (const item of orderBy)
        if (keys.includes(item.name)) throw new DagConversionError(nodeId, 'badOrder', item.name);
      check(nodeId, schema, [...keys, ...orderBy.map((item) => item.name)]);
      return { type: 'deduplicate', params: { keys, order_by: orderBy }, schema };
    }
    case 'regex': {
      const name = column(nodeId, required(nodeId, 'column', params.column));
      const operation = params.operation === 'replace' ? 'replace' : 'extract';
      const pattern = params.pattern ?? '';
      if (pattern.length === 0) throw new DagConversionError(nodeId, 'missingParam', 'pattern');
      const groups = portableGroups(nodeId, pattern);
      const output = (params.output ?? '').trim();
      if (output) column(nodeId, output);
      requireText(nodeId, schema, name);
      let extra: Record<string, unknown>;
      if (operation === 'extract') {
        const group = integer(nodeId, params.group?.trim() || '1', 0, 9);
        if (group > groups) throw new DagConversionError(nodeId, 'badNumber', String(group));
        extra = { group };
      } else {
        const replacement = params.replacement ?? '';
        if (/[\\$]/u.test(replacement) || replacement.length > 256)
          throw new DagConversionError(nodeId, 'badValue', replacement);
        extra = { replacement };
      }
      return {
        type: 'regex',
        params: { column: name, operation, pattern, ...extra, ...(output ? { output } : {}) },
        schema: schema ? put(schema, output || name, 'str') : undefined,
      };
    }
    case 'dateParse': {
      const name = column(nodeId, required(nodeId, 'column', params.column));
      const format = params.dateFormat ?? '';
      if (!(DATE_FORMATS as readonly string[]).includes(format))
        throw new DagConversionError(nodeId, 'badValue', format);
      const output = (params.output ?? '').trim();
      if (output) column(nodeId, output);
      requireText(nodeId, schema, name);
      return {
        type: 'date_parse',
        params: { column: name, format, ...(output ? { output } : {}) },
        schema: schema ? put(schema, output || name, 'str') : undefined,
      };
    }
    case 'bin': {
      const name = column(nodeId, required(nodeId, 'column', params.column));
      const output = column(nodeId, required(nodeId, 'output', params.output));
      const edges = list(params.edges).map((item) => {
        const text = item.trim();
        if (!/^-?\d+(\.\d+)?$/u.test(text)) throw new DagConversionError(nodeId, 'badNumber', text);
        return Number(text);
      });
      const labels = list(params.labels).map(unquote);
      if (edges.length < 2) throw new DagConversionError(nodeId, 'missingParam', 'edges');
      const increasing = edges.every((edge, index) => index === 0 || edge > edges[index - 1]!);
      if (
        !increasing ||
        edges.length > 51 ||
        labels.length !== edges.length - 1 ||
        new Set(labels).size !== labels.length ||
        labels.some((label) => label === '')
      )
        throw new DagConversionError(nodeId, 'badBins');
      if (!schema) throw new DagConversionError(nodeId, 'missingStructure');
      if (!isNumeric(typeOf(nodeId, schema, name))) throw new DagConversionError(nodeId, 'badType', name);
      return {
        type: 'bin',
        params: { column: name, edges, labels, output },
        schema: put(schema, output, 'str'),
      };
    }
    default:
      throw new DagConversionError(nodeId, 'unsupportedNode');
  }
}

/**
 * Le sous-ensemble d'expressions régulières commun aux moteurs (`lowcode/src/etl/dag/portable.py`,
 * même règle, refus nommé `badPattern`) ; rend le nombre de groupes capturants. Le moteur revérifie
 * avec la VRAIE grammaire de Python : ce contrôle ne sert qu'à dire tôt ce qu'il refuserait.
 */
function portableGroups(nodeId: string, pattern: string): number {
  const fail = (): never => {
    throw new DagConversionError(nodeId, 'badPattern', pattern);
  };
  // eslint-disable-next-line no-control-regex -- refuser les caractères de contrôle, c'est le but
  if (pattern.length > 256 || /[\u0000-\u001f\u007f]/u.test(pattern)) fail();
  let groups = 0;
  let inClass = false;
  for (let index = 0; index < pattern.length; index++) {
    const char = pattern[index]!;
    if (char === '\\') {
      const next = pattern[index + 1] ?? '';
      if (!'.\\-[](){}*+?|^$/dtn'.includes(next) || next === '') fail();
      index++;
      continue;
    }
    if (inClass) {
      if (char === ']') inClass = false;
      else if (char === '[' || ['&&', '--', '~~'].includes(pattern.slice(index, index + 2))) fail();
      continue;
    }
    if (char === '[') {
      inClass = true;
      if (pattern.startsWith('[:', index) || pattern.startsWith('[^:', index)) fail();
      const skip = pattern.startsWith('[^', index) ? 2 : 1;
      if (pattern[index + skip] === ']') fail();
      index += skip - 1;
      continue;
    }
    if (char === '(') {
      if (pattern.startsWith('(?', index)) {
        if (!pattern.startsWith('(?:', index)) fail();
      } else groups++;
      continue;
    }
    if (char === '{') {
      const quantifier = /^\{(\d+)(,(\d*))?\}/u.exec(pattern.slice(index));
      if (!quantifier || index === 0) return fail();
      if (Math.max(Number(quantifier[1]), Number(quantifier[3] || 0)) > 1000) fail();
      index += quantifier[0].length - 1;
      if (pattern[index + 1] === '+') fail();
      continue;
    }
    if (char === '}') fail();
    if ('*+?'.includes(char) && pattern[index + 1] === '+') fail();
  }
  if (inClass) fail();
  try {
    // Sans le drapeau « u » : il refuserait « \- » hors d'une classe, que les moteurs acceptent.
    new RegExp(pattern);
  } catch {
    fail();
  }
  return groups;
}
