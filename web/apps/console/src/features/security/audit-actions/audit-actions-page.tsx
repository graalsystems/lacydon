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
import { EntityRef } from '@/features/references/entity-ref';
import { ResourceRef } from '@/features/references/resource-ref';

/**
 * Journal d'audit des ACTIONS (R2.4, 2026-09-30) : qui a fait quoi, humain ou agent, et avec quel
 * résultat — `GET /audit/actions`. À côté de l'écran « Connexions » (`/$tenant/audit`, les
 * connexions Keycloak de `GET /auditlogs`), inchangé.
 *
 * - **Filtres serveur** (période, type de principal, résultat, action, projet, principal) : ils
 *   partent dans la requête, pas dans le tableau — le journal peut être long, on ne filtre pas en
 *   mémoire ce qu'on n'a pas chargé. D'où `AuditActionFiltersBar` dans l'emplacement `serverFilters` du
 *   pattern, et non ses `filters`, qui filtrent la page chargée.
 * - **Pagination par curseur** (`X-Cursor`) : « Charger plus » ajoute la page suivante à la liste,
 *   que `ResourceListPage` pagine ensuite en mémoire. Le tri reste celui du serveur (du plus récent
 *   au plus ancien) ; trier une colonne ne réordonne que ce qui est chargé.
 * - **Humain, agent ou appareil** se voit sur chaque ligne (colonne « Acteur », `actor` du backend
 *   depuis F8.10, déduit du jeton vérifié) : badge « Agent » (`AgentBadge`, teinte `*-agent`
 *   réservée) pour tout jeton machine.
 * - **Lectures et écritures** (F8.10, 2026-10-10) : les lectures authentifiées sont journalisées
 *   aussi ; colonne « Accès » et filtre `kind`.
 * - **Exporter** (CSV, JSON) : `GET /audit/actions/export` avec les MÊMES filtres, par le mutator
 *   (jeton, `X-Tenant`), corps en `Blob` puis `saveBlob` ; nom du fichier tiré de
 *   `Content-Disposition`. Jamais de `window.open` : l'URL porterait le jeton.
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
      // Un 501 est une réponse (fonction coupée), pas une panne : ton neutre, jamais de toast rouge.
      if (kind === 'unavailable') toast(t('patterns.states.unavailable.title'), { description });
      else toast.error(t('security.auditActions.export.failed'), { description });
    } finally {
      setExporting(null);
    }
  };

  const items = useMemo(() => actions.data?.pages.flatMap((page) => page.items) ?? [], [actions.data]);
  const now = new Date();
  const absolute = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium', timeStyle: 'medium' });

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
          <span className="min-w-0">
            <span className="block truncate font-medium text-foreground">
              {row.principal_name ?? <EntityRef tenantId={tenantId} kind="principal" id={row.principal_id} />}
            </span>
            <span className="block truncate font-mono text-2xs text-muted-foreground">
              {row.azp && row.azp !== row.principal_name
                ? `${row.principal_id ?? ''} · ${row.azp}`
                : row.principal_id}
            </span>
          </span>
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
      id: 'action',
      header: t('security.auditActions.columns.action'),
      sortValue: (row) => row.action ?? '',
      cell: (row) => (
        <span className="inline-flex flex-col">
          <span className="font-mono text-xs text-foreground">{row.action ?? '—'}</span>
          <span className="font-mono text-2xs text-muted-foreground">
            {row.method} {row.operation_id ?? row.path}
          </span>
        </span>
      ),
    },
    {
      id: 'resource',
      header: t('security.auditActions.columns.resource'),
      cell: (row) => (
        <span className="inline-flex min-w-0 flex-col">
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

  // Filtres SERVEUR dans l'emplacement `serverFilters` du pattern : ils partent dans la requête,
  // restent visibles sur un résultat vide, et gardent leurs data-testid (`audit-actions-filter-*`).
  return (
    <ResourceListPage<ContractAuditAction>
      title={t('security.auditActions.title')}
      description={t('security.auditActions.subtitle', { tenant: tenantId })}
      meta={
        <p className="max-w-2xl text-2xs text-muted-foreground">{t('security.auditActions.scopeNote')}</p>
      }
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
