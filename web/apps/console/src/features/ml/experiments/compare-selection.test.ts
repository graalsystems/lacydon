// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  addRun,
  applyToggle,
  defaultSelection,
  MAX_COMPARED,
  parseSelection,
  removeRun,
  selectedIds,
  serializeSelection,
  slotOf,
} from './compare-selection';

describe('selection of compared runs (`?runs=`)', () => {
  it('reading the URL: three slots at most, a duplicate or an empty one frees its place', () => {
    expect(parseSelection('run_a,run_b')).toEqual(['run_a', 'run_b']);
    expect(parseSelection(',run_b,run_c')).toEqual([null, 'run_b', 'run_c']);
    expect(parseSelection('run_a,run_a,run_c')).toEqual(['run_a', null, 'run_c']);
    expect(parseSelection('a,b,c,d')).toHaveLength(MAX_COMPARED);
    expect(parseSelection('run_a,,')).toEqual(['run_a']);
    expect(parseSelection('')).toEqual([]);
    expect(parseSelection(undefined)).toEqual([]);
    expect(parseSelection(['run_a', 'run_b'])).toEqual(['run_a', 'run_b']);
  });

  it('writing into the URL: the round trip is exact, an empty selection is not written', () => {
    for (const raw of ['run_a', 'run_a,run_b,run_c', ',run_b', ',,run_c']) {
      expect(serializeSelection(parseSelection(raw))).toBe(raw);
    }
    expect(serializeSelection([null, null])).toBeUndefined();
    expect(serializeSelection([])).toBeUndefined();
  });

  it('the color follows the run: removing a run does not move the others', () => {
    const selection = ['run_a', 'run_b', 'run_c'];
    const without = removeRun(selection, 'run_a');
    expect(without).toEqual([null, 'run_b', 'run_c']);
    expect(slotOf(without, 'run_b')).toBe(1);
    expect(slotOf(without, 'run_c')).toBe(2);
    // The next run added takes back the freed slot.
    expect(addRun(without, 'run_d')).toEqual(['run_d', 'run_b', 'run_c']);
    expect(removeRun(['run_a', 'run_b'], 'run_b')).toEqual(['run_a']);
  });

  it('beyond three, nothing is added; a run already there is not added twice', () => {
    expect(addRun(['a', 'b', 'c'], 'd')).toEqual(['a', 'b', 'c']);
    expect(addRun(['a'], 'a')).toEqual(['a']);
    expect(addRun([], 'a')).toEqual(['a']);
  });

  it('the checked list of the ToggleGroup becomes a selection that keeps the slots', () => {
    expect(applyToggle(['run_a', 'run_b'], ['run_b'])).toEqual([null, 'run_b']);
    expect(applyToggle([null, 'run_b'], ['run_b', 'run_c'])).toEqual(['run_c', 'run_b']);
    expect(applyToggle(['run_a'], ['run_a', 'run_b', 'run_c'])).toEqual(['run_a', 'run_b', 'run_c']);
    expect(applyToggle(['run_a'], [])).toEqual([]);
    expect(selectedIds([null, 'run_b', 'run_c'])).toEqual(['run_b', 'run_c']);
  });

  it('without a selection in the URL: the three most recent runs', () => {
    expect(
      defaultSelection([
        { id: 'run_old', start: '2026-09-20T10:00:00Z' },
        { id: 'run_new', start: '2026-09-27T10:00:00Z' },
        { start: '2026-09-28T10:00:00Z' },
        { id: 'run_mid', start: '2026-09-24T10:00:00Z' },
        { id: 'run_mid2', start: '2026-09-25T10:00:00Z' },
      ]),
    ).toEqual(['run_new', 'run_mid2', 'run_mid']);
    expect(defaultSelection([])).toEqual([]);
  });
});
