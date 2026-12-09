// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { apiDocsUrl, isReadyMessage, sessionMessage } from './api-docs-session';

describe('documentation de l’API : protocole console ↔ page de graal-api', () => {
  it('vise {apiUrl}/docs, sans double barre', () => {
    expect(apiDocsUrl('/api/v1')).toBe('/api/v1/docs');
    expect(apiDocsUrl('/api/v1/')).toBe('/api/v1/docs');
  });

  it('ne reconnaît le signal « prête » que de la même origine', () => {
    const origin = 'https://app.graal.systems';
    expect(isReadyMessage({ origin, data: { type: 'graal.api-docs.ready' } }, origin)).toBe(true);
    expect(
      isReadyMessage({ origin: 'https://evil.example', data: { type: 'graal.api-docs.ready' } }, origin),
    ).toBe(false);
    expect(isReadyMessage({ origin, data: 'graal.api-docs.ready' }, origin)).toBe(false);
    expect(isReadyMessage({ origin, data: null }, origin)).toBe(false);
  });

  it('le message de session porte le jeton, le locataire et la langue, rien d’autre', () => {
    expect(sessionMessage('jeton', 'energie-demo', 'fr')).toEqual({
      type: 'graal.api-docs.session',
      token: 'jeton',
      tenant: 'energie-demo',
      lang: 'fr',
    });
  });
});
