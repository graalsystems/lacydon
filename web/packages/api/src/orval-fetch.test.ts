// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { normalizeUrl } from './orval-fetch';

describe('normalizeUrl', () => {
  it('laisse une URL simple intacte', () => {
    expect(normalizeUrl('/jobs')).toBe('/jobs');
    expect(normalizeUrl('/jobs?page=0&size=20')).toBe('/jobs?page=0&size=20');
  });

  it('recolle le second ? produit par orval sur les chemins à query embarquée', () => {
    expect(normalizeUrl('/code?download?jobId=j1')).toBe('/code?download&jobId=j1');
    expect(normalizeUrl('/permissions?metadata?page=0&size=20')).toBe('/permissions?metadata&page=0&size=20');
    expect(normalizeUrl('/secrets/s1?data?decode=true')).toBe('/secrets/s1?data&decode=true');
  });

  it('préserve le | de /paymentmethods?favorite|random', () => {
    expect(normalizeUrl('/paymentmethods?favorite|random')).toBe('/paymentmethods?favorite|random');
  });
});
