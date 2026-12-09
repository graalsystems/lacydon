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

describe('classification des erreurs du contrat', () => {
  it('501 feature_disabled = fonction indisponible, jamais une erreur', () => {
    const error = new ApiError(501, { code: 'feature_disabled', message: 'off', reason: 'Coupée.' });
    expect(classifyError(error)).toBe('unavailable');
    expect(isFeatureDisabled(error)).toBe(true);
    expect(errorDetail(error)).toBe('Coupée.');
    expect(errorCode(error)).toBe('feature_disabled');
  });

  it('un 501 nu reste « indisponible » mais n’est pas feature_disabled', () => {
    const error = new ApiError(501, {});
    expect(classifyError(error)).toBe('unavailable');
    expect(isFeatureDisabled(error)).toBe(false);
  });

  it('401 et 403 mènent au même état « sans droits »', () => {
    expect(classifyError(new ApiError(401, {}))).toBe('forbidden');
    expect(classifyError(new ApiError(403, {}))).toBe('forbidden');
  });

  it('404 mène à « introuvable », le reste à « erreur »', () => {
    expect(classifyError(new ApiError(404, {}))).toBe('not-found');
    expect(classifyError(new ApiError(500, {}))).toBe('error');
    expect(classifyError(new TypeError('réseau'))).toBe('error');
  });

  it('préfère `reason` à `message`, et ignore un corps vide', () => {
    expect(errorDetail(new ApiError(400, { message: 'm', reason: 'r' }))).toBe('r');
    expect(errorDetail(new ApiError(400, { message: 'm' }))).toBe('m');
    expect(errorDetail(new ApiError(400, {}))).toBeUndefined();
    expect(errorDetail(new Error('x'))).toBeUndefined();
  });
});

describe('référence de corrélation', () => {
  const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';

  it('une erreur serveur expose son traceId (corps, sinon X-Request-Id)', () => {
    expect(errorReference(new ApiError(500, { traceId: TRACE }))).toBe(TRACE);
    expect(errorReference(new ApiError(502, {}, undefined, undefined, TRACE))).toBe(TRACE);
    expect(errorReference(new ApiError(503, { traceId: TRACE }, undefined, 5))).toBe(TRACE);
  });

  it('ni un 4xx, ni un 501 feature_disabled, ni une erreur hors API, ni une réponse sans référence', () => {
    expect(errorReference(new ApiError(404, { traceId: TRACE }))).toBeUndefined();
    expect(errorReference(new ApiError(501, { code: 'feature_disabled', traceId: TRACE }))).toBeUndefined();
    expect(errorReference(new TypeError('réseau'))).toBeUndefined();
    expect(errorReference(new ApiError(500, {}))).toBeUndefined();
  });

  it('forme affichée : les 8 premiers caractères', () => {
    expect(shortReference(TRACE)).toBe('4bf92f35');
  });
});
