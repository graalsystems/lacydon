// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { hostedOn } from './hosted-on';

describe('hostedOn — where the instance runs', () => {
  it('says the infrastructure and the country', () => {
    expect(hostedOn(i18n.t, 'Kubernetes on-premise', 'FR')).toBe(
      i18n.t('login.hostedOn', { place: 'Kubernetes on-premise · FR' }),
    );
  });

  it('leaves no dangling separator without a country', () => {
    expect(hostedOn(i18n.t, 'Kubernetes on-premise', '')).toBe(
      i18n.t('login.hostedOn', { place: 'Kubernetes on-premise' }),
    );
  });

  it('says nothing when the operator declared nothing, even with the default country', () => {
    expect(hostedOn(i18n.t, '', 'FR')).toBeUndefined();
  });
});
