// SPDX-License-Identifier: Apache-2.0
import type { CatalogLevel } from './catalog-api';

/**
 * Tabs of the detail of a catalog entry. The active tab lives in the URL (`?tab=`).
 *   - catalog (layer) and database: Contents (the children), Summary, Access, Definition;
 *   - table (Unity Catalog Explorer / DataHub standard, 2026-10-19): Overview, Schema,
 *     Preview, Statistics, History, Lineage, Usages, Access, Definition;
 *   - field: Summary, Definition (no children).
 */
export const CATALOG_TABS = [
  'overview',
  'content',
  'schema',
  'summary',
  'preview',
  'statistics',
  'history',
  'lineage',
  'usage',
  'access',
  'definition',
] as const;
export type CatalogTab = (typeof CATALOG_TABS)[number];

export const TABLE_TABS: CatalogTab[] = [
  'overview',
  'schema',
  'preview',
  'statistics',
  'history',
  'lineage',
  'usage',
  'access',
  'definition',
];

/** A tab added by an add-on module: known only once the server has said what it loaded. */
export type ModuleTab = `module:${string}`;

export const isModuleTab = (value: unknown): value is ModuleTab =>
  typeof value === 'string' && value.startsWith('module:');

export const isCatalogTab = (value: unknown): value is CatalogTab =>
  typeof value === 'string' && (CATALOG_TABS as readonly string[]).includes(value);

export const tabsFor = (level: CatalogLevel): CatalogTab[] =>
  level === 'table'
    ? TABLE_TABS
    : level === 'field'
      ? ['summary', 'definition']
      : ['content', 'summary', 'access', 'definition'];

export const defaultCatalogTab = (level: CatalogLevel): CatalogTab =>
  level === 'table' ? 'overview' : level === 'field' ? 'summary' : 'content';

/**
 * The tab displayed for a `?tab=`: links from before 2026-10-19 to a table (`content` = its
 * fields, `summary`) land on their successors (Schema, Overview), not on an empty tab.
 */
export function resolveCatalogTab(level: CatalogLevel, tab: CatalogTab | undefined): CatalogTab {
  if (level === 'table' && tab === 'content') return 'schema';
  if (level === 'table' && tab === 'summary') return 'overview';
  return tab && tabsFor(level).includes(tab) ? tab : defaultCatalogTab(level);
}

/** `validateSearch` of the catalog routes: `?tab=` optional (the default depends on the level). */
export const catalogSearch = (search: Record<string, unknown>): { tab?: CatalogTab | ModuleTab } =>
  isCatalogTab(search['tab']) || isModuleTab(search['tab']) ? { tab: search['tab'] } : {};
