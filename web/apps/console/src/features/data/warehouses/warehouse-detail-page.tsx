// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { DatabaseZapIcon } from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  classifyError,
  errorDetail,
  LogViewer,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
  type LogLine,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { DeleteAction } from '@/features/access/delete-action';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { DefinitionList, DefinitionRow, LabelChips } from '../definition';
import { formatDate } from '../format';
import {
  deleteDataWarehouse,
  patchDataWarehouse,
  WAREHOUSES_PAGE_SIZE,
  warehouseChangesQuery,
  warehouseKeys,
  warehouseLogsQuery,
  warehouseQuery,
  warehouseTablesQuery,
  type ContractChange,
  type ContractDataWarehouse,
  type ContractWarehouseTable,
} from './warehouse-api';
import {
  toWarehouseEditPayload,
  warehouseEditFields,
  warehouseEditSchema,
  warehouseEditValues,
} from './warehouse-forms';
import {
  connectionAddress,
  isDedicatedSqlEngine,
  isManagedDatabase,
  RESTART_WATCH_MS,
  statusPollInterval,
} from './managed-warehouse';
import { ManagedWarehouseDeleteAction, WarehousePowerActions } from './managed-warehouse-actions';
import { warehouseEngine, warehouseKind, declaredEngine } from './warehouse-model';
import { WarehouseStatusBadge } from './warehouse-status';
import { isWarehouseTab, type WarehouseTab } from './warehouse-tabs';
import { EntityRef } from '@/features/references/entity-ref';
import { PROJECT_LABEL } from '@/features/data/connections/connection-api';

/**
 * SQL warehouse — detail (porting README #75, brief `docs/porting/wave-2/warehouse-detail.md`).
 * Five tabs, each on an operation of the contract: Summary (`findDataWarehouseById`), Tables
 * (`findTables`), Migrations (`findChanges`), Log (`getLogsForDatawarehouse`), Costs
 * (`GET /costs`, 501 "feature unavailable" as long as billing is switched off).
 *
 * The "Query" button opens the SQL screen (`POST /datawarehouses/{id}/queries`, ADR 0020 §5).
 *
 * 2026-10-23 (gaps with the Angular console): Definition tab (`PATCH`, name, description,
 * tags; permission `/datawarehouse/edit`) and "Delete the warehouse" (`DELETE`, permission
 * `/datawarehouse/delete`, confirmation). The engine and the connection are not modified here.
 *
 * 2026-10-28 (ADR 0100): a MANAGED database (PostgreSQL, MySQL, MariaDB) shows its `host:port` address
 * (set by the server, read-only), its volume, and carries "Start" / "Stop"; its deletion
 * offers to erase the volume too (`purge=true`, confirmation by name). While it is starting, the record
 * is read again every 3 s.
 *
 * A DEDICATED Trino or Starburst carries the same "Start" / "Stop", and a Trino "Restart"
 * (`POST …/rotate`, after a confirmation); same reading while it starts.
 */
export function WarehouseDetailPage({
  tenantId,
  warehouseId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  warehouseId: string;
  tab: WarehouseTab;
  onTabChange: (tab: WarehouseTab) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [watch, setWatch] = useState({ id: '', until: 0 });
  const warehouse = useQuery({
    ...warehouseQuery(tenantId, warehouseId),
    refetchInterval: (query) =>
      statusPollInterval(query.state.data, watch.id === warehouseId ? watch.until : 0, Date.now()),
  });
  const data = warehouse.data;
  const resource = { type: 'datawarehouse', id: warehouseId };
  const name = data?.name ?? warehouseId;
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchDataWarehouse>[1]) =>
      patchDataWarehouse(warehouseId, operations),
    onSuccess: async (saved) => {
      toast.success(t('warehouseManage.saved'));
      queryClient.setQueryData(warehouseKeys.warehouse(tenantId, warehouseId), saved);
      await queryClient.invalidateQueries({ queryKey: warehouseKeys.all(tenantId) });
    },
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('data.warehouses.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} warehouse={data} warehouseId={warehouseId} />,
    },
    {
      id: 'tables',
      label: t('data.warehouses.detail.tabs.tables'),
      content: () => <TablesTab tenantId={tenantId} warehouseId={warehouseId} />,
    },
    {
      id: 'changes',
      label: t('data.warehouses.detail.tabs.changes'),
      content: () => <ChangesTab tenantId={tenantId} warehouseId={warehouseId} />,
    },
    {
      id: 'logs',
      label: t('data.warehouses.detail.tabs.logs'),
      content: () => <LogsTab tenantId={tenantId} warehouseId={warehouseId} />,
    },
    {
      id: 'costs',
      label: t('data.warehouses.detail.tabs.costs'),
      content: () => <CostsTab />,
    },
    {
      id: 'definition',
      label: t('warehouseManage.tabs.definition'),
      permission: '/datawarehouse/edit',
      resource,
      content: () =>
        data ? (
          <div className="max-w-3xl space-y-3">
            <ResourceForm
              key={data.updated ?? ''}
              mode="edit"
              original={data}
              schema={warehouseEditSchema()}
              fields={warehouseEditFields(t)}
              initialValues={warehouseEditValues(data)}
              toPayload={(values) => toWarehouseEditPayload(data, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="warehouse-definition"
            />
            <p className="text-2xs text-muted-foreground">{t('warehouseManage.definitionNote')}</p>
          </div>
        ) : null,
    },
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={t('data.warehouses.detail.subtitle', {
        engine:
          declaredEngine(data?.options) ??
          t(`data.warehouses.engines.${warehouseEngine(data?.options?.type)}`),
        version: data?.version ?? '',
        kind: t(`data.warehouses.kinds.${warehouseKind(data?.type)}`),
      })}
      status={data ? <WarehouseStatusBadge status={data.status} /> : undefined}
      backTo={`/${tenantId}/sql`}
      backLabel={t('data.warehouses.title')}
      state={{
        isPending: warehouse.isPending,
        error: warehouse.error,
        found: !warehouse.isSuccess || Boolean(data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isWarehouseTab(next) ? next : 'summary')}
      actions={
        <>
          {data && (isManagedDatabase(data) || isDedicatedSqlEngine(data)) && (
            <WarehousePowerActions
              tenantId={tenantId}
              warehouse={data}
              onRestartRequested={() => setWatch({ id: warehouseId, until: Date.now() + RESTART_WATCH_MS })}
            />
          )}
          {data && isManagedDatabase(data) ? (
            <ManagedWarehouseDeleteAction tenantId={tenantId} warehouse={data} />
          ) : (
            <DeleteAction
              label={t('warehouseManage.delete')}
              confirm={t('warehouseManage.confirmDelete', { name })}
              deleted={t('warehouseManage.deleted', { name })}
              permission="/datawarehouse/delete"
              resource={resource}
              remove={() => deleteDataWarehouse(warehouseId)}
              invalidate={[warehouseKeys.all(tenantId)]}
              backTo={`/${tenantId}/sql`}
              testId="warehouse-delete"
            />
          )}
          <Button asChild data-testid="warehouse-query">
            <Link to="/$tenant/sql/$warehouseId/query" params={{ tenant: tenantId, warehouseId }}>
              <DatabaseZapIcon />
              {t('data.warehouses.detail.query')}
            </Link>
          </Button>
        </>
      }
      testId="warehouse-detail"
    />
  );
}

function SummaryTab({
  tenantId,
  warehouse,
  warehouseId,
}: {
  tenantId: string;
  warehouse: ContractDataWarehouse | undefined;
  warehouseId: string;
}) {
  const { t, i18n } = useTranslation();
  const options = warehouse?.options;
  const conf = Object.entries(options?.conf ?? {}).map(([key, value]) => [key, String(value)] as const);
  const address = connectionAddress(warehouse);
  const managed = isManagedDatabase(warehouse);
  return (
    <div className="space-y-4">
      <DefinitionList testId="warehouse-summary">
        <DefinitionRow label={t('data.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{warehouse?.id ?? warehouseId}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.engine')}>
          <span className="inline-flex items-center gap-2">
            <WorkloadIcon kind="warehouse" type={options?.type} className="size-3.5 text-muted-foreground" />
            {declaredEngine(options) ?? t(`data.warehouses.engines.${warehouseEngine(options?.type)}`)}
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.kind')}>
          {t(`data.warehouses.kinds.${warehouseKind(warehouse?.type)}`)}
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.version')}>
          <span className="font-mono text-xs">{warehouse?.version ?? '—'}</span>
        </DefinitionRow>
        {address && (
          <DefinitionRow label={t('managedWarehouse.connection')}>
            <span className="font-mono text-xs select-all" data-testid="warehouse-address">
              {address}
            </span>
          </DefinitionRow>
        )}
        {warehouse?.type === 'managed' && (
          // ADR 0108: the connection graal created for this managed warehouse, in its project.
          <DefinitionRow label={t('managedWarehouse.dataConnection')}>
            <span data-testid="warehouse-connection">
              <EntityRef
                tenantId={tenantId}
                kind="connection"
                id={warehouse.connection_id}
                scope={{ projectId: warehouse.labels?.[PROJECT_LABEL] }}
                empty={t('managedWarehouse.noDataConnection')}
              />
            </span>
          </DefinitionRow>
        )}
        {managed && (
          <>
            <DefinitionRow label={t('managedWarehouse.database')}>
              <span className="font-mono text-xs">{options?.database ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('managedWarehouse.storageSize')}>
              <span className="font-mono text-xs">{options?.storage_size ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('managedWarehouse.storageClass')}>
              <span className="font-mono text-xs">{options?.storage_class ?? '—'}</span>
            </DefinitionRow>
          </>
        )}
        <DefinitionRow label={t('data.warehouses.detail.instanceType')}>
          <span className="font-mono text-xs">{options?.instance_type ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.workers')}>
          {typeof options?.number_workers === 'number' ? options.number_workers : '—'}
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.infrastructure')}>
          <EntityRef tenantId={tenantId} kind="infrastructure" id={warehouse?.infrastructure_id} />
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.identity')}>
          <EntityRef tenantId={tenantId} kind="identity" id={warehouse?.identity_id} />
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.publicUrl')}>
          <span className="font-mono text-xs">{warehouse?.public_url ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.common.owner')}>
          <EntityRef tenantId={tenantId} kind="principal" id={warehouse?.owner} />
        </DefinitionRow>
        <DefinitionRow label={t('data.common.description')}>
          <span className="text-muted-foreground">{warehouse?.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.common.labels')}>
          <LabelChips labels={warehouse?.labels} />
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.conf')}>
          <LabelChips labels={conf.length > 0 ? Object.fromEntries(conf) : undefined} />
        </DefinitionRow>
        <DefinitionRow label={t('data.warehouses.detail.env')}>
          <LabelChips labels={options?.env} />
        </DefinitionRow>
        <DefinitionRow label={t('data.common.created')}>
          {formatDate(warehouse?.created, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('data.common.updated')}>
          {formatDate(warehouse?.updated, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
      {managed && (
        <p className="max-w-2xl text-2xs text-muted-foreground">{t('managedWarehouse.connectionHelp')}</p>
      )}
      <p className="max-w-2xl text-2xs text-muted-foreground">
        {t('data.warehouses.detail.credentialsNote')}
      </p>
    </div>
  );
}

function TablesTab({ tenantId, warehouseId }: { tenantId: string; warehouseId: string }) {
  const { t } = useTranslation();
  const tables = useQuery(warehouseTablesQuery(tenantId, warehouseId));
  const columns: ListColumn<ContractWarehouseTable>[] = [
    {
      id: 'name',
      header: t('data.warehouses.tables.column'),
      sortValue: (table) => table.name ?? '',
      cell: (table) =>
        table.name ? (
          <Link
            to="/$tenant/sql/$warehouseId/tables/$tableName"
            params={{ tenant: tenantId, warehouseId, tableName: table.name }}
            aria-label={t('data.warehouses.tables.open', { name: table.name })}
            className="font-mono text-xs underline-offset-4 hover:underline"
            data-testid="warehouse-table-link"
          >
            {table.name}
          </Link>
        ) : (
          <span className="font-mono text-xs">—</span>
        ),
    },
  ];
  return (
    <ResourceListPage<ContractWarehouseTable>
      title={t('data.warehouses.tables.title')}
      description={t('data.warehouses.tables.description')}
      state={{ isPending: tables.isPending, error: tables.error, data: asPage(tables.data) }}
      columns={columns}
      rowKey={(table) => table.name ?? ''}
      search={{
        placeholder: t('data.warehouses.tables.searchPlaceholder'),
        text: (table) => table.name ?? '',
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      empty={{
        title: t('data.warehouses.tables.empty.title'),
        description: t('data.warehouses.tables.empty.description'),
      }}
      testId="warehouse-tables"
    />
  );
}

function ChangesTab({ tenantId, warehouseId }: { tenantId: string; warehouseId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const changes = useQuery(warehouseChangesQuery(tenantId, warehouseId, page));
  const columns: ListColumn<ContractChange>[] = [
    {
      id: 'order',
      header: t('data.warehouses.changes.columns.order'),
      sortValue: (change) => change.order ?? 0,
      cell: (change) => <span className="font-mono text-xs">{change.order ?? '—'}</span>,
    },
    {
      id: 'filename',
      header: t('data.warehouses.changes.columns.filename'),
      sortValue: (change) => change.filename ?? '',
      cell: (change) => <span className="font-mono text-xs">{change.filename ?? '—'}</span>,
    },
    {
      id: 'description',
      header: t('data.warehouses.changes.columns.description'),
      cell: (change) => <span className="text-muted-foreground">{change.description ?? '—'}</span>,
    },
    {
      id: 'author',
      header: t('data.warehouses.changes.columns.author'),
      sortValue: (change) => change.author ?? '',
      cell: (change) => <span className="text-muted-foreground">{change.author ?? '—'}</span>,
    },
    {
      id: 'tag',
      header: t('data.warehouses.changes.columns.tag'),
      cell: (change) => <span className="font-mono text-2xs text-muted-foreground">{change.tag ?? '—'}</span>,
    },
    {
      id: 'executed',
      header: t('data.warehouses.changes.columns.executed'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (change) => change.executed ?? '',
      cell: (change) => (
        <span className="text-muted-foreground">{formatDate(change.executed, i18n.language)}</span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractChange>
      title={t('data.warehouses.changes.title')}
      description={t('data.warehouses.changes.description')}
      state={{ isPending: changes.isPending, error: changes.error, data: changes.data }}
      columns={columns}
      rowKey={(change) => change.id ?? `${change.order ?? ''}${change.filename ?? ''}`}
      search={{
        placeholder: t('data.warehouses.changes.searchPlaceholder'),
        text: (change) => `${change.filename ?? ''} ${change.description ?? ''} ${change.author ?? ''}`,
      }}
      defaultSort={{ columnId: 'order', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: WAREHOUSES_PAGE_SIZE, onPageChange: setPage }}
      empty={{
        title: t('data.warehouses.changes.empty.title'),
        description: t('data.warehouses.changes.empty.description'),
      }}
      testId="warehouse-changes"
    />
  );
}

function LogsTab({ tenantId, warehouseId }: { tenantId: string; warehouseId: string }) {
  const { t, i18n } = useTranslation();
  const logs = useQuery(warehouseLogsQuery(tenantId, warehouseId));
  const lines: LogLine[] = useMemo(() => {
    const time = new Intl.DateTimeFormat(i18n.language, {
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    });
    return (logs.data?.entries ?? []).map((entry) => ({
      ts: entry.at ? time.format(new Date(entry.at)) : '',
      text: entry.message ?? '',
    }));
  }, [logs.data, i18n.language]);

  if (logs.isPending) return <ResourceState kind="loading" rows={4} />;
  if (logs.error)
    return (
      <ResourceState kind={classifyError(logs.error)} detail={errorDetail(logs.error)} error={logs.error} />
    );
  if (lines.length === 0) return <ResourceState kind="empty" description={t('data.warehouses.logs.empty')} />;
  return (
    <div className="flex h-[28rem] min-h-0 flex-col" data-testid="warehouse-logs">
      <LogViewer lines={lines} defaultFollow={false} className="min-h-0 flex-1" />
    </div>
  );
}

/**
 * The backend does not measure costs per warehouse: `CostHandler` only knows tenant, project,
 * job, jobrun, workflow and workflowrun. The former call (`for=datawarehouse:<id>`) returned a 400;
 * the tab says "feature unavailable" without a call (2026-10-05).
 */
function CostsTab() {
  return <ResourceState kind="unavailable" />;
}
