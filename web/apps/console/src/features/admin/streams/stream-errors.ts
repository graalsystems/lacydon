// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';

/**
 * Server refusals on creating a stream, translated (the contract's `message` is a technical English
 * text): `StreamManager` and `KubernetesStreamSchedulerAdapter` return 400 `STREAM_INVALID`
 * with the reason in the message (`Stream invalid: conf: listeners is set by the platform`), and
 * 400 `WRONG_TYPE_PARAMETER` for an unknown instance type.
 */
const messageOf = (body: unknown): string =>
  typeof body === 'object' && body !== null && 'message' in body && typeof body.message === 'string'
    ? body.message
    : '';

/** The fields named by `errors[].field` (FieldError of the contract). */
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
  // 400 MISSING_PARAMETER on `identity_id` (NOT NULL column): the field is in `errors[].field`,
  // and also in the message ("Parameter identity_id is mandatory").
  if (
    error.code === 'MISSING_PARAMETER' &&
    (fieldsOf(error.body).includes('identity_id') || message.includes('identity_id'))
  )
    return t('admin.streams.refusals.identity');
  if (error.code === 'WRONG_TYPE_PARAMETER' && message.includes('broker_instance_type'))
    return t('admin.streams.refusals.instanceType');
  return undefined;
}

/** The original error, with the TRANSLATED reason set where the form banner reads it (`reason`). */
export function withStreamReason(t: TFunction, error: unknown): unknown {
  const reason = streamRefusal(t, error);
  if (!reason || !(error instanceof ApiError)) return error;
  const body = typeof error.body === 'object' && error.body !== null ? error.body : {};
  return new ApiError(error.status, { ...body, reason }, error.message, error.retryAfterSeconds);
}
