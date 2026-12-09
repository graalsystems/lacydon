// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { CalendarPlusIcon, DownloadIcon, FileMinusIcon, FileTextIcon, WalletIcon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  Can,
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  ResourceStateSkeleton,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import {
  BILLING_PAGE_SIZE,
  billingKeys,
  cancelInvoice,
  createInvoice,
  isCreditNote,
  INVOICE_STATUSES,
  invoiceQuery,
  invoicesQuery,
  invoiceTransactionsQuery,
  payInvoice,
  paymentMethodsQuery,
  type ContractInvoice,
  type ContractTransaction,
} from './billing-api';
import {
  defaultPaymentMethodId,
  generateInvoiceFields,
  generateInvoiceSchema,
  payInvoiceFields,
  payInvoiceSchema,
} from './billing-forms';
import { billingHref } from './billing-href';
import {
  formatAmount,
  formatDate,
  formatPeriod,
  isCancellable,
  isPayable,
  isUsable,
  previousMonth,
} from './billing-model';
import { StatusFilter } from './billing-filters';
import { useInvoiceDownload, usePaymentMethodLabel } from './billing-hooks';
import { billingGuard, INVOICE_TABS, type InvoiceTab } from './billing-shared';
import { InvoiceStatusBadge, TransactionStatusBadge } from './billing-status';
import { BillingFrame } from './payment-method-banner';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import { Badge } from '@/components/ui/badge';
import { Spinner } from '@/components/ui/spinner';

/**
 * Factures du locataire (lot L01). Lecture : `/tenant/admin` (403 → « accès refusé » du pattern).
 * Payer : choisir un moyen de paiement valide, puis `POST /transactions` — avec le fournisseur
 * `manual`, la transaction naît `pending` et porte la référence à indiquer en libellé du virement.
 * Générer la facture d'un mois : administrateur de la PLATEFORME seulement (`usePlatformAdmin`).
 */
function Amount({ value }: { value: ContractInvoice['total'] }) {
  const { i18n } = useTranslation();
  const text = formatAmount(value, i18n.language);
  return <span className="font-mono text-xs whitespace-nowrap text-foreground">{text ?? '—'}</span>;
}

function DownloadButton({ invoiceId, compact = false }: { invoiceId: string; compact?: boolean }) {
  const { t } = useTranslation();
  const download = useInvoiceDownload();
  const [pending, setPending] = useState(false);
  const run = async () => {
    setPending(true);
    try {
      await download(invoiceId);
    } finally {
      setPending(false);
    }
  };
  return compact ? (
    <Button
      variant="ghost"
      size="icon-sm"
      disabled={pending}
      onClick={() => void run()}
      aria-label={t('billing.invoices.downloadLabel', { id: invoiceId })}
      data-testid={`invoice-download-${invoiceId}`}
    >
      <DownloadIcon />
    </Button>
  ) : (
    <Button variant="outline" disabled={pending} onClick={() => void run()} data-testid="invoice-download">
      <DownloadIcon />
      {t('billing.invoices.download')}
    </Button>
  );
}

/**
 * « Payer » une facture impayée. Sans moyen de paiement valide, le dialogue le dit et mène à l'ajout.
 * Après le paiement, il montre la transaction créée et, pour un virement, la RÉFÉRENCE à porter.
 */
function PayInvoiceDialog({
  tenantId,
  invoiceId,
  open,
  onOpenChange,
}: {
  tenantId: string;
  invoiceId: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const labelOf = usePaymentMethodLabel();
  const methods = useQuery({ ...paymentMethodsQuery(tenantId), enabled: open });
  const usable = (methods.data ?? []).filter(isUsable);
  const [paid, setPaid] = useState<ContractTransaction | undefined>();
  const pay = useMutation({
    mutationFn: (paymentMethodId: string) => payInvoice(invoiceId, paymentMethodId),
    onSuccess: async (transaction) => {
      setPaid(transaction);
      toast.success(t('billing.invoices.pay.done', { id: invoiceId }));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: billingKeys.transactions(tenantId) }),
        queryClient.invalidateQueries({ queryKey: billingKeys.invoices(tenantId) }),
        queryClient.invalidateQueries({ queryKey: billingKeys.invoice(tenantId, invoiceId) }),
      ]);
    },
  });
  const close = (next: boolean) => {
    if (!next) setPaid(undefined);
    onOpenChange(next);
  };

  let content: ReactNode;
  if (paid) {
    content = (
      <div className="space-y-4" data-testid="invoice-pay-result">
        <DefinitionList>
          <DefinitionRow label={t('billing.transactions.columns.status')}>
            <TransactionStatusBadge status={paid.status} />
          </DefinitionRow>
          <DefinitionRow label={t('billing.transactions.columns.total')}>
            <Amount value={paid.total} />
          </DefinitionRow>
        </DefinitionList>
        {paid.payment_reference && (
          <div className="space-y-1 rounded-lg border bg-surface-2 px-3 py-2">
            <p className="text-caption text-muted-foreground uppercase">
              {t('billing.transactions.reference')}
            </p>
            <p className="font-mono text-sm text-foreground" data-testid="invoice-pay-reference">
              {paid.payment_reference}
            </p>
            <p className="text-2xs text-muted-foreground">{t('billing.transactions.referenceHint')}</p>
          </div>
        )}
        <DialogFooter>
          {paid.id && (
            <Button variant="outline" asChild>
              <Link to={billingHref.transaction(tenantId, paid.id)}>
                {t('billing.invoices.pay.openTransaction')}
              </Link>
            </Button>
          )}
          <Button onClick={() => close(false)}>{t('billing.common.close')}</Button>
        </DialogFooter>
      </div>
    );
  } else if (methods.isPending) {
    content = <ResourceStateSkeleton rows={2} />;
  } else if (methods.error) {
    content = (
      <ResourceState
        kind={classifyError(methods.error)}
        detail={errorDetail(methods.error)}
        error={methods.error}
      />
    );
  } else if (usable.length === 0) {
    content = (
      <div className="space-y-4" data-testid="invoice-pay-none">
        <p className="text-control text-muted-foreground">{t('billing.invoices.pay.none')}</p>
        <DialogFooter>
          <Button asChild>
            <Link to={billingHref.newPaymentMethod(tenantId)}>{t('billing.paymentMethods.new')}</Link>
          </Button>
        </DialogFooter>
      </div>
    );
  } else {
    content = (
      <ResourceForm
        mode="create"
        schema={payInvoiceSchema(usable)}
        fields={payInvoiceFields(t, usable, labelOf)}
        initialValues={{ paymentMethodId: defaultPaymentMethodId(usable) }}
        submitLabel={t('billing.invoices.pay.submit')}
        onCancel={() => close(false)}
        onCreate={(payload) =>
          pay.mutateAsync(String((payload as { paymentMethodId?: unknown }).paymentMethodId ?? ''))
        }
        permission={billingGuard(tenantId)}
        testId="invoice-pay-form"
      />
    );
  }

  return (
    <Dialog open={open} onOpenChange={close}>
      <DialogContent data-testid="invoice-pay-dialog">
        <DialogHeader>
          <DialogTitle>{t('billing.invoices.pay.title', { id: invoiceId })}</DialogTitle>
          <DialogDescription>{t('billing.invoices.pay.description')}</DialogDescription>
        </DialogHeader>
        {content}
      </DialogContent>
    </Dialog>
  );
}

function PayButton({
  tenantId,
  invoiceId,
  compact = false,
}: {
  tenantId: string;
  invoiceId: string;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  return (
    <>
      <Can {...billingGuard(tenantId)} mode="disable">
        <Button
          variant={compact ? 'ghost' : 'default'}
          size={compact ? 'sm' : 'default'}
          onClick={() => setOpen(true)}
          data-testid={compact ? `invoice-pay-${invoiceId}` : 'invoice-pay'}
        >
          <WalletIcon />
          {t('billing.invoices.pay.action')}
        </Button>
      </Can>
      <PayInvoiceDialog tenantId={tenantId} invoiceId={invoiceId} open={open} onOpenChange={setOpen} />
    </>
  );
}

/** Administrateur de la plateforme : la facture d'un mois du locataire courant (`POST /invoices?month=`). */
function GenerateInvoiceButton({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { isPlatformAdmin } = usePlatformAdmin();
  const [open, setOpen] = useState(false);
  const generate = useMutation({
    mutationFn: (month: string) => createInvoice(month),
    onSuccess: async (invoice) => {
      setOpen(false);
      toast.success(t('billing.invoices.generate.done', { id: invoice.id ?? '' }));
      await queryClient.invalidateQueries({ queryKey: billingKeys.invoices(tenantId) });
      if (invoice.id) await navigate({ to: billingHref.invoice(tenantId, invoice.id) });
    },
  });
  if (!isPlatformAdmin) return null;
  return (
    <>
      <Button variant="outline" onClick={() => setOpen(true)} data-testid="invoice-generate">
        <CalendarPlusIcon />
        {t('billing.invoices.generate.action')}
      </Button>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent data-testid="invoice-generate-dialog">
          <DialogHeader>
            <DialogTitle>{t('billing.invoices.generate.title')}</DialogTitle>
            <DialogDescription>
              {t('billing.invoices.generate.description', { tenant: tenantId })}
            </DialogDescription>
          </DialogHeader>
          {open && (
            <ResourceForm
              mode="create"
              schema={generateInvoiceSchema(t)}
              fields={generateInvoiceFields(t)}
              initialValues={{ month: previousMonth(new Date()) }}
              submitLabel={t('billing.invoices.generate.submit')}
              onCancel={() => setOpen(false)}
              onCreate={(payload) =>
                generate.mutateAsync(String((payload as { month?: unknown }).month ?? '').trim())
              }
              testId="invoice-generate-form"
            />
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}

/**
 * « Annuler par un avoir » : administrateur de la PLATEFORME, sur une facture (pas un avoir) non annulée.
 * Une facture émise ne se supprime jamais (ADR 0038) : l'avoir, numéroté dans la même séquence, l'annule.
 * Le geste se confirme ; il mène à l'avoir.
 */
function CancelInvoiceButton({ tenantId, invoice }: { tenantId: string; invoice: ContractInvoice }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { isPlatformAdmin } = usePlatformAdmin();
  const [open, setOpen] = useState(false);
  const id = invoice.id ?? '';
  const cancel = useMutation({
    mutationFn: () => cancelInvoice(id),
    onSuccess: async (credit) => {
      setOpen(false);
      toast.success(t('billing.invoices.creditNote.done', { id: credit.id ?? '', invoice: id }));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: billingKeys.invoices(tenantId) }),
        queryClient.invalidateQueries({ queryKey: billingKeys.invoice(tenantId, id) }),
        queryClient.invalidateQueries({ queryKey: billingKeys.transactions(tenantId) }),
      ]);
      if (credit.id) void navigate({ to: billingHref.invoice(tenantId, credit.id) });
    },
    onError: (error) =>
      toast.error(
        t('billing.invoices.creditNote.failed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      ),
  });
  if (!isPlatformAdmin || !isCancellable(invoice)) return null;
  return (
    <>
      <Button variant="outline" onClick={() => setOpen(true)} data-testid="invoice-cancel">
        <FileMinusIcon />
        {t('billing.invoices.creditNote.action')}
      </Button>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent data-testid="invoice-cancel-dialog">
          <DialogHeader>
            <DialogTitle>{t('billing.invoices.creditNote.title', { id })}</DialogTitle>
            <DialogDescription>
              {t(
                invoice.status === 'PAID'
                  ? 'billing.invoices.creditNote.descriptionPaid'
                  : 'billing.invoices.creditNote.description',
                { id },
              )}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setOpen(false)} disabled={cancel.isPending}>
              {t('common.cancel')}
            </Button>
            <Button
              variant="destructive"
              onClick={() => cancel.mutate()}
              disabled={cancel.isPending}
              data-testid="invoice-cancel-confirm"
            >
              {cancel.isPending && <Spinner />}
              {t('billing.invoices.creditNote.submit')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}

export function InvoicesPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const [status, setStatus] = useState('');
  const invoices = useQuery(invoicesQuery(tenantId, page, status));
  const now = new Date();
  const columns: ListColumn<ContractInvoice>[] = [
    {
      id: 'id',
      header: t('billing.invoices.columns.number'),
      sortValue: (invoice) => invoice.id ?? '',
      cell: (invoice) => (
        <span className="inline-flex items-center gap-2">
          {isCreditNote(invoice) ? (
            <FileMinusIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          ) : (
            <FileTextIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          )}
          <span className="font-mono text-xs text-foreground">{invoice.id ?? '—'}</span>
          {isCreditNote(invoice) && (
            <Badge variant="secondary" data-testid="invoice-credit-note-badge">
              {t('billing.invoices.creditNote.badge')}
            </Badge>
          )}
        </span>
      ),
    },
    {
      id: 'period',
      header: t('billing.invoices.columns.period'),
      sortValue: (invoice) => invoice.start_period ?? '',
      cell: (invoice) => (
        <span className="text-foreground">
          {formatPeriod(invoice.start_period, invoice.end_period, i18n.language) ?? '—'}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('billing.invoices.columns.status'),
      sortValue: (invoice) => invoice.status ?? '',
      cell: (invoice) => <InvoiceStatusBadge status={invoice.status} />,
    },
    {
      id: 'subTotal',
      header: t('billing.invoices.columns.subTotal'),
      align: 'end',
      cell: (invoice) => <Amount value={invoice.sub_total} />,
    },
    {
      id: 'taxes',
      header: t('billing.invoices.columns.taxes'),
      align: 'end',
      cell: (invoice) => <Amount value={invoice.taxes_total} />,
    },
    {
      id: 'total',
      header: t('billing.invoices.columns.total'),
      align: 'end',
      sortValue: (invoice) => Number.parseFloat(String(invoice.total?.amount ?? '')) || 0,
      cell: (invoice) => <Amount value={invoice.total} />,
    },
    {
      id: 'created',
      header: t('billing.common.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (invoice) => invoice.created ?? '',
      cell: (invoice) => (
        <span className="text-muted-foreground">
          {invoice.created ? formatRelative(new Date(invoice.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <BillingFrame tenantId={tenantId}>
      <ResourceListPage<ContractInvoice>
        title={t('billing.invoices.title')}
        description={t('billing.invoices.subtitle')}
        state={{ isPending: invoices.isPending, error: invoices.error, data: invoices.data }}
        columns={columns}
        rowKey={(invoice) => invoice.id ?? ''}
        rowHref={(invoice) => (invoice.id ? billingHref.invoice(tenantId, invoice.id) : undefined)}
        rowActions={(invoice) =>
          invoice.id ? (
            <span className="inline-flex items-center justify-end gap-1">
              {isPayable(invoice) && <PayButton tenantId={tenantId} invoiceId={invoice.id} compact />}
              <DownloadButton invoiceId={invoice.id} compact />
            </span>
          ) : null
        }
        search={{
          placeholder: t('billing.invoices.searchPlaceholder'),
          text: (invoice) => `${invoice.id ?? ''} ${invoice.status ?? ''}`,
        }}
        serverFilters={
          <StatusFilter
            value={status}
            onChange={(next) => {
              setStatus(next);
              setPage(0);
            }}
            options={INVOICE_STATUSES}
            labelOf={(value) => t(`billing.invoices.statuses.${value as (typeof INVOICE_STATUSES)[number]}`)}
            label={t('billing.invoices.columns.status')}
            testId="invoices-filter-status"
          />
        }
        defaultSort={{ columnId: 'period', direction: 'desc' }}
        pagination={{ mode: 'server', page, size: BILLING_PAGE_SIZE, onPageChange: setPage }}
        secondaryActions={<GenerateInvoiceButton tenantId={tenantId} />}
        empty={{
          title: t('billing.invoices.empty.title'),
          description: t('billing.invoices.empty.description'),
        }}
        testId="invoices-list"
      />
    </BillingFrame>
  );
}

function InvoiceTransactions({ tenantId, invoiceId }: { tenantId: string; invoiceId: string }) {
  const { t, i18n } = useTranslation();
  const transactions = useQuery(invoiceTransactionsQuery(tenantId));
  const mine = transactions.data?.items.filter((transaction) => transaction.invoice_id === invoiceId);
  const columns: ListColumn<ContractTransaction>[] = [
    {
      id: 'id',
      header: t('billing.transactions.columns.id'),
      cell: (transaction) => (
        <span className="font-mono text-xs text-foreground">{transaction.id ?? '—'}</span>
      ),
    },
    {
      id: 'status',
      header: t('billing.transactions.columns.status'),
      cell: (transaction) => <TransactionStatusBadge status={transaction.status} />,
    },
    {
      id: 'reference',
      header: t('billing.transactions.columns.reference'),
      cell: (transaction) => (
        <span className="font-mono text-xs text-muted-foreground">
          {transaction.payment_reference ?? '—'}
        </span>
      ),
    },
    {
      id: 'total',
      header: t('billing.transactions.columns.total'),
      align: 'end',
      cell: (transaction) => <Amount value={transaction.total} />,
    },
    {
      id: 'created',
      header: t('billing.common.created'),
      align: 'end',
      sortValue: (transaction) => transaction.created ?? '',
      cell: (transaction) => (
        <span className="text-muted-foreground">{formatDate(transaction.created, i18n.language) ?? '—'}</span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractTransaction>
      title={t('billing.invoices.detail.tabs.transactions')}
      description={t('billing.invoices.detail.transactionsHint')}
      state={{ isPending: transactions.isPending, error: transactions.error, data: asPage(mine) }}
      columns={columns}
      rowKey={(transaction) => transaction.id ?? ''}
      rowHref={(transaction) =>
        transaction.id ? billingHref.transaction(tenantId, transaction.id) : undefined
      }
      defaultSort={{ columnId: 'created', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      empty={{ title: t('billing.invoices.detail.noTransaction') }}
      testId="invoice-transactions"
    />
  );
}

export function InvoiceDetailPage({
  tenantId,
  invoiceId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  invoiceId: string;
  tab: InvoiceTab;
  onTabChange: (tab: InvoiceTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const invoice = useQuery(invoiceQuery(tenantId, invoiceId));
  const data = invoice.data;
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('billing.invoices.detail.tabs.summary'),
      content: () =>
        data ? (
          <DefinitionList testId="invoice-summary">
            <DefinitionRow label={t('billing.invoices.columns.number')}>
              <span className="font-mono text-xs">{data.id ?? invoiceId}</span>
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.columns.status')}>
              <InvoiceStatusBadge status={data.status} />
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.columns.period')}>
              {formatPeriod(data.start_period, data.end_period, i18n.language) ?? '—'}
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.detail.from')}>
              {formatDate(data.start_period, i18n.language) ?? '—'}
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.detail.to')}>
              {formatDate(data.end_period, i18n.language) ?? '—'}
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.columns.subTotal')}>
              <Amount value={data.sub_total} />
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.columns.taxes')}>
              <Amount value={data.taxes_total} />
            </DefinitionRow>
            <DefinitionRow label={t('billing.invoices.columns.total')}>
              <span data-testid="invoice-total">
                <Amount value={data.total} />
              </span>
            </DefinitionRow>
            <DefinitionRow label={t('billing.common.created')}>
              {formatDate(data.created, i18n.language) ?? '—'}
            </DefinitionRow>
            {isCreditNote(data) ? (
              <DefinitionRow label={t('billing.invoices.creditNote.credits')}>
                {data.credited_invoice_id ? (
                  <Link
                    to={billingHref.invoice(tenantId, data.credited_invoice_id)}
                    className="font-mono text-xs text-signal-text hover:underline"
                    data-testid="credit-note-credited"
                  >
                    {data.credited_invoice_id}
                  </Link>
                ) : (
                  '—'
                )}
              </DefinitionRow>
            ) : (
              <DefinitionRow label={t('billing.invoices.detail.transferReference')}>
                <span className="font-mono text-xs">{data.id ?? invoiceId}</span>
              </DefinitionRow>
            )}
            {data.credit_note_id && (
              <DefinitionRow label={t('billing.invoices.creditNote.cancelledBy')}>
                <Link
                  to={billingHref.invoice(tenantId, data.credit_note_id)}
                  className="font-mono text-xs text-signal-text hover:underline"
                  data-testid="invoice-credit-note-link"
                >
                  {data.credit_note_id}
                </Link>
              </DefinitionRow>
            )}
          </DefinitionList>
        ) : null,
    },
    {
      id: 'transactions',
      label: t('billing.invoices.detail.tabs.transactions'),
      content: () => <InvoiceTransactions tenantId={tenantId} invoiceId={invoiceId} />,
    },
  ];
  return (
    <ResourceDetailPage
      title={t(
        isCreditNote(data) ? 'billing.invoices.creditNote.detailTitle' : 'billing.invoices.detail.title',
        { id: invoiceId },
      )}
      description={formatPeriod(data?.start_period, data?.end_period, i18n.language)}
      status={data ? <InvoiceStatusBadge status={data.status} /> : undefined}
      backTo={billingHref.invoices(tenantId)}
      backLabel={t('billing.invoices.title')}
      state={{
        isPending: invoice.isPending,
        error: invoice.error,
        found: !invoice.isSuccess || Boolean(data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(INVOICE_TABS.parse(next))}
      actions={
        <span className="inline-flex items-center gap-2">
          <DownloadButton invoiceId={invoiceId} />
          {isPayable(data) && <PayButton tenantId={tenantId} invoiceId={invoiceId} />}
          {data && <CancelInvoiceButton tenantId={tenantId} invoice={data} />}
        </span>
      }
      testId="invoice-detail"
    />
  );
}
