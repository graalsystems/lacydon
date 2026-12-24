// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { GraphsPage } from '@/features/editor/graphs-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * The current page lives in the URL: a screenshot or a link points to the right page.
 * The first page does not write it (`?page=0` says nothing more than the bare URL).
 */
export const Route = createFileRoute('/$tenant/editor/')({
  validateSearch: (search: Record<string, unknown>): { page?: number } => {
    const page = Number(search['page']);
    return Number.isInteger(page) && page > 0 ? { page } : {};
  },
  component: GraphsRoute,
});

function GraphsRoute() {
  const { tenant } = Route.useParams();
  const { page = 0 } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();

  return (
    <ConsoleShell tenantId={tenant} activeItem="editor" crumbs={[{ label: t('nav.items.editor') }]}>
      <GraphsPage
        tenantId={tenant}
        page={page}
        onPageChange={(next) => void navigate({ search: next > 0 ? { page: next } : {}, replace: true })}
      />
    </ConsoleShell>
  );
}
