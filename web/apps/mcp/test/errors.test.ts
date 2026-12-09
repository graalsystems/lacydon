// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { OutOfScopeError, toToolErrorPayload } from '../src/api/errors.ts';
import { AuthError } from '../src/auth/token.ts';
import { UnknownTenantError } from '../src/config.ts';

/**
 * Traduction des erreurs. Deux exigences opposées se rencontrent ici :
 * le contrat doit remonter tel quel, **et** l'agent doit comprendre ce qui lui arrive quand le
 * contrat ne dit rien. Les valeurs par défaut ne s'appliquent donc que sur un corps muet.
 */
describe('toToolErrorPayload', () => {
  it('501 feature_disabled sans corps explicite : l’agent est prévenu de ne pas réessayer', () => {
    const payload = toToolErrorPayload(new ApiError(501, { code: 'feature_disabled' }));
    expect(payload.kind).toBe('feature_disabled');
    expect(payload.message).toContain("Ce n'est pas une panne");
    expect(payload.hint).toContain('Ne pas réessayer');
  });

  it('501 feature_disabled avec un corps : message et indice du contrat, intacts', () => {
    const payload = toToolErrorPayload(
      new ApiError(501, {
        code: 'feature_disabled',
        message: 'Le pare-feu est masqué.',
        hint: 'Voir périmètre v1.',
      }),
    );
    expect(payload.message).toBe('Le pare-feu est masqué.');
    expect(payload.hint).toBe('Voir périmètre v1.');
  });

  it('403 sans indice : on explique le RBAC par projet', () => {
    const payload = toToolErrorPayload(new ApiError(403, { code: 'forbidden' }));
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('RBAC');
  });

  it('503 DATABASE_BUSY : unavailable, l’agent peut réessayer après Retry-After, valeur citée', () => {
    const payload = toToolErrorPayload(new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 5));
    expect(payload.kind).toBe('unavailable');
    expect(payload.status).toBe(503);
    expect(payload.code).toBe('DATABASE_BUSY');
    expect(payload.retry_after_seconds).toBe(5);
    expect(payload.hint).toContain('5 s');
    expect(payload.hint).not.toContain('Ne pas réessayer');
  });

  it('429 : rate_limited, distinct d’une panne, avec le délai annoncé (dette 4)', () => {
    const payload = toToolErrorPayload(new ApiError(429, { code: 'TOO_MANY_REQUESTS' }, undefined, 30));
    expect(payload).toMatchObject({ kind: 'rate_limited', status: 429, retry_after_seconds: 30 });
    expect(payload.hint).toContain('30 s');
    const silent = toToolErrorPayload(new ApiError(429, undefined));
    expect(silent.kind).toBe('rate_limited');
    expect(silent.retry_after_seconds).toBeUndefined();
  });

  it('requêtes SQL : refus (INVALID, FORBIDDEN) et échec du moteur (FAILED, TIMEOUT) ont leur kind', () => {
    const kinds = Object.fromEntries(
      [
        'DATAWAREHOUSE_QUERY_INVALID',
        'DATAWAREHOUSE_QUERY_FORBIDDEN',
        'DATAWAREHOUSE_QUERY_FAILED',
        'DATAWAREHOUSE_QUERY_TIMEOUT',
      ].map((code) => [code, toToolErrorPayload(new ApiError(400, { code, message: 'm' })).kind]),
    );
    expect(kinds).toEqual({
      DATAWAREHOUSE_QUERY_INVALID: 'query_refused',
      DATAWAREHOUSE_QUERY_FORBIDDEN: 'query_refused',
      DATAWAREHOUSE_QUERY_FAILED: 'query_failed',
      DATAWAREHOUSE_QUERY_TIMEOUT: 'query_failed',
    });
    // Un autre 400 reste un api_error.
    expect(toToolErrorPayload(new ApiError(400, { code: 'MISSING_PARAMETER' })).kind).toBe('api_error');
  });

  it('504 DATABASE_TIMEOUT sans Retry-After : unavailable, réessayer dans quelques secondes', () => {
    const payload = toToolErrorPayload(new ApiError(504, { code: 'DATABASE_TIMEOUT' }));
    expect(payload.kind).toBe('unavailable');
    expect(payload.retry_after_seconds).toBeUndefined();
    expect(payload.hint).toContain('quelques secondes');
    expect(payload.message).toContain('trop lente');
  });

  it('501 sans le code feature_disabled reste une erreur d’API ordinaire', () => {
    expect(toToolErrorPayload(new ApiError(501, { code: 'not_implemented' })).kind).toBe('api_error');
  });

  it('404 → not_found, 401 → unauthorized', () => {
    expect(toToolErrorPayload(new ApiError(404, {})).kind).toBe('not_found');
    expect(toToolErrorPayload(new ApiError(401, {})).kind).toBe('unauthorized');
  });

  it('les erreurs locales ont leur propre genre, distinguables d’une erreur d’API', () => {
    expect(toToolErrorPayload(new AuthError('t', 'jeton refusé')).kind).toBe('auth_error');
    expect(toToolErrorPayload(new UnknownTenantError('x', ['a'])).kind).toBe('unknown_tenant');
    expect(toToolErrorPayload(new OutOfScopeError('hors portée', 'indice')).kind).toBe('out_of_scope');
    expect(toToolErrorPayload(new TypeError('boom')).kind).toBe('transport_error');
  });
});
