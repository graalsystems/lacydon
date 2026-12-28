// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { BucketExplorerPage } from '@/features/data/buckets/bucket-explorer-page';
import { normalizePrefix } from '@/features/data/buckets/bucket-paths';
import { isBucketTab, type BucketTab } from '@/features/data/buckets/bucket-types';
import { ConsoleShell } from '@/features/shell/console-shell';
import { EntityName } from '@/features/references/entity-ref';
import { searchText } from '@/lib/valid-search';

/**
 * Active tab AND current folder in the URL (`?tab=files&path=raw/eco2mix/`): a link or a
 * screenshot points to a precise folder, and the browser's Back button goes up one level.
 */
export const Route = createFileRoute('/$tenant/buckets/$bucketId')({
  validateSearch: (search: Record<string, unknown>): { tab: BucketTab; path: string } => ({
    tab: isBucketTab(search['tab']) ? search['tab'] : 'files',
    path: normalizePrefix(searchText(search['path'])),
  }),
  component: BucketRoute,
});

function BucketRoute() {
  const { tenant, bucketId } = Route.useParams();
  const { tab, path } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();

  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="buckets"
      crumbs={[
        { label: t('nav.items.buckets') },
        { label: <EntityName tenantId={tenant} kind="bucket" id={bucketId} /> },
      ]}
    >
      <BucketExplorerPage
        tenantId={tenant}
        bucketId={bucketId}
        tab={tab}
        path={path}
        onTabChange={(next) => void navigate({ search: { tab: next, path }, replace: true })}
      />
    </ConsoleShell>
  );
}
