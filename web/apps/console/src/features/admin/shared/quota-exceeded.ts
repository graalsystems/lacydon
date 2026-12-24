// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';

/**
 * The backend's `400 QUOTA_EXCEEDED` refusal (F8.12, 2026-10-10), made readable: creating or starting a
 * workspace (`POST /workspaces`, `POST /workspaces/{id}/start`) can be refused because of the sum of
 * running vCPU / memory in the organization (`runs.cpu.max`, `runs.memory.max`) or because of the
 * size of a single pod (`job.cpu.max`, `job.memory.max`).
 *
 * The body has no structured field: the backend writes everything in `message`
 * (`StandardErrorCodes#RESOURCE_QUOTA_EXCEEDED`) —
 * "Operation results in exceeding quota runs.cpu.max (vCPU). Maximum allowed: 12, Current in use: 6,
 * Additional requested: 8. ". COUNT quotas (historical `QUOTA_EXCEEDED`) write
 * "… exceeding quota limits of workspaces. Maximum allowed: 5, … ". Both forms are read; failing
 * that, the key alone if the message names one.
 */
export type QuotaExceeded = {
  key: string | undefined;
  unit: string | undefined;
  max: string | undefined;
  current: string | undefined;
  requested: string | undefined;
};

/** The resource quota keys for which the console has a translated label (`admin.quotaExceeded.keys`). */
export const RESOURCE_QUOTA_KEYS = [
  'runs.cpu.max',
  'runs.memory.max',
  'job.cpu.max',
  'job.memory.max',
] as const;
type ResourceQuotaKey = (typeof RESOURCE_QUOTA_KEYS)[number];

const NUMBER = String.raw`(\d+(?:\.\d+)?)`;
const RESOURCE = new RegExp(
  String.raw`exceeding quota ([\w.-]+) \(([^)]*)\)\.\s*Maximum allowed: ${NUMBER}, Current in use: ${NUMBER}, Additional requested: ${NUMBER}`,
  'u',
);
const COUNT =
  /exceeding quota limits of ([^.\n]+)\.\s*Maximum allowed: (\d+), Current in use: (\d+), Additional requested: (\d+)/u;
const ANY_KEY = /\b((?:runs|run|job)\.[a-z]+(?:\.[a-z]+)*)\b/u;

const messageOf = (body: unknown): string =>
  typeof body === 'object' && body !== null && 'message' in body && typeof body.message === 'string'
    ? body.message
    : '';

/** The quota refusal carried by `error`, or `undefined` if it is not one. */
export function parseQuotaExceeded(error: unknown): QuotaExceeded | undefined {
  if (!(error instanceof ApiError) || error.code !== 'QUOTA_EXCEEDED') return undefined;
  const message = messageOf(error.body);
  const resource = RESOURCE.exec(message);
  if (resource)
    return {
      key: resource[1],
      unit: resource[2],
      max: resource[3],
      current: resource[4],
      requested: resource[5],
    };
  const count = COUNT.exec(message);
  if (count)
    return { key: count[1]?.trim(), unit: undefined, max: count[2], current: count[3], requested: count[4] };
  return {
    key: ANY_KEY.exec(message)?.[1],
    unit: undefined,
    max: undefined,
    current: undefined,
    requested: undefined,
  };
}

const isResourceKey = (key: string | undefined): key is ResourceQuotaKey =>
  RESOURCE_QUOTA_KEYS.some((known) => known === key);

/** The translated sentence: which quota (label AND key), the ceiling, the usage, the request. */
export function quotaExceededText(t: TFunction, quota: QuotaExceeded): string {
  const key = quota.key ?? t('admin.quotaExceeded.unknownKey');
  const label = isResourceKey(quota.key) ? t(`admin.quotaExceeded.keys.${quota.key}`) : key;
  const unit = quota.unit ? ` ${quota.unit}` : '';
  if (quota.max === undefined) return t('admin.quotaExceeded.short', { label, key });
  return t('admin.quotaExceeded.full', {
    label,
    key,
    max: `${quota.max}${unit}`,
    current: `${quota.current ?? '?'}${unit}`,
    requested: `${quota.requested ?? '?'}${unit}`,
  });
}

/**
 * Same error, but whose REASON (`reason`, what `errorDetail` of the patterns displays first)
 * is the translated sentence: the banner of `ResourceForm` (frozen) shows it as is, without technical
 * English text. Any other error is returned unchanged.
 */
export function withQuotaReason(t: TFunction, error: unknown): unknown {
  const quota = parseQuotaExceeded(error);
  if (!quota || !(error instanceof ApiError)) return error;
  const body = typeof error.body === 'object' && error.body !== null ? error.body : {};
  return new ApiError(
    error.status,
    { ...body, reason: quotaExceededText(t, quota) },
    error.message,
    error.retryAfterSeconds,
  );
}
