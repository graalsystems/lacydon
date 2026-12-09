// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';

/**
 * Refus du serveur à la création d'un flux, traduits (le `message` du contrat est un texte anglais
 * technique) : `StreamManager` et `KubernetesStreamSchedulerAdapter` rendent 400 `STREAM_INVALID`
 * avec la raison dans le message (`Stream invalid: conf: listeners is set by the platform`), et
 * 400 `WRONG_TYPE_PARAMETER` pour un type d'instance inconnu.
 */
const messageOf = (body: unknown): string =>
  typeof body === 'object' && body !== null && 'message' in body && typeof body.message === 'string'
    ? body.message
    : '';

/** Les champs nommés par `errors[].field` (FieldError du contrat). */
const fieldsOf = (body: unknown): string[] =>
  typeof body === 'object' && body !== null && 'errors' in body && Array.isArray(body.errors)
    ? body.errors
        .map((entry: unknown) =>
          typeof entry === 'object' && entry !== null && 'field' in entry && typeof entry.field === 'string'
            ? entry.field.replace(/^\//u, '')
            : '',
        )
        .filter(Boolean)
    : [];

export function streamRefusal(t: TFunction, error: unknown): string | undefined {
  if (!(error instanceof ApiError)) return undefined;
  const message = messageOf(error.body);
  if (error.code === 'STREAM_INVALID') {
    const reserved = /conf: (\S+) is set by the platform/u.exec(message);
    if (reserved) return t('admin.streams.refusals.reservedKey', { key: reserved[1] ?? '' });
    const invalid = /conf: invalid key (.*)$/u.exec(message);
    if (invalid) return t('admin.streams.refusals.invalidKey', { key: invalid[1]?.trim() ?? '' });
    const value = /conf: invalid value for (\S+)/u.exec(message);
    if (value) return t('admin.streams.refusals.invalidValue', { key: value[1] ?? '' });
    if (message.includes('conf is not supported')) return t('admin.streams.refusals.pulsarConf');
    if (message.includes('conf: at most')) return t('admin.streams.refusals.tooManyKeys');
    return t('admin.streams.refusals.invalid');
  }
  // 400 MISSING_PARAMETER sur `identity_id` (colonne NOT NULL) : le champ est dans `errors[].field`,
  // et aussi dans le message (« Parameter identity_id is mandatory »).
  if (
    error.code === 'MISSING_PARAMETER' &&
    (fieldsOf(error.body).includes('identity_id') || message.includes('identity_id'))
  )
    return t('admin.streams.refusals.identity');
  if (error.code === 'WRONG_TYPE_PARAMETER' && message.includes('broker_instance_type'))
    return t('admin.streams.refusals.instanceType');
  return undefined;
}

/** L'erreur d'origine, avec la raison TRADUITE posée là où le bandeau du formulaire la lit (`reason`). */
export function withStreamReason(t: TFunction, error: unknown): unknown {
  const reason = streamRefusal(t, error);
  if (!reason || !(error instanceof ApiError)) return error;
  const body = typeof error.body === 'object' && error.body !== null ? error.body : {};
  return new ApiError(error.status, { ...body, reason }, error.message, error.retryAfterSeconds);
}
