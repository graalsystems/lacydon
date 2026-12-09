// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { ResourceDetailPage, ResourceForm, type DetailTab } from '@/components/patterns';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { QUOTA_TABS, type QuotaTab } from '../shared/tabs';
import { UsageMeter } from '../shared/usage-meter';
import { quotaIncreaseFields, quotaIncreaseSchema, toQuotaTicketPayload } from '../tickets/ticket-forms';
import { createTicket, ticketKeys, ticketsQuery, type TicketInput } from '../tickets/tickets-api';
import { quotaQuery, type ContractQuota } from './quotas-api';
import { QuotaScope } from './quota-scope';

/**
 * Détail d'un quota : compteur, limite, et les demandes d'augmentation en cours (tickets `quota`
 * dont `scope` est la clé). L'onglet « Demander plus » ouvre un ticket : un quota ne s'édite pas
 * depuis la console (le contrat n'a ni `POST` ni `PATCH` sur `/quotas`).
 */
export function QuotaDetailPage({
  tenantId,
  quotaKey,
  tab,
  onTabChange,
}: {
  tenantId: string;
  quotaKey: string;
  tab: QuotaTab;
  onTabChange: (tab: QuotaTab) => void;
}) {
  const { t } = useTranslation();
  const quota = useQuery(quotaQuery(tenantId, quotaKey));
  const name = quota.data?.name ?? quotaKey;

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.quotas.detail.tabs.summary'),
      content: () => (quota.data ? <SummaryTab tenantId={tenantId} quota={quota.data} /> : null),
    },
    {
      id: 'increase',
      label: t('admin.quotas.detail.tabs.increase'),
      content: () => (quota.data ? <IncreaseTab tenantId={tenantId} quota={quota.data} /> : null),
    },
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={<span className="font-mono">{quotaKey}</span>}
      backTo={adminHref.quotas(tenantId)}
      backLabel={t('admin.quotas.title')}
      state={{
        isPending: quota.isPending,
        error: quota.error,
        found: !quota.isSuccess || Boolean(quota.data?.key),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(QUOTA_TABS.parse(next))}
      testId="quota-detail"
    />
  );
}

function SummaryTab({ tenantId, quota }: { tenantId: string; quota: ContractQuota }) {
  const { t, i18n } = useTranslation();
  const tickets = useQuery(ticketsQuery(tenantId));
  const pending = (tickets.data ?? []).filter(
    (ticket) =>
      ticket.status === 'OPEN' && ticket.details?.type === 'quota' && ticket.details.scope === quota.key,
  );
  const now = new Date();
  return (
    <div className="max-w-3xl space-y-6">
      <UsageMeter
        label={t('admin.quotas.meterLabel', { name: quota.name ?? quota.key ?? '' })}
        current={quota.current ?? 0}
        limit={quota.limit ?? 0}
        testId="quota-detail-meter"
      />
      <DefinitionList testId="quota-summary">
        <DefinitionRow label={t('admin.quotas.columns.description')}>
          <span className="text-muted-foreground">{quota.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('admin.quotas.fields.level')}>{quota.level ?? '—'}</DefinitionRow>
        <DefinitionRow label={t('admin.quotas.columns.scope')}>
          <QuotaScope scope={quota.scope} />
        </DefinitionRow>
        <DefinitionRow label={t('admin.quotas.fields.sku')}>
          <span className="font-mono text-xs">{quota.sku ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('admin.common.updated')}>
          <span className="text-muted-foreground">
            {quota.updated ? formatRelative(new Date(quota.updated), now, i18n.language) : '—'}
          </span>
        </DefinitionRow>
      </DefinitionList>
      <section className="space-y-2" data-testid="quota-pending">
        <h3 className="text-sm font-medium text-foreground">{t('admin.quotas.detail.pending')}</h3>
        {pending.length === 0 ? (
          <p className="text-control text-muted-foreground">{t('admin.quotas.detail.noPending')}</p>
        ) : (
          <ul className="space-y-1 text-control">
            {pending.map((ticket) => (
              <li key={ticket.id}>
                <Link
                  to={adminHref.ticket(tenantId, ticket.id ?? '')}
                  className="text-primary-text hover:underline"
                >
                  {ticket.title}
                </Link>
                <span className="text-muted-foreground">
                  {' '}
                  — {ticket.created ? formatRelative(new Date(ticket.created), now, i18n.language) : ''}
                </span>
              </li>
            ))}
          </ul>
        )}
      </section>
    </div>
  );
}

function IncreaseTab({ tenantId, quota }: { tenantId: string; quota: ContractQuota }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const limit = quota.limit ?? 0;
  const create = useMutation({
    mutationFn: (payload: TicketInput) => createTicket(payload),
    onSuccess: async (ticket) => {
      toast.success(t('admin.quotas.increase.sent'));
      await queryClient.invalidateQueries({ queryKey: ticketKeys.tickets(tenantId) });
      if (ticket.id) await navigate({ to: adminHref.ticket(tenantId, ticket.id) });
    },
  });
  return (
    <div className="max-w-3xl space-y-3">
      <p className="text-control text-muted-foreground">{t('admin.quotas.increase.hint')}</p>
      <ResourceForm
        mode="create"
        schema={quotaIncreaseSchema(t, limit)}
        fields={quotaIncreaseFields(t, limit)}
        initialValues={{ newValue: undefined, reason: '' }}
        toPayload={(values) =>
          toQuotaTicketPayload(
            quota,
            values,
            t('admin.quotas.increase.ticketTitle', {
              name: quota.name ?? quota.key ?? '',
              value: Number(values['newValue']),
            }),
          )
        }
        onCreate={(payload) => create.mutateAsync(payload as TicketInput)}
        submitLabel={t('admin.quotas.increase.submit')}
        testId="quota-increase"
      />
    </div>
  );
}
