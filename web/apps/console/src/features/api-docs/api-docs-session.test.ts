// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { apiDocsUrl, isReadyMessage, sessionMessage } from './api-docs-session';

describe('API documentation: protocol console ↔ graal-api page', () => {
  it('targets {apiUrl}/docs, without a double slash', () => {
    expect(apiDocsUrl('/api/v1')).toBe('/api/v1/docs');
    expect(apiDocsUrl('/api/v1/')).toBe('/api/v1/docs');
  });

  it('only recognizes the “ready” signal from the same origin', () => {
    const origin = 'https://app.graal.systems';
    expect(isReadyMessage({ origin, data: { type: 'graal.api-docs.ready' } }, origin)).toBe(true);
    expect(
      isReadyMessage({ origin: 'https://evil.example', data: { type: 'graal.api-docs.ready' } }, origin),
    ).toBe(false);
    expect(isReadyMessage({ origin, data: 'graal.api-docs.ready' }, origin)).toBe(false);
    expect(isReadyMessage({ origin, data: null }, origin)).toBe(false);
  });

  it('the session message carries the token, tenant and language, nothing else', () => {
    expect(sessionMessage('token', 'energie-demo', 'fr')).toEqual({
      type: 'graal.api-docs.session',
      token: 'token',
      tenant: 'energie-demo',
      lang: 'fr',
    });
  });
});
