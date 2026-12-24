// SPDX-License-Identifier: Apache-2.0
import { runtimeEnv } from '@/lib/env';
import type { ContractSubscriptionUsage, VcpuQuotaStatus } from './subscription-api';

/**
 * Pure computations of the "Subscription" page (ADR 0089, workstream 5), tested by `subscription-model.test.ts`.
 */

/**
 * Mocks only: `sessionStorage['graal.mock.billing-mode'] = 'saas'` simulates a `saas` installation (the menu
 * entry disappears, the MSW handler answers 501). Outside mocks, only `env.js` decides.
 */
export const MOCK_BILLING_MODE_KEY = 'graal.mock.billing-mode';

/** The billing model of the deployment, read from `env.js` (`GRAAL_BILLING_MODE`, same value as graal-api). */
export function billingMode(): 'saas' | 'self-hosted' {
  const env = runtimeEnv();
  if (env.mocks) {
    try {
      const forced = window.sessionStorage.getItem(MOCK_BILLING_MODE_KEY);
      if (forced === 'saas' || forced === 'self-hosted') return forced;
    } catch {
      // storage inaccessible: the env.js value
    }
  }
  return env.billingMode;
}

/**
 * The "Subscription" entry only exists for the PLATFORM administrator of a `self-hosted` installation: in
 * `saas`, the vCPU subscription concerns nobody (the operation answers 501). A mask: the backend refuses
 * anyway (403, 501).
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
  /** The peak exceeds the subscribed vCPU (both known). */
  peakOverSubscribed: boolean;
  /** The cluster quota allows more than the subscription (both known). */
  quotaOverSubscribed: boolean;
  /** The months of the period, the latest first. */
  months: SubscriptionMonth[];
};

export type SubscriptionMonth = {
  month: string;
  complete: boolean;
  peak: number | null;
  peakAt: string | null;
  unsized: string[];
  overSubscribed: boolean;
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
    months: (usage.months ?? [])
      .map((month) => {
        const monthPeak = known(month.vcpu_peak_allocated);
        return {
          month: month.month,
          complete: month.complete,
          peak: monthPeak,
          peakAt: month.vcpu_peak_at ?? null,
          unsized: [...new Set(month.unsized_instance_types ?? [])].sort(),
          overSubscribed: subscribed !== null && monthPeak !== null && monthPeak > subscribed,
        };
      })
      .sort((a, b) => b.month.localeCompare(a.month)),
  };
}

/** A CSV field (RFC 4180); one that a spreadsheet would read as a formula is preceded by an apostrophe. */
function csvField(value: string): string {
  const inert = /^[=+\-@\t\r]/u.test(value) ? `'${value}` : value;
  return /[",\r\n]/u.test(inert) ? `"${inert.replaceAll('"', '""')}"` : inert;
}

/**
 * The monthly statement, the oldest month first. An unknown peak is an empty field, never 0. The subscribed vCPUs are
 * today's setting, for every line: the platform does not keep their history.
 */
export function statementCsv(view: SubscriptionView): string {
  const lines = [
    [
      'month',
      'complete',
      'vcpu_peak_allocated',
      'vcpu_peak_at',
      'vcpu_subscribed_now',
      'unsized_instance_types',
    ],
    ...[...view.months]
      .reverse()
      .map((month) => [
        month.month,
        String(month.complete),
        month.peak === null ? '' : String(month.peak),
        month.peakAt ?? '',
        view.subscribed === null ? '' : String(view.subscribed),
        month.unsized.join(' '),
      ]),
  ];
  return lines.map((fields) => `${fields.map(csvField).join(',')}\r\n`).join('');
}

/** A number of vCPU (at most 3 decimals, without useless zeros). */
export function formatVcpu(value: number, locale: string): string {
  return new Intl.NumberFormat(locale, { maximumFractionDigits: 3 }).format(value);
}
