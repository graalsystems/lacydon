// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { OutOfScopeError, toToolErrorPayload } from '../src/api/errors.ts';
import { AuthError } from '../src/auth/token.ts';
import { UnknownTenantError } from '../src/config.ts';

/**
 * Error translation. Two opposing requirements meet here:
 * the contract must be passed up as is, **and** the agent must understand what is happening to it when the
 * contract says nothing. The defaults therefore only apply to a silent body.
 */
describe('toToolErrorPayload', () => {
  it('501 feature_disabled without an explicit body: the agent is told not to retry', () => {
    const payload = toToolErrorPayload(new ApiError(501, { code: 'feature_disabled' }));
    expect(payload.kind).toBe('feature_disabled');
    expect(payload.message).toContain('This is not an outage');
    expect(payload.hint).toContain('Do not retry');
  });

  it('501 feature_disabled with a body: message and hint of the contract, intact', () => {
    const payload = toToolErrorPayload(
      new ApiError(501, {
        code: 'feature_disabled',
        message: 'The firewall is hidden.',
        hint: 'See v1 scope.',
      }),
    );
    expect(payload.message).toBe('The firewall is hidden.');
    expect(payload.hint).toBe('See v1 scope.');
  });

  it('403 without a hint: per-project RBAC is explained', () => {
    const payload = toToolErrorPayload(new ApiError(403, { code: 'forbidden' }));
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('RBAC');
  });

  it('503 DATABASE_BUSY: unavailable, the agent may retry after Retry-After, value quoted', () => {
    const payload = toToolErrorPayload(new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 5));
    expect(payload.kind).toBe('unavailable');
    expect(payload.status).toBe(503);
    expect(payload.code).toBe('DATABASE_BUSY');
    expect(payload.retry_after_seconds).toBe(5);
    expect(payload.hint).toContain('5 s');
    expect(payload.hint).not.toContain('Do not retry');
  });

  it('429: rate_limited, distinct from an outage, with the announced delay (debt 4)', () => {
    const payload = toToolErrorPayload(new ApiError(429, { code: 'TOO_MANY_REQUESTS' }, undefined, 30));
    expect(payload).toMatchObject({ kind: 'rate_limited', status: 429, retry_after_seconds: 30 });
    expect(payload.hint).toContain('30 s');
    const silent = toToolErrorPayload(new ApiError(429, undefined));
    expect(silent.kind).toBe('rate_limited');
    expect(silent.retry_after_seconds).toBeUndefined();
  });

  it('SQL queries: refusal (INVALID, FORBIDDEN) and engine failure (FAILED, TIMEOUT) have their kind', () => {
    const kinds = Object.fromEntries(
      [
        'DATAWAREHOUSE_QUERY_INVALID',
        'DATAWAREHOUSE_QUERY_FORBIDDEN',
        'DATAWAREHOUSE_TABLE_FORBIDDEN',
        'DATAWAREHOUSE_QUERY_FAILED',
        'DATAWAREHOUSE_QUERY_TIMEOUT',
      ].map((code) => [code, toToolErrorPayload(new ApiError(400, { code, message: 'm' })).kind]),
    );
    expect(kinds).toEqual({
      DATAWAREHOUSE_QUERY_INVALID: 'query_refused',
      DATAWAREHOUSE_QUERY_FORBIDDEN: 'query_refused',
      DATAWAREHOUSE_TABLE_FORBIDDEN: 'query_refused',
      DATAWAREHOUSE_QUERY_FAILED: 'query_failed',
      DATAWAREHOUSE_QUERY_TIMEOUT: 'query_failed',
    });
    // Another 400 remains an api_error.
    expect(toToolErrorPayload(new ApiError(400, { code: 'MISSING_PARAMETER' })).kind).toBe('api_error');
  });

  it('504 DATABASE_TIMEOUT without Retry-After: unavailable, retry in a few seconds', () => {
    const payload = toToolErrorPayload(new ApiError(504, { code: 'DATABASE_TIMEOUT' }));
    expect(payload.kind).toBe('unavailable');
    expect(payload.retry_after_seconds).toBeUndefined();
    expect(payload.hint).toContain('few seconds');
    expect(payload.message).toContain('too slow');
  });

  it('501 without the feature_disabled code remains an ordinary API error', () => {
    expect(toToolErrorPayload(new ApiError(501, { code: 'not_implemented' })).kind).toBe('api_error');
  });

  it('404 → not_found, 401 → unauthorized', () => {
    expect(toToolErrorPayload(new ApiError(404, {})).kind).toBe('not_found');
    expect(toToolErrorPayload(new ApiError(401, {})).kind).toBe('unauthorized');
  });

  it('local errors have their own kind, distinguishable from an API error', () => {
    expect(toToolErrorPayload(new AuthError('t', 'token refused')).kind).toBe('auth_error');
    expect(toToolErrorPayload(new UnknownTenantError('x', ['a'])).kind).toBe('unknown_tenant');
    expect(toToolErrorPayload(new OutOfScopeError('out of scope', 'indice')).kind).toBe('out_of_scope');
    expect(toToolErrorPayload(new TypeError('boom')).kind).toBe('transport_error');
  });
});
