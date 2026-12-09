// SPDX-License-Identifier: Apache-2.0
/** Opération JSON Patch RFC 6902 (seul format d'édition accepté par le backend). */
export type JsonPatchOperation =
  | { op: 'add'; path: string; value: unknown }
  | { op: 'replace'; path: string; value: unknown }
  | { op: 'remove'; path: string };

const escape = (segment: string) => segment.replace(/~/g, '~0').replace(/\//g, '~1');

const isObject = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

/**
 * Diff minimal entre deux objets → JSON Patch RFC 6902.
 * Les tableaux sont remplacés en bloc (`replace`) : le backend n'accepte pas d'index positionnel.
 */
export function toJsonPatch(before: unknown, after: unknown, path = ''): JsonPatchOperation[] {
  if (Object.is(before, after)) return [];
  if (!isObject(before) || !isObject(after)) {
    if (after === undefined) return [{ op: 'remove', path }];
    return [{ op: 'replace', path, value: after }];
  }
  const operations: JsonPatchOperation[] = [];
  for (const key of new Set([...Object.keys(before), ...Object.keys(after)])) {
    const childPath = `${path}/${escape(key)}`;
    const hadKey = key in before;
    const hasKey = key in after;
    if (hadKey && !hasKey) operations.push({ op: 'remove', path: childPath });
    else if (!hadKey && hasKey) operations.push({ op: 'add', path: childPath, value: after[key] });
    else if (!deepEqual(before[key], after[key])) {
      if (isObject(before[key]) && isObject(after[key]))
        operations.push(...toJsonPatch(before[key], after[key], childPath));
      else operations.push({ op: 'replace', path: childPath, value: after[key] });
    }
  }
  return operations;
}

function deepEqual(a: unknown, b: unknown): boolean {
  if (Object.is(a, b)) return true;
  if (Array.isArray(a) && Array.isArray(b))
    return a.length === b.length && a.every((item, i) => deepEqual(item, b[i]));
  if (isObject(a) && isObject(b)) {
    const keys = Object.keys(a);
    return (
      keys.length === Object.keys(b).length && keys.every((key) => key in b && deepEqual(a[key], b[key]))
    );
  }
  return false;
}
