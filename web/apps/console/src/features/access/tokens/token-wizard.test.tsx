// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import type * as Router from '@tanstack/react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import {
  createTestQueryClient,
  renderWithProviders,
  seedPermissions,
  stubFetch,
  type FetchRoute,
} from '@/test/render';
import { TokenWizardPage } from './token-wizard';

vi.mock('@tanstack/react-router', async (importOriginal) => ({
  ...(await importOriginal<typeof Router>()),
  useNavigate: () => vi.fn(),
}));

const TENANT = 'energie-demo';
/** Réponse de `POST /applications` : le backend y met le secret Keycloak EN CLAIR. */
const CREATED_APPLICATION = {
  id: 'app_ci_nocturne',
  name: 'ci-nocturne',
  user_id: 'usr_yanis',
  remote_application_id: 'kc-client-ci-nocturne',
  remote_application_secret: 'valeur-factice-ci-nocturne',
  created: '2026-09-27T08:00:00Z',
  updated: '2026-09-27T08:00:00Z',
};

const routes = (permissions: string[]): FetchRoute[] => [
  { match: /\/me$/u, body: { id: 'usr_yanis', username: 'yanis' } },
  { match: /\/permissions/u, body: permissions },
  { match: /\/projects/u, body: [] },
  { match: /\/roles/u, body: [] },
  { match: /\/applications$/u, status: 201, body: CREATED_APPLICATION },
];

type FetchCall = [RequestInfo | URL, RequestInit | undefined];
const posts = () =>
  (fetch as unknown as { mock: { calls: FetchCall[] } }).mock.calls
    .filter(([, init]) => init?.method === 'POST')
    .map(([url]) => new URL(String(url), 'http://localhost').pathname);

/**
 * Le verdict sur `/identity/create` est mis en cache AVANT le rendu : l'assistant (qui attend ce
 * verdict pour choisir ses valeurs initiales) s'ouvre au premier rendu, au lieu d'attendre la chaîne
 * `/me` → `/permissions` contre l'échéance d'horloge d'un `findBy` (1 s, dépassée sur une CI chargée).
 */
const render = (permissions: string[]) =>
  renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <TokenWizardPage tenantId={TENANT} />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: TENANT,
        userId: 'usr_yanis',
        resource: { type: 'tenant', id: TENANT },
        granted: permissions,
      }),
    },
  );

afterEach(() => vi.unstubAllGlobals());

describe('Nouveau jeton — qui peut entrer', () => {
  it('sans `/identity/create`, un utilisateur crée quand même son jeton API personnel', async () => {
    stubFetch(routes(['/project/read']));
    const { container } = render(['/project/read']);

    // Pas d'écran « accès refusé » : l'assistant s'ouvre, jeton API présélectionné, et l'agent
    // absent est expliqué.
    const wizard = screen.getByTestId('token-wizard');
    expect(screen.queryByTestId('resource-state-forbidden')).toBeNull();
    expect(screen.getByTestId('token-kind-help-api')).toBeTruthy();
    expect(screen.getByTestId('token-agent-reserved')).toBeTruthy();

    fireEvent.click(screen.getByTestId('token-wizard-next'));
    await waitFor(() => expect(wizard.getAttribute('data-step')).toBe('identity'));
    fireEvent.change(container.querySelector('#field-name')!, { target: { value: 'ci-nocturne' } });
    fireEvent.click(screen.getByTestId('token-wizard-next'));
    await waitFor(() => expect(wizard.getAttribute('data-step')).toBe('rights'));
    fireEvent.click(screen.getByTestId('token-wizard-next'));
    await waitFor(() => expect(wizard.getAttribute('data-step')).toBe('review'));
    fireEvent.click(screen.getByTestId('token-wizard-finish'));

    await screen.findByTestId('token-reveal');
    // Une seule création, et c'est une Application : aucune identité du tenant n'est créée.
    expect(posts()).toEqual(['/api/v1/applications']);
    expect(screen.getByTestId('token-client-id').textContent).toContain('app_ci_nocturne');
  });

  it('avec `/identity/create`, le jeton d’agent est proposé en premier, sans note de réserve', async () => {
    stubFetch(routes(['/identity/create']));
    render(['/identity/create']);
    screen.getByTestId('token-wizard');
    expect(screen.getByTestId('token-kind-help-agent')).toBeTruthy();
    expect(screen.queryByTestId('token-agent-reserved')).toBeNull();
  });
});
