// SPDX-License-Identifier: Apache-2.0
/**
 * What an add-on module (ADR 0130) brings to the console. Chosen when the console is BUILT
 * (`GRAAL_CONSOLE_MODULES`, see README.md): nothing is loaded from elsewhere at run time.
 */
import type { LucideIcon } from 'lucide-react';
import type { ComponentType } from 'react';
import type { ContributedNavGroupId } from '@/components/shell/nav';
import type { ContractCatalogTable, TablePath } from '@/features/data/catalog/catalog-api';

/** Texts of a module in one language, read under the i18n namespace `module-<id>`. */
export type ModuleMessages = { [key: string]: string | ModuleMessages };

export type ModulePageProps = {
  tenantId: string;
  /** What follows the path of the page in the URL (`''` on the page itself). */
  path: string;
};

export type ModuleTableTabProps = {
  tenantId: string;
  path: TablePath;
  table: ContractCatalogTable;
};

export type ConsolePage = {
  /** Under `/<tenant>/modules/<module>/`: lower-case words, `-` and `/`. */
  path: string;
  /** The feature the SERVER must list for this module; without it the page does not exist. */
  feature: string;
  /** A group of the organisation: a module page is never inside a project. */
  group: ContributedNavGroupId;
  icon: LucideIcon;
  /** Key in the texts of the module. */
  labelKey: string;
  /** Permission on the tenant, as for the entries of the core. */
  permission?: string;
  component: () => Promise<{ default: ComponentType<ModulePageProps> }>;
};

export type ConsoleTableTab = {
  id: string;
  feature: string;
  labelKey: string;
  /** Permission on the tenant, as for a page: without it the tab does not exist. */
  permission?: string;
  component: () => Promise<{ default: ComponentType<ModuleTableTabProps> }>;
};

export type ConsoleModule = {
  /** The id of the server module (`GET /modules`). */
  id: string;
  locales: { fr: ModuleMessages; en: ModuleMessages };
  pages: ConsolePage[];
  /** Tabs added after those of the core on a catalog table. */
  tableTabs?: ConsoleTableTab[];
};
