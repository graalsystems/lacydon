// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { CheckCircle2Icon, PlusIcon, RotateCcwIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  Can,
  classifyError,
  PageHeader,
  problemDescription,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { DeleteAction } from '@/features/access/delete-action';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { TICKET_TABS, type TicketTab } from '../shared/tabs';
import {
  ticketCreateFields,
  ticketCreateSchema,
  ticketDefaults,
  ticketEditFields,
  ticketEditSchema,
  toTicketEditPayload,
  toTicketPayload,
} from './ticket-forms';
import {
  createTicket,
  deleteTicket,
  patchTicket,
  ticketKeys,
  ticketQuery,
  ticketsQuery,
  TICKET_SEVERITIES,
  type ContractTicket,
  type TicketInput,
} from './tickets-api';
import { ResourceRef } from '@/features/references/resource-ref';

const SEVERITY_TONE = {
  p1_minimal: 'secondary',
  p2_moderate: 'warning',
  p3_critical: 'destructive',
} as const;

/**
 * PATCH et DELETE d'un ticket exigent `/tenant/admin` sur le locataire depuis d40545fa (balayage des
 * droits d'écriture) : fermer, rouvrir, modifier et supprimer sont grisés sans lui. Ouvrir un
 * ticket reste à chacun.
 */
const ADMIN = (tenantId: string) => ({
  permission: '/tenant/admin',
  resource: { type: 'tenant', id: tenantId },
});

export function TicketStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  return status === 'CLOSED' ? (
    <Badge variant="secondary" data-status="CLOSED">
      {t('admin.tickets.statuses.CLOSED')}
    </Badge>
  ) : (
    <Badge variant="info" data-status="OPEN">
      {t('admin.tickets.statuses.OPEN')}
    </Badge>
  );
}

/** Nature du ticket : un incident (avec sa gravité), une demande de quota, une souscription. */
function TicketKind({ ticket }: { ticket: ContractTicket }) {
  const { t } = useTranslation();
  const details = ticket.details;
  if (details?.type === 'issue') {
    const severity = TICKET_SEVERITIES.find((value) => value === details.severity);
    return (
      <span className="inline-flex items-center gap-2">
        <span>{t('admin.tickets.kinds.issue')}</span>
        {severity && (
          <Badge variant={SEVERITY_TONE[severity]}>{t(`admin.tickets.severities.${severity}`)}</Badge>
        )}
      </span>
    );
  }
  if (details?.type === 'quota')
    return (
      <span>
        {t('admin.tickets.kinds.quota', { key: details.scope ?? '', value: details.new_value ?? '' })}
      </span>
    );
  if (details?.type === 'subscription') return <span>{t('admin.tickets.kinds.subscription')}</span>;
  return <span className="text-muted-foreground">—</span>;
}

/**
 * Support — liste des tickets (porting README #90). Un administrateur de la PLATEFORME voit ceux de
 * tous les tenants (`TicketManager#findTickets`) ; un utilisateur, ceux de son tenant.
 */
export function TicketsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const tickets = useQuery(ticketsQuery(tenantId));
  const now = new Date();
  const columns: ListColumn<ContractTicket>[] = [
    {
      id: 'title',
      header: t('admin.tickets.columns.title'),
      sortValue: (ticket) => ticket.title ?? '',
      cell: (ticket) => <span className="text-foreground">{ticket.title ?? ticket.id}</span>,
    },
    { id: 'kind', header: t('admin.tickets.columns.kind'), cell: (ticket) => <TicketKind ticket={ticket} /> },
    {
      id: 'status',
      header: t('admin.tickets.columns.status'),
      sortValue: (ticket) => ticket.status ?? '',
      cell: (ticket) => <TicketStatusBadge status={ticket.status} />,
    },
    {
      id: 'created',
      header: t('admin.tickets.columns.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (ticket) => ticket.created ?? '',
      cell: (ticket) => (
        <span className="text-muted-foreground">
          {ticket.created ? formatRelative(new Date(ticket.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractTicket>
      title={t('admin.tickets.title')}
      description={t('admin.tickets.subtitle')}
      state={{ isPending: tickets.isPending, error: tickets.error, data: asPage(tickets.data) }}
      columns={columns}
      rowKey={(ticket) => ticket.id ?? ''}
      rowHref={(ticket) => (ticket.id ? adminHref.ticket(tenantId, ticket.id) : undefined)}
      search={{
        placeholder: t('admin.tickets.searchPlaceholder'),
        text: (ticket) => `${ticket.title ?? ''} ${ticket.description ?? ''}`,
      }}
      filters={[
        {
          id: 'status',
          label: t('admin.tickets.columns.status'),
          options: (['OPEN', 'CLOSED'] as const).map((status) => ({
            value: status,
            label: t(`admin.tickets.statuses.${status}`),
          })),
          match: (ticket, value) => (ticket.status ?? 'OPEN') === value,
        },
      ]}
      defaultSort={{ columnId: 'created', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{ label: t('admin.tickets.new'), icon: PlusIcon, to: adminHref.newTicket(tenantId) }}
      empty={{ title: t('admin.tickets.empty.title'), description: t('admin.tickets.empty.description') }}
      testId="tickets-list"
    />
  );
}

/** Nouveau ticket d'incident (porting README #91). Aucun droit exigé : `POST /tickets` est ouvert. */
export function TicketCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: TicketInput) => createTicket(payload),
    onSuccess: async (ticket) => {
      toast.success(t('admin.tickets.created'));
      await queryClient.invalidateQueries({ queryKey: ticketKeys.tickets(tenantId) });
      await navigate({ to: ticket.id ? adminHref.ticket(tenantId, ticket.id) : adminHref.tickets(tenantId) });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.tickets.newTitle')} description={t('admin.tickets.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={ticketCreateSchema}
        fields={ticketCreateFields(t)}
        initialValues={ticketDefaults()}
        toPayload={toTicketPayload}
        onCreate={(payload) => create.mutateAsync(payload as TicketInput)}
        onCancel={() => void navigate({ to: adminHref.tickets(tenantId) })}
        submitLabel={t('admin.tickets.submit')}
        testId="ticket-form"
      />
    </div>
  );
}

/** Détail d'un ticket (porting README #92) : résumé, définition, clôture ou réouverture, suppression. */
export function TicketDetailPage({
  tenantId,
  ticketId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  ticketId: string;
  tab: TicketTab;
  onTabChange: (tab: TicketTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const ticket = useQuery(ticketQuery(tenantId, ticketId));
  const title = ticket.data?.title ?? ticketId;
  const closed = ticket.data?.status === 'CLOSED';

  const invalidate = () =>
    Promise.all([
      queryClient.invalidateQueries({ queryKey: ticketKeys.ticket(tenantId, ticketId) }),
      queryClient.invalidateQueries({ queryKey: ticketKeys.tickets(tenantId) }),
    ]);
  const toggle = useMutation({
    mutationFn: () =>
      patchTicket(ticketId, [{ op: 'replace', path: '/status', value: closed ? 'OPEN' : 'CLOSED' }]),
    onSuccess: async () => {
      toast.success(closed ? t('admin.tickets.detail.reopened') : t('admin.tickets.detail.closed'));
      await invalidate();
    },
    // 403 (d40545fa : /tenant/admin) et 503/504 : messages traduits, jamais le texte du contrat.
    onError: (error) => toast.error(problemDescription(t, classifyError(error), error)),
  });
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchTicket>[1]) => patchTicket(ticketId, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await invalidate();
    },
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.tickets.detail.tabs.summary'),
      content: () =>
        ticket.data ? (
          <div className="max-w-3xl space-y-6">
            <DefinitionList testId="ticket-summary">
              <DefinitionRow label={t('admin.tickets.columns.kind')}>
                <TicketKind ticket={ticket.data} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.tickets.columns.status')}>
                <TicketStatusBadge status={ticket.data.status} />
              </DefinitionRow>
              {ticket.data.details?.type === 'issue' && ticket.data.details.resource_type && (
                <DefinitionRow label={t('admin.tickets.fields.resourceType')}>
                  <ResourceRef
                    tenantId={tenantId}
                    type={ticket.data.details.resource_type}
                    id={ticket.data.details.resource_id}
                  />
                </DefinitionRow>
              )}
              {ticket.data.details?.type === 'quota' && ticket.data.details.scope && (
                <DefinitionRow label={t('admin.tickets.detail.quota')}>
                  <Link
                    to={adminHref.quota(tenantId, ticket.data.details.scope)}
                    className="font-mono text-xs text-primary-text hover:underline"
                  >
                    {ticket.data.details.scope}
                  </Link>
                </DefinitionRow>
              )}
              <DefinitionRow label={t('admin.common.created')}>
                <span className="text-muted-foreground">
                  {ticket.data.created
                    ? formatRelative(new Date(ticket.data.created), new Date(), i18n.language)
                    : '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.identifier')}>
                <span className="font-mono text-xs text-muted-foreground">{ticket.data.id}</span>
              </DefinitionRow>
            </DefinitionList>
            <p className="text-control whitespace-pre-line text-foreground">
              {ticket.data.description || '—'}
            </p>
          </div>
        ) : null,
    },
    {
      id: 'definition',
      label: t('admin.tickets.detail.tabs.definition'),
      ...ADMIN(tenantId),
      content: () =>
        ticket.data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={ticket.data}
              schema={ticketEditSchema}
              fields={ticketEditFields(t)}
              initialValues={{ title: ticket.data.title ?? '', description: ticket.data.description ?? '' }}
              toPayload={(values) => toTicketEditPayload(ticket.data as Record<string, unknown>, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="ticket-definition"
            />
          </div>
        ) : null,
    },
  ];

  return (
    <ResourceDetailPage
      title={title}
      status={<TicketStatusBadge status={ticket.data?.status} />}
      description={t('admin.tickets.detail.subtitle')}
      backTo={adminHref.tickets(tenantId)}
      backLabel={t('admin.tickets.title')}
      state={{
        isPending: ticket.isPending,
        error: ticket.error,
        found: !ticket.isSuccess || Boolean(ticket.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(TICKET_TABS.parse(next))}
      actions={
        <>
          <Can {...ADMIN(tenantId)} mode="disable">
            <Button
              variant="outline"
              onClick={() => toggle.mutate()}
              disabled={toggle.isPending || !ticket.data}
              data-testid="ticket-toggle"
            >
              {closed ? <RotateCcwIcon /> : <CheckCircle2Icon />}
              {closed ? t('admin.tickets.detail.reopen') : t('admin.tickets.detail.close')}
            </Button>
          </Can>
          <DeleteAction
            label={t('admin.tickets.detail.delete')}
            confirm={t('admin.tickets.detail.confirmDelete', { name: title })}
            deleted={t('admin.tickets.detail.deleted', { name: title })}
            {...ADMIN(tenantId)}
            remove={() => deleteTicket(ticketId)}
            invalidate={[ticketKeys.tickets(tenantId)]}
            backTo={adminHref.tickets(tenantId)}
            testId="ticket-delete"
          />
        </>
      }
      testId="ticket-detail"
    />
  );
}
