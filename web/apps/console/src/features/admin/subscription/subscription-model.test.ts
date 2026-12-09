// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import {
  billingMode,
  MOCK_BILLING_MODE_KEY,
  showsSubscription,
  subscriptionView,
} from './subscription-model';

describe('abonnement au vCPU (ADR 0089) — calculs', () => {
  afterEach(() => {
    window.sessionStorage.clear();
    delete window.__GRAAL_ENV__;
    resetRuntimeEnv();
  });

  it('les inconnus restent null (jamais 0) ; dépassements calculés seulement quand les deux valeurs sont connues', () => {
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

  it('l’entrée n’existe que pour l’administrateur de la plateforme d’une installation self-hosted', () => {
    expect(showsSubscription(true, 'self-hosted')).toBe(true);
    expect(showsSubscription(true, 'saas')).toBe(false);
    expect(showsSubscription(false, 'self-hosted')).toBe(false);
  });

  it('mode : env.js (self-hosted par défaut) ; en mocks, sessionStorage peut simuler le saas', () => {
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
