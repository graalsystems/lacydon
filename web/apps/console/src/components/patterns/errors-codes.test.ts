// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { classifyError, problemDescription } from './errors';

// Un `t` témoin : rend la clé demandée, pour vérifier QUEL texte la console choisit.
const t = ((key: string) => key) as unknown as TFunction;

describe('problemDescription — codes du contrat traduits', () => {
  it('SECRET_MANAGED et SECRET_INVALID : le texte traduit, jamais le message anglais du contrat', () => {
    for (const code of ['SECRET_MANAGED', 'SECRET_INVALID']) {
      const error = new ApiError(400, { code, message: 'Secret x is managed by the platform' });
      expect(problemDescription(t, classifyError(error), error)).toBe(`patterns.codes.${code}`);
    }
  });

  it('INFRASTRUCTURE_NOT_TRUSTED et INFRASTRUCTURE_WORKLOAD_UNSUPPORTED (078272fc) : le texte traduit', () => {
    for (const code of ['INFRASTRUCTURE_NOT_TRUSTED', 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED']) {
      const error = new ApiError(400, { code, message: 'Infrastructure inf_1 is not trusted' });
      expect(problemDescription(t, classifyError(error), error)).toBe(`patterns.codes.${code}`);
    }
  });

  it('ADR 0095 : les refus du coffre externe (502, 409) ont leur texte traduit', () => {
    for (const [status, code] of [
      [502, 'SECRET_STORE_UNAVAILABLE'],
      [502, 'SECRET_STORE_DENIED'],
      [502, 'SECRET_STORE_VALUE_MISSING'],
      [409, 'SECRET_STORE_NOT_CONFIGURED'],
    ] as const) {
      const error = new ApiError(status, { code, message: 'The external secret store cannot be used' });
      expect(problemDescription(t, classifyError(error), error)).toBe(`patterns.codes.${code}`);
    }
  });

  it('un autre 400 garde la raison du contrat', () => {
    const error = new ApiError(400, { code: 'JOB_INVALID', reason: 'cron invalide' });
    expect(problemDescription(t, classifyError(error), error)).toBe('cron invalide');
  });
});
