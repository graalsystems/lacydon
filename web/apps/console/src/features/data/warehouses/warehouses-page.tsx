// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { formatRelative } from '@/lib/format';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { WAREHOUSES_PAGE_SIZE, warehousesQuery, type ContractDataWarehouse } from './warehouse-api';
import { warehouseCreateGuard } from './warehouse-forms';
import { WAREHOUSE_STATUSES, warehouseEngine, warehouseStatus, declaredEngine } from './warehouse-model';
import { WarehouseStatusBadge } from './warehouse-status';
import { EntityRef } from '@/features/references/entity-ref';
import { ConnectBiTool } from '@/features/data/sql-endpoint/connect-bi-tool';

/**
 * SQL warehouses — list (porting README #73, brief `docs/porting/wave-2/warehouses.md`).
 * `GET /datawarehouses` is paginated in the contract (`DataWarehousePage`): server pagination.
 *
 * "New warehouse" (2026-10-23; ADR 0104 on 2026-11-04): a dedicated Trino on a tenant infrastructure
 * (never in `graal-run`), a managed database or an external database; Starburst, DB2 and Snowflake, cut in the
 * backend, are not offered (`warehouse-forms.ts`).
 */
export function WarehousesPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const warehouses = useQuery(warehousesQuery(tenantId, page));
  const now = new Date();

  const columns: ListColumn<ContractDataWarehouse>[] = [
    {
      id: 'name',
      header: t('data.warehouses.columns.name'),
      sortValue: (warehouse) => warehouse.name ?? '',
      cell: (warehouse) => warehouse.name ?? warehouse.id,
    },
    {
      id: 'engine',
      header: t('data.warehouses.columns.engine'),
      sortValue: (warehouse) => warehouse.options?.type ?? '',
      cell: (warehouse) => (
        <span className="inline-flex items-center gap-2 whitespace-nowrap text-muted-foreground">
          <WorkloadIcon kind="warehouse" type={warehouse.options?.type} className="size-3.5" />
          {declaredEngine(warehouse.options) ??
            t(`data.warehouses.engines.${warehouseEngine(warehouse.options?.type)}`)}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('data.warehouses.columns.status'),
      sortValue: (warehouse) => warehouse.status ?? '',
      cell: (warehouse) => <WarehouseStatusBadge status={warehouse.status} />,
    },
    {
      id: 'version',
      header: t('data.warehouses.columns.version'),
      cell: (warehouse) => (
        <span className="font-mono text-xs text-muted-foreground">{warehouse.version ?? '—'}</span>
      ),
    },
    {
      id: 'size',
      header: t('data.warehouses.columns.size'),
      cell: (warehouse) => (
        <span className="text-muted-foreground">
          {warehouse.options?.instance_type ?? '—'}
          {typeof warehouse.options?.number_workers === 'number' &&
            ` · ${t('data.warehouses.workers', { count: warehouse.options.number_workers })}`}
        </span>
      ),
    },
    {
      id: 'owner',
      header: t('data.warehouses.columns.owner'),
      sortValue: (warehouse) => warehouse.owner ?? '',
      cell: (warehouse) => <EntityRef tenantId={tenantId} kind="principal" id={warehouse.owner} />,
    },
    {
      id: 'updated',
      header: t('data.warehouses.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (warehouse) => warehouse.updated ?? '',
      cell: (warehouse) => (
        <span className="text-muted-foreground">
          {warehouse.updated ? formatRelative(new Date(warehouse.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractDataWarehouse>
      title={t('data.warehouses.title')}
      description={t('data.warehouses.subtitle', { tenant: tenantId })}
      state={{ isPending: warehouses.isPending, error: warehouses.error, data: warehouses.data }}
      columns={columns}
      rowKey={(warehouse) => warehouse.id ?? warehouse.name ?? ''}
      rowHref={(warehouse) =>
        warehouse.id ? `/${tenantId}/sql/${encodeURIComponent(warehouse.id)}` : undefined
      }
      search={{
        placeholder: t('data.warehouses.searchPlaceholder'),
        text: (warehouse) => `${warehouse.name ?? ''} ${warehouse.description ?? ''}`,
      }}
      filters={[
        {
          id: 'status',
          label: t('data.warehouses.filters.status'),
          options: WAREHOUSE_STATUSES.map((status) => ({
            value: status,
            label: t(`data.warehouses.statuses.${status}`),
          })),
          match: (warehouse, value) => warehouseStatus(warehouse.status) === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: WAREHOUSES_PAGE_SIZE, onPageChange: setPage }}
      secondaryActions={<ConnectBiTool tenantId={tenantId} />}
      primaryAction={{
        label: t('warehouseManage.new'),
        icon: PlusIcon,
        to: `/${tenantId}/sql/new`,
        ...warehouseCreateGuard(tenantId),
      }}
      empty={{ title: t('data.warehouses.empty.title'), description: t('data.warehouses.empty.description') }}
      testId="warehouses-list"
    />
  );
}
