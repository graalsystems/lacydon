// SPDX-License-Identifier: Apache-2.0
import {
  createMemoryHistory,
  createRootRoute,
  createRoute,
  createRouter,
  RouterProvider,
} from '@tanstack/react-router';
import { render, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { Route as TenantRoute } from '@/routes/$tenant';
import { Route as CallbackRoute } from '@/routes/callback';
import { Route as LoginRoute } from '@/routes/login';
import { Route as OpenRoute } from '@/routes/workspaces/$workspaceId.open';

const completeSignIn = vi.hoisted(() => vi.fn());
vi.mock('@/auth/auth-service', () => ({ completeSignIn }));
vi.mock('@/auth/realm', () => ({ lookupDomain: () => Promise.resolve(null) }));
vi.mock('@/auth/auth-store', () => ({
  ensureSession: () => Promise.resolve(null),
  setSession: () => undefined,
}));

/** The guard, /login and /callback of the console, around any page of an organization. */
function consoleAt(address: string) {
  const root = createRootRoute();
  const tenant = createRoute({
    getParentRoute: () => root,
    path: '/$tenant',
    beforeLoad: TenantRoute.options.beforeLoad as unknown as () => Promise<void>,
  });
  const page = createRoute({ getParentRoute: () => tenant, path: '$', component: () => null });
  const login = createRoute({
    getParentRoute: () => root,
    path: '/login',
    validateSearch: LoginRoute.options.validateSearch as unknown as (
      search: Record<string, unknown>,
    ) => Record<string, unknown>,
    component: () => null,
  });
  const callback = createRoute({
    getParentRoute: () => root,
    path: '/callback',
    component: CallbackRoute.options.component!,
  });
  const open = createRoute({
    getParentRoute: () => root,
    path: '/workspaces/$workspaceId/open',
    beforeLoad: OpenRoute.options.beforeLoad as unknown as () => Promise<void>,
  });
  return createRouter({
    routeTree: root.addChildren([tenant.addChildren([page]), open, login, callback]),
    history: createMemoryHistory({ initialEntries: [address] }),
  });
}

/** What the page reads: the search after validation, not the one of the address. */
const searchOf = (router: ReturnType<typeof consoleAt>) =>
  router.state.matches.at(-1)!.search as Record<string, unknown>;

async function afterSignIn(returnTo: string) {
  completeSignIn.mockResolvedValue({ session: { tenantId: 'acme' }, returnTo });
  const router = consoleAt('/callback');
  // The page it comes back to has its own guard: left out here, the address is what is checked.
  const replace = vi.spyOn(router.history, 'replace');
  render(<RouterProvider router={router as never} />);
  await waitFor(() => expect(replace).toHaveBeenCalled());
  return replace.mock.calls[0]![0];
}

describe('the address of a link through the sign-in', () => {
  beforeEach(() => completeSignIn.mockReset());

  it('the guard hands path, query and hash to /login', async () => {
    const link = '/acme/glossary?search=%222024%22&page=2#terms';
    const router = consoleAt(link);
    await router.load();
    expect(router.state.location.pathname).toBe('/login');
    expect(searchOf(router)['returnTo']).toBe(link);
  });

  it('so does the address of a workspace, which names no organization', async () => {
    const link = '/workspaces/ws-1/open?from=mail#top';
    const router = consoleAt(link);
    await router.load();
    expect(router.state.location.pathname).toBe('/login');
    expect(searchOf(router)['returnTo']).toBe(link);
  });

  it('/login drops an address that is not one of the console', async () => {
    for (const typed of ['//host/x', '/\\host/x', 'https://host/x', '/callback']) {
      const router = consoleAt(`/login?returnTo=${encodeURIComponent(typed)}`);
      await router.load();
      expect(searchOf(router)['returnTo'], typed).toBeUndefined();
    }
  });

  it('/callback goes back to path, query and hash, a text made of digits staying a text', async () => {
    const link = '/acme/glossary?search=%222024%22&page=2#terms';
    expect(await afterSignIn(link)).toBe(link);
    const router = consoleAt('/login');
    expect(router.options.parseSearch('?search=%222024%22&page=2')).toEqual({ search: '2024', page: 2 });
  });

  it('/callback opens the overview for an address it must not follow', async () => {
    for (const stored of ['https://host/x', '//host/x', '/callback', '/']) {
      expect(await afterSignIn(stored), stored).toBe('/acme/overview');
    }
  });
});
