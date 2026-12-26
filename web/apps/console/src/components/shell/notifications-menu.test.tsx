// SPDX-License-Identifier: Apache-2.0
import { createMemoryHistory, createRootRoute, createRouter, RouterProvider } from '@tanstack/react-router';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { NotificationsMenu } from './notifications-menu';
import type { AppNotification } from './types';

const item = (id: string, title: string, link?: string): AppNotification => ({
  id,
  kind: 'failure',
  title,
  detail: 'run r1',
  at: '2026-09-25T19:00:00Z',
  unread: true,
  ...(link ? { link } : {}),
});

async function openMenu() {
  const router = createRouter({
    routeTree: createRootRoute({
      component: () => (
        <NotificationsMenu
          tenantId="acme"
          now={new Date('2026-09-25T20:00:00Z')}
          notifications={[
            item('1', 'Job failed!', '/projects/p1/jobs/j1/runs/r1?tab=logs'),
            item('2', 'Quota'),
          ]}
        />
      ),
    }),
    history: createMemoryHistory(),
  });
  await router.load();
  renderWithProviders(<RouterProvider router={router as never} />);
  fireEvent.click(await screen.findByRole('button', { name: i18n.t('topbar.notifications') }));
  return router;
}

describe('notifications menu', () => {
  it('makes an item with a link a real link inside the organization, and closes on it', async () => {
    const router = await openMenu();
    const linked = screen.getByRole('link', { name: /Job failed!/u });
    expect(linked.getAttribute('href')).toBe('/acme/projects/p1/jobs/j1/runs/r1?tab=logs');
    expect(screen.getByText('Quota').closest('a')).toBeNull();

    fireEvent.click(linked);
    await waitFor(() => expect(screen.queryByText('Quota')).toBeNull());
    expect(router.state.location.pathname).toBe('/acme/projects/p1/jobs/j1/runs/r1');
  });

  it('“View all” goes to the notifications page and closes', async () => {
    const router = await openMenu();
    fireEvent.click(screen.getByRole('link', { name: i18n.t('topbar.viewAll') }));
    await waitFor(() => expect(screen.queryByText('Quota')).toBeNull());
    expect(router.state.location.pathname).toBe('/acme/notifications');
  });
});
