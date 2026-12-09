// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { RefreshCwIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Can, classifyError, errorDetail } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { formatRelative } from '@/lib/format';
import {
  catalogKeys,
  layerSynchronizationQuery,
  synchronizeLayer,
  type CatalogSynchronization,
  type SyncStatus,
} from './catalog-api';

/**
 * Synchronisation d'un catalogue (la couche `iceberg`) avec le catalogue Iceberg du moteur
 * (2026-10-19) : `GET` / `POST /layers/{layer}/synchronization`. Un 501 (pas de catalogue Iceberg)
 * se dit en ton neutre et retire le bouton ; une synchronisation en cours ou en file est relue
 * toutes les 3 s (`layerSynchronizationQuery`).
 */
const STATUS_VARIANTS: Record<SyncStatus, 'success' | 'info' | 'scheduled' | 'destructive' | 'secondary'> = {
  completed: 'success',
  running: 'info',
  queued: 'scheduled',
  failed: 'destructive',
  never: 'secondary',
  disabled: 'secondary',
};

export function LayerSynchronization({
  tenantId,
  layer,
  layerId,
}: {
  tenantId: string;
  layer: string;
  layerId: string | undefined;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const query = layerSynchronizationQuery(tenantId, layer);
  const sync = useQuery(query);
  const run = useMutation({
    mutationFn: () => synchronizeLayer(layer),
    onSuccess: async (result: CatalogSynchronization) => {
      queryClient.setQueryData(query.queryKey, result);
      if (result.status === 'failed')
        toast.error(t('catalogTable.sync.failed', { detail: result.error ?? '' }));
      else if (result.status === 'queued') toast.info(t('catalogTable.sync.queued'));
      else
        toast.success(
          t('catalogTable.sync.done', {
            created: result.tables_created ?? 0,
            dropped: result.tables_dropped ?? 0,
          }),
        );
      await queryClient.invalidateQueries({
        queryKey: catalogKeys.children(tenantId, { level: 'layer', layer }),
      });
      await queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) });
    },
    onError: (error) =>
      classifyError(error) === 'unavailable'
        ? toast.info(t('catalogTable.sync.unavailable'))
        : toast.error(t('catalogTable.sync.failed', { detail: errorDetail(error) ?? '' })),
  });

  const unavailable = sync.error !== null && classifyError(sync.error) === 'unavailable';
  const data = sync.data;
  const status: SyncStatus = unavailable ? 'disabled' : (data?.status ?? 'never');
  const when = data?.finished ?? data?.started;
  return (
    <section
      className="mx-6 mt-5 flex flex-wrap items-center justify-between gap-3 rounded-xl border bg-surface-1 px-4 py-3"
      aria-label={t('catalogTable.sync.title')}
      data-testid="catalog-sync"
      data-status={status}
    >
      <div className="min-w-0 space-y-1">
        <p className="flex items-center gap-2 text-control font-medium text-foreground">
          {t('catalogTable.sync.title')}
          <Badge variant={STATUS_VARIANTS[status]}>{t(`catalogTable.sync.statuses.${status}`)}</Badge>
        </p>
        <p className="text-2xs text-muted-foreground" data-testid="catalog-sync-detail">
          {unavailable
            ? t('catalogTable.sync.unavailable')
            : sync.isPending
              ? t('catalogTable.sync.loading')
              : sync.error
                ? (errorDetail(sync.error) ?? t('patterns.states.error.title'))
                : data && status !== 'never'
                  ? t('catalogTable.sync.summary', {
                      when: when ? formatRelative(new Date(when), new Date(), i18n.language) : '—',
                      trigger: t(`catalogTable.sync.triggers.${data.trigger ?? 'manual'}`),
                      seen: data.tables_seen ?? 0,
                      created: data.tables_created ?? 0,
                      updated: data.tables_updated ?? 0,
                      dropped: data.tables_dropped ?? 0,
                    })
                  : t('catalogTable.sync.never')}
          {data?.truncated && ` ${t('catalogTable.sync.truncated')}`}
        </p>
        {data?.status === 'failed' && data.error && (
          <p className="font-mono text-2xs text-danger-text">{data.error}</p>
        )}
      </div>
      {!unavailable && (
        <Can permission="/catalog/edit" resource={{ type: 'catalog', id: layerId ?? layer }} mode="disable">
          <Button
            variant="outline"
            size="sm"
            onClick={() => run.mutate()}
            disabled={run.isPending || status === 'running' || status === 'queued'}
            data-testid="catalog-sync-run"
          >
            {run.isPending ? <Spinner /> : <RefreshCwIcon />}
            {t('catalogTable.sync.run')}
          </Button>
        </Can>
      )}
    </section>
  );
}
