// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { en } from '@/i18n/locales/en';
import { fr } from '@/i18n/locales/fr';
import { CONNECTION_REFUSALS, classifyError, connectionRefusal, problemDescription } from './errors';

const t = ((key: string) => key) as unknown as TFunction;

describe('connection refusal (CONNECTION_INVALID / CONNECTION_SECRET, ADR 0112)', () => {
  it('the cause is recognized from the server message and translated', () => {
    const cases: [string, string, string, string][] = [
      ['CONNECTION_INVALID', 'Connection invalid: base_url must be https with OAuth', 'baseUrlHttps', ''],
      [
        'CONNECTION_INVALID',
        'Connection invalid: scope is required with oauth2-jwt-bearer',
        'scopeRequired',
        '',
      ],
      [
        'CONNECTION_SECRET',
        'secret s is not bound to the API a:443 (label lowcode-api-host)',
        'secretApiHost',
        '',
      ],
      ['CONNECTION_SECRET', 'secret s is not bound to a:443 (label lowcode-host)', 'secretHost', ''],
      ['CONNECTION_SECRET', 'secret s is not bound to the project (label x)', 'secretProject', ''],
      ['CONNECTION_SECRET', 'secret s value spans several lines', 'clientSecretLines', ''],
    ];
    for (const [code, message, key] of cases) {
      const error = new ApiError(400, { code, message });
      expect(connectionRefusal(error)).toBe(key);
      expect(problemDescription(t, classifyError(error), error)).toBe(`patterns.connectionRefusals.${key}`);
    }
  });

  it('an unknown cause or another code keeps the server text', () => {
    const unknown = new ApiError(400, { code: 'CONNECTION_INVALID', reason: 'something new' });
    expect(problemDescription(t, classifyError(unknown), unknown)).toBe('something new');
    const other = new ApiError(400, { code: 'JOB_INVALID', reason: 'base_url must be https' });
    expect(connectionRefusal(other)).toBeUndefined();
  });

  it('each cause is translated in fr AND in en', () => {
    const keys = [...new Set(CONNECTION_REFUSALS.map((refusal) => refusal.key))];
    const frTable: Record<string, string> = fr.patterns.connectionRefusals;
    const enTable: Record<string, string> = en.patterns.connectionRefusals;
    for (const key of keys) {
      expect(frTable[key], key).toBeTruthy();
      expect(enTable[key], key).toBeTruthy();
    }
  });
});
