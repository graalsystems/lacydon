// SPDX-License-Identifier: Apache-2.0
import { useInfiniteQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  ChevronsDownIcon,
  CpuIcon,
  DownloadIcon,
  EyeIcon,
  FolderSyncIcon,
  LogInIcon,
  PencilIcon,
  RefreshCwIcon,
  UserIcon,
} from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  AgentBadge,
  classifyError,
  problemDescription,
  ResourceListPage,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { Spinner } from '@/components/ui/spinner';
import { saveBlob } from '@/lib/download';
import { formatRelative } from '@/lib/format';
import { AuditActionFiltersBar } from './audit-actions-filters';
import {
  actorOf,
  EMPTY_FILTERS,
  EXPORT_FORMATS,
  exportAuditActions,
  findAuditActions,
  kindOf,
  toServerFilters,
  type AuditFilterValues,
  type ContractAuditAction,
  type ExportFormat,
} from './audit-actions-api';
import { personalTokenClient, tokenIdStart } from '@/features/access/personal-tokens/token-id';
import { EntityRef } from '@/features/references/entity-ref';
import { shortId } from '@/features/references/reference-kinds';
import { ResourceRef } from '@/features/references/resource-ref';

/**
 * Audit log of ACTIONS (R2.4, 2026-09-30): who did what, human or agent, and with what
 * result — `GET /audit/actions`. Next to the "Sign-ins" screen (`/$tenant/audit`, the
 * Keycloak sign-ins of `GET /auditlogs`), unchanged.
 *
 * - **Server-side filters** (period, principal type, result, action, project, principal): they
 *   go into the request, not into the table — the log can be long, we do not filter in
 *   memory what we have not loaded. Hence `AuditActionFiltersBar` in the `serverFilters` slot of the
 *   pattern, and not its `filters`, which filter the loaded page.
 * - **Cursor pagination** (`X-Cursor`): "Load more" appends the next page to the list,
 *   which `ResourceListPage` then paginates in memory. The order stays the server's (newest
 *   to oldest); sorting a column only reorders what is loaded.
 * - **Human, agent or device** shows on each row ("Actor" column, the backend's `actor`
 *   since F8.10, derived from the verified token): "Agent" badge (`AgentBadge`, reserved
 *   `*-agent` hue) for any machine token.
 * - **Reads and writes** (F8.10, 2026-10-10): authenticated reads are logged too;
 *   "Access" column and `kind` filter.
 * - **Export** (CSV, JSON): `GET /audit/actions/export` with the SAME filters, through the mutator
 *   (token, `X-Tenant`), body as `Blob` then `saveBlob`; file name taken from
 *   `Content-Disposition`. Never a `window.open`: the URL would carry the token.
 */
export function AuditActionsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const [values, setValues] = useState<AuditFilterValues>(EMPTY_FILTERS);
  const filters = useMemo(() => toServerFilters(values), [values]);

  const actions = useInfiniteQuery({
    queryKey: ['audit-actions', tenantId, filters],
    queryFn: ({ pageParam, signal }) => findAuditActions(filters, pageParam, signal),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: (last) => last.cursor,
  });

  const [exporting, setExporting] = useState<ExportFormat | null>(null);
  const runExport = async (format: ExportFormat) => {
    setExporting(format);
    try {
      const { blob, filename } = await exportAuditActions(filters, format);
      saveBlob(blob, filename);
      toast.success(t('security.auditActions.export.done', { filename }));
    } catch (error) {
      const kind = classifyError(error);
      const description = problemDescription(t, kind, error);
      // A 501 is an answer (disabled feature), not an outage: neutral tone, never a red toast.
      if (kind === 'unavailable') toast(t('patterns.states.unavailable.title'), { description });
      else toast.error(t('security.auditActions.export.failed'), { description });
    } finally {
      setExporting(null);
    }
  };

  const items = useMemo(() => actions.data?.pages.flatMap((page) => page.items) ?? [], [actions.data]);
  const now = new Date();
  const absolute = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium', timeStyle: 'medium' });

  /** The client the call came through; a personal token is named by the beginning of its id. */
  const clientOf = (row: ContractAuditAction) => {
    const token = personalTokenClient(row.azp);
    if (!token) return row.azp === row.principal_name ? undefined : row.azp;
    return token.id
      ? t('security.auditActions.personalTokenId', { id: tokenIdStart(token.id) })
      : t('security.auditActions.personalToken');
  };

  const columns: ListColumn<ContractAuditAction>[] = [
    {
      id: 'when',
      header: t('security.auditActions.columns.when'),
      className: 'whitespace-nowrap',
      sortValue: (row) => row.created ?? '',
      cell: (row) =>
        row.created ? (
          <span className="inline-flex flex-col">
            <span className="text-foreground">{absolute.format(new Date(row.created))}</span>
            <span className="text-2xs text-muted-foreground">
              {formatRelative(new Date(row.created), now, i18n.language)}
            </span>
          </span>
        ) : (
          '—'
        ),
    },
    {
      id: 'who',
      header: t('security.auditActions.columns.who'),
      sortValue: (row) => row.principal_name ?? row.principal_id ?? '',
      cell: (row) => (
        <span
          className="inline-flex min-w-0 items-center gap-2"
          data-audit-principal-type={row.principal_type ?? ''}
        >
          <span className="max-w-64 min-w-0">
            <span className="block truncate font-medium text-foreground">
              {row.principal_name ?? <EntityRef tenantId={tenantId} kind="principal" id={row.principal_id} />}
            </span>
            <span
              className="block truncate font-mono text-2xs text-muted-foreground"
              title={row.principal_id}
            >
              {[row.principal_id && shortId(row.principal_id), clientOf(row)].filter(Boolean).join(' · ')}
            </span>
          </span>
        </span>
      ),
    },
    {
      id: 'result',
      header: t('security.auditActions.columns.result'),
      sortValue: (row) => row.result ?? '',
      cell: (row) => (
        <span className="inline-flex items-center gap-2" data-audit-result={row.result ?? ''}>
          <Badge variant={row.result === 'DENIED' ? 'destructive' : 'success'}>
            {row.result === 'DENIED'
              ? t('security.auditActions.results.DENIED')
              : t('security.auditActions.results.ALLOWED')}
          </Badge>
          {row.http_status !== undefined && (
            <span className="font-mono text-2xs text-muted-foreground">{row.http_status}</span>
          )}
        </span>
      ),
    },
    {
      id: 'action',
      header: t('security.auditActions.columns.action'),
      sortValue: (row) => row.action ?? '',
      cell: (row) => (
        <span className="inline-flex flex-col">
          <span className="font-mono text-xs text-foreground">{row.action ?? '—'}</span>
          <span
            className="max-w-56 truncate font-mono text-2xs text-muted-foreground"
            title={`${row.method ?? ''} ${row.operation_id ?? row.path ?? ''}`}
          >
            {row.method} {row.operation_id ?? row.path}
          </span>
          {row.external_ref && (
            <span
              className="max-w-56 truncate text-2xs text-muted-foreground"
              title={row.external_ref}
              data-testid="audit-external-ref"
            >
              {t(`security.auditActions.${row.action === '/query/create' ? 'engineQuery' : 'externalRef'}`)}{' '}
              <span className="font-mono">{row.external_ref}</span>
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'resource',
      header: t('security.auditActions.columns.resource'),
      cell: (row) => (
        <span className="inline-flex max-w-60 min-w-0 flex-col">
          <span className="truncate text-xs text-foreground">
            <ResourceRef
              tenantId={tenantId}
              type={row.resource_type}
              id={row.resource_id}
              projectId={row.project_id}
            />
          </span>
          {row.project_id && row.resource_type !== 'project' && (
            <span className="truncate text-2xs text-muted-foreground">
              {t('security.auditActions.project')}{' '}
              <EntityRef tenantId={tenantId} kind="project" id={row.project_id} />
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'actor',
      header: t('security.auditActions.columns.actor'),
      sortValue: (row) => actorOf(row),
      cell: (row) => {
        const actor = actorOf(row);
        return (
          <span className="inline-flex items-center" data-audit-actor={actor}>
            {actor === 'AGENT' ? (
              <AgentBadge client={row.azp ?? 'mcp'} />
            ) : (
              <Badge variant="secondary" data-audit-human={actor === 'HUMAN' ? 'true' : undefined}>
                {actor === 'DEVICE' ? (
                  <CpuIcon className="size-3" aria-hidden />
                ) : actor === 'SCIM' ? (
                  <FolderSyncIcon className="size-3" aria-hidden />
                ) : (
                  <UserIcon className="size-3" aria-hidden />
                )}
                {t(`security.auditActions.actors.${actor}`)}
              </Badge>
            )}
          </span>
        );
      },
    },
    {
      id: 'kind',
      header: t('security.auditActions.columns.kind'),
      sortValue: (row) => kindOf(row),
      cell: (row) => {
        const kind = kindOf(row);
        return (
          <span
            className="inline-flex items-center gap-1 text-xs text-muted-foreground"
            data-audit-kind={kind}
          >
            {kind === 'READ' ? (
              <EyeIcon className="size-3" aria-hidden />
            ) : (
              <PencilIcon className="size-3" aria-hidden />
            )}
            {t(`security.auditActions.accessKinds.${kind}`)}
          </span>
        );
      },
    },
    {
      id: 'origin',
      header: t('security.auditActions.columns.origin'),
      cell: (row) => (
        <span className="inline-flex flex-col font-mono text-2xs text-muted-foreground">
          <span>{row.ip ?? '—'}</span>
          <span className="max-w-40 truncate" title={row.request_id}>
            {row.request_id ?? ''}
          </span>
        </span>
      ),
    },
  ];

  // SERVER-side filters in the pattern's `serverFilters` slot: they go into the request,
  // stay visible on an empty result, and keep their data-testid (`audit-actions-filter-*`).
  return (
    <ResourceListPage<ContractAuditAction>
      title={t('security.auditActions.title')}
      // The note is part of the description: beside the title, it cut it at 1440 px.
      description={`${t('security.auditActions.subtitle', { tenant: tenantId })} ${t('security.auditActions.scopeNote')}`}
      state={{
        isPending: actions.isPending,
        error: actions.error,
        data: actions.data
          ? { items, total: items.length, page: 0, size: items.length, pages: 1 }
          : undefined,
      }}
      columns={columns}
      rowKey={(row) => row.id ?? `${row.created ?? ''}|${row.request_id ?? ''}`}
      defaultSort={null}
      pagination={{ mode: 'client', size: 50 }}
      secondaryActions={
        <>
          <Button variant="ghost" size="sm" asChild>
            <Link to="/$tenant/audit" params={{ tenant: tenantId }} data-testid="audit-actions-logins">
              <LogInIcon />
              {t('security.auditActions.logins')}
            </Link>
          </Button>
          {actions.hasNextPage && (
            <Button
              variant="outline"
              size="sm"
              disabled={actions.isFetchingNextPage}
              onClick={() => void actions.fetchNextPage()}
              data-testid="audit-actions-more"
            >
              <ChevronsDownIcon />
              {t('security.auditActions.loadMore')}
            </Button>
          )}
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                variant="outline"
                size="sm"
                disabled={exporting !== null || Boolean(actions.error)}
                data-testid="audit-actions-export"
              >
                {exporting ? <Spinner /> : <DownloadIcon />}
                {t('security.auditActions.export.label')}
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end">
              {EXPORT_FORMATS.map((format) => (
                <DropdownMenuItem
                  key={format}
                  onSelect={() => void runExport(format)}
                  data-testid={`audit-actions-export-${format}`}
                >
                  {t(`security.auditActions.export.${format}`)}
                </DropdownMenuItem>
              ))}
            </DropdownMenuContent>
          </DropdownMenu>
          <Button
            variant="outline"
            size="sm"
            onClick={() => void actions.refetch()}
            data-testid="audit-actions-refresh"
          >
            <RefreshCwIcon />
            {t('common.refresh')}
          </Button>
        </>
      }
      empty={{
        title: t('security.auditActions.empty.title'),
        description: t('security.auditActions.empty.description'),
      }}
      serverFilters={<AuditActionFiltersBar values={values} onChange={setValues} />}
      testId="audit-actions-list"
    />
  );
}
