// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { DagConversionError } from './dag';
import { formatChecks, parseChecks } from './quality';

const reason = (text: string): string => {
  try {
    parseChecks('q', text);
  } catch (error) {
    return error instanceof DagConversionError ? error.reason : 'autre';
  }
  return 'accepté';
};

describe('parseChecks — un contrôle par ligne, forme du moteur', () => {
  it('lit les sept contrôles du moteur', () => {
    expect(
      parseChecks(
        'q',
        [
          'not_null(id)',
          'unique(id, jour)',
          'between(montant, min=0, max=1000.5)',
          "regex(code, '^[0-9]{2,5}$')",
          'row_count(max=10)',
          'freshness(maj, 3600)',
          "in_set(statut, 'ouvert', \"l'autre\", 1, 2.5, true)",
        ].join('\n'),
      ),
    ).toEqual([
      { check: 'not_null', column: 'id' },
      { check: 'unique', columns: ['id', 'jour'] },
      { check: 'between', column: 'montant', min: 0, max: 1000.5 },
      // La virgule du quantificateur est entre apostrophes : elle ne coupe pas.
      { check: 'regex', column: 'code', pattern: '^[0-9]{2,5}$' },
      { check: 'row_count', max: 10 },
      { check: 'freshness', column: 'maj', max_age_seconds: 3600 },
      { check: 'in_set', column: 'statut', values: ['ouvert', "l'autre", 1, 2.5, true] },
    ]);
  });

  it('positionnel ou nommé : même contrôle ; severity sur chacun ; lignes vides ignorées', () => {
    expect(parseChecks('q', 'between(v, 1, 2)\n\n')).toEqual(parseChecks('q', 'between(v, min=1, max=2)'));
    expect(parseChecks('q', 'freshness(d, max_age_seconds=60)')).toEqual(
      parseChecks('q', 'freshness(d, 60)'),
    );
    expect(parseChecks('q', 'not_null(id, severity=warning)')).toEqual([
      { check: 'not_null', column: 'id', severity: 'warning' },
    ]);
    expect(parseChecks('q', 'row_count(min=1, severity=error)')).toEqual([
      { check: 'row_count', min: 1, severity: 'error' },
    ]);
  });

  it('refuse ce que le moteur refuserait, en nommant la ligne', () => {
    expect(reason('inconnu(x)')).toBe('badCheck');
    expect(reason('not_null()')).toBe('badCheck');
    expect(reason("not_null('id')")).toBe('badCheck');
    expect(reason('between(v)')).toBe('badCheck');
    expect(reason('between(v, min=5, max=1)')).toBe('badCheck');
    expect(reason('row_count(min=-1)')).toBe('badCheck');
    expect(reason('row_count(min=1.5)')).toBe('badCheck');
    expect(reason('freshness(d, 0)')).toBe('badCheck');
    expect(reason('regex(c, motif_sans_guillemets)')).toBe('badCheck');
    expect(reason("regex(c, 'non fermé)")).toBe('badCheck');
    expect(reason('unique(a, a)')).toBe('badCheck');
    expect(reason('in_set(c)')).toBe('badCheck');
    expect(reason('not_null(id, severity=fatal)')).toBe('badCheck');
    expect(reason('not_null(id, inconnu=1)')).toBe('badCheck');
    expect(reason('not_null(df.col)')).toBe('badColumn');
    expect(reason(Array.from({ length: 65 }, () => 'not_null(id)').join('\n'))).toBe('badCheck');
    expect(reason('  ')).toBe('missingParam');
  });
});

describe('formatChecks — l’inverse exact', () => {
  it('parseChecks(formatChecks(checks)) rend les mêmes contrôles', () => {
    const checks = parseChecks(
      'q',
      [
        'not_null(id, severity=warning)',
        'unique(id, jour)',
        'between(montant, max=10)',
        `regex(code, "^l'[a-z]+$")`,
        'row_count(min=0, max=3)',
        'freshness(maj, 86400)',
        "in_set(statut, 'a', 1, false)",
      ].join('\n'),
    );
    const text = formatChecks(checks);
    expect(text).toBeDefined();
    expect(parseChecks('q', text)).toEqual(checks);
  });

  it('rend `undefined` sur ce qui ne s’écrit pas dans la syntaxe (le moteur l’ouvrirait faux)', () => {
    expect(formatChecks([])).toBeUndefined();
    expect(formatChecks([{ check: 'inconnu', column: 'x' }])).toBeUndefined();
    expect(formatChecks([{ check: 'regex', column: 'x', pattern: `a'b"c` }])).toBeUndefined();
    expect(formatChecks([{ check: 'not_null', column: 'x', extra: 1 }])).toBeUndefined();
    expect(formatChecks([{ check: 'not_null', column: 'x', severity: 'fatal' }])).toBeUndefined();
  });
});
