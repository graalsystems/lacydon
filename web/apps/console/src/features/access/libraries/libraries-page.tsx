// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { DownloadIcon, EyeIcon, FileArchiveIcon, Trash2Icon, UploadIcon } from 'lucide-react';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { asPage, errorDetail, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { FilePreviewDialog } from '@/features/data/file-preview/file-preview-dialog';
import { formatBytes } from '@/features/data/format';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { deleteFailureMessage } from '../delete-messages';
import { saveBlob } from '@/lib/download';
import { formatRelative } from '@/lib/format';
import {
  accessKeys,
  deleteLibrary,
  downloadLibrary,
  librariesQuery,
  librarySource,
  uploadLibraries,
  type ContractLibrary,
} from '../access-api';

/**
 * Librairies — liste, dépôt, téléchargement, suppression (porting README #44 ; revue DM-14).
 * `GET /libraries` rend les `BlobMetadata` du bucket `libraries` du tenant ; l'identifiant d'une
 * librairie est sa `key` (un UUID), le nom lisible est `filename`. C'est là que `upload_code` du MCP
 * et le champ « Librairies » d'un job (`python.run.sh.ftl` : `pip install`) vont chercher le code.
 *
 * Le backend n'applique AUCUN droit aux librairies (`LibraryManager`, 0 appel `rbacService`, revue
 * DM-14) : les gestes ne sont donc pas gardés par `Can` — il n'y a pas de chaîne de permission à
 * vérifier. L'écran le dit (`scopeNote`) plutôt que de laisser croire à un cloisonnement par projet.
 */
export function LibrariesPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const libraries = useQuery(librariesQuery(tenantId));
  const input = useRef<HTMLInputElement>(null);
  const [removing, setRemoving] = useState<ContractLibrary | undefined>();
  // Aperçu (2026-10-30) : même requête que Télécharger (`GET /libraries/{id}`), lue plafonnée.
  const [previewing, setPreviewing] = useState<ContractLibrary | null>(null);
  const now = new Date();
  const nameOf = (library: ContractLibrary) => library.filename || library.key || '';

  const upload = useMutation({
    mutationFn: (files: File[]) => uploadLibraries(files),
    onSuccess: async (_uploaded, files) => {
      toast.success(t('access.libraries.uploaded', { count: files.length }));
      await queryClient.invalidateQueries({ queryKey: accessKeys.libraries(tenantId) });
    },
    onError: (error) =>
      toast.error(
        t('access.libraries.uploadFailed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      ),
  });

  const remove = useMutation({
    mutationFn: (library: ContractLibrary) => deleteLibrary(library.key ?? ''),
    onSuccess: async (_result, library) => {
      toast.success(t('access.libraries.deleted', { name: nameOf(library) }));
      await queryClient.invalidateQueries({ queryKey: accessKeys.libraries(tenantId) });
    },
    // 403 (d40545fa : /tenant/admin) et 503/504 : messages traduits, comme DeleteAction.
    onError: (error) => toast.error(deleteFailureMessage(t, error)),
  });

  // Le téléchargement passe entier en mémoire (Blob : l'appel porte le jeton), puis `saveBlob`, qui
  // ne révoque l'URL d'objet qu'après coup (Firefox, Safari).
  const download = async (library: ContractLibrary) => {
    try {
      saveBlob(await downloadLibrary(library.key ?? ''), nameOf(library));
    } catch (error) {
      toast.error(
        t('access.libraries.downloadFailed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      );
    }
  };

  const columns: ListColumn<ContractLibrary>[] = [
    {
      id: 'filename',
      header: t('access.libraries.columns.filename'),
      sortValue: nameOf,
      cell: (library) => (
        <button
          type="button"
          onClick={() => setPreviewing(library)}
          className="inline-flex min-w-0 items-center gap-2 rounded-sm text-left outline-none hover:text-primary-text hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
          data-testid="library-name"
        >
          <FileArchiveIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="truncate font-mono text-xs text-foreground">{nameOf(library)}</span>
        </button>
      ),
    },
    {
      id: 'size',
      header: t('access.libraries.columns.size'),
      align: 'end',
      sortValue: (library) => Number(library.size ?? 0),
      cell: (library) => (
        <span className="font-mono text-xs text-muted-foreground tabular-nums">
          {formatBytes(library.size, i18n.language)}
        </span>
      ),
    },
    {
      id: 'type',
      header: t('access.libraries.columns.type'),
      cell: (library) => (
        <span className="font-mono text-2xs text-muted-foreground">{library.content_type ?? '—'}</span>
      ),
    },
    {
      id: 'key',
      header: t('access.libraries.columns.key'),
      cell: (library) => (
        <span className="font-mono text-2xs text-subtle-foreground">{library.key ?? '—'}</span>
      ),
    },
    {
      id: 'modified',
      header: t('access.libraries.columns.modified'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (library) => library.last_modified ?? '',
      cell: (library) => (
        <span className="text-muted-foreground">
          {library.last_modified ? formatRelative(new Date(library.last_modified), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <>
      <ResourceListPage<ContractLibrary>
        title={t('access.libraries.title')}
        description={t('access.libraries.subtitle', { tenant: tenantId })}
        meta={<span className="text-2xs text-muted-foreground">{t('access.libraries.scopeNote')}</span>}
        state={{ isPending: libraries.isPending, error: libraries.error, data: asPage(libraries.data) }}
        columns={columns}
        rowKey={(library) => library.key ?? nameOf(library)}
        rowActions={(library) => (
          <span className="inline-flex items-center justify-end gap-1">
            <Button
              variant="ghost"
              size="icon-sm"
              onClick={() => setPreviewing(library)}
              aria-label={t('filePreview.open', { name: nameOf(library) })}
              data-testid="library-preview"
            >
              <EyeIcon />
            </Button>
            <Button
              variant="ghost"
              size="icon-sm"
              onClick={() => void download(library)}
              aria-label={t('access.libraries.download', { name: nameOf(library) })}
              data-testid="library-download"
            >
              <DownloadIcon />
            </Button>
            {/* Supprimer : son PROPRIÉTAIRE (enregistré à l'envoi depuis b445d7b9, dette 59) ou qui porte
                /tenant/admin. La liste ne dit pas qui est propriétaire : le bouton reste actif, et un
                refus revient en 403, dit et traduit (deleteFailureMessage). */}
            <Button
              variant="ghost"
              size="icon-sm"
              className="text-danger-text hover:text-danger-text"
              onClick={() => setRemoving(library)}
              aria-label={t('access.libraries.deleteLabel', { name: nameOf(library) })}
              data-testid="library-delete"
            >
              <Trash2Icon />
            </Button>
          </span>
        )}
        search={{
          placeholder: t('access.libraries.searchPlaceholder'),
          text: (library) => `${nameOf(library)} ${library.content_type ?? ''} ${library.key ?? ''}`,
        }}
        defaultSort={{ columnId: 'modified', direction: 'desc' }}
        pagination={{ mode: 'client', size: 20 }}
        secondaryActions={
          <>
            <input
              ref={input}
              type="file"
              multiple
              className="sr-only"
              aria-label={t('access.libraries.uploadInput')}
              data-testid="library-upload-input"
              onChange={(event) => {
                const selected = Array.from(event.target.files ?? []);
                event.target.value = '';
                if (selected.length > 0) upload.mutate(selected);
              }}
            />
            <Button
              size="sm"
              onClick={() => input.current?.click()}
              disabled={upload.isPending}
              data-testid="library-upload"
            >
              {upload.isPending ? <Spinner /> : <UploadIcon />}
              {t('access.libraries.upload')}
            </Button>
          </>
        }
        empty={{
          title: t('access.libraries.empty.title'),
          description: t('access.libraries.empty.description'),
        }}
        testId="libraries-list"
      />
      <FilePreviewDialog
        tenantId={tenantId}
        file={
          previewing
            ? { name: nameOf(previewing), size: previewing.size, contentType: previewing.content_type }
            : null
        }
        source={previewing ? librarySource(previewing.key ?? '') : null}
        onOpenChange={(open) => {
          if (!open) setPreviewing(null);
        }}
        onDownload={() => {
          if (previewing) void download(previewing);
        }}
        testId="library-preview-dialog"
      />
      <ConfirmDialog
        open={removing !== undefined}
        onOpenChange={(open) => {
          if (!open) setRemoving(undefined);
        }}
        title={t('access.libraries.delete')}
        description={t('access.libraries.confirmDelete', { name: removing ? nameOf(removing) : '' })}
        confirmLabel={t('access.libraries.delete')}
        pending={remove.isPending}
        onConfirm={() => {
          if (removing) remove.mutate(removing, { onSettled: () => setRemoving(undefined) });
        }}
        testId="library-delete-dialog"
      />
    </>
  );
}
