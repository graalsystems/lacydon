// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { normalizeUrl } from './orval-fetch';

describe('normalizeUrl', () => {
  it('leaves a simple URL intact', () => {
    expect(normalizeUrl('/jobs')).toBe('/jobs');
    expect(normalizeUrl('/jobs?page=0&size=20')).toBe('/jobs?page=0&size=20');
  });

  it('rejoins the second ? produced by orval on paths with an embedded query', () => {
    expect(normalizeUrl('/code?download?jobId=j1')).toBe('/code?download&jobId=j1');
    expect(normalizeUrl('/permissions?metadata?page=0&size=20')).toBe('/permissions?metadata&page=0&size=20');
    expect(normalizeUrl('/secrets/s1?data?decode=true')).toBe('/secrets/s1?data&decode=true');
  });

  it('preserves the | of /paymentmethods?favorite|random', () => {
    expect(normalizeUrl('/paymentmethods?favorite|random')).toBe('/paymentmethods?favorite|random');
  });
});
