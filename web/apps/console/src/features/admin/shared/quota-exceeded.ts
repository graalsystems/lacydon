// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';

/**
 * Le refus `400 QUOTA_EXCEEDED` du backend (F8.12, 2026-10-10), lisible : créer ou démarrer un espace
 * de travail (`POST /workspaces`, `POST /workspaces/{id}/start`) peut être refusé par la somme des
 * vCPU / de la mémoire en cours dans l'organisation (`runs.cpu.max`, `runs.memory.max`) ou par la
 * taille d'un seul pod (`job.cpu.max`, `job.memory.max`).
 *
 * Le corps n'a pas de champ structuré : le backend écrit tout dans `message`
 * (`StandardErrorCodes#RESOURCE_QUOTA_EXCEEDED`) —
 * « Operation results in exceeding quota runs.cpu.max (vCPU). Maximum allowed: 12, Current in use: 6,
 * Additional requested: 8. ». Les quotas de NOMBRE (`QUOTA_EXCEEDED` historique) écrivent
 * « … exceeding quota limits of workspaces. Maximum allowed: 5, … ». On lit les deux formes ; à
 * défaut, la clé seule si le message en nomme une.
 */
export type QuotaExceeded = {
  key: string | undefined;
  unit: string | undefined;
  max: string | undefined;
  current: string | undefined;
  requested: string | undefined;
};

/** Les clés de quota de ressources dont la console a un libellé traduit (`admin.quotaExceeded.keys`). */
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

/** Le refus de quota porté par `error`, ou `undefined` si ce n'en est pas un. */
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

/** La phrase traduite : quel quota (libellé ET clé), le plafond, l'usage, la demande. */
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
 * Même erreur, mais dont la RAISON (`reason`, ce que `errorDetail` des patterns affiche en premier)
 * est la phrase traduite : le bandeau de `ResourceForm` (gelé) la montre telle quelle, sans texte
 * anglais technique. Toute autre erreur est rendue inchangée.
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
