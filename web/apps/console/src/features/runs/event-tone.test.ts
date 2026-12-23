// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { eventTone } from './event-tone';

describe('eventTone', () => {
  it('follows the status grid for the five legacy types', () => {
    expect(eventTone('prestart')).toBe('scheduled');
    expect(eventTone('started')).toBe('info');
    expect(eventTone('prestop')).toBe('info');
    expect(eventTone('complete')).toBe('success');
    expect(eventTone('failed')).toBe('danger');
  });

  it('an unknown or missing type stays neutral', () => {
    expect(eventTone('mystere')).toBe('neutral');
    expect(eventTone(undefined)).toBe('neutral');
  });
});
