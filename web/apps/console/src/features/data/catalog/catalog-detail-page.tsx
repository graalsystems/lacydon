// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { GitForkIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  Can,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceState,
  type DetailTab,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { DescribeTableButton, GeneratedBadge } from '@/features/ai/assist/describe-table-dialog';
import { DefinitionList, DefinitionRow } from '../definition';
import { LineageGraphLink } from '../lineage/lineage-pages';
import { QualityBadge } from '../lineage/quality-badge';
import { formatDate } from '../format';
import {
  catalogEntryQuery,
  catalogKeys,
  consoleHref,
  deleteCatalogEntry,
  entrySegment,
  isSynchronizedLayer,
  parentHref,
  parentOf,
  patchCatalogEntry,
  type CatalogParent,
  type CatalogPath,
  type ContractCatalogField,
  type ContractCatalogTable,
} from './catalog-api';
import { CatalogAccessTab } from './catalog-access-tab';
import { editDefaults, editFields, editSchema, toEditPayload } from './catalog-forms';
import { CertificationBadge } from './catalog-governance-view';
import { CatalogChildrenList } from './catalog-list';
import { LayerSynchronization } from './catalog-sync';
import { TableActions } from './catalog-table-actions';
import {
  TableHistoryTab,
  TableLineageTab,
  TableOverviewTab,
  TablePreviewTab,
  TableSchemaTab,
  TableStatisticsTab,
  TableUsageTab,
} from './catalog-table-tabs';
import {
  defaultCatalogTab,
  isCatalogTab,
  isModuleTab,
  resolveCatalogTab,
  type CatalogTab,
  type ModuleTab,
} from './catalog-tabs';
import { useModuleTableTabs } from '@/modules/use-module-table-tabs';

type Entry = ContractCatalogTable & ContractCatalogField;

/**
 * Catalog — detail of an entry (catalog, database, table or field). Brief:
 * `docs/porting/wave-2/catalogue.md`, then the governance of 2026-10-19 (contract 929e8437).
 *   - catalog and database: **Contents** (the children), **Summary**, **Access**, **Definition** (JSON Patch, the technical
 *     name is not editable); the `iceberg` catalog also shows its synchronization;
 *   - table: Overview, Schema, Preview, Statistics, History, Lineage, Usages, Access, Definition
 *     (`catalog-table-tabs.tsx`), and the actions Query / notebook / snippets / governance;
 *   - field: Summary, Definition.
 *
 * Deletion guards `/catalog/delete` on the entry, like the legacy
 * (`*hasPermission="'/catalog/delete'; id catalog.id; type 'catalog'"`). The backend, however,
 * applies no RBAC on the catalog (review DM-05, workstream C12).
 */
export function CatalogDetailPage({
  tenantId,
  path,
  tab,
  onTabChange,
}: {
  tenantId: string;
  path: CatalogPath;
  tab: CatalogTab | ModuleTab | undefined;
  onTabChange: (tab: CatalogTab | ModuleTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const entry = useQuery(catalogEntryQuery(tenantId, path));
  const [confirm, setConfirm] = useState(false);
  const data = entry.data as Entry | undefined;
  const name = data?.name ?? data?.technical_name ?? entrySegment(path);
  const parent = parentOf(path);
  const moduleTabs = useModuleTableTabs(tenantId, path, data);
  // A module tab the server does not offer falls back to the default one, like any unknown tab.
  const active =
    moduleTabs.find((added) => added.id === tab)?.id ??
    resolveCatalogTab(path.level, isModuleTab(tab) ? undefined : tab);
  // Lot L07: what lineage stores in a table's `metadata` (`LineageManager#syncOutputs`).
  const metadata = (data?.metadata ?? {}) as Record<string, unknown>;
  const quality = typeof metadata['quality_status'] === 'string' ? metadata['quality_status'] : undefined;
  const lineage =
    path.level === 'table' && path.layer === 'lineage'
      ? {
          namespace:
            typeof metadata['lineage_namespace'] === 'string' ? metadata['lineage_namespace'] : path.database,
          name: data?.technical_name ?? path.table,
        }
      : undefined;

  const remove = useMutation({
    mutationFn: () => deleteCatalogEntry(path),
    onSuccess: async () => {
      toast.success(t('data.catalog.deleted', { name }));
      // Leave the entry BEFORE invalidating: otherwise its own query, still active, is rerun
      // on a resource that no longer exists (404 in the console). Then we forget it entirely.
      await navigate({ to: parentHref(tenantId, parent), replace: true });
      queryClient.removeQueries({ queryKey: catalogKeys.entry(tenantId, path) });
      await queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) });
    },
    onError: (error) =>
      toast.error(
        t('data.catalog.deleteFailed', { detail: errorDetail(error) ?? t('data.common.unknownDetail') }),
      ),
  });

  const tabs: DetailTab[] =
    path.level === 'table'
      ? [
          {
            id: 'overview',
            label: t('catalogTable.tabs.overview'),
            content: () => <TableOverviewTab tenantId={tenantId} path={path} table={data} />,
          },
          {
            id: 'schema',
            label: t('catalogTable.tabs.schema'),
            content: () => <TableSchemaTab tenantId={tenantId} path={path} />,
          },
          {
            id: 'preview',
            label: t('catalogTable.tabs.preview'),
            content: () => <TablePreviewTab tenantId={tenantId} path={path} table={data} />,
          },
          {
            id: 'statistics',
            label: t('catalogTable.tabs.statistics'),
            content: () => <TableStatisticsTab tenantId={tenantId} path={path} table={data} />,
          },
          {
            id: 'history',
            label: t('catalogTable.tabs.history'),
            content: () => <TableHistoryTab tenantId={tenantId} path={path} table={data} />,
          },
          {
            id: 'lineage',
            label: t('catalogTable.tabs.lineage'),
            content: () => <TableLineageTab tenantId={tenantId} table={data} />,
          },
          {
            id: 'usage',
            label: t('catalogTable.tabs.usage'),
            content: () => <TableUsageTab tenantId={tenantId} path={path} />,
          },
          {
            id: 'access',
            label: t('catalogAccess.tab'),
            content: () => <CatalogAccessTab tenantId={tenantId} path={path} entryId={data?.id} />,
          },
          {
            id: 'definition',
            label: t('data.catalog.detail.tabs.definition'),
            content: () => <DefinitionTab tenantId={tenantId} path={path} entry={data} />,
          },
        ]
      : [
          ...(path.level === 'field'
            ? []
            : [
                {
                  id: 'content',
                  label: t(`data.catalog.children.${path.level}`),
                  content: () => (
                    <>
                      {path.level === 'layer' && isSynchronizedLayer(path.layer) && (
                        <LayerSynchronization tenantId={tenantId} layer={path.layer} layerId={data?.id} />
                      )}
                      <CatalogChildrenList
                        tenantId={tenantId}
                        parent={path}
                        title={t(`data.catalog.children.${path.level}`)}
                      />
                    </>
                  ),
                },
              ]),
          {
            id: 'summary',
            label: t('data.catalog.detail.tabs.summary'),
            content: () => <SummaryTab path={path} entry={data} />,
          },
          ...(path.level === 'field'
            ? []
            : [
                {
                  id: 'access',
                  label: t('catalogAccess.tab'),
                  content: () => <CatalogAccessTab tenantId={tenantId} path={path} entryId={data?.id} />,
                },
              ]),
          {
            id: 'definition',
            label: t('data.catalog.detail.tabs.definition'),
            content: () => <DefinitionTab tenantId={tenantId} path={path} entry={data} />,
          },
        ];

  return (
    <>
      <ResourceDetailPage
        title={name}
        description={<CatalogTrail tenantId={tenantId} path={path} />}
        status={
          <span className="inline-flex items-center gap-2">
            <Badge variant="secondary">{t(`data.catalog.levels.${path.level}`)}</Badge>
            {/* Lot L08: description written by the assistant, not yet approved by a person. */}
            <GeneratedBadge metadata={data?.metadata} />
            {path.level === 'table' && quality && (
              <span data-testid="catalog-quality">
                <QualityBadge status={quality} />
              </span>
            )}
            {path.level === 'table' && <CertificationBadge status={data?.certification?.status} />}
            {data?.status === 'dropped' && (
              <Badge variant="warning">{t('catalogTable.status.dropped')}</Badge>
            )}
          </span>
        }
        backTo={parentHref(tenantId, parent)}
        backLabel={parent ? entrySegment(parent) : t('data.catalog.title')}
        state={{
          isPending: entry.isPending,
          error: entry.error,
          found: !entry.isSuccess || Boolean(data?.id ?? data?.technical_name),
        }}
        tabs={[...tabs, ...moduleTabs]}
        activeTab={active}
        onTabChange={(next) =>
          onTabChange(isCatalogTab(next) || isModuleTab(next) ? next : defaultCatalogTab(path.level))
        }
        actions={
          data?.id ? (
            <>
              {path.level === 'table' && <TableActions tenantId={tenantId} path={path} table={data} />}
              {path.level === 'table' && (
                <DescribeTableButton
                  tenantId={tenantId}
                  layer={path.layer}
                  database={path.database}
                  table={path.table}
                  catalogId={data.id}
                  onApplied={() => queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) })}
                />
              )}
              {lineage && (
                <Button variant="outline" asChild>
                  <LineageGraphLink
                    tenantId={tenantId}
                    namespace={lineage.namespace}
                    name={lineage.name}
                    className="no-underline"
                    testId="catalog-view-lineage"
                  >
                    <GitForkIcon />
                    {t('catalogSearch.viewLineage')}
                  </LineageGraphLink>
                </Button>
              )}
              <Can permission="/catalog/delete" resource={{ type: 'catalog', id: data.id }} mode="disable">
                {/* A table already has six actions: its deletion fits in an icon (full accessible name). */}
                <Button
                  variant="outline"
                  {...(path.level === 'table' ? { size: 'icon' as const } : {})}
                  className="text-danger-text"
                  onClick={() => setConfirm(true)}
                  aria-label={t(`data.catalog.delete.${path.level}`)}
                  title={t(`data.catalog.delete.${path.level}`)}
                  data-testid="catalog-delete"
                >
                  <Trash2Icon />
                  {path.level !== 'table' && t(`data.catalog.delete.${path.level}`)}
                </Button>
              </Can>
            </>
          ) : undefined
        }
        testId={`catalog-${path.level}-detail`}
      />
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t(`data.catalog.delete.${path.level}`)}
        description={t(`data.catalog.confirmDelete.${path.level}`, { name })}
        confirmLabel={t(`data.catalog.delete.${path.level}`)}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="catalog-delete-dialog"
      />
    </>
  );
}

/**
 * Tree breadcrumb, each level clickable: Catalog / raw / energie_demo / eco2mix. INLINE
 * elements only: it sits in the header description, which is a `<p>` (a `<nav>` or an
 * `<ol>` there would be an invalid nesting, which React reports in the console).
 */
export function CatalogTrail({ tenantId, path }: { tenantId: string; path: CatalogPath | CatalogParent }) {
  const { t } = useTranslation();
  const levels: CatalogPath[] = [];
  let cursor: CatalogPath | CatalogParent = path;
  while (cursor) {
    levels.unshift(cursor);
    cursor = parentOf(cursor);
  }
  const link = 'text-muted-foreground hover:text-foreground hover:underline';
  return (
    <span className="inline-flex flex-wrap items-center gap-1 font-mono text-xs" data-testid="catalog-trail">
      <Link to={parentHref(tenantId, undefined)} className={link}>
        {t('data.catalog.title')}
      </Link>
      {levels.map((level) => (
        <span key={level.level} className="inline-flex items-center gap-1">
          <span className="text-subtle-foreground" aria-hidden>
            /
          </span>
          <Link to={consoleHref(tenantId, level)} className={link}>
            {entrySegment(level)}
          </Link>
        </span>
      ))}
    </span>
  );
}

function SummaryTab({ path, entry }: { path: CatalogPath; entry: Entry | undefined }) {
  const { t, i18n } = useTranslation();
  return (
    <DefinitionList testId="catalog-summary">
      <DefinitionRow label={t('data.catalog.columns.technicalName')}>
        <span className="font-mono text-xs">{entry?.technical_name ?? entrySegment(path)}</span>
      </DefinitionRow>
      <DefinitionRow label={t('data.catalog.columns.name')}>{entry?.name ?? '—'}</DefinitionRow>
      <DefinitionRow label={t('data.common.description')}>
        <span className="text-muted-foreground">{entry?.description ?? '—'}</span>
      </DefinitionRow>
      {path.level === 'table' && (
        <>
          <DefinitionRow label={t('data.catalog.columns.location')}>
            <span className="font-mono text-xs">{entry?.uri ?? '—'}</span>
          </DefinitionRow>
          <DefinitionRow label={t('data.catalog.fields.tableType')}>{entry?.type ?? '—'}</DefinitionRow>
          <DefinitionRow label={t('data.catalog.columns.format')}>{entry?.format ?? '—'}</DefinitionRow>
        </>
      )}
      {path.level === 'field' && (
        <>
          <DefinitionRow label={t('data.catalog.columns.type')}>
            <span className="font-mono text-xs">{entry?.type ?? '—'}</span>
          </DefinitionRow>
          <DefinitionRow label={t('data.catalog.columns.nullable')}>
            {entry?.nullable === false ? t('data.common.no') : t('data.common.yes')}
          </DefinitionRow>
        </>
      )}
      <DefinitionRow label={t('data.common.identifier')}>
        <span className="font-mono text-2xs text-muted-foreground">{entry?.id ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('data.common.created')}>
        {formatDate(entry?.created, i18n.language)}
      </DefinitionRow>
      <DefinitionRow label={t('data.common.updated')}>
        {formatDate(entry?.updated, i18n.language)}
      </DefinitionRow>
    </DefinitionList>
  );
}

function DefinitionTab({
  tenantId,
  path,
  entry,
}: {
  tenantId: string;
  path: CatalogPath;
  entry: Entry | undefined;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  if (!entry) return <ResourceState kind="loading" rows={3} />;
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={entry}
        schema={editSchema(path.level)}
        fields={editFields(path.level, t)}
        initialValues={editDefaults(path.level, entry)}
        toPayload={(values) => toEditPayload(path.level, entry, values)}
        onPatch={async (operations: JsonPatchOperation[]) => {
          await patchCatalogEntry(path, operations);
          toast.success(t('data.common.saved'));
          await queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) });
        }}
        permission={{
          permission: '/catalog/edit',
          resource: { type: 'catalog', id: entry.id ?? entrySegment(path) },
        }}
        testId="catalog-definition-form"
      />
    </div>
  );
}
