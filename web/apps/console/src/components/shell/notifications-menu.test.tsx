// SPDX-License-Identifier: Apache-2.0
import {
  createMemoryHistory,
  createRootRoute,
  createRoute,
  createRouter,
  RouterProvider,
} from '@tanstack/react-router';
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

const LINKED = [item('1', 'Job failed!', '/projects/p1/jobs/j1/runs/r1?tab=logs'), item('2', 'Quota')];

/** The bell, whatever it counts. */
const bell = () => screen.findByRole('button', { name: /Notifications/u });

async function openMenu(notifications: AppNotification[] = LINKED) {
  const router = createRouter({
    routeTree: createRootRoute({
      component: () => (
        <NotificationsMenu
          tenantId="acme"
          now={new Date('2026-09-25T20:00:00Z')}
          notifications={notifications}
        />
      ),
    }),
    history: createMemoryHistory(),
  });
  await router.load();
  renderWithProviders(<RouterProvider router={router as never} />);
  fireEvent.click(await bell());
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

  it('opens a notification of another organization in that organization', async () => {
    const router = await openMenu([{ ...item('1', 'Job failed!', '/jobs/j1/runs/r1'), tenantId: 'other' }]);
    const linked = screen.getByRole('link', { name: /Job failed!/u });
    expect(linked.getAttribute('href')).toBe('/other/jobs/j1/runs/r1');
    fireEvent.click(linked);
    await waitFor(() => expect(router.state.location.pathname).toBe('/other/jobs/j1/runs/r1'));
  });

  it('says who sent it, and nothing for what the platform wrote', async () => {
    await openMenu([
      { ...item('1', 'Import done'), sender: { name: 'alice', application: false } },
      { ...item('2', 'Job created'), sender: { name: 'night import', application: true } },
      item('3', 'Job failed!'),
    ]);
    expect(screen.getByText(i18n.t('topbar.sentBy', { name: 'alice' }))).toBeDefined();
    expect(screen.getByText(i18n.t('topbar.sentByApplication', { name: 'night import' }))).toBeDefined();
    expect(screen.getByText('Job failed!').parentElement?.children).toHaveLength(2);
  });

  const many = (count: number) => Array.from({ length: count }, (_, i) => item(String(i), `run ${i}`));

  it.each([
    ['19 loaded, all unread', many(19), 'topbar.unread', 19],
    ['20 loaded, all unread: there may be more', many(20), 'topbar.unreadOrMore', 20],
    ['20 loaded, one read', [...many(19), { ...item('r', 'old'), unread: false }], 'topbar.unread', 19],
  ] as const)('counts what is unread: %s', async (_case, notifications, key, count) => {
    await openMenu([...notifications]);
    expect(screen.getByText(i18n.t(key, { count }))).toBeDefined();
  });

  it('says “20+” in both languages', () => {
    expect(i18n.getFixedT('en')('topbar.unreadOrMore', { count: 20 })).toBe('20+ unread');
    expect(i18n.getFixedT('fr')('topbar.unreadOrMore', { count: 20 })).toBe('20+ non lues');
  });

  it.each([
    ['en', 'nothing unread', [{ ...item('1', 'old'), unread: false }], 'Notifications'],
    ['en', '3 unread', many(3), 'Notifications, 3 unread'],
    ['en', '20 or more', many(20), 'Notifications, 20+ unread'],
    ['fr', '1 unread', many(1), 'Notifications, 1 non lue'],
    ['fr', '20 or more', many(20), 'Notifications, 20+ non lues'],
  ] as const)(
    'the name of the bell says what is unread (%s, %s)',
    async (lng, _case, notifications, name) => {
      const before = i18n.language;
      await i18n.changeLanguage(lng);
      try {
        await openMenu([...notifications]);
        // The open menu hides the rest of the page from the accessibility tree.
        expect(screen.getByRole('button', { name, hidden: true })).toBeDefined();
      } finally {
        await i18n.changeLanguage(before);
      }
    },
  );

  it('does not preload another organization’s page: that would sign the console into it', async () => {
    const loaded: string[] = [];
    const root = createRootRoute({
      component: () => (
        <NotificationsMenu
          tenantId="acme"
          now={new Date('2026-09-25T20:00:00Z')}
          notifications={[
            { ...item('1', 'Over there', '/jobs'), tenantId: 'other' },
            { ...item('2', 'Right here', '/jobs'), tenantId: 'acme' },
          ]}
        />
      ),
    });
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
    fireEvent.click(await bell());

    fireEvent.focus(screen.getByRole('link', { name: /Over there/u }));
    fireEvent.focus(screen.getByRole('link', { name: /Right here/u }));
    await waitFor(() => expect(loaded).toContain('acme'));
    expect(loaded).not.toContain('other');
  });
});
