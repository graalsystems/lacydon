// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { PencilIcon, PlusIcon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  Can,
  classifyError,
  errorCode,
  errorDetail,
  isDataReadRefusal,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Timeline, TimelineItem, type TimelineTone } from '@/components/ui/timeline';
import { CopyValue } from '@/features/access/copy-value';
import { formatNumber } from '@/lib/format';
import { DefinitionList, DefinitionRow, LabelChips } from '../definition';
import { formatBytes, formatDate } from '../format';
import { LineageDepthSelect, LineageGraphLink, LineageGraphView } from '../lineage/lineage-pages';
import { DEFAULT_DEPTH, lineageDatasetsQuery } from '../lineage/lineage-api';
import { QualityBadge } from '../lineage/quality-badge';
import { cellText } from '../warehouses/sql-query';
import { TableMaintenanceBlock } from './table-maintenance';
import {
  catalogChildrenQuery,
  childPath,
  consoleHref,
  parentHref,
  segmentOf,
  tablePreviewQuery,
  tableSnapshotsQuery,
  tableStatisticsQuery,
  tableUsageQuery,
  type ColumnStatistics,
  type ContractCatalogField,
  type ContractCatalogTable,
  type TablePath,
  type TableSnapshot,
} from './catalog-api';
import {
  CertificationBadge,
  ClassificationBadge,
  FieldGovernanceDialog,
  GlossaryTermChips,
  PrincipalLabel,
  TagChips,
} from './catalog-governance-view';
import { usePrincipalOptions } from './use-principal-options';
import { lineageSearchText, lineageTarget } from './catalog-lineage';
import { engineNames } from './catalog-snippets';

/**
 * Tabs of a catalog table, to the Unity Catalog Explorer / DataHub standard (2026-10-19,
 * contract 929e8437). Each tab reads ITS resource and renders its states through `ResourceState`:
 * 403 = no permissions, 501 `feature_disabled` = unavailable (neutral tone), 400 `TABLE_WITHOUT_ENGINE`
 * = "table without an engine reference". The tabs that query the engine (preview, statistics,
 * history) do NOT send requests for a table without an engine reference: the response would be a 400 known
 * in advance.
 */

const hasEngine = (table: ContractCatalogTable | undefined) => engineNames(table) !== undefined;

/** The error state of a tab: a table without an engine has its own message. */
function TabError({
  error,
  unavailable,
}: {
  error: unknown;
  unavailable?: { title: string; description: string };
}) {
  const { t } = useTranslation();
  if (errorCode(error) === 'TABLE_WITHOUT_ENGINE') return <NoEngine />;
  const kind = classifyError(error);
  if (kind === 'unavailable' && unavailable)
    return (
      <ResourceState kind="unavailable" title={unavailable.title} description={unavailable.description} />
    );
  if (kind === 'not-found')
    return (
      <ResourceState
        kind="not-found"
        title={t('catalogTable.engineMissing.title')}
        description={t('catalogTable.engineMissing.description')}
      />
    );
  return <ResourceState kind={kind} detail={errorDetail(error)} error={error} />;
}

function NoEngine() {
  const { t } = useTranslation();
  return (
    <ResourceState
      kind="empty"
      title={t('catalogTable.noEngine.title')}
      description={t('catalogTable.noEngine.description')}
    />
  );
}

function TabFrame({ children, testId }: { children: ReactNode; testId: string }) {
  return (
    <div className="space-y-6" data-testid={testId}>
      {children}
    </div>
  );
}

// --- Overview ------------------------------------------------------------

export function TableOverviewTab({
  tenantId,
  table,
  path,
}: {
  tenantId: string;
  table: ContractCatalogTable | undefined;
  path: TablePath;
}) {
  const { t, i18n } = useTranslation();
  const principals = usePrincipalOptions(tenantId);
  if (!table) return <ResourceState kind="loading" rows={4} />;
  const names = engineNames(table);
  const metadata = (table.metadata ?? {}) as Record<string, unknown>;
  const quality = typeof metadata['quality_status'] === 'string' ? metadata['quality_status'] : undefined;
  const certification = table.certification;
  return (
    <TabFrame testId="catalog-overview">
      {table.status === 'dropped' && (
        <div
          role="status"
          className="rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
          data-testid="catalog-dropped"
        >
          <p className="font-medium">{t('catalogTable.dropped.title')}</p>
          <p className="text-2xs opacity-90">
            {t('catalogTable.dropped.description', { date: formatDate(table.dropped_at, i18n.language) })}
          </p>
        </div>
      )}
      <section className="space-y-2">
        <h2 className="text-caption text-muted-foreground uppercase">{t('data.common.description')}</h2>
        <p className="max-w-3xl text-body text-foreground" data-testid="catalog-description">
          {table.description || (
            <span className="text-muted-foreground">{t('catalogTable.noDescription')}</span>
          )}
        </p>
      </section>
      <DefinitionList testId="catalog-summary">
        <DefinitionRow label={t('catalogTable.overview.qualifiedName')}>
          {names ? (
            <CopyValue
              value={names.qualified}
              label={t('catalogTable.overview.qualifiedName')}
              testId="catalog-qualified-name"
            />
          ) : (
            <span className="text-muted-foreground">{t('catalogTable.noEngine.short')}</span>
          )}
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.governance.owner')}>
          <PrincipalLabel principal={table.owner} options={principals} />
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.governance.stewards')}>
          {table.stewards?.length ? (
            <span className="inline-flex flex-wrap justify-end gap-3">
              {table.stewards.map((steward) => (
                <PrincipalLabel
                  key={`${steward.type}:${steward.id}`}
                  principal={steward}
                  options={principals}
                />
              ))}
            </span>
          ) : (
            <span className="text-muted-foreground">—</span>
          )}
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.governance.certification')}>
          {certification?.status && certification.status !== 'none' ? (
            <span className="inline-flex flex-col items-end gap-1" data-testid="catalog-certification">
              <CertificationBadge status={certification.status} />
              {(certification.note || certification.by) && (
                <span className="text-2xs text-muted-foreground">
                  {[
                    certification.note,
                    certification.by &&
                      t('catalogTable.overview.certifiedBy', {
                        by: certification.by,
                        date: formatDate(certification.at, i18n.language),
                      }),
                  ]
                    .filter(Boolean)
                    .join(' · ')}
                </span>
              )}
            </span>
          ) : (
            <span className="text-muted-foreground">{t('catalogTable.certification.none')}</span>
          )}
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.overview.quality')}>
          {quality ? <QualityBadge status={quality} /> : <span className="text-muted-foreground">—</span>}
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.governance.tags')}>
          <TagChips tags={table.tags} testId="catalog-tags" />
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.governance.glossary')}>
          <GlossaryTermChips tenantId={tenantId} terms={table.glossary_terms} />
        </DefinitionRow>
        <DefinitionRow label={t('data.catalog.columns.format')}>{table.format ?? '—'}</DefinitionRow>
        <DefinitionRow label={t('data.catalog.fields.tableType')}>{table.type ?? '—'}</DefinitionRow>
        <DefinitionRow label={t('data.catalog.columns.location')}>
          <span className="font-mono text-xs">{table.uri ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.overview.status')}>
          <Badge variant={table.status === 'dropped' ? 'warning' : 'secondary'}>
            {t(`catalogTable.status.${table.status === 'dropped' ? 'dropped' : 'active'}`)}
          </Badge>
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.overview.properties')}>
          <LabelChips labels={table.properties} />
        </DefinitionRow>
        <DefinitionRow label={t('data.common.identifier')}>
          <span className="font-mono text-2xs text-muted-foreground">{table.id ?? path.table}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.common.created')}>
          {formatDate(table.created, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('data.common.updated')}>
          {formatDate(table.updated, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
    </TabFrame>
  );
}

// --- Schema --------------------------------------------------------------------

type FieldRow = ContractCatalogField;

/** The table's columns: engine type, nullable, description, classification, tags. */
export function TableSchemaTab({ tenantId, path }: { tenantId: string; path: TablePath }) {
  const { t } = useTranslation();
  const fields = useQuery(catalogChildrenQuery(tenantId, path));
  const [editing, setEditing] = useState<FieldRow | null>(null);
  const rows = (fields.data as FieldRow[] | undefined)
    ?.slice()
    .sort((a, b) => (a.position ?? Number.MAX_SAFE_INTEGER) - (b.position ?? Number.MAX_SAFE_INTEGER));
  const href = (field: FieldRow) => {
    const segment = segmentOf(field);
    return segment ? consoleHref(tenantId, childPath(path, segment)) : undefined;
  };
  const columns: ListColumn<FieldRow>[] = [
    {
      id: 'name',
      header: t('data.catalog.columns.name'),
      sortValue: (field) => field.technical_name ?? field.name ?? '',
      cell: (field) => {
        const link = href(field);
        const label = (
          <span
            className={field.status === 'dropped' ? 'font-mono text-xs line-through' : 'font-mono text-xs'}
          >
            {field.technical_name ?? field.name}
          </span>
        );
        return (
          <span className="inline-flex items-center gap-2">
            {link ? (
              <Link to={link} className="text-foreground hover:text-signal-text hover:underline">
                {label}
              </Link>
            ) : (
              label
            )}
            {field.status === 'dropped' && (
              <Badge variant="warning">{t('catalogTable.status.dropped')}</Badge>
            )}
          </span>
        );
      },
    },
    {
      id: 'type',
      header: t('data.catalog.columns.type'),
      sortValue: (field) => field.trino_type ?? field.type ?? '',
      cell: (field) => (
        <Badge variant="secondary" className="font-mono" title={field.type}>
          {field.trino_type ?? field.type ?? '—'}
        </Badge>
      ),
    },
    {
      id: 'nullable',
      header: t('data.catalog.columns.nullable'),
      sortValue: (field) => (field.nullable === false ? 0 : 1),
      cell: (field) => (
        <span className="text-muted-foreground">
          {field.nullable === false ? t('data.common.no') : t('data.common.yes')}
        </span>
      ),
    },
    {
      id: 'description',
      header: t('data.catalog.columns.description'),
      cell: (field) => (
        <span className="block max-w-[24rem] truncate text-muted-foreground">{field.description ?? '—'}</span>
      ),
    },
    {
      id: 'classification',
      header: t('catalogTable.columns.classification'),
      sortValue: (field) => field.classification ?? '',
      cell: (field) => <ClassificationBadge value={field.classification} />,
    },
    {
      id: 'tags',
      header: t('catalogTable.governance.tags'),
      cell: (field) => <TagChips tags={field.tags} />,
    },
  ];
  return (
    <>
      <ResourceListPage<FieldRow>
        title={t('catalogTable.tabs.schema')}
        state={{ isPending: fields.isPending, error: fields.error, data: asPage(rows) }}
        columns={columns}
        rowKey={(field) => field.id ?? field.technical_name ?? ''}
        rowActions={(field) =>
          field.id ? (
            <Can permission="/catalog/edit" resource={{ type: 'catalog', id: field.id }} mode="hide">
              <Button
                variant="ghost"
                size="icon-xs"
                aria-label={t('catalogTable.columns.edit', { name: field.technical_name ?? '' })}
                onClick={() => setEditing(field)}
                data-testid={`catalog-field-edit-${field.technical_name ?? field.id}`}
              >
                <PencilIcon />
              </Button>
            </Can>
          ) : null
        }
        search={{
          placeholder: t('data.catalog.search.field'),
          text: (field) =>
            `${field.technical_name ?? ''} ${field.description ?? ''} ${(field.tags ?? []).join(' ')} ${field.classification ?? ''}`,
        }}
        defaultSort={null}
        pagination={{ mode: 'client', size: 50 }}
        primaryAction={{
          label: t('data.catalog.new.field'),
          icon: PlusIcon,
          to: `${parentHref(tenantId, path)}/new`,
          permission: '/catalog/edit',
          resource: { type: 'tenant', id: tenantId },
        }}
        empty={{
          title: t('data.catalog.empty.field.title'),
          description: t('data.catalog.empty.field.description'),
        }}
        testId="catalog-field-list"
      />
      {editing && segmentOf(editing) && (
        <FieldGovernanceDialog
          tenantId={tenantId}
          path={{ ...path, level: 'field', field: segmentOf(editing) as string }}
          field={editing}
          onClose={() => setEditing(null)}
        />
      )}
    </>
  );
}

// --- Preview -------------------------------------------------------------------

type PreviewRow = { index: number; cells: unknown[] };

export function TablePreviewTab({
  tenantId,
  path,
  table,
}: {
  tenantId: string;
  path: TablePath;
  table: ContractCatalogTable | undefined;
}) {
  const { t } = useTranslation();
  const engine = hasEngine(table);
  const preview = useQuery({ ...tablePreviewQuery(tenantId, path), enabled: engine });
  if (!table) return <ResourceState kind="loading" rows={4} />;
  if (!engine) return <NoEngine />;
  if (preview.isPending) return <ResourceState kind="loading" rows={6} />;
  if (isDataReadRefusal(preview.error))
    return (
      <ResourceState
        kind="forbidden"
        title={t('catalogAccess.refusal.title')}
        description={t('catalogAccess.refusal.table')}
      />
    );
  if (preview.error)
    return (
      <TabError
        error={preview.error}
        unavailable={{
          title: t('catalogTable.preview.unavailable.title'),
          description: t('catalogTable.preview.unavailable.description'),
        }}
      />
    );
  const data = preview.data;
  const columns: ListColumn<PreviewRow>[] = (data.columns ?? []).map((column, index) => ({
    id: `c${index}`,
    header: column.name ?? `#${index + 1}`,
    sortValue: (row) => {
      const value = row.cells[index];
      return typeof value === 'number' || typeof value === 'string' ? value : cellText(value);
    },
    cell: (row) => <span className="font-mono text-xs whitespace-nowrap">{cellText(row.cells[index])}</span>,
  }));
  const rows: PreviewRow[] = (data.rows ?? []).map((cells, index) => ({ index, cells }));
  return (
    <ResourceListPage<PreviewRow>
      title={t('catalogTable.tabs.preview')}
      meta={
        <span
          className="inline-flex items-center gap-2 text-2xs text-muted-foreground"
          data-testid="catalog-preview-meta"
        >
          {t('catalogTable.preview.meta', { count: rows.length, name: data.qualified_name ?? '' })}
          {data.truncated && (
            <Badge variant="secondary">
              {t('catalogTable.preview.truncated', { limit: data.limit ?? rows.length })}
            </Badge>
          )}
        </span>
      }
      state={{ isPending: false, data: asPage(rows) }}
      columns={columns}
      rowKey={(row) => String(row.index)}
      pagination={{ mode: 'client', size: 25 }}
      empty={{
        title: t('catalogTable.preview.empty.title'),
        description: t('catalogTable.preview.empty.description'),
      }}
      testId="catalog-preview"
    />
  );
}

// --- Statistics ------------------------------------------------------------------

function Metric({ label, value, testId }: { label: string; value: string; testId?: string }) {
  return (
    <div className="rounded-xl border bg-surface-1 px-4 py-3" {...(testId ? { 'data-testid': testId } : {})}>
      <p className="text-caption text-muted-foreground uppercase">{label}</p>
      <p className="pt-1 font-mono text-body text-foreground tabular-nums">{value}</p>
    </div>
  );
}

export function TableStatisticsTab({
  tenantId,
  path,
  table,
}: {
  tenantId: string;
  path: TablePath;
  table: ContractCatalogTable | undefined;
}) {
  const { t, i18n } = useTranslation();
  const engine = hasEngine(table);
  const statistics = useQuery({ ...tableStatisticsQuery(tenantId, path), enabled: engine });
  if (!table) return <ResourceState kind="loading" rows={4} />;
  if (!engine) return <NoEngine />;
  const maintenance = <TableMaintenanceBlock tenantId={tenantId} path={path} tableId={table.id} />;
  if (statistics.isPending) return <ResourceState kind="loading" rows={6} />;
  if (statistics.error)
    return (
      <>
        <TabError error={statistics.error} />
        {maintenance}
      </>
    );
  const data = statistics.data;
  const number = (value: number | undefined) =>
    value === undefined ? '—' : formatNumber(value, i18n.language);
  const columns: ListColumn<ColumnStatistics>[] = [
    {
      id: 'name',
      header: t('catalogTable.statistics.columns.name'),
      sortValue: (row) => row.name ?? '',
      cell: (row) => <span className="font-mono text-xs">{row.name}</span>,
    },
    {
      id: 'nulls',
      header: t('catalogTable.statistics.columns.nulls'),
      align: 'end',
      sortValue: (row) => row.null_count,
      cell: (row) => <span className="font-mono text-xs tabular-nums">{number(row.null_count)}</span>,
    },
    {
      id: 'distinct',
      header: t('catalogTable.statistics.columns.distinct'),
      align: 'end',
      sortValue: (row) => row.distinct_count,
      cell: (row) => <span className="font-mono text-xs tabular-nums">{number(row.distinct_count)}</span>,
    },
    {
      id: 'min',
      header: t('catalogTable.statistics.columns.min'),
      cell: (row) => <span className="font-mono text-xs">{row.min ?? '—'}</span>,
    },
    {
      id: 'max',
      header: t('catalogTable.statistics.columns.max'),
      cell: (row) => <span className="font-mono text-xs">{row.max ?? '—'}</span>,
    },
    {
      id: 'size',
      header: t('catalogTable.statistics.columns.size'),
      align: 'end',
      sortValue: (row) => row.size_bytes,
      cell: (row) => (
        <span className="font-mono text-xs tabular-nums">{formatBytes(row.size_bytes, i18n.language)}</span>
      ),
    },
  ];
  return (
    <TabFrame testId="catalog-statistics">
      <div className="grid gap-3 px-6 pt-5 sm:grid-cols-4">
        <Metric
          label={t('catalogTable.statistics.records')}
          value={number(data.record_count)}
          testId="catalog-stat-records"
        />
        <Metric label={t('catalogTable.statistics.files')} value={number(data.file_count)} />
        <Metric
          label={t('catalogTable.statistics.size')}
          value={formatBytes(data.total_size_bytes, i18n.language)}
        />
        <Metric label={t('catalogTable.statistics.deleteFiles')} value={number(data.delete_file_count)} />
      </div>
      <div className="px-6">
        <DefinitionList>
          <DefinitionRow label={t('catalogTable.statistics.partitionSpec')}>
            {data.partition_spec?.length ? (
              <span className="font-mono text-xs" data-testid="catalog-partition-spec">
                {data.partition_spec
                  .map((field) =>
                    field.transform && field.transform !== 'identity'
                      ? `${field.transform}(${field.source_column ?? ''})`
                      : (field.source_column ?? field.name ?? ''),
                  )
                  .join(', ')}
              </span>
            ) : (
              <span className="text-muted-foreground">{t('catalogTable.statistics.unpartitioned')}</span>
            )}
          </DefinitionRow>
          <DefinitionRow label={t('catalogTable.statistics.sortOrder')}>
            {data.sort_order?.length ? (
              <span className="font-mono text-xs">
                {data.sort_order
                  .map((field) =>
                    [
                      field.source_column,
                      field.direction?.toUpperCase(),
                      field.null_order?.replace('-', ' ').toUpperCase(),
                    ]
                      .filter(Boolean)
                      .join(' '),
                  )
                  .join(', ')}
              </span>
            ) : (
              <span className="text-muted-foreground">{t('catalogTable.statistics.unsorted')}</span>
            )}
          </DefinitionRow>
          <DefinitionRow label={t('catalogTable.statistics.snapshot')}>
            <span className="font-mono text-2xs">{data.snapshot_id ?? '—'}</span>
          </DefinitionRow>
          <DefinitionRow label={t('catalogTable.statistics.computedAt')}>
            {formatDate(data.computed_at, i18n.language)}
          </DefinitionRow>
        </DefinitionList>
        {data.complete === false && (
          <p className="pt-3 text-2xs text-muted-foreground" data-testid="catalog-statistics-partial">
            {t('catalogTable.statistics.partial', { files: number(data.files_scanned) })}
          </p>
        )}
      </div>
      <ResourceListPage<ColumnStatistics>
        title={t('catalogTable.statistics.columnsTitle')}
        state={{ isPending: false, data: asPage(data.columns ?? []) }}
        columns={columns}
        rowKey={(row) => `${row.field_id ?? ''}|${row.name ?? ''}`}
        pagination={{ mode: 'client', size: 25 }}
        empty={{
          title: t('catalogTable.statistics.noColumns.title'),
          description: t('catalogTable.statistics.noColumns.description'),
        }}
        testId="catalog-column-statistics"
      />
      {maintenance}
    </TabFrame>
  );
}

// --- History ------------------------------------------------------------------

const OPERATION_TONES: Record<string, TimelineTone> = {
  append: 'success',
  overwrite: 'warning',
  replace: 'info',
  delete: 'danger',
};
const KNOWN_OPERATIONS = ['append', 'overwrite', 'replace', 'delete'] as const;

const shortDay = (value: string | undefined, locale: string) =>
  value ? new Intl.DateTimeFormat(locale, { day: 'numeric', month: 'short' }).format(new Date(value)) : '—';

export function TableHistoryTab({
  tenantId,
  path,
  table,
}: {
  tenantId: string;
  path: TablePath;
  table: ContractCatalogTable | undefined;
}) {
  const { t, i18n } = useTranslation();
  const engine = hasEngine(table);
  const snapshots = useQuery({ ...tableSnapshotsQuery(tenantId, path), enabled: engine });
  if (!table) return <ResourceState kind="loading" rows={4} />;
  if (!engine) return <NoEngine />;
  if (snapshots.isPending) return <ResourceState kind="loading" rows={6} />;
  if (snapshots.error) return <TabError error={snapshots.error} />;
  if (snapshots.data.length === 0)
    return (
      <ResourceState
        kind="empty"
        title={t('catalogTable.history.empty.title')}
        description={t('catalogTable.history.empty.description')}
      />
    );
  const number = (value: number | undefined) => formatNumber(value ?? 0, i18n.language);
  const operationLabel = (snapshot: TableSnapshot) =>
    KNOWN_OPERATIONS.find((operation) => operation === snapshot.operation)
      ? t(`catalogTable.history.operations.${snapshot.operation as (typeof KNOWN_OPERATIONS)[number]}`)
      : (snapshot.operation ?? '—');
  return (
    <div className="space-y-4 px-6 py-5" data-testid="catalog-history">
      <p className="text-control text-muted-foreground">
        {t('catalogTable.history.subtitle', { count: snapshots.data.length })}
      </p>
      <Timeline aria-label={t('catalogTable.tabs.history')}>
        {snapshots.data.map((snapshot) => (
          <TimelineItem
            key={snapshot.snapshot_id ?? snapshot.committed_at}
            tone={OPERATION_TONES[snapshot.operation ?? ''] ?? 'neutral'}
            // The timestamp column of the timeline is narrow (5.5 rem): the day only, the full
            // date in the meta, with the snapshot id.
            time={shortDay(snapshot.committed_at, i18n.language)}
            title={
              <span className="inline-flex items-center gap-2">
                {operationLabel(snapshot)}
                {snapshot.current && <Badge variant="info">{t('catalogTable.history.current')}</Badge>}
              </span>
            }
            meta={
              <span className="font-mono">
                {formatDate(snapshot.committed_at, i18n.language)} · {snapshot.snapshot_id}
              </span>
            }
            data-testid="catalog-snapshot"
          >
            <p className="font-mono text-2xs text-muted-foreground tabular-nums">
              {t('catalogTable.history.summary', {
                added: number(snapshot.summary?.added_records),
                deleted: number(snapshot.summary?.deleted_records),
                total: number(snapshot.summary?.total_records),
                files: number(snapshot.summary?.total_files),
                size: formatBytes(snapshot.summary?.total_size_bytes, i18n.language),
              })}
            </p>
          </TimelineItem>
        ))}
      </Timeline>
    </div>
  );
}

// --- Lineage ---------------------------------------------------------------------

export function TableLineageTab({
  tenantId,
  table,
}: {
  tenantId: string;
  table: ContractCatalogTable | undefined;
}) {
  const { t } = useTranslation();
  const [depth, setDepth] = useState(DEFAULT_DEPTH);
  const declared = lineageTarget(table, undefined);
  const search = lineageSearchText(table);
  const datasets = useQuery({
    ...lineageDatasetsQuery(tenantId, search),
    enabled: Boolean(table) && !declared && search !== '',
  });
  if (!table || (!declared && datasets.isPending && search !== ''))
    return <ResourceState kind="loading" rows={4} />;
  if (!declared && datasets.error) return <TabError error={datasets.error} />;
  const target = declared ?? lineageTarget(table, datasets.data);
  if (!target)
    return (
      <ResourceState
        kind="empty"
        title={t('catalogTable.lineage.empty.title')}
        description={t('catalogTable.lineage.empty.description')}
      />
    );
  return (
    <div className="flex flex-col" data-testid="catalog-lineage">
      <div className="flex flex-wrap items-center justify-between gap-3 px-6 pt-5 pb-4">
        <p className="text-control text-muted-foreground">
          {t('catalogTable.lineage.subtitle', { namespace: target.namespace, name: target.name })}
        </p>
        <span className="inline-flex items-center gap-4">
          <LineageDepthSelect depth={depth} onDepthChange={setDepth} />
          <LineageGraphLink
            tenantId={tenantId}
            namespace={target.namespace}
            name={target.name}
            className="text-xs"
            testId="catalog-lineage-open"
          >
            {t('catalogSearch.viewLineage')}
          </LineageGraphLink>
        </span>
      </div>
      <LineageGraphView
        tenantId={tenantId}
        namespace={target.namespace}
        name={target.name}
        depth={depth}
        notFoundTitle={t('catalogTable.lineage.empty.title')}
      />
    </div>
  );
}

// --- Usages ----------------------------------------------------------------------

export function TableUsageTab({ tenantId, path }: { tenantId: string; path: TablePath }) {
  const { t, i18n } = useTranslation();
  const usage = useQuery(tableUsageQuery(tenantId, path));
  if (usage.isPending) return <ResourceState kind="loading" rows={3} />;
  if (usage.error) {
    // 501 `feature_disabled` (`catalog.usage`): declared, not yet served — "coming soon", without red.
    if (usage.error instanceof ApiError && usage.error.status === 501)
      return (
        <ResourceState
          kind="unavailable"
          title={t('catalogTable.usage.soon.title')}
          description={t('catalogTable.usage.soon.description')}
        />
      );
    return <TabError error={usage.error} />;
  }
  return (
    <div className="px-6 py-5" data-testid="catalog-usage">
      <DefinitionList>
        <DefinitionRow label={t('catalogTable.usage.queries')}>
          {formatNumber(usage.data.queries_7d ?? 0, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.usage.users')}>
          {formatNumber(usage.data.users_7d ?? 0, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('catalogTable.usage.lastQueried')}>
          {formatDate(usage.data.last_queried, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
    </div>
  );
}
