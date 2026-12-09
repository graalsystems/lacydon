// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { eventTone } from './event-tone';

describe('eventTone', () => {
  it('suit la grille des statuts pour les cinq types du legacy', () => {
    expect(eventTone('prestart')).toBe('scheduled');
    expect(eventTone('started')).toBe('info');
    expect(eventTone('prestop')).toBe('info');
    expect(eventTone('complete')).toBe('success');
    expect(eventTone('failed')).toBe('danger');
  });

  it('un type inconnu ou absent reste neutre', () => {
    expect(eventTone('mystere')).toBe('neutral');
    expect(eventTone(undefined)).toBe('neutral');
  });
});
