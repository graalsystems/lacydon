// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ArrowLeftIcon, DatabaseIcon, EyeIcon, FileIcon, FolderIcon, TableIcon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { formatBytes } from '../format';
import { PagedPreview } from '../paged-preview';
import {
  INSPECT_LIMIT,
  inspectionQuery,
  isFileType,
  type ContractConnection,
  type InspectedColumn,
  type InspectedObject,
} from './connection-api';

/** Chemin d'un objet listé : le dossier courant + son nom (un dossier finit par `/`). */
export function childObject(folder: string, entry: InspectedObject): string {
  const name = (entry.name ?? '').replace(/^\/+/u, '');
  const path = isFolder(folder) && folder ? `${folder}${name}` : name;
  // Une base d'un métastore Hive se parcourt comme un dossier : « base/ », puis « base/table ».
  return (entry.kind === 'directory' || entry.kind === 'database') && !path.endsWith('/') ? `${path}/` : path;
}

/** Un dossier (ou la racine) se LISTE ; un objet se PRÉVISUALISE (`DataConnectionManager#inspectBucket`). */
export const isFolder = (object: string) => object === '' || object.endsWith('/');

/** Les dossiers parents d'un chemin, racine exclue : `a/b/` → [`a/`, `a/b/`]. */
export function crumbsOf(object: string): { path: string; label: string }[] {
  const parts = object.split('/').filter(Boolean);
  return parts.map((label, index) => ({
    path: `${parts.slice(0, index + 1).join('/')}${index < parts.length - 1 || isFolder(object) ? '/' : ''}`,
    label,
  }));
}

const KIND_ICONS = {
  table: TableIcon,
  view: EyeIcon,
  file: FileIcon,
  directory: FolderIcon,
  database: DatabaseIcon,
} as const;

/**
 * « Explorer » une connexion : `POST …/inspect` (lecture seule). Sans objet, ce que la connexion
 * contient (tables et vues d'une base ; dossiers et fichiers d'un SFTP, d'un HDFS, d'un bucket) ; un
 * clic ouvre l'objet — un dossier se liste à son tour, une table ou un fichier montre ses colonnes
 * et ses premières lignes. L'objet ouvert est dans l'URL (`?object=`).
 */
export function ConnectionExploreTab({
  tenantId,
  projectId,
  connection,
  object,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
  object: string;
}) {
  const { t, i18n } = useTranslation();
  const id = connection.id ?? '';
  // Un métastore Hive est hiérarchique (base, puis table) : même fil d'Ariane qu'un système de fichiers.
  const files = isFileType(connection.type) || connection.type === 'hive-metastore';
  // Une API REST n'a pas d'objets : son chemin d'aperçu par défaut se prévisualise d'emblée.
  const [page, setPage] = useState(0);
  const [pageObject, setPageObject] = useState(object);
  // Un autre objet repart de sa première page (état dérivé : pas d'effet, pas de page périmée un rendu).
  if (pageObject !== object) {
    setPageObject(object);
    setPage(0);
  }
  const inspection = useQuery({
    ...inspectionQuery(tenantId, projectId, id, object, page),
    // Changer de page garde la précédente à l'écran ; changer d'objet, jamais.
    placeholderData: (previous, previousQuery) =>
      previousQuery?.queryKey[6] === object ? previous : undefined,
  });
  const params = { tenant: tenantId, projectId, connectionId: id };

  const objectLink = (target: string, children: ReactNode, testId?: string) => (
    <Link
      to="/$tenant/projects/$projectId/connections/$connectionId"
      params={params}
      search={{ tab: 'explore', ...(target ? { object: target } : {}) }}
      className="inline-flex items-center gap-1.5 font-medium text-foreground hover:text-signal-text hover:underline"
      {...(testId ? { 'data-testid': testId } : {})}
    >
      {children}
    </Link>
  );

  // Fil de l'objet courant, en LIGNE (la description d'un en-tête est un `<p>`).
  const trail = (
    <span
      className="inline-flex flex-wrap items-center gap-1 font-mono text-xs"
      data-testid="connection-explore-trail"
    >
      {objectLink('', t('connections.explore.root'), 'connection-explore-root')}
      {(files ? crumbsOf(object) : object ? [{ path: object, label: object }] : []).map((crumb) => (
        <span key={crumb.path} className="inline-flex items-center gap-1">
          <span className="text-subtle-foreground" aria-hidden>
            /
          </span>
          {objectLink(crumb.path, crumb.label)}
        </span>
      ))}
    </span>
  );

  if (inspection.isPending) return <ResourceState kind="loading" rows={5} />;
  if (inspection.error)
    return (
      <div className="space-y-3">
        {trail}
        <ResourceState
          kind={classifyError(inspection.error)}
          detail={errorDetail(inspection.error)}
          error={inspection.error}
        />
      </div>
    );
  const data = inspection.data;
  const listing =
    (data?.columns ?? []).length === 0 && (data?.rows ?? []).length === 0 && connection.type !== 'http';

  if (listing) {
    const columns: ListColumn<InspectedObject>[] = [
      {
        id: 'name',
        header: t('connections.explore.columns.name'),
        sortValue: (entry) => `${entry.kind === 'directory' ? 0 : 1}${entry.name ?? ''}`,
        cell: (entry) => {
          const Icon = KIND_ICONS[entry.kind ?? 'file'] ?? FileIcon;
          return objectLink(
            childObject(object, entry),
            <>
              <Icon
                className={
                  entry.kind === 'directory' ? 'size-3.5 text-signal-text' : 'size-3.5 text-muted-foreground'
                }
                aria-hidden
              />
              <span className="font-mono text-xs break-all">{entry.name}</span>
            </>,
          );
        },
      },
      {
        id: 'kind',
        header: t('connections.explore.columns.kind'),
        sortValue: (entry) => entry.kind ?? '',
        cell: (entry) => (
          <span className="text-muted-foreground">
            {entry.kind ? t(`connections.explore.kinds.${entry.kind}`) : '—'}
          </span>
        ),
      },
      {
        id: 'size',
        header: t('connections.explore.columns.size'),
        align: 'end',
        className: 'whitespace-nowrap tabular-nums',
        sortValue: (entry) => entry.size ?? -1,
        cell: (entry) => (
          <span className="text-muted-foreground">{formatBytes(entry.size, i18n.language)}</span>
        ),
      },
    ];
    return (
      <ResourceListPage<InspectedObject>
        // Un dossier = une liste neuve (page, recherche et tri repartent de zéro).
        key={object}
        title={t('connections.explore.title')}
        description={trail}
        state={{ isPending: false, data: asPage(data?.objects ?? []) }}
        columns={columns}
        rowKey={(entry) => childObject(object, entry)}
        search={{ text: (entry) => entry.name ?? '' }}
        pagination={{ mode: 'client', size: 50 }}
        empty={{
          title: t('connections.explore.empty.title'),
          description: t('connections.explore.empty.description'),
        }}
        testId="connection-objects"
      />
    );
  }

  const schemaColumns: ListColumn<InspectedColumn>[] = [
    {
      id: 'name',
      header: t('connections.explore.schemaColumns.name'),
      cell: (column) => <span className="font-mono text-xs">{column.name}</span>,
    },
    {
      id: 'type',
      header: t('connections.explore.schemaColumns.type'),
      cell: (column) => (
        <Badge variant="secondary" className="font-mono">
          {column.type ?? '—'}
        </Badge>
      ),
    },
    {
      id: 'nullable',
      header: t('connections.explore.schemaColumns.nullable'),
      cell: (column) => (
        <span className="text-muted-foreground">
          {column.nullable === false ? t('data.common.no') : t('data.common.yes')}
        </span>
      ),
    },
  ];
  const rows = data?.rows ?? [];
  const parent = files && object ? (crumbsOf(object).at(-2)?.path ?? '') : '';
  return (
    <div className="space-y-6" data-testid="connection-object">
      <div className="flex flex-wrap items-center gap-3 px-6">
        {trail}
        {connection.type !== 'http' &&
          objectLink(
            parent,
            <>
              <ArrowLeftIcon className="size-3.5" aria-hidden />
              {files ? t('connections.explore.up') : t('connections.explore.back')}
            </>,
            'connection-explore-up',
          )}
        {data?.format && (
          <Badge variant="secondary">{t('connections.explore.format', { format: data.format })}</Badge>
        )}
      </div>
      <ResourceListPage<InspectedColumn>
        title={t('connections.explore.schema', { object: data?.object ?? object })}
        state={{ isPending: false, data: asPage(data?.columns ?? []) }}
        columns={schemaColumns}
        rowKey={(column) => column.name ?? ''}
        pagination={{ mode: 'client', size: 50 }}
        testId="connection-schema"
      />
      <PagedPreview
        title={t('connections.explore.preview')}
        meta={
          <span
            className="inline-flex items-center gap-2 text-2xs text-muted-foreground"
            data-testid="connection-preview-meta"
          >
            {t('connections.explore.previewMeta', {
              count: rows.length,
              ms: data?.elapsed_ms ?? 0,
              page: page + 1,
            })}
            {data?.truncated && <Badge variant="warning">{t('connections.explore.truncated')}</Badge>}
          </span>
        }
        columns={data?.columns ?? []}
        rows={rows}
        page={page}
        size={INSPECT_LIMIT}
        truncated={Boolean(data?.truncated)}
        isPending={false}
        onPageChange={setPage}
        empty={{
          title: t('connections.explore.noRows.title'),
          description: t('connections.explore.noRows.description'),
        }}
        testId="connection-preview"
      />
    </div>
  );
}
