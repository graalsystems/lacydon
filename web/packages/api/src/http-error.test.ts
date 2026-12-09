// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { ApiError, parseRetryAfter } from './http-error';

describe('parseRetryAfter', () => {
  it('lit la forme « secondes »', () => {
    expect(parseRetryAfter('5')).toBe(5);
    expect(parseRetryAfter(' 0 ')).toBe(0);
  });
  it('lit la forme « date HTTP », relative à maintenant', () => {
    const now = Date.parse('Sat, 03 Oct 2026 08:00:00 GMT');
    expect(parseRetryAfter('Sat, 03 Oct 2026 08:00:07 GMT', now)).toBe(7);
    expect(parseRetryAfter('Sat, 03 Oct 2026 07:59:00 GMT', now)).toBe(0);
  });
  it('rend undefined si absent ou illisible', () => {
    expect(parseRetryAfter(null)).toBeUndefined();
    expect(parseRetryAfter('bientôt')).toBeUndefined();
  });
});

describe('ApiError', () => {
  it('503 et 504 sont « occupés » et portent Retry-After ; 501 ne l’est pas', () => {
    expect(new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 5).isBusy).toBe(true);
    expect(new ApiError(504, { code: 'DATABASE_TIMEOUT' }).isBusy).toBe(true);
    expect(new ApiError(503, {}, undefined, 5).retryAfterSeconds).toBe(5);
    expect(new ApiError(501, { code: 'feature_disabled' }).isBusy).toBe(false);
  });

  it('traceId : le champ du corps l’emporte sur X-Request-Id, et les deux sont facultatifs', () => {
    expect(new ApiError(500, { code: 'X', traceId: 'corps' }, undefined, undefined, 'entete').traceId).toBe(
      'corps',
    );
    expect(new ApiError(500, { code: 'X' }, undefined, undefined, 'entete').traceId).toBe('entete');
    expect(
      new ApiError(500, { code: 'X', traceId: '  ' }, undefined, undefined, ' ').traceId,
    ).toBeUndefined();
    expect(new ApiError(500, { traceId: 42 }).traceId).toBeUndefined();
    // Rétrocompatible : les appelants à deux ou quatre arguments ne changent pas.
    expect(new ApiError(500, undefined).traceId).toBeUndefined();
    expect(new ApiError(503, {}, undefined, 5).retryAfterSeconds).toBe(5);
  });
});
