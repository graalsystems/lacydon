// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import {
  billingMode,
  MOCK_BILLING_MODE_KEY,
  showsSubscription,
  statementCsv,
  subscriptionView,
} from './subscription-model';

describe('per-vCPU subscription (ADR 0089): calculations', () => {
  afterEach(() => {
    window.sessionStorage.clear();
    delete window.__GRAAL_ENV__;
    resetRuntimeEnv();
  });

  it('unknowns stay null (never 0); overruns computed only when both values are known', () => {
    const view = subscriptionView({
      mode: 'self-hosted',
      vcpu_subscribed: 32,
      vcpu_quota: null,
      vcpu_quota_status: 'forbidden',
      vcpu_peak_allocated: 40,
      unsized_instance_types: ['b', 'a', 'a'],
    });
    expect(view.quota).toBeNull();
    expect(view.quotaStatus).toBe('forbidden');
    expect(view.peakOverSubscribed).toBe(true);
    expect(view.quotaOverSubscribed).toBe(false);
    expect(view.unsized).toEqual(['a', 'b']);
    const unknown = subscriptionView({ mode: 'self-hosted', vcpu_subscribed: null, vcpu_quota: 48 });
    expect(unknown.subscribed).toBeNull();
    expect(unknown.quotaStatus).toBe('ok');
    expect(unknown.peakOverSubscribed).toBe(false);
  });

  it('monthly statement: the latest month first on screen, the oldest first in the file, unknowns left empty', () => {
    const view = subscriptionView({
      mode: 'self-hosted',
      vcpu_subscribed: 32,
      months: [
        { month: '2026-10', complete: true, vcpu_peak_allocated: 40.5, vcpu_peak_at: '2026-10-10T12:00:00Z' },
        {
          month: '2026-11',
          complete: true,
          vcpu_peak_allocated: null,
          unsized_instance_types: ['=x', 'a,b'],
        },
        { month: '2026-12', complete: false, vcpu_peak_allocated: 0 },
      ],
    });
    expect(view.months.map((month) => month.month)).toEqual(['2026-12', '2026-11', '2026-10']);
    expect(view.months.map((month) => month.overSubscribed)).toEqual([false, false, true]);
    expect(statementCsv(view).split('\r\n')).toEqual([
      'month,complete,vcpu_peak_allocated,vcpu_peak_at,vcpu_subscribed_now,unsized_instance_types',
      '2026-10,true,40.5,2026-10-10T12:00:00Z,32,',
      `2026-11,true,,,32,"'=x a,b"`,
      '2026-12,false,0,,32,',
      '',
    ]);
    // An older graal-api does not send the months.
    expect(subscriptionView({ mode: 'self-hosted' }).months).toEqual([]);
  });

  it('the entry exists only for the platform administrator of a self-hosted installation', () => {
    expect(showsSubscription(true, 'self-hosted')).toBe(true);
    expect(showsSubscription(true, 'saas')).toBe(false);
    expect(showsSubscription(false, 'self-hosted')).toBe(false);
  });

  it('mode: env.js (self-hosted by default); with mocks, sessionStorage can simulate saas', () => {
    window.__GRAAL_ENV__ = { billingMode: 'saas' };
    resetRuntimeEnv();
    expect(billingMode()).toBe('saas');
    window.__GRAAL_ENV__ = { mocks: '1' };
    resetRuntimeEnv();
    expect(billingMode()).toBe('self-hosted');
    window.sessionStorage.setItem(MOCK_BILLING_MODE_KEY, 'saas');
    expect(billingMode()).toBe('saas');
  });
});
