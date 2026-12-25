// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  createMemoryHistory,
  createRootRoute,
  createRouter,
  Link,
  RouterProvider,
} from '@tanstack/react-router';
import { screen, waitFor } from '@testing-library/react';
import { renderWithProviders, stubFetch } from '@/test/render';
import { Button } from '@/components/ui/button';
import { Can } from './can';
import { matchesPermission } from './permissions';
import { PermissionsProvider } from './permissions-provider';

const ME = { match: /\/me$/, body: { id: 'usr_1', username: 'camille' } };
const action = () => (
  <Can permission="/job/grant" resource={{ type: 'job', id: 'job_1' }} mode="disable">
    <Button>grant</Button>
  </Can>
);

/** Always query the DOM again: `Can` mounts a new button when the verdict changes. */
const grantButton = () => screen.getByRole('button', { name: 'grant' }) as HTMLButtonElement;

afterEach(() => vi.unstubAllGlobals());

describe('Can — the guardrail for actions', () => {
  it('outside PermissionsProvider, refuses everything (fails closed)', () => {
    stubFetch([ME]);
    renderWithProviders(
      <Can permission="/job/grant" resource={{ type: 'job', id: 'job_1' }}>
        <Button>grant</Button>
      </Can>,
    );
    expect(screen.queryByRole('button', { name: 'grant' })).toBeNull();
  });

  it('hides the action when the permission is missing', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/job/read'] }]);
    renderWithProviders(
      <PermissionsProvider tenantId="t1">
        <Can permission="/job/grant" resource={{ type: 'job', id: 'job_1' }}>
          <Button>grant</Button>
        </Can>
      </PermissionsProvider>,
    );
    await waitFor(() => expect(globalThis.fetch).toHaveBeenCalled());
    expect(screen.queryByRole('button', { name: 'grant' })).toBeNull();
  });

  it('in disable mode, leaves the button visible but not clickable', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/job/read'] }]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(true));
  });

  it('in disable mode, a link that looks like a button leads nowhere AND looks disabled', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/project/read'] }]);
    const page = () => (
      <PermissionsProvider tenantId="t1">
        <Can permission="/project/create" resource={{ type: 'tenant', id: 't1' }} mode="disable">
          <Button asChild>
            <Link to="/">New project</Link>
          </Button>
        </Can>
      </PermissionsProvider>
    );
    const router = createRouter({
      routeTree: createRootRoute({ component: page }),
      history: createMemoryHistory(),
    });
    renderWithProviders(<RouterProvider router={router as never} />);

    const link = await screen.findByText('New project');
    await waitFor(() => expect(globalThis.fetch).toHaveBeenCalledTimes(2));
    expect(link.getAttribute('href')).toBeNull();
    expect(link.getAttribute('aria-disabled')).toBe('true');
    // `disabled:opacity-50` says nothing on an <a>: the class itself is needed.
    expect(link.classList.contains('opacity-50')).toBe(true);
    expect(link.classList.contains('pointer-events-none')).toBe(true);
  });

  it('renders the action when the permission is granted', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/job/read', '/job/grant'] }]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(false));
  });

  it('501 feature_disabled on /permissions: no RBAC on the backend side, so allow', async () => {
    stubFetch([
      ME,
      { match: /\/permissions/, status: 501, body: { code: 'feature_disabled', message: 'off' } },
    ]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(false));
  });

  it('a 500 error on /permissions refuses the action', async () => {
    stubFetch([ME, { match: /\/permissions/, status: 500, body: { code: 'boom' } }]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(true));
  });
});

describe('matchesPermission — the patterns the backend really returns', () => {
  it('grants everything with "/*" (Tenant Administrator, measured: ["/*"])', () => {
    expect(matchesPermission(['/*'], '/project/create')).toBe(true);
    expect(matchesPermission(['/*'], '/role/delete')).toBe(true);
  });

  it('grants a family with "/job/*" (Project Owner, measured: ["/*","/job/*","/project/*"])', () => {
    expect(matchesPermission(['/job/*', '/project/*'], '/job/run')).toBe(true);
    expect(matchesPermission(['/job/*'], '/workflow/run')).toBe(false);
  });

  it('stays exact without a wildcard', () => {
    expect(matchesPermission(['/job/read'], '/job/read')).toBe(true);
    expect(matchesPermission(['/job/read'], '/job/run')).toBe(false);
    expect(matchesPermission([], '/job/read')).toBe(false);
  });
});
