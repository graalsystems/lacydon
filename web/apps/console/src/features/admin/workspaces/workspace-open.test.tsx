// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor } from '@testing-library/react';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders, stubFetch } from '@/test/render';
import { OpenWorkspaceRedirect } from './workspace-open';

afterEach(() => vi.unstubAllGlobals());
beforeAll(() => i18n.changeLanguage('fr'));
afterAll(() => i18n.changeLanguage('en'));

const WS = 'ws-previsions';
const PUBLIC_URL = `https://${WS}.ws.graal.test/`;
const workspace = (status: string) => ({
  id: WS,
  name: 'previsions',
  type: 'jupyter',
  status,
  public_url: PUBLIC_URL,
});

describe('OpenWorkspaceRedirect (redirect from a workspace host without a session)', () => {
  it('a running workspace: requests the session then replaces the page with the opening address, ONCE', async () => {
    const opened = `${PUBLIC_URL}_graal/open?ticket=t`;
    stubFetch([
      { match: /\/api\/w\/ws-previsions\/_session$/u, status: 201, body: { url: opened, expires_at: 1 } },
      { match: /\/workspaces\/ws-previsions$/u, body: workspace('running') },
    ]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operator" workspaceId={WS} assign={assign} />);
    await waitFor(() => expect(assign).toHaveBeenCalledWith(opened));
    const sessions = vi.mocked(fetch).mock.calls.filter(([url]) => String(url).endsWith('/_session'));
    expect(sessions).toHaveLength(1);
  });

  it('a stopped workspace: says so, sends back to its page, requests no session', async () => {
    stubFetch([{ match: /\/workspaces\/ws-previsions$/u, body: workspace('stopped') }]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operator" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText('L’espace « previsions » est arrêté')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Aller à la page de l’espace' }).getAttribute('href')).toBe(
      `/operator/workspaces/${WS}`,
    );
    expect(assign).not.toHaveBeenCalled();
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).endsWith('/_session'))).toBe(false);
  });

  it('a workspace whose state cannot be read: says so, never “stopped”, requests no session', async () => {
    stubFetch([{ match: /\/workspaces\/ws-previsions$/u, body: workspace('unknown') }]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operator" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText('L’état de l’espace « previsions » ne peut pas être lu')).toBeTruthy();
    expect(screen.queryByText('L’espace « previsions » est arrêté')).toBeNull();
    expect(screen.getByRole('link', { name: 'Aller à la page de l’espace' })).toBeTruthy();
    expect(assign).not.toHaveBeenCalled();
  });

  it('a starting workspace: waits, without a session', async () => {
    stubFetch([{ match: /\/workspaces\/ws-previsions$/u, body: workspace('starting') }]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operator" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText(/démarre : il s’ouvrira dès qu’il sera prêt/u)).toBeTruthy();
    expect(assign).not.toHaveBeenCalled();
  });

  it('a workspace absent from the organization: “notfound”, link to the list', async () => {
    stubFetch([
      { match: /\/workspaces\/ws-previsions$/u, status: 404, body: { code: 'WORKSPACE_NOT_FOUND' } },
    ]);
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operator" workspaceId={WS} assign={vi.fn()} />);
    expect(await screen.findByText('Espace introuvable')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Voir les espaces de travail' }).getAttribute('href')).toBe(
      '/operator/workspaces',
    );
  });

  it('session refused (permission): “impossible d’ouvrir”, link to the workspace page', async () => {
    stubFetch([
      { match: /\/api\/w\/ws-previsions\/_session$/u, status: 403, body: { code: 'UNAUTHORIZED' } },
      { match: /\/workspaces\/ws-previsions$/u, body: workspace('running') },
    ]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operator" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText('Impossible d’ouvrir l’espace')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Aller à la page de l’espace' })).toBeTruthy();
    expect(assign).not.toHaveBeenCalled();
  });
});
