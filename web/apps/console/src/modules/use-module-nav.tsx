// SPDX-License-Identifier: Apache-2.0
import { Can } from '@/components/patterns';
import type { ContributedNavEntry } from '@/components/shell/nav';
import { useModuleTexts } from './i18n';
import { modules } from './registry';
import { useServerModules } from './use-server-modules';

/** Sidebar and ⌘K entries of the installed modules that the server offers. */
export function useModuleNavEntries(tenantId: string, activePage: string | undefined): ContributedNavEntry[] {
  const server = useServerModules(tenantId);
  const texts = useModuleTexts();
  return modules.flatMap((module) =>
    module.pages
      .filter((page) => server.offers(module.id, page.feature))
      .map((page): ContributedNavEntry => {
        const key = `${module.id}/${page.path}`;
        const { permission } = page;
        return {
          key,
          group: page.group,
          icon: page.icon,
          label: texts(module.id)(page.labelKey),
          href: `/${tenantId}/modules/${key}`,
          active: key === activePage,
          gate: (node) =>
            permission ? (
              <Can permission={permission} resource={{ type: 'tenant', id: tenantId }}>
                {node}
              </Can>
            ) : (
              node
            ),
        };
      }),
  );
}
