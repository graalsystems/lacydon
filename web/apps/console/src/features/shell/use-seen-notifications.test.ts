// SPDX-License-Identifier: Apache-2.0
import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContractNotification } from '@/api/contract';
import { toAppNotifications } from './live-agents';
import { useSeenNotifications } from './use-seen-notifications';

const session = vi.hoisted(() => ({ user: { id: 'sub_claire', email: 'claire@acme.example' } }));
vi.mock('@/auth/auth-store', () => ({ useSession: () => ({ user: session.user }) }));

const notification = (id: number, to = 'usr_claire'): ContractNotification => ({
  id,
  to,
  tenant_id: 'acme',
  subject: `run ${id}`,
  body: 'done',
  created: new Date(Date.UTC(2026, 0, 1, 0, id)).toISOString(),
});
/** 100 notifications, oldest first, as the server returns them; the bell loads the last 20. */
const PAGE = Array.from({ length: 100 }, (_, index) => notification(index + 1));
const BELL = PAGE.slice(-20);

function mount(feed: ContractNotification[] = PAGE) {
  return renderHook(() => useSeenNotifications(feed));
}

function unread(feed: ContractNotification[] = PAGE, hook = mount(feed)) {
  return toAppNotifications(feed, new Date(), hook.result.current.readUpTo).filter((item) => item.unread)
    .length;
}

/** The tab is closed: what it held is gone. */
function markThenCloseTheTab(feed: ContractNotification[] = BELL) {
  const bell = mount(feed);
  act(() => bell.result.current.markAllRead());
  bell.unmount();
  window.sessionStorage.clear();
}

beforeEach(() => {
  session.user = { id: 'sub_claire', email: 'claire@acme.example' };
});
afterEach(() => {
  vi.restoreAllMocks();
  window.sessionStorage.clear();
  window.localStorage.clear();
});

describe('useSeenNotifications', () => {
  it('marks from the bell all that is written until now, the older ones of the page included', () => {
    const bell = mount(BELL);
    const page = mount();
    act(() => bell.result.current.markAllRead());
    expect(unread(PAGE, page)).toBe(0);
  });

  it('keeps them read after the tab is closed, and lets a later one be unread', () => {
    markThenCloseTheTab();
    expect(unread()).toBe(0);
    expect(unread([...PAGE, notification(101)])).toBe(1);
  });

  it('counts as unread one written later by a clock that is behind', () => {
    markThenCloseTheTab();
    const late = { ...notification(101), created: '2025-12-31T23:59:00Z' };
    expect(unread([...PAGE, late])).toBe(1);
  });

  it('keeps one number on the disk, and no text of a message', () => {
    markThenCloseTheTab();
    expect({ ...window.localStorage }).toEqual({ 'graal.notifications.readUpTo/usr_claire': '100' });
    expect({ ...window.sessionStorage }).toEqual({});
  });

  it('shares the mark between the organizations that show one inbox', () => {
    markThenCloseTheTab();
    // A platform administrator: in the next organization, the token has another `sub`.
    session.user = { id: 'sub_claire_in_other', email: 'claire@acme.example' };
    const elsewhere = PAGE.map((item) => ({ ...item, tenant_id: 'other' }));
    expect(unread(elsewhere)).toBe(0);
  });

  it('gives each inbox its own mark', () => {
    markThenCloseTheTab();
    session.user = { id: 'sub_paul', email: 'paul@acme.example' };
    expect(unread(PAGE.map((item) => ({ ...item, to: 'usr_paul' })))).toBe(100);
  });

  it('keeps it under the person when the rows name no recipient', () => {
    const anonymous = PAGE.map(({ to: _to, ...item }) => item);
    markThenCloseTheTab(anonymous);
    expect(window.localStorage.getItem('graal.notifications.readUpTo/sub_claire')).toBe('100');
    expect(unread(anonymous)).toBe(0);
  });

  it('follows another tab', () => {
    const tab = mount();
    act(() => {
      window.localStorage.setItem('graal.notifications.readUpTo/usr_claire', '100');
      window.dispatchEvent(new StorageEvent('storage'));
    });
    expect(unread(PAGE, tab)).toBe(0);
  });

  it('never goes back to an earlier notification', () => {
    markThenCloseTheTab();
    markThenCloseTheTab(PAGE.slice(0, 10));
    expect(unread()).toBe(0);
  });

  it('marks nothing when the API gives no id', () => {
    const old = PAGE.map(({ id: _id, ...item }) => item);
    markThenCloseTheTab(old);
    expect(window.localStorage.length).toBe(0);
    expect(unread(old)).toBe(100);
  });

  it('ignores a garbled mark', () => {
    window.localStorage.setItem('graal.notifications.readUpTo/usr_claire', '{nonsense');
    expect(unread()).toBe(100);
  });

  it('holds until the page is reloaded when the storage is refused', () => {
    // An inbox of its own: what the page holds outlives this test.
    const feed = PAGE.map((item) => ({ ...item, to: 'usr_private' }));
    const refuse = () => {
      throw new Error('refused');
    };
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(refuse);
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(refuse);
    const bell = mount(feed.slice(-20));
    const page = mount(feed);
    act(() => bell.result.current.markAllRead());
    expect(unread(feed, page)).toBe(0);
    expect(unread(feed)).toBe(0);
    expect(unread([...feed, notification(101, 'usr_private')])).toBe(1);
  });
});
