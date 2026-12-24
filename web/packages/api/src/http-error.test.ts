// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { ApiError, parseRetryAfter } from './http-error';

describe('parseRetryAfter', () => {
  it('reads the "seconds" form', () => {
    expect(parseRetryAfter('5')).toBe(5);
    expect(parseRetryAfter(' 0 ')).toBe(0);
  });
  it('reads the "HTTP date" form, relative to now', () => {
    const now = Date.parse('Sat, 03 Oct 2026 08:00:00 GMT');
    expect(parseRetryAfter('Sat, 03 Oct 2026 08:00:07 GMT', now)).toBe(7);
    expect(parseRetryAfter('Sat, 03 Oct 2026 07:59:00 GMT', now)).toBe(0);
  });
  it('returns undefined if absent or unreadable', () => {
    expect(parseRetryAfter(null)).toBeUndefined();
    expect(parseRetryAfter('soon')).toBeUndefined();
  });
});

describe('ApiError', () => {
  it('503 and 504 are "busy" and carry Retry-After; 501 is not', () => {
    expect(new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 5).isBusy).toBe(true);
    expect(new ApiError(504, { code: 'DATABASE_TIMEOUT' }).isBusy).toBe(true);
    expect(new ApiError(503, {}, undefined, 5).retryAfterSeconds).toBe(5);
    expect(new ApiError(501, { code: 'feature_disabled' }).isBusy).toBe(false);
  });

  it('traceId: the body field takes precedence over X-Request-Id, and both are optional', () => {
    expect(new ApiError(500, { code: 'X', traceId: 'body' }, undefined, undefined, 'header').traceId).toBe(
      'body',
    );
    expect(new ApiError(500, { code: 'X' }, undefined, undefined, 'header').traceId).toBe('header');
    expect(
      new ApiError(500, { code: 'X', traceId: '  ' }, undefined, undefined, ' ').traceId,
    ).toBeUndefined();
    expect(new ApiError(500, { traceId: 42 }).traceId).toBeUndefined();
    // Backward compatible: callers with two or four arguments do not change.
    expect(new ApiError(500, undefined).traceId).toBeUndefined();
    expect(new ApiError(503, {}, undefined, 5).retryAfterSeconds).toBe(5);
  });
});
