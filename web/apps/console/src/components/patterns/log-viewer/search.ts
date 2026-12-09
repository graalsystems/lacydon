// SPDX-License-Identifier: Apache-2.0
/** Recherche plein texte (insensible à la casse) dans les lignes de log, sans les séquences ANSI. */
export type LogMatch = { line: number; start: number; end: number };

export function findMatches(lines: readonly string[], query: string, limit = 10_000): LogMatch[] {
  const needle = query.trim().toLowerCase();
  if (needle.length === 0) return [];
  const matches: LogMatch[] = [];
  for (let line = 0; line < lines.length && matches.length < limit; line++) {
    const haystack = (lines[line] ?? '').toLowerCase();
    let from = 0;
    for (let index = haystack.indexOf(needle, from); index !== -1; index = haystack.indexOf(needle, from)) {
      matches.push({ line, start: index, end: index + needle.length });
      from = index + needle.length;
      if (matches.length >= limit) break;
    }
  }
  return matches;
}

export type Piece = { text: string; start: number; match: 'none' | 'match' | 'current' };

/**
 * Coupe un texte [offset, offset + text.length[ selon les correspondances de la ligne.
 * `current` = index (dans `ranges`) de la correspondance active, ou -1.
 */
export function splitByMatches(
  text: string,
  offset: number,
  ranges: readonly { start: number; end: number; current: boolean }[],
): Piece[] {
  const pieces: Piece[] = [];
  let cursor = 0;
  const end = text.length;
  for (const range of ranges) {
    const s = Math.max(range.start - offset, 0);
    const e = Math.min(range.end - offset, end);
    if (e <= 0 || s >= end || e <= s) continue;
    if (s > cursor) pieces.push({ text: text.slice(cursor, s), start: offset + cursor, match: 'none' });
    pieces.push({ text: text.slice(s, e), start: offset + s, match: range.current ? 'current' : 'match' });
    cursor = e;
  }
  if (cursor < end) pieces.push({ text: text.slice(cursor), start: offset + cursor, match: 'none' });
  return pieces;
}
