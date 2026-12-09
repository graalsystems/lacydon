// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  ArrowUpIcon,
  DownloadIcon,
  EyeIcon,
  FileIcon,
  FolderIcon,
  FolderPlusIcon,
  RefreshCwIcon,
  Trash2Icon,
  UploadIcon,
} from 'lucide-react';
import { useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  Can,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Spinner } from '@/components/ui/spinner';
import { DeleteAction } from '@/features/access/delete-action';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { saveBlob } from '@/lib/download';
import { formatRelative } from '@/lib/format';
import { DefinitionList, DefinitionRow, LabelChips } from '../definition';
import { FilePreviewDialog } from '../file-preview/file-preview-dialog';
import { formatBytes, formatDate } from '../format';
import {
  bucketFileSource,
  bucketFilesQuery,
  bucketKeys,
  bucketQuery,
  createBucketFolder,
  deleteBucket,
  deleteBucketFiles,
  downloadBucketFile,
  patchBucket,
  uploadBucketFiles,
  type ContractBucket,
  type ContractFileOrDirectory,
} from './bucket-api';
import {
  bucketEditFields,
  bucketEditSchema,
  bucketEditValues,
  folderFields,
  folderSchema,
  toBucketEditPayload,
} from './bucket-forms';
import { breadcrumbOf, displayName, entryPath, normalizePrefix, parentOf } from './bucket-paths';
import { BACKEND_LISTING_CAP, bucketType, isBucketTab, type BucketTab } from './bucket-types';
import { EntityRef } from '@/features/references/entity-ref';
import { PROJECT_LABEL } from '@/features/data/connections/connection-api';

/**
 * Bucket — détail et explorateur de fichiers (porting README #69, « Data — explorer » #77 en
 * doublon). Onglet Fichiers : lister un niveau, descendre et remonter, déposer, télécharger,
 * supprimer, paginer. Le dossier courant est dans l'URL (`?path=raw/eco2mix/`) : un lien ou une
 * capture pointe sur un dossier précis.
 *
 * Droits : déposer et supprimer passent par `Can` (`/bucket/edit`, `/bucket/delete` sur le
 * bucket). Le backend, lui, ne vérifie que la LECTURE du bucket sur ces gestes (`BucketManager` :
 * `findBucketByBucketId` seul) — écart signalé dans le tableau des dépendances de la PR.
 *
 * 2026-10-23 (écarts avec la console Angular) : « Nouveau dossier » (un fichier vide `keep` sous le
 * dossier, comme le legacy), onglet Définition (`PATCH /buckets/{id}`, `/bucket/edit`) et « Supprimer
 * le bucket » (`DELETE /buckets/{id}`, `/bucket/delete`, confirmation).
 */
export function BucketExplorerPage({
  tenantId,
  bucketId,
  tab,
  path,
  onTabChange,
}: {
  tenantId: string;
  bucketId: string;
  tab: BucketTab;
  path: string;
  onTabChange: (tab: BucketTab) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const bucket = useQuery(bucketQuery(tenantId, bucketId));
  const type = bucketType(bucket.data?.uri);
  const data = bucket.data;
  const name = data?.name ?? bucketId;
  const resource = { type: 'bucket', id: bucketId };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchBucket>[1]) => patchBucket(bucketId, operations),
    onSuccess: async (saved) => {
      toast.success(t('bucketManage.saved'));
      queryClient.setQueryData(bucketKeys.bucket(tenantId, bucketId), saved);
      await queryClient.invalidateQueries({ queryKey: bucketKeys.all(tenantId) });
    },
  });

  const tabs: DetailTab[] = [
    {
      id: 'files',
      label: t('data.buckets.detail.tabs.files'),
      content: () => <FilesTab tenantId={tenantId} bucketId={bucketId} path={normalizePrefix(path)} />,
    },
    {
      id: 'summary',
      label: t('data.buckets.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} bucket={bucket.data} bucketId={bucketId} />,
    },
    {
      id: 'definition',
      label: t('bucketManage.tabs.definition'),
      permission: '/bucket/edit',
      resource,
      content: () =>
        data ? (
          <div className="max-w-3xl space-y-3">
            <ResourceForm
              key={data.updated ?? ''}
              mode="edit"
              original={data}
              schema={bucketEditSchema(t)}
              fields={bucketEditFields(t, data)}
              initialValues={bucketEditValues(data)}
              toPayload={(values) => toBucketEditPayload(data, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="bucket-definition"
            />
            <p className="text-2xs text-muted-foreground">{t('bucketManage.definitionNote')}</p>
          </div>
        ) : null,
    },
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={t('data.buckets.detail.subtitle', {
        type: t(`data.buckets.types.${type}`),
        location: bucket.data?.uri?.path ?? '—',
      })}
      backTo={`/${tenantId}/buckets`}
      backLabel={t('data.buckets.title')}
      state={{
        isPending: bucket.isPending,
        error: bucket.error,
        found: !bucket.isSuccess || Boolean(bucket.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isBucketTab(next) ? next : 'files')}
      actions={
        <DeleteAction
          label={t('bucketManage.delete')}
          confirm={t('bucketManage.confirmDelete', { name })}
          deleted={t('bucketManage.deleted', { name })}
          permission="/bucket/delete"
          resource={resource}
          remove={() => deleteBucket(bucketId)}
          invalidate={[bucketKeys.all(tenantId)]}
          backTo={`/${tenantId}/buckets`}
          testId="bucket-delete"
        />
      }
      testId="bucket-detail"
    />
  );
}

function FilesTab({ tenantId, bucketId, path }: { tenantId: string; bucketId: string; path: string }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const files = useQuery(bucketFilesQuery(tenantId, bucketId, path));
  const input = useRef<HTMLInputElement>(null);
  const [doomed, setDoomed] = useState<ContractFileOrDirectory | null>(null);
  const [folderOpen, setFolderOpen] = useState(false);
  // Aperçu (2026-10-30) : le fichier ouvert, ou `null`. Même requête et même droit que Télécharger.
  const [previewing, setPreviewing] = useState<ContractFileOrDirectory | null>(null);
  const resource = { type: 'bucket', id: bucketId };
  const now = new Date();
  const where = path || '/';
  const refresh = () =>
    queryClient.invalidateQueries({ queryKey: bucketKeys.files(tenantId, bucketId, path) });

  const upload = useMutation({
    mutationFn: (selected: File[]) => uploadBucketFiles(bucketId, path, selected),
    onSuccess: async (_result, selected) => {
      toast.success(t('data.buckets.files.uploaded', { count: selected.length, path: where }));
      await refresh();
    },
    onError: (error) =>
      toast.error(
        t('data.buckets.files.uploadFailed', {
          detail: errorDetail(error) ?? t('data.common.unknownDetail'),
        }),
      ),
  });

  // « Nouveau dossier » : appel direct (le formulaire porte l'attente et le bandeau d'erreur), puis
  // la liste du dossier courant est relue.
  const createFolder = async (payload: unknown) => {
    const folder = String((payload as { name?: unknown }).name ?? '');
    await createBucketFolder(bucketId, path, folder);
    toast.success(t('bucketManage.folder.created', { path: `/${path}${folder}/` }));
    setFolderOpen(false);
    await refresh();
  };

  const remove = useMutation({
    mutationFn: (entry: ContractFileOrDirectory) => deleteBucketFiles(bucketId, [entryPath(entry, path)]),
    onSuccess: async (_result, entry) => {
      toast.success(t('data.buckets.files.deleted', { name: displayName(entry) }));
      await refresh();
    },
    onError: (error) =>
      toast.error(
        t('data.buckets.files.deleteFailed', {
          detail: errorDetail(error) ?? t('data.common.unknownDetail'),
        }),
      ),
  });

  // Le fichier passe entier en mémoire (Blob) : l'appel porte le jeton, un lien direct ne le
  // pourrait pas. `saveBlob` ne révoque l'URL d'objet qu'après coup (Firefox, Safari).
  const download = async (entry: ContractFileOrDirectory) => {
    try {
      saveBlob(await downloadBucketFile(bucketId, entryPath(entry, path)), displayName(entry));
    } catch (error) {
      toast.error(
        t('data.buckets.files.downloadFailed', {
          detail: errorDetail(error) ?? t('data.common.unknownDetail'),
        }),
      );
    }
  };

  const folderLink = (target: string, children: ReactNode, testId?: string) => (
    <Link
      to="/$tenant/buckets/$bucketId"
      params={{ tenant: tenantId, bucketId }}
      search={{ tab: 'files', path: target }}
      className="inline-flex items-center gap-1.5 font-medium text-foreground hover:text-primary-text hover:underline"
      {...(testId ? { 'data-testid': testId } : {})}
    >
      {children}
    </Link>
  );

  const columns: ListColumn<ContractFileOrDirectory>[] = [
    {
      id: 'name',
      header: t('data.buckets.files.columns.name'),
      // Dossiers d'abord, puis fichiers, chacun par nom.
      sortValue: (entry) => `${entry.directory ? 0 : 1}${displayName(entry)}`,
      cell: (entry) =>
        entry.directory ? (
          folderLink(
            entryPath(entry, path),
            <>
              <FolderIcon className="size-3.5 text-primary-text" aria-hidden />
              <span className="font-mono text-xs">{displayName(entry)}/</span>
            </>,
          )
        ) : (
          // Le nom ouvre l'aperçu (comme l'œil des actions de la ligne) : un bouton, pas un lien.
          <button
            type="button"
            onClick={() => setPreviewing(entry)}
            className="inline-flex items-center gap-1.5 rounded-sm text-left text-foreground outline-none hover:text-primary-text hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
            data-testid="bucket-file-name"
          >
            <FileIcon className="size-3.5 text-muted-foreground" aria-hidden />
            <span className="font-mono text-xs break-all">{displayName(entry)}</span>
          </button>
        ),
    },
    {
      id: 'size',
      header: t('data.buckets.files.columns.size'),
      align: 'end',
      className: 'whitespace-nowrap tabular-nums',
      sortValue: (entry) => (entry.directory ? -1 : Number(entry.metadata?.size ?? 0)),
      cell: (entry) => (
        <span className="text-muted-foreground">
          {entry.directory ? '—' : formatBytes(entry.metadata?.size, i18n.language)}
        </span>
      ),
    },
    {
      id: 'type',
      header: t('data.buckets.files.columns.type'),
      cell: (entry) => (
        <span className="font-mono text-2xs text-muted-foreground">
          {entry.directory ? '—' : (entry.metadata?.content_type ?? '—')}
        </span>
      ),
    },
    {
      id: 'modified',
      header: t('data.buckets.files.columns.modified'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (entry) => entry.metadata?.last_modified ?? '',
      cell: (entry) => (
        <span className="text-muted-foreground">
          {entry.metadata?.last_modified
            ? formatRelative(new Date(entry.metadata.last_modified), now, i18n.language)
            : '—'}
        </span>
      ),
    },
  ];

  const crumbs = breadcrumbOf(path);
  // Éléments EN LIGNE : la description de l'en-tête est un `<p>` (un `<nav>`, un `<ol>` y seraient
  // une imbrication invalide, que React signale en console).
  const location = (
    <span
      className="inline-flex flex-wrap items-center gap-1 font-mono text-xs"
      title={t('data.buckets.files.breadcrumb')}
      data-testid="bucket-breadcrumb"
    >
      {folderLink('', t('data.buckets.files.root'), 'bucket-breadcrumb-root')}
      {crumbs.map((crumb) => (
        <span key={crumb.path} className="inline-flex items-center gap-1">
          <span className="text-subtle-foreground" aria-hidden>
            /
          </span>
          {folderLink(crumb.path, crumb.label)}
        </span>
      ))}
    </span>
  );

  const count = files.data?.length ?? 0;

  return (
    <>
      <ResourceListPage<ContractFileOrDirectory>
        // Un dossier = une liste neuve : page, recherche et tri repartent de zéro. Sans cette clé,
        // revenir à la racine depuis la page 2 d'un sous-dossier affichait « aucun résultat ».
        key={path}
        title={t('data.buckets.files.title')}
        description={location}
        {...(count >= BACKEND_LISTING_CAP
          ? {
              meta: (
                <span className="text-2xs text-warning-text" data-testid="bucket-files-truncated">
                  {t('data.buckets.files.truncated', { count: BACKEND_LISTING_CAP })}
                </span>
              ),
            }
          : {})}
        state={{
          isPending: files.isPending,
          error: files.error,
          data: files.data ? { items: files.data, total: count, page: 0, size: count, pages: 1 } : undefined,
        }}
        columns={columns}
        rowKey={(entry) => entryPath(entry, path)}
        // FICHIERS seulement. Un dossier n'a pas d'action : `deleteFiles` passe ses clés telles
        // quelles à `DeleteObjects` (`S3BlobStorageClient#deleteFiles`), sans parcourir de préfixe —
        // envoyer `raw/` n'efface que l'objet `raw/` s'il existe, pas le contenu. Le faire côté
        // console (lister chaque niveau, puis supprimer par lots) reposerait sur un listing coupé à
        // 1 000 entrées (revue DM-06) et sur un contrôle d'accès qui n'exige que la LECTURE (voir
        // l'en-tête de ce fichier) : c'est au backend d'offrir la suppression d'un préfixe.
        rowActions={(entry) =>
          entry.directory ? null : (
            <span className="inline-flex items-center gap-0.5">
              <Button
                variant="ghost"
                size="icon-xs"
                onClick={() => setPreviewing(entry)}
                aria-label={t('filePreview.open', { name: displayName(entry) })}
                data-testid="bucket-file-preview"
              >
                <EyeIcon />
              </Button>
              <Button
                variant="ghost"
                size="icon-xs"
                onClick={() => void download(entry)}
                aria-label={t('data.buckets.files.download', { name: displayName(entry) })}
                data-testid="bucket-file-download"
              >
                <DownloadIcon />
              </Button>
              <Can permission="/bucket/delete" resource={resource} mode="hide">
                <Button
                  variant="ghost"
                  size="icon-xs"
                  className="text-danger-text"
                  onClick={() => setDoomed(entry)}
                  aria-label={t('data.buckets.files.delete', { name: displayName(entry) })}
                  data-testid="bucket-file-delete"
                >
                  <Trash2Icon />
                </Button>
              </Can>
            </span>
          )
        }
        search={{
          placeholder: t('data.buckets.files.searchPlaceholder'),
          text: (entry) => displayName(entry),
        }}
        defaultSort={{ columnId: 'name', direction: 'asc' }}
        pagination={{ mode: 'client', size: 20 }}
        secondaryActions={
          <>
            {path && (
              <Button variant="ghost" size="sm" asChild>
                <Link
                  to="/$tenant/buckets/$bucketId"
                  params={{ tenant: tenantId, bucketId }}
                  search={{ tab: 'files', path: parentOf(path) }}
                  data-testid="bucket-parent"
                >
                  <ArrowUpIcon />
                  {t('data.buckets.files.parent')}
                </Link>
              </Button>
            )}
            <Button variant="ghost" size="sm" onClick={() => void refresh()} data-testid="bucket-refresh">
              <RefreshCwIcon />
              {t('common.refresh')}
            </Button>
            <input
              ref={input}
              type="file"
              multiple
              hidden
              aria-label={t('data.buckets.files.uploadInput')}
              data-testid="bucket-upload-input"
              onChange={(event) => {
                const selected = [...(event.target.files ?? [])];
                event.target.value = '';
                if (selected.length > 0) upload.mutate(selected);
              }}
            />
            <Can permission="/bucket/edit" resource={resource} mode="disable">
              <Button variant="outline" onClick={() => setFolderOpen(true)} data-testid="bucket-new-folder">
                <FolderPlusIcon />
                {t('bucketManage.folder.new')}
              </Button>
            </Can>
            <Can permission="/bucket/edit" resource={resource} mode="disable">
              <Button
                onClick={() => input.current?.click()}
                disabled={upload.isPending}
                data-testid="bucket-upload"
              >
                {upload.isPending ? <Spinner /> : <UploadIcon />}
                {t('data.buckets.files.upload')}
              </Button>
            </Can>
          </>
        }
        empty={{
          title: t('data.buckets.files.empty.title'),
          description: t('data.buckets.files.empty.description'),
        }}
        testId="bucket-files"
      />
      <ConfirmDialog
        open={doomed !== null}
        onOpenChange={(open) => !open && setDoomed(null)}
        title={t('data.buckets.files.deleteTitle')}
        description={t('data.buckets.files.confirmDelete', { path: doomed ? entryPath(doomed, path) : '' })}
        confirmLabel={t('data.buckets.files.deleteTitle')}
        pending={remove.isPending}
        onConfirm={() => doomed && remove.mutate(doomed, { onSettled: () => setDoomed(null) })}
        testId="bucket-file-delete-dialog"
      />
      <FilePreviewDialog
        tenantId={tenantId}
        file={
          previewing
            ? {
                name: displayName(previewing),
                size: previewing.metadata?.size,
                contentType: previewing.metadata?.content_type,
              }
            : null
        }
        source={previewing ? bucketFileSource(bucketId, entryPath(previewing, path)) : null}
        onOpenChange={(open) => !open && setPreviewing(null)}
        onDownload={() => previewing && void download(previewing)}
        testId="bucket-file-preview-dialog"
      />
      <Dialog open={folderOpen} onOpenChange={setFolderOpen}>
        <DialogContent data-testid="bucket-folder-dialog">
          <DialogHeader>
            <DialogTitle>{t('bucketManage.folder.title')}</DialogTitle>
            <DialogDescription>
              {t('bucketManage.folder.description', { path: `/${path}` })}
            </DialogDescription>
          </DialogHeader>
          {folderOpen && (
            <ResourceForm
              mode="create"
              schema={folderSchema(t)}
              fields={folderFields(t)}
              initialValues={{ name: '' }}
              submitLabel={t('bucketManage.folder.submit')}
              onCancel={() => setFolderOpen(false)}
              onCreate={createFolder}
              testId="bucket-folder-form"
            />
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}

function SummaryTab({
  tenantId,
  bucket,
  bucketId,
}: {
  tenantId: string;
  bucket: ContractBucket | undefined;
  bucketId: string;
}) {
  const { t, i18n } = useTranslation();
  const uri = bucket?.uri;
  return (
    <div className="space-y-4">
      <DefinitionList testId="bucket-summary">
        <DefinitionRow label={t('data.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{bucket?.id ?? bucketId}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.buckets.columns.type')}>
          {t(`data.buckets.types.${bucketType(uri)}`)}
        </DefinitionRow>
        <DefinitionRow label={t('data.buckets.detail.location')}>
          <span className="font-mono text-xs">{uri?.path ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.buckets.detail.endpoint')}>
          <span className="font-mono text-xs">{uri?.endpoint ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.buckets.detail.region')}>{uri?.region ?? '—'}</DefinitionRow>
        {uri?.infrastructure_id && (
          <DefinitionRow label={t('data.buckets.detail.infrastructure')}>
            <EntityRef tenantId={tenantId} kind="infrastructure" id={uri.infrastructure_id} />
          </DefinitionRow>
        )}
        {bucketType(uri) === 'managed' && (
          // ADR 0108 : la connexion que graal a créée pour ce bucket géré, dans son projet.
          <DefinitionRow label={t('managedWarehouse.dataConnection')}>
            <span data-testid="bucket-connection">
              <EntityRef
                tenantId={tenantId}
                kind="connection"
                id={bucket?.connection_id}
                scope={{ projectId: bucket?.labels?.[PROJECT_LABEL] }}
                empty={t('managedWarehouse.noDataConnection')}
              />
            </span>
          </DefinitionRow>
        )}
        <DefinitionRow label={t('data.buckets.detail.scope')}>{bucket?.scope ?? '—'}</DefinitionRow>
        <DefinitionRow label={t('data.buckets.detail.locked')}>
          {bucket?.locked ? t('data.common.yes') : t('data.common.no')}
        </DefinitionRow>
        <DefinitionRow label={t('data.common.description')}>
          <span className="text-muted-foreground">{bucket?.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('data.common.labels')}>
          <LabelChips labels={bucket?.labels} />
        </DefinitionRow>
        <DefinitionRow label={t('data.common.created')}>
          {formatDate(bucket?.created, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('data.common.updated')}>
          {formatDate(bucket?.updated, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
      <p className="max-w-2xl text-2xs text-muted-foreground">{t('data.buckets.detail.credentialsNote')}</p>
    </div>
  );
}
