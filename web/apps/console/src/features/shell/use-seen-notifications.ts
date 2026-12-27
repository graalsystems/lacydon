// SPDX-License-Identifier: Apache-2.0
import { useCallback, useSyncExternalStore } from 'react';
import { useSession } from '@/auth/auth-store';
import type { ContractNotification } from '@/api/contract';
import { loadReadUpTo, READ_EVENT, readUpToKey, saveReadUpTo } from './live-agents';

/** `READ_EVENT` speaks for this tab, `storage` for the others. */
function subscribe(listener: () => void): () => void {
  window.addEventListener(READ_EVENT, listener);
  window.addEventListener('storage', listener);
  return () => {
    window.removeEventListener(READ_EVENT, listener);
    window.removeEventListener('storage', listener);
  };
}

/**
 * How far the signed-in person has read, shared between the bell of the top bar and the "Activity"
 * page (lot L5): a "mark all as read" on one side is seen at once on the other. It covers all that
 * was written up to the most recent notification loaded (`readUpTo`), in every organization.
 */
export function useSeenNotifications(feed: readonly ContractNotification[]) {
  const user = useSession()?.user;
  // The recipient of the rows names the inbox. The `sub` of the token may not: a platform
  // administrator has one in each organization, for a single inbox.
  const inbox = feed.find((notification) => notification.to)?.to || user?.id || user?.email;
  const key = inbox ? readUpToKey(inbox) : undefined;
  const readUpTo = useSyncExternalStore(subscribe, () => (key ? loadReadUpTo(key) : undefined));
  const markAllRead = useCallback(() => {
    if (key) saveReadUpTo(key, feed);
  }, [key, feed]);
  return { readUpTo, markAllRead };
}
