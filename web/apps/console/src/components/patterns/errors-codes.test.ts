// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { classifyError, problemDescription, problemTitle } from './errors';

// A control `t`: returns the requested key, to check WHICH text the console chooses.
const t = ((key: string) => key) as unknown as TFunction;

describe('problemDescription: translated contract codes', () => {
  it('SECRET_MANAGED and SECRET_INVALID: the translated text, never the English message of the contract', () => {
    for (const code of ['SECRET_MANAGED', 'SECRET_INVALID']) {
      const error = new ApiError(400, { code, message: 'Secret x is managed by the platform' });
      expect(problemDescription(t, classifyError(error), error)).toBe(`patterns.codes.${code}`);
    }
  });

  it('INFRASTRUCTURE_NOT_TRUSTED and INFRASTRUCTURE_WORKLOAD_UNSUPPORTED (078272fc): the translated text', () => {
    for (const code of ['INFRASTRUCTURE_NOT_TRUSTED', 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED']) {
      const error = new ApiError(400, { code, message: 'Infrastructure inf_1 is not trusted' });
      expect(problemDescription(t, classifyError(error), error)).toBe(`patterns.codes.${code}`);
    }
  });

  it('ADR 0095: the external vault refusals (502, 409) have their translated text', () => {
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

  it('a warehouse that does not run is neither a broken query nor a busy database', () => {
    for (const [status, code, state] of [
      [409, 'DATAWAREHOUSE_STOPPED', 'stopped'],
      [503, 'DATAWAREHOUSE_STARTING', 'starting'],
    ] as const) {
      const error = new ApiError(status, { code, message: 'Data Warehouse dwh_1 does not run' });
      const kind = classifyError(error);
      expect(kind).toBe('busy');
      expect(problemTitle(t, kind, error)).toBe(`patterns.warehouse.${state}.title`);
      expect(problemDescription(t, kind, error)).toBe(`patterns.warehouse.${state}.description`);
    }
    const busy = new ApiError(503, { code: 'DATABASE_BUSY' });
    expect(problemTitle(t, classifyError(busy), busy)).toBe('patterns.states.busy.title');
  });

  it('another 400 keeps the reason from the contract', () => {
    const error = new ApiError(400, { code: 'JOB_INVALID', reason: 'cron invalid' });
    expect(problemDescription(t, classifyError(error), error)).toBe('cron invalid');
  });
});
