// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { errorDetail, ResourceState, usePermission } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Checkbox } from '@/components/ui/checkbox';
import { Input } from '@/components/ui/input';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatDuration, formatNumber } from '@/lib/format';
import { formatBytes, formatDate } from '../format';
import {
  cancelTableMaintenance,
  MAINTENANCE_OPERATIONS,
  MIN_RETENTION_DAYS,
  requestTableMaintenance,
  tableMaintenancesQuery,
  type MaintenanceOperation,
  type TableMaintenance,
  type TableMaintenanceMeasure,
  type TablePath,
} from './catalog-api';

/**
 * Maintenance of a lake table (ADR 0135): ask for it (merge needs `/catalog/edit`, what destroys needs
 * `/catalog/delete`, with a confirmation), and follow the last ones. Nothing is shown where the function is switched
 * off (501) or the caller may not read it (403).
 */
export function TableMaintenanceBlock({
  tenantId,
  path,
  tableId,
}: {
  tenantId: string;
  path: TablePath;
  tableId: string | undefined;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const list = useQuery(tableMaintenancesQuery(tenantId, path));
  const resource = { type: 'catalog', id: tableId ?? path.table };
  const mayEdit = usePermission('/catalog/edit', resource).allowed;
  const mayDelete = usePermission('/catalog/delete', resource).allowed;
  const [selected, setSelected] = useState<ReadonlySet<MaintenanceOperation>>(new Set());
  const [retention, setRetention] = useState(String(MIN_RETENTION_DAYS));
  const [mergeBelow, setMergeBelow] = useState('');
  const [confirm, setConfirm] = useState(false);
  const refresh = () =>
    queryClient.invalidateQueries({ queryKey: tableMaintenancesQuery(tenantId, path).queryKey });

  const request = useMutation({
    mutationFn: () => {
      const operations = MAINTENANCE_OPERATIONS.filter((operation) => selected.has(operation));
      return requestTableMaintenance(path, {
        operations,
        ...(operations.some((operation) => operation !== 'optimize')
          ? { retention_days: Number(retention) }
          : {}),
        ...(selected.has('optimize') && mergeBelow ? { merge_below_mb: Number(mergeBelow) } : {}),
      });
    },
    onSuccess: () => {
      toast.success(t('catalogTable.maintenance.queued'));
      setSelected(new Set());
    },
    onError: (error) =>
      toast.error(
        t('catalogTable.maintenance.requestFailed', {
          detail: errorDetail(error) ?? t('data.common.unknownDetail'),
        }),
      ),
    onSettled: () => {
      setConfirm(false);
      return refresh();
    },
  });
  const cancel = useMutation({
    mutationFn: (id: string) => cancelTableMaintenance(path, id),
    onError: (error) =>
      toast.error(
        t('catalogTable.maintenance.cancelFailed', {
          detail: errorDetail(error) ?? t('data.common.unknownDetail'),
        }),
      ),
    onSettled: refresh,
  });

  if (list.isPending) return null;
  if (list.error instanceof ApiError && (list.error.status === 501 || list.error.status === 403)) return null;

  const destructive = [...selected].some((operation) => operation !== 'optimize');
  const days = Number(retention);
  const size = Number(mergeBelow);
  const valid =
    selected.size > 0 &&
    (!destructive || (Number.isInteger(days) && days >= MIN_RETENTION_DAYS)) &&
    (!selected.has('optimize') || mergeBelow === '' || (Number.isInteger(size) && size >= 1 && size <= 1024));
  const active = list.data?.some((m) => m.state === 'queued' || m.state === 'running') ?? false;
  const toggle = (operation: MaintenanceOperation, on: boolean) =>
    setSelected((current) => {
      const next = new Set(current);
      if (on) next.add(operation);
      else next.delete(operation);
      return next;
    });

  return (
    <section className="space-y-4 px-6 pb-6" data-testid="table-maintenance">
      <div>
        <h2 className="text-caption text-muted-foreground uppercase">
          {t('catalogTable.maintenance.title')}
        </h2>
        <p className="pt-1 text-control text-muted-foreground">{t('catalogTable.maintenance.help')}</p>
      </div>
      {list.error ? (
        <ResourceState kind="error" detail={errorDetail(list.error)} />
      ) : (
        <>
          {(mayEdit || mayDelete) && (
            <div className="space-y-3">
              <div className="flex flex-wrap gap-4">
                {MAINTENANCE_OPERATIONS.map((operation) => (
                  <label key={operation} className="inline-flex items-center gap-2 text-control">
                    <Checkbox
                      checked={selected.has(operation)}
                      disabled={operation === 'optimize' ? !mayEdit : !mayDelete}
                      onCheckedChange={(on) => toggle(operation, on === true)}
                      data-testid={`table-maintenance-${operation}`}
                    />
                    {t(`catalogTable.maintenance.operations.${operation}`)}
                  </label>
                ))}
              </div>
              <div className="flex flex-wrap items-end gap-4">
                {selected.has('optimize') && (
                  <label className="space-y-1 text-control">
                    <span className="block">{t('catalogTable.maintenance.mergeBelow')}</span>
                    <Input
                      type="number"
                      min={1}
                      max={1024}
                      value={mergeBelow}
                      onChange={(event) => setMergeBelow(event.target.value)}
                      data-testid="table-maintenance-merge-below"
                    />
                    <span className="block text-2xs text-muted-foreground">
                      {t('catalogTable.maintenance.mergeBelowHelp')}
                    </span>
                  </label>
                )}
                {destructive && (
                  <label className="space-y-1 text-control">
                    <span className="block">{t('catalogTable.maintenance.retention')}</span>
                    <Input
                      type="number"
                      min={MIN_RETENTION_DAYS}
                      value={retention}
                      onChange={(event) => setRetention(event.target.value)}
                      data-testid="table-maintenance-retention"
                    />
                    <span className="block text-2xs text-muted-foreground">
                      {t('catalogTable.maintenance.retentionHelp', { min: MIN_RETENTION_DAYS })}
                    </span>
                  </label>
                )}
                <Button
                  disabled={!valid || active || request.isPending}
                  onClick={() => (destructive ? setConfirm(true) : request.mutate())}
                  data-testid="table-maintenance-run"
                >
                  {t('catalogTable.maintenance.run')}
                </Button>
              </div>
            </div>
          )}
          {list.data?.length ? (
            <ul className="divide-y rounded-xl border">
              {list.data.map((maintenance) => (
                <MaintenanceRow
                  key={maintenance.id}
                  maintenance={maintenance}
                  cancelling={cancel.isPending}
                  onCancel={
                    maintenance.state === 'queued' &&
                    ((maintenance.operations ?? []).includes('optimize') ? mayEdit : true) &&
                    ((maintenance.operations ?? []).some((o) => o !== 'optimize') ? mayDelete : true)
                      ? () => cancel.mutate(maintenance.id ?? '')
                      : undefined
                  }
                />
              ))}
            </ul>
          ) : (
            <p className="text-control text-muted-foreground" data-testid="table-maintenance-none">
              {t('catalogTable.maintenance.none')}
            </p>
          )}
        </>
      )}
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('catalogTable.maintenance.confirm.title')}
        description={t('catalogTable.maintenance.confirm.description', { days })}
        confirmLabel={t('catalogTable.maintenance.run')}
        pending={request.isPending}
        onConfirm={() => request.mutate()}
        testId="table-maintenance-confirm"
      />
    </section>
  );
}

const STATE_VARIANTS = {
  queued: 'secondary',
  running: 'info',
  succeeded: 'success',
  failed: 'destructive',
  cancelled: 'secondary',
} as const;

function MaintenanceRow({
  maintenance,
  onCancel,
  cancelling,
}: {
  maintenance: TableMaintenance;
  onCancel: (() => void) | undefined;
  cancelling: boolean;
}) {
  const { t, i18n } = useTranslation();
  const state = maintenance.state ?? 'queued';
  const operations = (maintenance.operations ?? []).map((operation) => {
    const known = MAINTENANCE_OPERATIONS.find((candidate) => candidate === operation);
    return known ? t(`catalogTable.maintenance.operations.${known}`) : operation;
  });
  return (
    <li className="space-y-2 px-4 py-3" data-testid="table-maintenance-row">
      <div className="flex flex-wrap items-center gap-2 text-control">
        <Badge variant={STATE_VARIANTS[state]}>{t(`catalogTable.maintenance.state.${state}`)}</Badge>
        <span>{operations.join(', ')}</span>
        <span className="text-2xs text-muted-foreground">
          {[
            formatDate(maintenance.requested_at, i18n.language),
            maintenance.requested_by &&
              t('catalogTable.maintenance.askedBy', { by: maintenance.requested_by }),
            maintenance.duration_ms !== undefined &&
              t('catalogTable.maintenance.duration', {
                duration: formatDuration(maintenance.duration_ms / 1000, i18n.language),
              }),
          ]
            .filter(Boolean)
            .join(' · ')}
        </span>
        {onCancel && (
          <Button
            variant="outline"
            size="sm"
            className="ml-auto"
            disabled={cancelling}
            onClick={onCancel}
            data-testid="table-maintenance-cancel"
          >
            {t('catalogTable.maintenance.cancel')}
          </Button>
        )}
      </div>
      {maintenance.waiting_for_engine && state === 'queued' && (
        <p className="text-2xs text-muted-foreground">{t('catalogTable.maintenance.waiting')}</p>
      )}
      {maintenance.error && <p className="text-2xs text-danger-text">{maintenance.error}</p>}
      {maintenance.before && <Measures before={maintenance.before} after={maintenance.after} />}
    </li>
  );
}

/** Before → after, one figure per measure. */
function Measures({
  before,
  after,
}: {
  before: TableMaintenanceMeasure;
  after: TableMaintenanceMeasure | undefined;
}) {
  const { t, i18n } = useTranslation();
  const count = (value: number | undefined) => formatNumber(value ?? 0, i18n.language);
  const bytes = (value: number | undefined) => formatBytes(value, i18n.language);
  const measures = [
    ['files', 'data_files', count],
    ['averageSize', 'average_file_size_bytes', bytes],
    ['totalSize', 'total_size_bytes', bytes],
    ['snapshots', 'snapshots', count],
  ] as const;
  return (
    <dl className="grid gap-x-6 gap-y-1 text-2xs sm:grid-cols-4">
      {measures.map(([label, key, format]) => (
        <div key={key}>
          <dt className="text-muted-foreground">{t(`catalogTable.maintenance.measure.${label}`)}</dt>
          <dd className="font-mono tabular-nums">
            {format(before[key])}
            {after && ` → ${format(after[key])}`}
          </dd>
        </div>
      ))}
    </dl>
  );
}
