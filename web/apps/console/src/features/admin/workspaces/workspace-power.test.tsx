// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { WorkspacePower } from './workspace-pages';

afterEach(() => vi.unstubAllGlobals());

const WS = 'ws-forecasts';

function renderPower(status: string) {
  stubFetch([{ match: /\/workspaces\/ws-forecasts\/(start|stop)$/u, status: 202, body: {} }]);
  const client = seedPermissions(createTestQueryClient(), {
    tenantId: 't1',
    resource: { type: 'workspace', id: WS },
    granted: ['/workspace/edit'],
  });
  renderWithProviders(
    <PermissionsProvider tenantId="t1">
      <WorkspacePower tenantId="t1" workspace={{ id: WS, name: 'forecasts', type: 'jupyter', status }} />
    </PermissionsProvider>,
    { client },
  );
}

/** What the buttons asked the API to do, in order. */
const asked = () =>
  vi
    .mocked(fetch)
    .mock.calls.map(([url]) => /\/(start|stop)$/u.exec(String(url))?.[1])
    .filter(Boolean);

describe('WorkspacePower', () => {
  it('a workspace that runs: “Stop” only; a stopped one: “Start” only', () => {
    renderPower('running');
    expect(screen.getByTestId(`workspace-stop-${WS}`)).toBeTruthy();
    expect(screen.queryByTestId(`workspace-start-${WS}`)).toBeNull();
    renderPower('stopped');
    expect(screen.getByTestId(`workspace-start-${WS}`)).toBeTruthy();
  });

  it('a workspace whose state cannot be read may be running or not: both are offered, each does its own', async () => {
    renderPower('unknown');
    fireEvent.click(screen.getByTestId(`workspace-stop-${WS}`));
    await waitFor(() => expect(asked()).toEqual(['stop']));
    fireEvent.click(screen.getByTestId(`workspace-start-${WS}`));
    await waitFor(() => expect(asked()).toEqual(['stop', 'start']));
  });
});
