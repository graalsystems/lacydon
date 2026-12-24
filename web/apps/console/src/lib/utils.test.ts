// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { cn } from './utils';

describe('cn', () => {
  it('keeps the graal font sizes next to a text color', () => {
    for (const size of ['text-2xs', 'text-caption', 'text-table', 'text-control', 'text-body']) {
      expect(cn(size, 'text-muted-foreground')).toBe(`${size} text-muted-foreground`);
    }
  });

  it('the last size wins', () => {
    expect(cn('text-caption', 'text-control')).toBe('text-control');
  });
});
