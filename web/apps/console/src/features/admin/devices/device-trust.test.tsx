// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { DevicePresenceBadge, DeviceTrust } from './device-pages';

const platform = vi.hoisted(() => ({ admin: true }));
vi.mock('@/auth/use-platform-admin', () => ({
  usePlatformAdmin: () => ({ isPlatformAdmin: platform.admin }),
}));

const DEVICE = {
  id: 'dev_poste_source_nantes',
  name: 'poste-source-nantes',
  trusted: false,
  online: true,
  mode: 'agent',
};

const render = () =>
  renderWithProviders(
    <PermissionsProvider tenantId="energie-demo">
      <DeviceTrust tenantId="energie-demo" device={DEVICE} />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: 'energie-demo',
        resource: { type: 'device', id: DEVICE.id },
        granted: ['/device/edit'],
      }),
    },
  );

describe('appareil — bascule « fiable » (trusted)', () => {
  afterEach(() => {
    platform.admin = true;
    vi.unstubAllGlobals();
  });

  it('administrateur de la plateforme : passer à « fiable » se confirme, puis un JSON Patch du seul champ', async () => {
    stubFetch([{ match: /\/devices\/dev_poste_source_nantes$/u, body: { ...DEVICE, trusted: true } }]);
    render();
    const toggle = screen.getByTestId('device-trusted');
    expect(toggle.getAttribute('aria-checked')).toBe('false');
    expect(screen.getByTestId('device-trust').textContent).toContain('identity');
    fireEvent.click(toggle);
    expect(await screen.findByTestId('device-trust-confirm')).toBeTruthy();
    fireEvent.click(screen.getByTestId('device-trust-confirm-confirm'));
    await waitFor(() => {
      const calls = (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls;
      const patch = calls.find(([, init]) => init?.method === 'PATCH');
      expect(patch).toBeDefined();
      expect(JSON.parse(String(patch![1].body))).toEqual([{ op: 'replace', path: '/trusted', value: true }]);
    });
  });

  it('un autre utilisateur ne voit pas la bascule : l’état seulement, et qui peut le changer', () => {
    platform.admin = false;
    render();
    expect(screen.queryByTestId('device-trusted')).toBeNull();
    expect(screen.getByTestId('device-trust-readonly').textContent).toContain('is not trusted');
  });

  it('pastille de présence : libellé et point, « Not tracked » pour un appareil kubeconfig', () => {
    renderWithProviders(
      <>
        <DevicePresenceBadge device={{ online: true }} />
        <DevicePresenceBadge device={{ online: false }} />
        <DevicePresenceBadge device={{}} />
      </>,
    );
    const badges = screen.getAllByTestId('device-presence');
    expect(badges.map((badge) => badge.getAttribute('data-presence'))).toEqual([
      'online',
      'offline',
      'untracked',
    ]);
    expect(badges.map((badge) => badge.textContent)).toEqual(['Online', 'Offline', 'Not tracked']);
  });
});
