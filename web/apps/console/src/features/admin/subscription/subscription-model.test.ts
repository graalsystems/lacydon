// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import {
  billingMode,
  MOCK_BILLING_MODE_KEY,
  showsSubscription,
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
