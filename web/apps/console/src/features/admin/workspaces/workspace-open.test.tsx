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

describe('OpenWorkspaceRedirect (renvoi de l’hôte d’un espace sans session)', () => {
  it('un espace qui tourne : demande la session puis remplace la page par l’adresse d’ouverture, UNE fois', async () => {
    const opened = `${PUBLIC_URL}_graal/open?ticket=t`;
    stubFetch([
      { match: /\/api\/w\/ws-previsions\/_session$/u, status: 201, body: { url: opened, expires_at: 1 } },
      { match: /\/workspaces\/ws-previsions$/u, body: workspace('running') },
    ]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operateur" workspaceId={WS} assign={assign} />);
    await waitFor(() => expect(assign).toHaveBeenCalledWith(opened));
    const sessions = vi.mocked(fetch).mock.calls.filter(([url]) => String(url).endsWith('/_session'));
    expect(sessions).toHaveLength(1);
  });

  it('un espace arrêté : le dit, renvoie à sa page, ne demande aucune session', async () => {
    stubFetch([{ match: /\/workspaces\/ws-previsions$/u, body: workspace('stopped') }]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operateur" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText('L’espace « previsions » est arrêté')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Aller à la page de l’espace' }).getAttribute('href')).toBe(
      `/operateur/workspaces/${WS}`,
    );
    expect(assign).not.toHaveBeenCalled();
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).endsWith('/_session'))).toBe(false);
  });

  it('un espace qui démarre : attend, sans session', async () => {
    stubFetch([{ match: /\/workspaces\/ws-previsions$/u, body: workspace('starting') }]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operateur" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText(/démarre : il s’ouvrira dès qu’il sera prêt/u)).toBeTruthy();
    expect(assign).not.toHaveBeenCalled();
  });

  it('un espace absent de l’organisation : « introuvable », lien vers la liste', async () => {
    stubFetch([
      { match: /\/workspaces\/ws-previsions$/u, status: 404, body: { code: 'WORKSPACE_NOT_FOUND' } },
    ]);
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operateur" workspaceId={WS} assign={vi.fn()} />);
    expect(await screen.findByText('Espace introuvable')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Voir les espaces de travail' }).getAttribute('href')).toBe(
      '/operateur/workspaces',
    );
  });

  it('la session refusée (droit) : « impossible d’ouvrir », lien vers la page de l’espace', async () => {
    stubFetch([
      { match: /\/api\/w\/ws-previsions\/_session$/u, status: 403, body: { code: 'UNAUTHORIZED' } },
      { match: /\/workspaces\/ws-previsions$/u, body: workspace('running') },
    ]);
    const assign = vi.fn();
    renderWithProviders(<OpenWorkspaceRedirect tenantId="operateur" workspaceId={WS} assign={assign} />);
    expect(await screen.findByText('Impossible d’ouvrir l’espace')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Aller à la page de l’espace' })).toBeTruthy();
    expect(assign).not.toHaveBeenCalled();
  });
});
