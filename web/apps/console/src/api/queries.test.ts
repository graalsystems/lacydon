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

  it.each(['running', 'started', 'pending', 'queued', 'retrying', 'unknown'])('%s is not', (status) =>
    expect(isTerminal(status)).toBe(false),
  );

  it('without a status, the run is still followed', () => expect(isTerminal(undefined)).toBe(false));
});
