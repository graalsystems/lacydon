// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { isTerminal } from './queries';

describe('isTerminal', () => {
  it.each([
    'complete',
    'completed',
    'failed',
    'killed',
    'error',
    'succeeded',
    'cancelled',
    'skipped',
    'COMPLETE',
  ])('%s est terminal', (status) => expect(isTerminal(status)).toBe(true));

  it.each(['running', 'started', 'pending', 'queued', 'retrying', 'inconnu'])('%s ne l’est pas', (status) =>
    expect(isTerminal(status)).toBe(false),
  );

  it('sans statut, le run est encore suivi', () => expect(isTerminal(undefined)).toBe(false));
});
