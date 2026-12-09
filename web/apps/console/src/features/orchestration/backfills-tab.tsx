// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { HistoryIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  cancelBackfill,
  createBackfill,
  cronOf,
  type BackfillKind,
  type ContractBackfill,
  type ContractSchedule,
} from '@/api/contract';
import { backfillsQuery, infrastructuresQuery, queryKeys } from '@/api/queries';
import {
  asPage,
  Can,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  StatusBadge,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { formatRelative } from '@/lib/format';
import {
  backfillDefaults,
  backfillFields,
  backfillProgress,
  backfillSchema,
  backfillStatus,
  toBackfillPayload,
} from './orchestration-forms';

/**
 * Onglet « Backfills » du détail d'un job ou d'un workflow planifié (2026-10-10) : la liste
 * (`findJobBackfills` / `findWorkflowBackfills`), la création (début, fin, parallélisme), la
 * progression (relue toutes les 5 s tant qu'un backfill tourne) et l'annulation. Le droit exigé par
 * le backend est `/run/create` sur la cible ou son projet (`BackfillManager`).
 *
 * Sans planification cron, il n'y a rien à rejouer : l'onglet le dit, sans appel.
 */
export function BackfillsTab({
  tenantId,
  kind,
  targetId,
  schedule,
}: {
  tenantId: string;
  kind: BackfillKind;
  targetId: string;
  schedule: ContractSchedule | { type?: string } | undefined;
}) {
  const { t } = useTranslation();
  const cron = cronOf(schedule);
  if (!cron) {
    return (
      <ResourceState
        kind="empty"
        title={t('orchestration.backfills.notCron')}
        description={t('orchestration.backfills.notCronHelp')}
      />
    );
  }
  return (
    <BackfillList tenantId={tenantId} kind={kind} targetId={targetId} cron={cron.cron_expression ?? ''} />
  );
}

function BackfillList({
  tenantId,
  kind,
  targetId,
  cron,
}: {
  tenantId: string;
  kind: BackfillKind;
  targetId: string;
  cron: string;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const backfills = useQuery(backfillsQuery(tenantId, kind, targetId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const [open, setOpen] = useState(false);
  const resource = { type: kind, id: targetId };
  const now = new Date();
  const refresh = () =>
    queryClient.invalidateQueries({ queryKey: queryKeys.backfills(tenantId, kind, targetId) });

  const create = useMutation({
    mutationFn: (payload: unknown) => createBackfill(kind, targetId, toBackfillPayload(payload as never)),
    onSuccess: async (created) => {
      toast.success(t('orchestration.backfills.created', { total: created?.total ?? 0 }));
      setOpen(false);
      await refresh();
    },
  });

  const cancel = useMutation({
    mutationFn: (backfillId: string) => cancelBackfill(kind, targetId, backfillId),
    onSuccess: async () => {
      toast.success(t('orchestration.backfills.cancelled'));
      await refresh();
    },
    onError: () => toast.error(t('orchestration.backfills.cancelFailed')),
  });

  const date = (value: string | undefined) =>
    value
      ? new Intl.DateTimeFormat(i18n.language, { dateStyle: 'short', timeStyle: 'short' }).format(
          new Date(value),
        )
      : '—';

  const columns: ListColumn<ContractBackfill>[] = [
    {
      id: 'period',
      header: t('orchestration.backfills.columns.period'),
      sortValue: (row) => row.start ?? '',
      cell: (row) => (
        <span className="font-mono text-xs tabular-nums">
          {date(row.start)} → {date(row.end)}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('orchestration.backfills.columns.status'),
      sortValue: (row) => row.status ?? '',
      cell: (row) => (
        <span className="inline-flex items-center gap-2">
          <StatusBadge status={backfillStatus(row)} />
          <span className="text-2xs text-muted-foreground">
            {t(`orchestration.backfills.statuses.${row.status ?? 'running'}`, {
              defaultValue: row.status ?? '',
            })}
          </span>
        </span>
      ),
    },
    {
      id: 'progress',
      header: t('orchestration.backfills.columns.progress'),
      sortValue: (row) => backfillProgress(row).percent,
      cell: (row) => <Progress backfill={row} />,
    },
    {
      id: 'parallel',
      header: t('orchestration.backfills.columns.parallel'),
      align: 'end',
      sortValue: (row) => row.max_parallel ?? 1,
      cell: (row) => <span className="font-mono text-xs tabular-nums">{row.max_parallel ?? 1}</span>,
    },
    {
      id: 'createdBy',
      header: t('orchestration.backfills.columns.createdBy'),
      sortValue: (row) => row.created_by ?? '',
      cell: (row) => <span className="text-muted-foreground">{row.created_by ?? '—'}</span>,
    },
    {
      id: 'created',
      header: t('orchestration.backfills.columns.created'),
      align: 'end',
      sortValue: (row) => row.created ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.created ? formatRelative(new Date(row.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  const infrastructureOptions = usableInfrastructures(infrastructures.data).map((item) => ({
    value: item.id,
    label: item.detail ? `${item.name} · ${item.detail}` : item.name,
  }));

  return (
    <>
      <ResourceListPage<ContractBackfill>
        title={t('orchestration.backfills.title')}
        description={t('orchestration.backfills.description')}
        state={{ isPending: backfills.isPending, error: backfills.error, data: asPage(backfills.data) }}
        columns={columns}
        rowKey={(row) => row.id ?? ''}
        rowActions={(row) =>
          row.status === 'running' && row.id ? (
            <Can permission="/run/create" resource={resource} mode="disable">
              <Button
                variant="ghost"
                size="sm"
                disabled={cancel.isPending}
                onClick={() => cancel.mutate(row.id!)}
                data-testid={`backfill-cancel-${row.id}`}
              >
                <XIcon />
                {t('orchestration.backfills.cancel')}
              </Button>
            </Can>
          ) : null
        }
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        pagination={{ mode: 'client', size: 10 }}
        primaryAction={{
          label: t('orchestration.backfills.create'),
          icon: HistoryIcon,
          onClick: () => setOpen(true),
          permission: '/run/create',
          resource,
        }}
        empty={{
          title: t('orchestration.backfills.empty'),
          description: t('orchestration.backfills.emptyHelp'),
        }}
        testId={`${kind}-backfills`}
      />
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent data-testid="backfill-dialog">
          <DialogHeader>
            <DialogTitle>{t('orchestration.backfills.createTitle')}</DialogTitle>
            <DialogDescription>{t('orchestration.backfills.createDescription', { cron })}</DialogDescription>
          </DialogHeader>
          {open && (
            <ResourceForm
              mode="create"
              schema={backfillSchema(t)}
              fields={backfillFields(t, infrastructureOptions)}
              initialValues={backfillDefaults()}
              submitLabel={t('orchestration.backfills.submit')}
              onCancel={() => setOpen(false)}
              onCreate={(payload) => create.mutateAsync(payload)}
              testId="backfill-form"
            />
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}

/** Avancement d'un backfill : barre (piste et remplissage de la même teinte) ET texte, jamais la couleur seule. */
function Progress({ backfill }: { backfill: ContractBackfill }) {
  const { t } = useTranslation();
  const { done, total, percent } = backfillProgress(backfill);
  return (
    <div className="min-w-44 space-y-1" data-testid={`backfill-progress-${backfill.id ?? ''}`}>
      <div
        className="h-1.5 overflow-hidden rounded-full bg-info-subtle"
        role="progressbar"
        aria-valuemin={0}
        aria-valuemax={total}
        aria-valuenow={done}
        aria-label={t('orchestration.backfills.progress', { done, total })}
      >
        <div className="h-full rounded-full bg-info" style={{ width: `${percent}%` }} />
      </div>
      <p className="text-2xs text-muted-foreground tabular-nums">
        {t('orchestration.backfills.progress', { done, total })} ·{' '}
        {t('orchestration.backfills.progressDetail', {
          succeeded: backfill.succeeded ?? 0,
          failed: backfill.failed ?? 0,
          launched: backfill.launched ?? 0,
          pending: backfill.pending ?? 0,
        })}
      </p>
    </div>
  );
}
