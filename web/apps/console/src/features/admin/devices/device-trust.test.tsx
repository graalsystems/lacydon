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
  id: 'dev_substation_nantes',
  name: 'substation-nantes',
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

describe('device: "trusted" toggle', () => {
  afterEach(() => {
    platform.admin = true;
    vi.unstubAllGlobals();
  });

  it('platform administrator: switching to “trusted” is confirmed, then a JSON Patch of that field only', async () => {
    stubFetch([{ match: /\/devices\/dev_substation_nantes$/u, body: { ...DEVICE, trusted: true } }]);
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

  it('another user does not see the toggle: the state only, and who can change it', () => {
    platform.admin = false;
    render();
    expect(screen.queryByTestId('device-trusted')).toBeNull();
    expect(screen.getByTestId('device-trust-readonly').textContent).toContain('is not trusted');
  });

  it('presence pill: label and dot, “Not tracked” for a kubeconfig device', () => {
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
