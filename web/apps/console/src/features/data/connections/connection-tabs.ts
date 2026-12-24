// SPDX-License-Identifier: Apache-2.0
import { defineTabs } from '@/features/admin/shared/tabs';

/**
 * Tabs of a connection's detail. The active tab lives in the URL (`?tab=`), and the explored object
 * too (`?object=`): a screenshot or a link points to a table, a folder, a file.
 */
export const CONNECTION_TABS = defineTabs(['summary', 'test', 'explore', 'definition'] as const);
export type ConnectionTab = (typeof CONNECTION_TABS.ids)[number];
