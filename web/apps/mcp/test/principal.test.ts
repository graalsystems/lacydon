// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { principalOf } from '../src/auth/token.js';

function token(claims: Record<string, unknown>): string {
  const part = (value: object) => Buffer.from(JSON.stringify(value)).toString('base64url');
  return `${part({ alg: 'none' })}.${part(claims)}.x`;
}

describe('principalOf — même règle que graal-api (R2.1, revue du 2026-09-29)', () => {
  it('un jeton de la console (azp = graal-ui) est un utilisateur : pas de owner', () => {
    expect(principalOf(token({ azp: 'graal-ui', sub: 'u-1' }))).toBeUndefined();
  });

  it('la comparaison à graal-ui est exacte : GRAAL-UI est un client', () => {
    expect(principalOf(token({ azp: 'GRAAL-UI', sub: 's' }))).toBe('GRAAL-UI');
  });

  it('une Application qui porte encore la revendication user écrit sous son azp', () => {
    expect(principalOf(token({ azp: 'agent-mcp', user: 'u-createur' }))).toBe('agent-mcp');
  });
});
