// SPDX-License-Identifier: Apache-2.0
import { useCallback, useEffect, useState } from 'react';
import type { ContractNotification } from '@/api/contract';
import { loadSeen, notificationKey, saveSeen, SEEN_EVENT } from './live-agents';

/**
 * "Already seen" notifications of this tab, shared between the bell of the top bar and the
 * "Activity" page (lot L5): a "mark all as read" on one side is seen at once on the other.
 */
export function useSeenNotifications() {
  const [seen, setSeen] = useState<Set<string>>(() => loadSeen());
  useEffect(() => {
    const reload = () => setSeen(loadSeen());
    window.addEventListener(SEEN_EVENT, reload);
    return () => window.removeEventListener(SEEN_EVENT, reload);
  }, []);
  const markAllRead = useCallback((feed: readonly ContractNotification[]) => {
    const next = new Set(loadSeen());
    for (const notification of feed) next.add(notificationKey(notification));
    saveSeen(next);
  }, []);
  return { seen, markAllRead };
}
