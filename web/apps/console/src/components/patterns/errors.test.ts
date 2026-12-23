// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { describe, expect, it } from 'vitest';
import {
  classifyError,
  errorCode,
  errorDetail,
  errorReference,
  isFeatureDisabled,
  shortReference,
} from './errors';

describe('classification of contract errors', () => {
  it('501 feature_disabled = feature unavailable, never an error', () => {
    const error = new ApiError(501, { code: 'feature_disabled', message: 'off', reason: 'Disabled.' });
    expect(classifyError(error)).toBe('unavailable');
    expect(isFeatureDisabled(error)).toBe(true);
    expect(errorDetail(error)).toBe('Disabled.');
    expect(errorCode(error)).toBe('feature_disabled');
  });

  it('a bare 501 stays “unavailable” but is not feature_disabled', () => {
    const error = new ApiError(501, {});
    expect(classifyError(error)).toBe('unavailable');
    expect(isFeatureDisabled(error)).toBe(false);
  });

  it('401 and 403 lead to the same “no permission” state', () => {
    expect(classifyError(new ApiError(401, {}))).toBe('forbidden');
    expect(classifyError(new ApiError(403, {}))).toBe('forbidden');
  });

  it('404 leads to “not found”, the rest to “error”', () => {
    expect(classifyError(new ApiError(404, {}))).toBe('not-found');
    expect(classifyError(new ApiError(500, {}))).toBe('error');
    expect(classifyError(new TypeError('réseau'))).toBe('error');
  });

  it('prefers `reason` over `message`, and ignores an empty body', () => {
    expect(errorDetail(new ApiError(400, { message: 'm', reason: 'r' }))).toBe('r');
    expect(errorDetail(new ApiError(400, { message: 'm' }))).toBe('m');
    expect(errorDetail(new ApiError(400, {}))).toBeUndefined();
    expect(errorDetail(new Error('x'))).toBeUndefined();
  });
});

describe('correlation reference', () => {
  const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';

  it('a server error exposes its traceId (body, otherwise X-Request-Id)', () => {
    expect(errorReference(new ApiError(500, { traceId: TRACE }))).toBe(TRACE);
    expect(errorReference(new ApiError(502, {}, undefined, undefined, TRACE))).toBe(TRACE);
    expect(errorReference(new ApiError(503, { traceId: TRACE }, undefined, 5))).toBe(TRACE);
  });

  it('neither a 4xx, nor a 501 feature_disabled, nor a non-API error, nor a response without a reference', () => {
    expect(errorReference(new ApiError(404, { traceId: TRACE }))).toBeUndefined();
    expect(errorReference(new ApiError(501, { code: 'feature_disabled', traceId: TRACE }))).toBeUndefined();
    expect(errorReference(new TypeError('réseau'))).toBeUndefined();
    expect(errorReference(new ApiError(500, {}))).toBeUndefined();
  });

  it('displayed form: the first 8 characters', () => {
    expect(shortReference(TRACE)).toBe('4bf92f35');
  });
});
