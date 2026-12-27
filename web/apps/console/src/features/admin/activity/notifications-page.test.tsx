// SPDX-License-Identifier: Apache-2.0
import {
  createMemoryHistory,
  createRootRoute,
  createRoute,
  createRouter,
  RouterProvider,
} from '@tanstack/react-router';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders, stubFetch } from '@/test/render';
import { NotificationsPage } from './notifications-page';

afterEach(() => vi.unstubAllGlobals());

describe('notifications page', () => {
  it('asks for all that is kept, and links a row to what it is about', async () => {
    stubFetch([
      {
        match: /\/notifications/u,
        body: [
          { subject: 'Job failed!', body: 'run r1', link: '/jobs/j1/runs/r1' },
          { subject: 'Elsewhere', body: 'x', link: '//evil.example' },
          {
            subject: 'Told',
            body: 'x',
            sender: { type: 'user', id: 'u1', name: 'alice' },
            vars: { sender: 'graal' },
          },
          { subject: 'Over there', body: 'x', link: '/jobs/j2/runs/r2', tenant_id: 'other' },
        ],
      },
    ]);
    const router = createRouter({
      routeTree: createRootRoute({ component: () => <NotificationsPage tenantId="acme" /> }),
      history: createMemoryHistory(),
    });
    await router.load();
    renderWithProviders(<RouterProvider router={router as never} />);

    const linked = await screen.findByRole('link', { name: 'Job failed!' });
    expect(linked.getAttribute('href')).toBe('/acme/jobs/j1/runs/r1');
    expect(screen.getByText('Elsewhere').closest('a')).toBeNull();
    const abroad = screen.getByRole('link', { name: 'Over there' });
    expect(abroad.getAttribute('href')).toBe('/other/jobs/j2/runs/r2');
    expect(screen.getAllByText(i18n.t('topbar.sentBy', { name: 'alice' }))).toHaveLength(1);
    expect(String(vi.mocked(fetch).mock.calls[0]?.[0])).toContain('size=100');
    expect(screen.getByText(i18n.t('admin.notifications.retention'))).toBeDefined();
  });

  it('does not preload another organization’s page: that would sign the console into it', async () => {
    stubFetch([
      {
        match: /\/notifications/u,
        body: [
          { subject: 'Over there', body: 'x', link: '/jobs', tenant_id: 'other' },
          { subject: 'Right here', body: 'x', link: '/jobs', tenant_id: 'acme' },
        ],
      },
    ]);
    const loaded: string[] = [];
    const root = createRootRoute({ component: () => <NotificationsPage tenantId="acme" /> });
    const jobs = createRoute({
      getParentRoute: () => root,
      path: '/$tenant/jobs',
      beforeLoad: ({ params }) => void loaded.push(params.tenant),
    });
    const router = createRouter({
      routeTree: root.addChildren([jobs]),
      history: createMemoryHistory(),
      defaultPreload: 'intent',
      defaultPreloadDelay: 0,
    });
    await router.load();
    renderWithProviders(<RouterProvider router={router as never} />);

    fireEvent.focus(await screen.findByRole('link', { name: 'Over there' }));
    fireEvent.focus(screen.getByRole('link', { name: 'Right here' }));
    await waitFor(() => expect(loaded).toContain('acme'));
    expect(loaded).not.toContain('other');
  });
});
