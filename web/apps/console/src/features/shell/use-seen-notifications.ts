// SPDX-License-Identifier: Apache-2.0
import { useCallback, useEffect, useState } from 'react';
import type { ContractNotification } from '@/api/contract';
import { loadSeen, notificationKey, saveSeen, SEEN_EVENT } from './live-agents';

/**
 * Notifications « déjà vues » de cet onglet, partagées entre la cloche de la barre supérieure et la
 * page « Activité » (lot L5) : un « tout marquer comme lu » d'un côté se voit aussitôt de l'autre.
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
