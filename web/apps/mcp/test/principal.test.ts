// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { principalOf } from '../src/auth/token.js';

function token(claims: Record<string, unknown>): string {
  const part = (value: object) => Buffer.from(JSON.stringify(value)).toString('base64url');
  return `${part({ alg: 'none' })}.${part(claims)}.x`;
}

describe('principalOf — same rule as graal-api (R2.1, review of 2026-09-29)', () => {
  it('a console token (azp = graal-ui) is a user: no owner', () => {
    expect(principalOf(token({ azp: 'graal-ui', sub: 'u-1' }))).toBeUndefined();
  });

  it('the comparison with graal-ui is exact: GRAAL-UI is a client', () => {
    expect(principalOf(token({ azp: 'GRAAL-UI', sub: 's' }))).toBe('GRAAL-UI');
  });

  it('an Application that still carries the user claim writes under its azp', () => {
    expect(principalOf(token({ azp: 'agent-mcp', user: 'u-creator' }))).toBe('agent-mcp');
  });
});
