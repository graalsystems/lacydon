// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { resetRuntimeEnv } from '@/lib/env';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { ConnectionTestTab } from './connection-test';

const KEY = 'SHA256:q3Vb8m0Z5xR1yTqk2pLw7nE4sA9cD6fH0jK3uV5iO2g';
const SFTP = { id: 'cnx_sftp', name: 'sftp-meteo', type: 'sftp', host: 'sftp.example.com', port: 22 };

/**
 * The permissions on the project are cached BEFORE rendering: `Can` gives its verdict at the first
 * render. Before, a `waitFor` awaited the chain `/me` → `/permissions` → `Can` against a 1 s clock
 * deadline, and the refusal was observed after an arbitrary 50 ms wait.
 */
const render = (connection: Record<string, unknown> = SFTP, granted = ['/project/edit']) =>
  renderWithProviders(
    <PermissionsProvider tenantId="energie-demo">
      <ConnectionTestTab tenantId="energie-demo" projectId="prj_conso" connection={connection} />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: 'energie-demo',
        resource: { type: 'project', id: 'prj_conso' },
        granted,
      }),
    },
  );

const runButton = () => screen.getByTestId('connection-test-run') as HTMLButtonElement;

describe('connection: Test tab (POST …/test)', () => {
  afterEach(() => {
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('SFTP without a fingerprint: the observed fingerprint is shown, “Épingler” sends PATCH add /host_key', async () => {
    stubFetch([
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: ['/project/edit'] },
      {
        match: /\/test$/u,
        body: { ok: false, latency_ms: 57, message: 'host key not pinned', host_key: KEY },
      },
      { match: /\/connections\/cnx_sftp$/u, body: { ...SFTP, host_key: KEY } },
    ]);
    render();
    expect(runButton().disabled).toBe(false);
    fireEvent.click(runButton());
    expect(await screen.findByTestId('connection-host-key-observed')).toBeTruthy();
    expect(screen.getByText(KEY)).toBeTruthy();
    expect(screen.getByTestId('connection-test-result').querySelector('[data-status="failed"]')).toBeTruthy();

    // Same permission, already cached: "Pin" is armed as soon as it appears.
    expect((screen.getByTestId('connection-host-key-pin') as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByTestId('connection-host-key-pin'));
    await waitFor(() => {
      const calls = (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls;
      const patch = calls.find(([, init]) => init?.method === 'PATCH');
      expect(patch).toBeDefined();
      expect(String(patch![0])).toMatch(/\/projects\/prj_conso\/connections\/cnx_sftp$/u);
      expect(new Headers(patch![1].headers).get('Content-Type')).toBe('application/json-patch+json');
      expect(JSON.parse(String(patch![1].body))).toEqual([{ op: 'add', path: '/host_key', value: KEY }]);
    });
  });

  it('a fingerprint that differs from the pinned one is NEVER pinned from here', async () => {
    stubFetch([
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: ['/project/edit'] },
      { match: /\/test$/u, body: { ok: false, message: 'host key mismatch', host_key: KEY } },
    ]);
    render({ ...SFTP, host_key: 'SHA256:other' });
    expect(runButton().disabled).toBe(false);
    fireEvent.click(runButton());
    expect(await screen.findByTestId('connection-host-key-mismatch')).toBeTruthy();
    expect(screen.queryByTestId('connection-host-key-pin')).toBeNull();
  });

  it('without /project/edit, the test is not clickable', async () => {
    stubFetch([
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: ['/project/read'] },
    ]);
    render(SFTP, ['/project/read']);
    expect(runButton().disabled).toBe(true);
  });
});
