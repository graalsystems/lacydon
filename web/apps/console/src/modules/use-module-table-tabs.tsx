// SPDX-License-Identifier: Apache-2.0
import { Suspense } from 'react';
import { ResourceState, usePermissions, type DetailTab } from '@/components/patterns';
import type { CatalogPath, ContractCatalogTable } from '@/features/data/catalog/catalog-api';
import { useModuleTexts } from './i18n';
import { lazyComponent } from './lazy';
import { modules } from './registry';
import { useServerModules } from './use-server-modules';

/** The tabs the installed modules add to a catalog table, after those of the core. */
export function useModuleTableTabs(
  tenantId: string,
  path: CatalogPath,
  table: ContractCatalogTable | undefined,
): DetailTab[] {
  const server = useServerModules(tenantId);
  const texts = useModuleTexts();
  const asked =
    path.level === 'table' && modules.some((module) => module.tableTabs?.some((tab) => tab.permission));
  const access = usePermissions({ type: 'tenant', id: tenantId }, asked);
  if (path.level !== 'table') return [];
  return modules.flatMap((module) =>
    (module.tableTabs ?? [])
      .filter((tab) => server.offers(module.id, tab.feature) && access(tab.permission).allowed)
      .map((tab) => ({
        id: `module:${module.id}:${tab.id}`,
        label: texts(module.id)(tab.labelKey),
        content: () => {
          if (!table) return <ResourceState kind="loading" rows={4} />;
          const Content = lazyComponent(tab.component);
          return (
            <Suspense fallback={<ResourceState kind="loading" rows={4} />}>
              <Content tenantId={tenantId} path={path} table={table} />
            </Suspense>
          );
        },
      })),
  );
}
