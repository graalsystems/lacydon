// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';

/**
 * "Hosted on: …", as the operator declared it in env.js. Nothing declared: nothing to say (the sign-in page of an
 * installation without these settings read "Hosted on:  · ").
 */
export function hostedOn(t: TFunction, infra: string, country: string): string | undefined {
  if (!infra) return undefined;
  return t('login.hostedOn', { place: [infra, country].filter(Boolean).join(' · ') });
}
