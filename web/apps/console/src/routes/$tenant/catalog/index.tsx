// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import {
  hasSearchCriteria,
  parseCatalogSearch,
  type CatalogSearchParams,
} from '@/features/data/catalog/catalog-api';
import { CatalogChildrenList } from '@/features/data/catalog/catalog-list';
import { CatalogSearchBar, CatalogSearchResults } from '@/features/data/catalog/catalog-search';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * Catalog — the catalogs (layers of the contract), and table search (`GET /tables`, lot
 * L07; facets, columns and vanished tables on 2026-10-19). All criteria live in the URL
 * (`?search=&column=&tag=&owner=…`): a link or a screenshot points to a filtered result.
 */
export const Route = createFileRoute('/$tenant/catalog/')({
  validateSearch: (search: Record<string, unknown>): CatalogSearchParams => parseCatalogSearch(search),
  component: CatalogRoute,
});

function CatalogRoute() {
  const { tenant } = Route.useParams();
  const params = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  const onChange = (next: CatalogSearchParams) => void navigate({ search: next, replace: true });
  return (
    <ConsoleShell tenantId={tenant} activeItem="catalog" crumbs={[{ label: t('nav.items.catalog') }]}>
      <CatalogSearchBar params={params} onChange={onChange} />
      {hasSearchCriteria(params) ? (
        <CatalogSearchResults tenantId={tenant} params={params} onChange={onChange} />
      ) : (
        <CatalogChildrenList
          tenantId={tenant}
          parent={undefined}
          title={t('data.catalog.title')}
          description={t('data.catalog.subtitle', { tenant })}
        />
      )}
    </ConsoleShell>
  );
}
