// SPDX-License-Identifier: Apache-2.0
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { CheckIcon, CopyIcon, PlusIcon, ShieldCheckIcon, TrashIcon, TriangleAlertIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  setJobNotifications,
  type ContractJob,
  type ContractNotificationDelivery,
  type ContractAlertNotifications,
} from '@/api/contract';
import { jobNotificationDeliveriesQuery, queryKeys } from '@/api/queries';
import {
  asPage,
  Can,
  ResourceForm,
  ResourceListPage,
  StatusBadge,
  type ListColumn,
  type RunStatus,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { formatRelative } from '@/lib/format';
import {
  alertDefaults,
  alertFields,
  alertRows,
  alertSchema,
  alertTarget,
  isWebhook,
  revealedSecrets,
  toAlert,
  VERIFY_SNIPPET,
  withAdded,
  withRemoved,
  type AlertRow,
  type RevealedSecret,
} from './job-alerts-model';

/**
 * Onglet **Alertes** d'un job (chantier P2 « alertes produit », 2026-10-19) : l'éditeur des
 * notifications (JSON Patch `add /notifications` sur le contrat existant), l'affichage UNIQUE du
 * secret de signature d'un webhook nouveau, et les derniers envois (`findJobNotificationDeliveries`).
 *
 * Le secret ne vit que dans l'état local de cet onglet : la réponse du PATCH n'entre pas dans le
 * cache (la requête du job est invalidée, et la relecture ne le porte plus).
 */
export function JobAlertsTab({
  tenantId,
  jobId,
  job,
}: {
  tenantId: string;
  jobId: string;
  job: ContractJob | undefined;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [adding, setAdding] = useState(false);
  const [revealed, setRevealed] = useState<RevealedSecret[]>([]);
  const resource = { type: 'job', id: jobId };
  const rows = alertRows(job?.notifications);

  const save = async (next: ContractAlertNotifications, message: string) => {
    const updated = await setJobNotifications(jobId, next);
    const secrets = revealedSecrets(updated.notifications);
    await queryClient.invalidateQueries({ queryKey: queryKeys.job(tenantId, jobId) });
    toast.success(message);
    if (secrets.length > 0) setRevealed(secrets);
  };

  const remove = async (row: AlertRow) => {
    try {
      await save(withRemoved(job?.notifications, row.event, row.index), t('alerts.removed'));
    } catch {
      toast.error(t('alerts.removeFailed'));
    }
  };

  const columns: ListColumn<AlertRow>[] = [
    {
      id: 'event',
      header: t('alerts.columns.event'),
      sortValue: (row) => row.event,
      cell: (row) => <span className="text-foreground">{t(`alerts.events.${row.event}`)}</span>,
    },
    {
      id: 'type',
      header: t('alerts.columns.type'),
      cell: (row) =>
        row.notification.type === 'webhook' ||
        row.notification.type === 'mail' ||
        row.notification.type === 'eventhub'
          ? t(`alerts.types.${row.notification.type}`)
          : t('alerts.types.other', { type: row.notification.type }),
    },
    {
      id: 'target',
      header: t('alerts.columns.target'),
      cell: (row) => (
        <span className="font-mono text-xs break-all">{alertTarget(row.notification) || '—'}</span>
      ),
    },
    {
      id: 'signature',
      header: t('alerts.columns.signature'),
      cell: (row) =>
        isWebhook(row.notification) ? (
          row.notification.id ? (
            <span className="inline-flex items-center gap-1 text-success-text" data-testid="alert-signed">
              <ShieldCheckIcon className="size-3.5" aria-hidden />
              {t('alerts.signed')}
            </span>
          ) : (
            <span className="text-muted-foreground">{t('alerts.unsigned')}</span>
          )
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'logTail',
      header: t('alerts.columns.logTail'),
      cell: (row) =>
        isWebhook(row.notification) && row.notification.include_log_tail
          ? t('alerts.logTailOn')
          : t('alerts.logTailOff'),
    },
  ];

  const fields = alertFields(t);

  return (
    <div className="space-y-8">
      <ResourceListPage
        title={t('alerts.title')}
        description={t('alerts.description')}
        state={{ isPending: false, data: asPage(rows) }}
        columns={columns}
        rowKey={(row) => row.key}
        rowActions={(row) => (
          <Can permission="/job/update" resource={resource} mode="disable">
            <Button
              variant="ghost"
              size="sm"
              onClick={() => void remove(row)}
              aria-label={t('alerts.removeLabel', { target: alertTarget(row.notification) })}
              data-testid="alert-remove"
            >
              <TrashIcon />
              {t('alerts.remove')}
            </Button>
          </Can>
        )}
        primaryAction={{
          label: t('alerts.add'),
          icon: PlusIcon,
          onClick: () => setAdding(true),
          permission: '/job/update',
          resource,
        }}
        empty={{ title: t('alerts.empty'), description: t('alerts.emptyHelp') }}
        pagination={{ mode: 'client', size: 20 }}
        testId="job-alerts"
      />

      <DeliveriesList tenantId={tenantId} jobId={jobId} />

      <Dialog open={adding} onOpenChange={setAdding}>
        <DialogContent data-testid="alert-dialog" className="sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>{t('alerts.addTitle')}</DialogTitle>
            <DialogDescription>{t('alerts.addDescription')}</DialogDescription>
          </DialogHeader>
          {adding && (
            <ResourceForm
              mode="create"
              schema={alertSchema(t)}
              fields={fields}
              initialValues={alertDefaults()}
              submitLabel={t('alerts.add')}
              onCancel={() => setAdding(false)}
              onCreate={async (payload) => {
                const { event, notification } = toAlert(payload as Record<string, unknown>);
                await save(withAdded(job?.notifications, event, notification), t('alerts.saved'));
                setAdding(false);
              }}
              permission={{ permission: '/job/update', resource }}
              testId="alert-form"
            />
          )}
        </DialogContent>
      </Dialog>

      <RevealedSecretsDialog revealed={revealed} onDone={() => setRevealed([])} />
    </div>
  );
}

/**
 * Les secrets de signature que la réponse d'une écriture vient de rendre, montrés UNE fois. Partagé avec
 * l'éditeur de workflow, dont les notifications portent les mêmes webhooks signés.
 */
export function RevealedSecretsDialog({
  revealed,
  onDone,
}: {
  revealed: readonly RevealedSecret[];
  onDone: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Dialog open={revealed.length > 0} onOpenChange={(open) => !open && onDone()}>
      <DialogContent data-testid="alert-secret-dialog" className="sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{t('alerts.secret.title')}</DialogTitle>
          <DialogDescription>{t('alerts.secret.description')}</DialogDescription>
        </DialogHeader>
        <div className="space-y-4">
          {revealed.map((item) => (
            <SecretOnce key={item.id} item={item} />
          ))}
          <CodeBlock code={VERIFY_SNIPPET} label={t('alerts.secret.verify')} wrap />
        </div>
        <div className="flex justify-end">
          <Button onClick={onDone} data-testid="alert-secret-done">
            {t('alerts.secret.done')}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  );
}

/** Le secret d'un webhook, en clair UNE fois, avec le bouton Copier et l'avertissement. */
function SecretOnce({ item }: { item: RevealedSecret }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(item.secret);
      setCopied(true);
      toast.success(t('alerts.secret.copied'));
    } catch {
      toast.error(t('alerts.secret.copyFailed'));
    }
  };
  return (
    <div className="space-y-2" data-testid="alert-secret">
      <p className="font-mono text-xs break-all text-muted-foreground">
        {alertTarget({ type: 'webhook', url: item.url })}
      </p>
      <div className="flex items-center gap-2 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2">
        <code
          className="min-w-0 flex-1 font-mono text-xs break-all text-foreground"
          data-testid="alert-secret-value"
        >
          {item.secret}
        </code>
        <Button
          type="button"
          variant="outline"
          size="sm"
          onClick={() => void copy()}
          data-testid="alert-secret-copy"
        >
          {copied ? <CheckIcon className="text-success" /> : <CopyIcon />}
          {t('alerts.secret.copy')}
        </Button>
      </div>
      <p className="flex items-center gap-1.5 text-2xs text-warning-text">
        <TriangleAlertIcon className="size-3.5" aria-hidden />
        {t('alerts.secret.once')}
      </p>
    </div>
  );
}

const OUTCOME_STATUS: Record<string, RunStatus> = {
  delivered: 'succeeded',
  failed: 'failed',
  blocked: 'skipped',
};

function DeliveriesList({ tenantId, jobId }: { tenantId: string; jobId: string }) {
  const { t, i18n } = useTranslation();
  const deliveries = useQuery(jobNotificationDeliveriesQuery(tenantId, jobId));
  const now = new Date();
  const outcome = (value: string | undefined) =>
    value === 'delivered' || value === 'failed' || value === 'blocked'
      ? t(`alerts.deliveries.outcomes.${value}`)
      : (value ?? '—');

  const columns: ListColumn<ContractNotificationDelivery>[] = [
    {
      id: 'at',
      header: t('alerts.deliveries.columns.at'),
      sortValue: (row) => row.created ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.created ? formatRelative(new Date(row.created), now, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'event',
      header: t('alerts.deliveries.columns.event'),
      cell: (row) => <span className="font-mono text-xs">{row.event ?? '—'}</span>,
    },
    {
      id: 'type',
      header: t('alerts.deliveries.columns.type'),
      cell: (row) =>
        row.type === 'webhook' || row.type === 'mail' || row.type === 'eventhub'
          ? t(`alerts.types.${row.type}`)
          : (row.type ?? '—'),
    },
    {
      id: 'outcome',
      header: t('alerts.deliveries.columns.outcome'),
      cell: (row) => (
        <span className="inline-flex items-center gap-2" data-outcome={row.outcome}>
          <StatusBadge status={OUTCOME_STATUS[row.outcome ?? ''] ?? 'skipped'} />
          <span className="text-muted-foreground">{outcome(row.outcome)}</span>
        </span>
      ),
    },
    {
      id: 'attempts',
      header: t('alerts.deliveries.columns.attempts'),
      align: 'end',
      cell: (row) => <span className="font-mono text-xs tabular-nums">{row.attempts ?? 1}</span>,
    },
    {
      id: 'detail',
      header: t('alerts.deliveries.columns.detail'),
      cell: (row) => (
        <span className="font-mono text-xs text-muted-foreground">
          {row.status_code ? t('alerts.deliveries.http', { code: row.status_code }) : (row.error ?? '—')}
        </span>
      ),
    },
    {
      id: 'destination',
      header: t('alerts.deliveries.columns.destination'),
      cell: (row) => <span className="font-mono text-xs break-all">{row.destination ?? '—'}</span>,
    },
  ];

  return (
    <ResourceListPage
      title={t('alerts.deliveries.title')}
      description={t('alerts.deliveries.description')}
      state={{ isPending: deliveries.isPending, error: deliveries.error, data: asPage(deliveries.data) }}
      columns={columns}
      rowKey={(row) => row.id ?? ''}
      defaultSort={{ columnId: 'at', direction: 'desc' }}
      pagination={{ mode: 'client', size: 10 }}
      empty={{ title: t('alerts.deliveries.empty'), description: t('alerts.deliveries.emptyHelp') }}
      testId="job-alert-deliveries"
    />
  );
}
