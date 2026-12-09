// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { cn } from './utils';

describe('cn', () => {
  it('garde les tailles de police graal à côté d’une couleur de texte', () => {
    for (const size of ['text-2xs', 'text-caption', 'text-table', 'text-control', 'text-body']) {
      expect(cn(size, 'text-muted-foreground')).toBe(`${size} text-muted-foreground`);
    }
  });

  it('la dernière taille l’emporte', () => {
    expect(cn('text-caption', 'text-control')).toBe('text-control');
  });
});
