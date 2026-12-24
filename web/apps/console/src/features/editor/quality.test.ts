// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { DagConversionError } from './dag';
import { formatChecks, parseChecks } from './quality';

const reason = (text: string): string => {
  try {
    parseChecks('q', text);
  } catch (error) {
    return error instanceof DagConversionError ? error.reason : 'other';
  }
  return 'accepté';
};

describe('parseChecks — one check per line, engine shape', () => {
  it('reads the seven engine checks', () => {
    expect(
      parseChecks(
        'q',
        [
          'not_null(id)',
          'unique(id, day)',
          'between(amount, min=0, max=1000.5)',
          "regex(code, '^[0-9]{2,5}$')",
          'row_count(max=10)',
          'freshness(maj, 3600)',
          "in_set(status, 'open', \"l'other\", 1, 2.5, true)",
        ].join('\n'),
      ),
    ).toEqual([
      { check: 'not_null', column: 'id' },
      { check: 'unique', columns: ['id', 'day'] },
      { check: 'between', column: 'amount', min: 0, max: 1000.5 },
      // The quantifier's comma is between apostrophes: it does not split.
      { check: 'regex', column: 'code', pattern: '^[0-9]{2,5}$' },
      { check: 'row_count', max: 10 },
      { check: 'freshness', column: 'maj', max_age_seconds: 3600 },
      { check: 'in_set', column: 'status', values: ['open', "l'other", 1, 2.5, true] },
    ]);
  });

  it('positional or named: same check; severity on each; empty lines ignored', () => {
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

  it('refuses what the engine would refuse, naming the line', () => {
    expect(reason('unknown(x)')).toBe('badCheck');
    expect(reason('not_null()')).toBe('badCheck');
    expect(reason("not_null('id')")).toBe('badCheck');
    expect(reason('between(v)')).toBe('badCheck');
    expect(reason('between(v, min=5, max=1)')).toBe('badCheck');
    expect(reason('row_count(min=-1)')).toBe('badCheck');
    expect(reason('row_count(min=1.5)')).toBe('badCheck');
    expect(reason('freshness(d, 0)')).toBe('badCheck');
    expect(reason('regex(c, pattern_without_quotes)')).toBe('badCheck');
    expect(reason("regex(c, 'non fermé)")).toBe('badCheck');
    expect(reason('unique(a, a)')).toBe('badCheck');
    expect(reason('in_set(c)')).toBe('badCheck');
    expect(reason('not_null(id, severity=fatal)')).toBe('badCheck');
    expect(reason('not_null(id, unknown=1)')).toBe('badCheck');
    expect(reason('not_null(df.col)')).toBe('badColumn');
    expect(reason(Array.from({ length: 65 }, () => 'not_null(id)').join('\n'))).toBe('badCheck');
    expect(reason('  ')).toBe('missingParam');
  });
});

describe('formatChecks — l’inverse exact', () => {
  it('parseChecks(formatChecks(checks)) gives the same checks', () => {
    const checks = parseChecks(
      'q',
      [
        'not_null(id, severity=warning)',
        'unique(id, day)',
        'between(amount, max=10)',
        `regex(code, "^l'[a-z]+$")`,
        'row_count(min=0, max=3)',
        'freshness(maj, 86400)',
        "in_set(status, 'a', 1, false)",
      ].join('\n'),
    );
    const text = formatChecks(checks);
    expect(text).toBeDefined();
    expect(parseChecks('q', text)).toEqual(checks);
  });

  it('returns `undefined` on what cannot be written in the syntax (the engine would open it wrong)', () => {
    expect(formatChecks([])).toBeUndefined();
    expect(formatChecks([{ check: 'unknown', column: 'x' }])).toBeUndefined();
    expect(formatChecks([{ check: 'regex', column: 'x', pattern: `a'b"c` }])).toBeUndefined();
    expect(formatChecks([{ check: 'not_null', column: 'x', extra: 1 }])).toBeUndefined();
    expect(formatChecks([{ check: 'not_null', column: 'x', severity: 'fatal' }])).toBeUndefined();
  });
});
