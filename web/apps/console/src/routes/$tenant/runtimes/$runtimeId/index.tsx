// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { RUNTIME_TABS, type RuntimeTab } from '@/features/admin/shared/tabs';
import { RuntimeDetailPage } from '@/features/admin/runtimes/runtime-pages';
import { ConsoleShell } from '@/features/shell/console-shell';
import { EntityName } from '@/features/references/entity-ref';

/** Detail of a runtime (porting README #41). The active tab lives in the URL (`?tab=`). */
export const Route = createFileRoute('/$tenant/runtimes/$runtimeId/')({
  validateSearch: (search: Record<string, unknown>): { tab: RuntimeTab } => ({
    tab: RUNTIME_TABS.parse(search['tab']),
  }),
  component: RuntimeRoute,
});

function RuntimeRoute() {
  const { tenant, runtimeId } = Route.useParams();
  const { tab } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="runtimes"
      crumbs={[
        { label: t('nav.items.runtimes') },
        { label: <EntityName tenantId={tenant} kind="runtime" id={runtimeId} /> },
      ]}
    >
      <RuntimeDetailPage
        tenantId={tenant}
        runtimeId={runtimeId}
        tab={tab}
        onTabChange={(next) => void navigate({ search: { tab: next }, replace: true })}
      />
    </ConsoleShell>
  );
}
