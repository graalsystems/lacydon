// SPDX-License-Identifier: Apache-2.0
import { column, DagConversionError } from './dag';

/**
 * Tâche « Contrôles qualité » (`expect`, lot L07 §7) : le texte du nœud ↔ les `checks` du moteur
 * (`lowcode/src/etl/dag/schemas/quality.py`).
 *
 * Le canevas ne range que du texte (`metadata.flow`) : un contrôle par ligne, dans une syntaxe
 * d'appel lisible, que `formatChecks` réécrit à l'identique (`parseChecks(formatChecks(x))` = `x`) :
 *
 *     not_null(id)
 *     unique(id, jour)
 *     between(montant, min=0, max=1000)        ← ou between(montant, 0, 1000)
 *     regex(code, '^[0-9]{5}$')
 *     row_count(min=1)
 *     freshness(horodatage, 86400)             ← ou max_age_seconds=86400
 *     in_set(statut, 'ouvert', 'clos', 1, true)
 *
 * Chaque contrôle accepte `severity=warning` (ou `error`, le défaut du moteur) : un `warning` en
 * échec laisse passer le run, un `error` le fait échouer. Une valeur texte est entre apostrophes
 * (ou guillemets, sans échappement : un motif qui contient les deux est refusé).
 *
 * Mêmes bornes que le moteur, vérifiées ici pour nommer le nœud : 64 contrôles, 32 colonnes par
 * `unique`, 1 000 valeurs par `in_set`, `min` ≤ `max`, au moins une borne. Le motif d'un `regex`
 * est compilé par le MOTEUR (syntaxe Python) : la console ne le juge pas.
 */
export const CHECK_KINDS = [
  'not_null',
  'unique',
  'between',
  'regex',
  'row_count',
  'freshness',
  'in_set',
] as const;
export type CheckKind = (typeof CHECK_KINDS)[number];

export type SetValue = string | number | boolean;
export type QualityCheck = {
  check: CheckKind;
  column?: string;
  columns?: string[];
  min?: number;
  max?: number;
  pattern?: string;
  max_age_seconds?: number;
  values?: SetValue[];
  severity?: 'error' | 'warning';
};

const MAX_CHECKS = 64;
const MAX_UNIQUE = 32;
const MAX_SET_VALUES = 1000;
const MAX_PATTERN = 1024;
const MAX_AGE = 10 * 366 * 86_400;

type Argument = { key?: string; raw: string; quoted: boolean };

/** `a, 'b, c', key=1` → trois arguments ; une virgule entre guillemets ne coupe pas. */
function splitArguments(nodeId: string, line: string, inner: string): Argument[] {
  const parts: string[] = [];
  let current = '';
  let quote: string | null = null;
  for (const char of inner) {
    if (quote) {
      if (char === quote) quote = null;
      current += char;
    } else if (char === "'" || char === '"') {
      quote = char;
      current += char;
    } else if (char === ',') {
      parts.push(current);
      current = '';
    } else current += char;
  }
  if (quote) throw new DagConversionError(nodeId, 'badCheck', line);
  parts.push(current);
  const trimmed = parts.map((part) => part.trim());
  if (trimmed.length === 1 && trimmed[0] === '') return [];
  return trimmed.map((part) => {
    if (part === '') throw new DagConversionError(nodeId, 'badCheck', line);
    const named = /^([a-z_]+)\s*=\s*(.*)$/u.exec(part);
    const key = named?.[1];
    const value = (named ? named[2]! : part).trim();
    const quoted = /^(['"]).*\1$/su.test(value) && value.length >= 2;
    return { ...(key ? { key } : {}), raw: quoted ? value.slice(1, -1) : value, quoted };
  });
}

function numberOf(nodeId: string, line: string, argument: Argument | undefined): number | undefined {
  if (!argument) return undefined;
  if (argument.quoted || !/^-?\d+(\.\d+)?$/u.test(argument.raw))
    throw new DagConversionError(nodeId, 'badCheck', line);
  return Number(argument.raw);
}

function integerOf(nodeId: string, line: string, argument: Argument | undefined, min: number, max: number) {
  const value = numberOf(nodeId, line, argument);
  if (value !== undefined && (!Number.isInteger(value) || value < min || value > max))
    throw new DagConversionError(nodeId, 'badCheck', line);
  return value;
}

const valueOf = (argument: Argument): SetValue =>
  argument.quoted
    ? argument.raw
    : /^-?\d+(\.\d+)?$/u.test(argument.raw)
      ? Number(argument.raw)
      : argument.raw === 'true' || argument.raw === 'false'
        ? argument.raw === 'true'
        : argument.raw;

function parseLine(nodeId: string, line: string): QualityCheck {
  const match = /^([a-z_]+)\s*\((.*)\)$/su.exec(line);
  const kind = match?.[1] as CheckKind | undefined;
  if (!match || !kind || !(CHECK_KINDS as readonly string[]).includes(kind))
    throw new DagConversionError(nodeId, 'badCheck', line);
  const all = splitArguments(nodeId, line, match[2] ?? '');
  const named = new Map<string, Argument>();
  for (const argument of all.filter((item) => item.key)) {
    if (named.has(argument.key!)) throw new DagConversionError(nodeId, 'badCheck', line);
    named.set(argument.key!, argument);
  }
  const positional = all.filter((item) => !item.key);
  const take = (name: string, index: number) => named.get(name) ?? positional[index];
  const allowed = (...names: string[]) => {
    for (const key of named.keys())
      if (key !== 'severity' && !names.includes(key)) throw new DagConversionError(nodeId, 'badCheck', line);
  };
  const columnAt = (index: number) => {
    const argument = positional[index];
    if (!argument || argument.quoted) throw new DagConversionError(nodeId, 'badCheck', line);
    return column(nodeId, argument.raw);
  };
  const bounds = (min: number | undefined, max: number | undefined) => {
    if (min === undefined && max === undefined) throw new DagConversionError(nodeId, 'badCheck', line);
    if (min !== undefined && max !== undefined && min > max)
      throw new DagConversionError(nodeId, 'badCheck', line);
    return { ...(min !== undefined ? { min } : {}), ...(max !== undefined ? { max } : {}) };
  };
  const expectPositional = (count: number) => {
    if (positional.length > count) throw new DagConversionError(nodeId, 'badCheck', line);
  };

  const severityArgument = named.get('severity');
  let severity: QualityCheck['severity'];
  if (severityArgument) {
    if (severityArgument.raw !== 'error' && severityArgument.raw !== 'warning')
      throw new DagConversionError(nodeId, 'badCheck', line);
    severity = severityArgument.raw;
  }

  let check: QualityCheck;
  switch (kind) {
    case 'not_null':
      allowed();
      expectPositional(1);
      check = { check: kind, column: columnAt(0) };
      break;
    case 'unique': {
      allowed();
      const columns = positional.map((_, index) => columnAt(index));
      if (columns.length === 0 || columns.length > MAX_UNIQUE || new Set(columns).size !== columns.length)
        throw new DagConversionError(nodeId, 'badCheck', line);
      check = { check: kind, columns };
      break;
    }
    case 'between':
      allowed('min', 'max');
      expectPositional(3);
      check = {
        check: kind,
        column: columnAt(0),
        ...bounds(numberOf(nodeId, line, take('min', 1)), numberOf(nodeId, line, take('max', 2))),
      };
      break;
    case 'regex': {
      allowed('pattern');
      expectPositional(2);
      const pattern = take('pattern', 1);
      if (!pattern || !pattern.quoted || pattern.raw.length === 0 || pattern.raw.length > MAX_PATTERN)
        throw new DagConversionError(nodeId, 'badCheck', line);
      check = { check: kind, column: columnAt(0), pattern: pattern.raw };
      break;
    }
    case 'row_count':
      allowed('min', 'max');
      expectPositional(2);
      check = {
        check: kind,
        ...bounds(
          integerOf(nodeId, line, take('min', 0), 0, Number.MAX_SAFE_INTEGER),
          integerOf(nodeId, line, take('max', 1), 0, Number.MAX_SAFE_INTEGER),
        ),
      };
      break;
    case 'freshness': {
      allowed('max_age_seconds');
      expectPositional(2);
      const age = integerOf(nodeId, line, take('max_age_seconds', 1), 1, MAX_AGE);
      if (age === undefined) throw new DagConversionError(nodeId, 'badCheck', line);
      check = { check: kind, column: columnAt(0), max_age_seconds: age };
      break;
    }
    case 'in_set': {
      allowed();
      const values = positional.slice(1).map(valueOf);
      if (values.length === 0 || values.length > MAX_SET_VALUES)
        throw new DagConversionError(nodeId, 'badCheck', line);
      check = { check: kind, column: columnAt(0), values };
      break;
    }
  }
  return severity ? { ...check, severity } : check;
}

/** Le texte du nœud (un contrôle par ligne, lignes vides ignorées) → `checks` du moteur. */
export function parseChecks(nodeId: string, value: string | undefined): QualityCheck[] {
  const lines = (value ?? '')
    .split(/\r?\n/u)
    .map((line) => line.trim())
    .filter(Boolean);
  if (lines.length === 0) throw new DagConversionError(nodeId, 'missingParam', 'checks');
  if (lines.length > MAX_CHECKS) throw new DagConversionError(nodeId, 'badCheck', `> ${MAX_CHECKS}`);
  return lines.map((line) => parseLine(nodeId, line));
}

/** Colonnes citées par les contrôles (le moteur les exige dans le schéma propagé). */
export const citedColumns = (checks: QualityCheck[]): string[] =>
  checks.flatMap((check) => (check.column ? [check.column] : (check.columns ?? [])));

/** Un texte entre apostrophes, ou guillemets s'il en contient ; `undefined` s'il porte les deux. */
function quote(value: string): string | undefined {
  if (!value.includes("'")) return `'${value}'`;
  if (!value.includes('"')) return `"${value}"`;
  return undefined;
}

const formatValue = (value: unknown): string | undefined =>
  typeof value === 'string'
    ? quote(value)
    : typeof value === 'number' && Number.isFinite(value)
      ? String(value)
      : typeof value === 'boolean'
        ? String(value)
        : undefined;

/**
 * L'inverse : `checks` du moteur → le texte du nœud. `undefined` si un contrôle ne s'écrit pas
 * dans cette syntaxe (champ inconnu, motif qui porte apostrophe ET guillemet…) : l'import le
 * refuse en le nommant plutôt que d'ouvrir un contrôle faux.
 */
export function formatChecks(checks: unknown): string | undefined {
  if (!Array.isArray(checks) || checks.length === 0) return undefined;
  const lines: string[] = [];
  for (const item of checks) {
    if (typeof item !== 'object' || item === null) return undefined;
    const check = item as Record<string, unknown>;
    const kind = check['check'];
    const args: string[] = [];
    const known = new Set(['check', 'severity']);
    const push = (name: string, render: (value: unknown) => string | undefined, keyword?: string) => {
      known.add(name);
      if (check[name] === undefined || check[name] === null) return true;
      const text = render(check[name]);
      if (text === undefined) return false;
      args.push(keyword ? `${keyword}=${text}` : text);
      return true;
    };
    const plain = (value: unknown) => (typeof value === 'string' && value ? value : undefined);
    const number = (value: unknown) =>
      typeof value === 'number' && Number.isFinite(value) ? String(value) : undefined;
    let ok = true;
    switch (kind) {
      case 'not_null':
        ok = push('column', plain);
        break;
      case 'unique':
        ok = push('columns', (value) =>
          Array.isArray(value) && value.length > 0 && value.every((name) => typeof name === 'string' && name)
            ? value.join(', ')
            : undefined,
        );
        break;
      case 'between':
        ok = push('column', plain) && push('min', number, 'min') && push('max', number, 'max');
        break;
      case 'regex':
        ok =
          push('column', plain) &&
          push('pattern', (value) => (typeof value === 'string' ? quote(value) : undefined));
        break;
      case 'row_count':
        ok = push('min', number, 'min') && push('max', number, 'max');
        break;
      case 'freshness':
        ok = push('column', plain) && push('max_age_seconds', number);
        break;
      case 'in_set':
        ok =
          push('column', plain) &&
          push('values', (value) => {
            if (!Array.isArray(value) || value.length === 0) return undefined;
            const rendered = value.map(formatValue);
            return rendered.every((text) => text !== undefined) ? rendered.join(', ') : undefined;
          });
        break;
      default:
        return undefined;
    }
    if (!ok || Object.keys(check).some((key) => !known.has(key))) return undefined;
    const severity = check['severity'];
    if (severity !== undefined) {
      if (severity !== 'error' && severity !== 'warning') return undefined;
      args.push(`severity=${severity}`);
    }
    lines.push(`${String(kind)}(${args.join(', ')})`);
  }
  return lines.join('\n');
}
