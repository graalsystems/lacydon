// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { DownloadIcon, FolderOpenIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import type { ContractRun } from '@/api/contract';
import { errorDetail, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { bucketsQuery, downloadBucketFile } from '@/features/data/buckets/bucket-api';
import { formatBytes } from '@/features/data/format';
import { saveBlob } from '@/lib/download';
import { locateOutput, runOutputs, type OutputLocation, type RunOutput } from './run-outputs-model';

/**
 * Section « Fichiers produits » de la fiche du run : une ligne par sortie déclarée (nom, type,
 * taille), avec le téléchargement direct (`GET /buckets/{id}/data?download`, `downloadFile`) et le
 * dossier dans l'explorateur du bucket quand la sortie a été publiée sur un bucket du locataire.
 * Rien à afficher (run sans résumé, type qui ne publie rien) : la section n'existe pas.
 */
export function RunOutputsSection({ tenantId, run }: { tenantId: string; run: ContractRun | undefined }) {
  const { t, i18n } = useTranslation();
  const outputs = runOutputs(run);
  const published = outputs.some((output) => output.uri);
  const buckets = useQuery({ ...bucketsQuery(tenantId), enabled: published });
  if (outputs.length === 0) return null;

  const located = (output: RunOutput) =>
    output.uri ? locateOutput(output.uri, buckets.data ?? []) : undefined;

  const download = async (output: RunOutput, where: OutputLocation) => {
    try {
      const blob = await downloadBucketFile(where.bucketId, where.key);
      saveBlob(blob, output.name.split('/').pop() ?? output.name);
    } catch (error) {
      toast.error(t('run.outputs.downloadFailed'), { description: errorDetail(error) });
    }
  };

  const columns: ListColumn<RunOutput>[] = [
    {
      id: 'name',
      header: t('run.outputs.columns.name'),
      sortValue: (output) => output.name,
      cell: (output) => (
        <span className="space-y-0.5">
          <span className="block font-mono text-xs break-all">{output.name}</span>
          {output.uri && !located(output) && (
            <span className="block font-mono text-2xs break-all text-muted-foreground">{output.uri}</span>
          )}
        </span>
      ),
    },
    {
      id: 'kind',
      header: t('run.outputs.columns.kind'),
      sortValue: (output) => output.kind,
      cell: (output) => <span className="text-xs text-muted-foreground">{output.kind}</span>,
    },
    {
      id: 'size',
      header: t('run.outputs.columns.size'),
      align: 'end',
      sortValue: (output) => output.bytes ?? -1,
      cell: (output) => (
        <span className="text-xs tabular-nums">{formatBytes(output.bytes, i18n.language)}</span>
      ),
    },
  ];

  return (
    <ResourceListPage<RunOutput>
      title={t('run.outputs.title')}
      description={t('run.outputs.description')}
      state={{
        isPending: false,
        error: null,
        data: { items: outputs, total: outputs.length, page: 0, size: outputs.length, pages: 1 },
      }}
      columns={columns}
      rowKey={(output) => output.name}
      rowActions={(output) => {
        const where = located(output);
        if (!where) return null;
        return (
          <span className="inline-flex items-center gap-1">
            <Button
              variant="ghost"
              size="sm"
              onClick={() => void download(output, where)}
              aria-label={t('run.outputs.download', { name: output.name })}
            >
              <DownloadIcon />
            </Button>
            <Button variant="ghost" size="sm" asChild>
              <Link
                to="/$tenant/buckets/$bucketId"
                params={{ tenant: tenantId, bucketId: where.bucketId }}
                search={{ tab: 'files', path: where.folder }}
                aria-label={t('run.outputs.browse', { name: output.name })}
                data-testid="run-output-browse"
              >
                <FolderOpenIcon />
              </Link>
            </Button>
          </span>
        );
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      empty={{ title: t('run.outputs.title'), description: t('run.outputs.description') }}
      testId="run-outputs"
    />
  );
}
