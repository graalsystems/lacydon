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
/** Response of `POST /applications`: the backend puts the Keycloak secret in it IN CLEAR TEXT. */
const CREATED_APPLICATION = {
  id: 'app_ci_nightly',
  name: 'nightly-ci',
  user_id: 'usr_yanis',
  remote_application_id: 'kc-client-nightly-ci',
  remote_application_secret: 'dummy-value-nightly-ci',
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
 * The verdict on `/identity/create` is cached BEFORE the render: the wizard (which waits for this
 * verdict to choose its initial values) opens at the first render, instead of waiting for the
 * `/me` → `/permissions` chain against the clock deadline of a `findBy` (1 s, exceeded on a loaded CI).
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

describe('New token — who can get in', () => {
  it('without `/identity/create`, a user still creates their personal API token', async () => {
    stubFetch(routes(['/project/read']));
    const { container } = render(['/project/read']);

    // No "access denied" screen: the wizard opens, API token preselected, and the absent
    // agent is explained.
    const wizard = screen.getByTestId('token-wizard');
    expect(screen.queryByTestId('resource-state-forbidden')).toBeNull();
    expect(screen.getByTestId('token-kind-help-api')).toBeTruthy();
    expect(screen.getByTestId('token-agent-reserved')).toBeTruthy();

    fireEvent.click(screen.getByTestId('token-wizard-next'));
    await waitFor(() => expect(wizard.getAttribute('data-step')).toBe('identity'));
    fireEvent.change(container.querySelector('#field-name')!, { target: { value: 'nightly-ci' } });
    fireEvent.click(screen.getByTestId('token-wizard-next'));
    await waitFor(() => expect(wizard.getAttribute('data-step')).toBe('rights'));
    fireEvent.click(screen.getByTestId('token-wizard-next'));
    await waitFor(() => expect(wizard.getAttribute('data-step')).toBe('review'));
    fireEvent.click(screen.getByTestId('token-wizard-finish'));

    await screen.findByTestId('token-reveal');
    // A single creation, and it is an Application: no tenant identity is created.
    expect(posts()).toEqual(['/api/v1/applications']);
    expect(screen.getByTestId('token-client-id').textContent).toContain('app_ci_nightly');
  });

  it('with `/identity/create`, the agent token is offered first, without a reservation note', async () => {
    stubFetch(routes(['/identity/create']));
    render(['/identity/create']);
    screen.getByTestId('token-wizard');
    expect(screen.getByTestId('token-kind-help-agent')).toBeTruthy();
    expect(screen.queryByTestId('token-agent-reserved')).toBeNull();
  });
});
