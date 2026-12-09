// SPDX-License-Identifier: Apache-2.0
import { runtimeEnv } from '@/lib/env';
import type { ContractSubscriptionUsage, VcpuQuotaStatus } from './subscription-api';

/**
 * Calculs purs de la page « Abonnement » (ADR 0089, chantier 5), testés par `subscription-model.test.ts`.
 */

/**
 * Mocks seulement : `sessionStorage['graal.mock.billing-mode'] = 'saas'` simule une installation `saas` (l'entrée de
 * menu disparaît, le handler MSW répond 501). Hors mocks, seul `env.js` décide.
 */
export const MOCK_BILLING_MODE_KEY = 'graal.mock.billing-mode';

/** Le modèle de facturation du déploiement, lu dans `env.js` (`GRAAL_BILLING_MODE`, même valeur que graal-api). */
export function billingMode(): 'saas' | 'self-hosted' {
  const env = runtimeEnv();
  if (env.mocks) {
    try {
      const forced = window.sessionStorage.getItem(MOCK_BILLING_MODE_KEY);
      if (forced === 'saas' || forced === 'self-hosted') return forced;
    } catch {
      // stockage inaccessible : la valeur d'env.js
    }
  }
  return env.billingMode;
}

/**
 * L'entrée « Abonnement » n'existe que pour l'administrateur de la PLATEFORME d'une installation `self-hosted` : en
 * `saas`, l'abonnement au vCPU ne concerne personne (l'opération répond 501). Un masque : le backend refuse de toute
 * façon (403, 501).
 */
export function showsSubscription(
  isPlatformAdmin: boolean,
  mode: 'saas' | 'self-hosted' = billingMode(),
): boolean {
  return isPlatformAdmin && mode === 'self-hosted';
}

const known = (value: number | null | undefined): number | null =>
  typeof value === 'number' && Number.isFinite(value) ? value : null;

export type SubscriptionView = {
  subscribed: number | null;
  quota: number | null;
  quotaStatus: VcpuQuotaStatus;
  quotaKey: string | null;
  namespace: string | null;
  inUse: number | null;
  peak: number | null;
  peakAt: string | null;
  unsized: string[];
  /** Le pic dépasse les vCPU souscrits (les deux connus). */
  peakOverSubscribed: boolean;
  /** Le quota du cluster autorise plus que l'abonnement (les deux connus). */
  quotaOverSubscribed: boolean;
};

export function subscriptionView(usage: ContractSubscriptionUsage): SubscriptionView {
  const subscribed = known(usage.vcpu_subscribed);
  const quota = known(usage.vcpu_quota);
  const peak = known(usage.vcpu_peak_allocated);
  return {
    subscribed,
    quota,
    quotaStatus: usage.vcpu_quota_status ?? (quota === null ? 'unavailable' : 'ok'),
    quotaKey: usage.vcpu_quota_key ?? null,
    namespace: usage.run_namespace ?? null,
    inUse: known(usage.vcpu_in_use),
    peak,
    peakAt: usage.vcpu_peak_at ?? null,
    unsized: [...new Set(usage.unsized_instance_types ?? [])].sort(),
    peakOverSubscribed: subscribed !== null && peak !== null && peak > subscribed,
    quotaOverSubscribed: subscribed !== null && quota !== null && quota > subscribed,
  };
}

/** Un nombre de vCPU (au plus 3 décimales, sans zéros inutiles). */
export function formatVcpu(value: number, locale: string): string {
  return new Intl.NumberFormat(locale, { maximumFractionDigits: 3 }).format(value);
}
