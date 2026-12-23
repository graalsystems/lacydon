// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { runLabel, runSortValue } from './run-label';

describe('naming a run (feedback of 2026-11-06: “#—” on dlt runs)', () => {
  it('the number if it exists, otherwise the name, otherwise the short id', () => {
    expect(runLabel({ id: 'run_1', name: 'x', metadata: { number: 12 } })).toEqual({
      kind: 'number',
      text: '#12',
    });
    expect(runLabel({ id: 'run_1', name: ' c360-extract-x7k2p ', metadata: {} })).toEqual({
      kind: 'name',
      text: 'c360-extract-x7k2p',
    });
    expect(runLabel({ id: 'c41e9b07-2a6d-4f13-8e5b-91d7a0c3f562' })).toEqual({
      kind: 'id',
      text: 'c41e9b07',
    });
    // `number: 0` (fallback of `toUiRun`) is not a number.
    expect(runLabel({ id: 'c41e9b07-2a6d-4f13-8e5b-91d7a0c3f562', metadata: { number: 0 } }).kind).toBe('id');
  });

  it('sort: numbered runs by number, the others by date, after', () => {
    const runs = [
      { id: 'a', created: '2026-11-05T10:00:00Z' },
      { id: 'b', metadata: { number: 9 } },
      { id: 'c', metadata: { number: 10 } },
      { id: 'd', created: '2026-11-06T10:00:00Z' },
    ];
    const sorted = [...runs].sort((x, y) => runSortValue(y).localeCompare(runSortValue(x)));
    expect(sorted.map((run) => run.id)).toEqual(['c', 'b', 'd', 'a']);
  });
});
