// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { CircleCheckIcon, CircleXIcon, FileDownIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceListPage,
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
import { Spinner } from '@/components/ui/spinner';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { saveBlob } from '@/lib/download';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import {
  BILLING_PAGE_SIZE,
  billingKeys,
  createSepaDirectDebits,
  settleTransaction,
  TRANSACTION_STATUSES,
  transactionQuery,
  transactionsQuery,
  type ContractTransaction,
} from './billing-api';
import { StatusFilter } from './billing-filters';
import { billingHref } from './billing-href';
import { formatAmount, formatDate, isSettleable } from './billing-model';
import { TRANSACTION_TABS, type TransactionTab } from './billing-shared';
import { TransactionStatusBadge } from './billing-status';
import { BillingFrame } from './payment-method-banner';
import { usePlatformAdmin } from '@/auth/use-platform-admin';

/**
 * Transactions du locataire (lot L01) : chaque paiement d'une facture. Lecture : `/tenant/admin`.
 * Avec le fournisseur `manual`, une transaction reste `pending` jusqu'à ce que l'administrateur de
 * la PLATEFORME constate l'encaissement (virement reçu, prélèvement présenté) et la solde à la main
 * (`PATCH /transactions/{id}`, `replace /status`). Une transaction Stripe se solde par son webhook :
 * la console ne propose pas de la solder.
 */
function Amount({ value }: { value: ContractTransaction['total'] }) {
  const { i18n } = useTranslation();
  return (
    <span className="font-mono text-xs whitespace-nowrap text-foreground">
      {formatAmount(value, i18n.language) ?? '—'}
    </span>
  );
}

function InvoiceLink({ tenantId, invoiceId }: { tenantId: string; invoiceId: string | undefined }) {
  if (!invoiceId) return <span className="text-muted-foreground">—</span>;
  return (
    <Link
      to={billingHref.invoice(tenantId, invoiceId)}
      className="font-mono text-xs text-signal-text underline underline-offset-2"
      onClick={(event) => event.stopPropagation()}
    >
      {invoiceId}
    </Link>
  );
}

/**
 * « Fichier de prélèvement SEPA » : administrateur de la PLATEFORME (ADR 0038). Les prélèvements dus de TOUS
 * les locataires, en un `pain.008.001.08` à déposer à la banque de l'opérateur ; chaque transaction passe
 * « engagée » (présentée) et se solde ensuite à la main, relevé lu. 204 : rien à prélever.
 */
function SepaFileButton({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { isPlatformAdmin } = usePlatformAdmin();
  const [open, setOpen] = useState(false);
  const [date, setDate] = useState('');
  const create = useMutation({
    mutationFn: () => createSepaDirectDebits(date.trim() || undefined),
    onSuccess: async (file) => {
      setOpen(false);
      if (!file || file.size === 0) {
        toast.info(t('billing.transactions.sepa.nothing'));
        return;
      }
      saveBlob(file, `pain008-${new Date().toISOString().slice(0, 10)}.xml`);
      toast.success(t('billing.transactions.sepa.done'));
      await queryClient.invalidateQueries({ queryKey: billingKeys.transactions(tenantId) });
    },
    onError: (error) =>
      toast.error(
        t('billing.transactions.sepa.failed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      ),
  });
  if (!isPlatformAdmin) return null;
  return (
    <>
      <Button variant="outline" onClick={() => setOpen(true)} data-testid="sepa-file">
        <FileDownIcon />
        {t('billing.transactions.sepa.action')}
      </Button>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent data-testid="sepa-file-dialog">
          <DialogHeader>
            <DialogTitle>{t('billing.transactions.sepa.title')}</DialogTitle>
            <DialogDescription>{t('billing.transactions.sepa.description')}</DialogDescription>
          </DialogHeader>
          <div className="space-y-2">
            <Label htmlFor="sepa-collection-date">{t('billing.transactions.sepa.date')}</Label>
            <Input
              id="sepa-collection-date"
              type="date"
              value={date}
              onChange={(event) => setDate(event.target.value)}
              data-testid="sepa-collection-date"
            />
            <p className="text-2xs text-muted-foreground">{t('billing.transactions.sepa.dateHint')}</p>
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setOpen(false)} disabled={create.isPending}>
              {t('common.cancel')}
            </Button>
            <Button
              onClick={() => create.mutate()}
              disabled={create.isPending}
              data-testid="sepa-file-confirm"
            >
              {create.isPending && <Spinner />}
              {t('billing.transactions.sepa.submit')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}

export function TransactionsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const [status, setStatus] = useState('');
  const transactions = useQuery(transactionsQuery(tenantId, page, status));
  const now = new Date();
  const columns: ListColumn<ContractTransaction>[] = [
    {
      id: 'id',
      header: t('billing.transactions.columns.id'),
      cell: (transaction) => (
        <span className="font-mono text-xs text-foreground">{transaction.id ?? '—'}</span>
      ),
    },
    {
      id: 'invoice',
      header: t('billing.transactions.columns.invoice'),
      sortValue: (transaction) => transaction.invoice_id ?? '',
      cell: (transaction) => <InvoiceLink tenantId={tenantId} invoiceId={transaction.invoice_id} />,
    },
    {
      id: 'status',
      header: t('billing.transactions.columns.status'),
      sortValue: (transaction) => transaction.status ?? '',
      cell: (transaction) => <TransactionStatusBadge status={transaction.status} />,
    },
    {
      id: 'provider',
      header: t('billing.transactions.columns.provider'),
      cell: (transaction) => (
        <span className="text-muted-foreground">
          {transaction.provider ? t(`billing.providers.${providerKey(transaction.provider)}`) : '—'}
        </span>
      ),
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
      className: 'whitespace-nowrap',
      sortValue: (transaction) => transaction.created ?? '',
      cell: (transaction) => (
        <span className="text-muted-foreground">
          {transaction.created ? formatRelative(new Date(transaction.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <BillingFrame tenantId={tenantId}>
      <ResourceListPage<ContractTransaction>
        title={t('billing.transactions.title')}
        description={t('billing.transactions.subtitle')}
        state={{ isPending: transactions.isPending, error: transactions.error, data: transactions.data }}
        columns={columns}
        rowKey={(transaction) => transaction.id ?? ''}
        rowHref={(transaction) =>
          transaction.id ? billingHref.transaction(tenantId, transaction.id) : undefined
        }
        search={{
          placeholder: t('billing.transactions.searchPlaceholder'),
          text: (transaction) =>
            `${transaction.id ?? ''} ${transaction.invoice_id ?? ''} ${transaction.payment_reference ?? ''}`,
        }}
        serverFilters={
          <StatusFilter
            value={status}
            onChange={(next) => {
              setStatus(next);
              setPage(0);
            }}
            options={TRANSACTION_STATUSES}
            labelOf={(value) =>
              t(`billing.transactions.statuses.${value as (typeof TRANSACTION_STATUSES)[number]}`)
            }
            label={t('billing.transactions.columns.status')}
            testId="transactions-filter-status"
          />
        }
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        pagination={{ mode: 'server', page, size: BILLING_PAGE_SIZE, onPageChange: setPage }}
        secondaryActions={<SepaFileButton tenantId={tenantId} />}
        empty={{
          title: t('billing.transactions.empty.title'),
          description: t('billing.transactions.empty.description'),
        }}
        testId="transactions-list"
      />
    </BillingFrame>
  );
}

const PROVIDERS = ['manual', 'stripe', 'platform'] as const;
const providerKey = (value: string) => PROVIDERS.find((provider) => provider === value) ?? 'other';

type Outcome = 'succeeded' | 'failed';

/**
 * « Marquer reçu » / « Marquer échoué » : administrateur de la PLATEFORME seulement, sur une
 * transaction encore ouverte et non gérée par Stripe. Le geste se confirme : `succeeded` marque la
 * facture PAYÉE et envoie la facture par courriel, il ne se défait pas.
 */
function SettleActions({ tenantId, transaction }: { tenantId: string; transaction: ContractTransaction }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { isPlatformAdmin } = usePlatformAdmin();
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const id = transaction.id ?? '';
  const settle = useMutation({
    mutationFn: (status: Outcome) => settleTransaction(id, status),
    onSuccess: async (_result, status) => {
      setOutcome(null);
      toast.success(t(`billing.transactions.settle.done.${status}`));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: billingKeys.transaction(tenantId, id) }),
        queryClient.invalidateQueries({ queryKey: billingKeys.transactions(tenantId) }),
        queryClient.invalidateQueries({ queryKey: billingKeys.invoices(tenantId) }),
        ...(transaction.invoice_id
          ? [
              queryClient.invalidateQueries({
                queryKey: billingKeys.invoice(tenantId, transaction.invoice_id),
              }),
            ]
          : []),
      ]);
    },
    onError: (error) =>
      toast.error(
        classifyError(error) === 'forbidden'
          ? t('billing.transactions.settle.forbidden')
          : t('billing.transactions.settle.failed', {
              detail: errorDetail(error) ?? t('security.common.unknownDetail'),
            }),
      ),
  });
  if (!isPlatformAdmin || !isSettleable(transaction)) return null;
  return (
    <>
      <Button
        variant="outline"
        onClick={() => setOutcome('succeeded')}
        data-testid="transaction-settle-succeeded"
      >
        <CircleCheckIcon className="text-success" />
        {t('billing.transactions.settle.succeeded')}
      </Button>
      <Button
        variant="outline"
        className="text-danger-text"
        onClick={() => setOutcome('failed')}
        data-testid="transaction-settle-failed"
      >
        <CircleXIcon />
        {t('billing.transactions.settle.failedAction')}
      </Button>
      <Dialog open={outcome !== null} onOpenChange={(open) => (open ? undefined : setOutcome(null))}>
        <DialogContent data-testid="transaction-settle-dialog">
          <DialogHeader>
            <DialogTitle>
              {outcome ? t(`billing.transactions.settle.confirm.${outcome}.title`) : null}
            </DialogTitle>
            <DialogDescription>
              {outcome
                ? t(`billing.transactions.settle.confirm.${outcome}.description`, {
                    invoice: transaction.invoice_id ?? '—',
                  })
                : null}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setOutcome(null)} disabled={settle.isPending}>
              {t('common.cancel')}
            </Button>
            <Button
              variant={outcome === 'failed' ? 'destructive' : 'default'}
              onClick={() => outcome && settle.mutate(outcome)}
              disabled={settle.isPending}
              data-testid="transaction-settle-confirm"
            >
              {settle.isPending && <Spinner />}
              {outcome === 'failed'
                ? t('billing.transactions.settle.failedAction')
                : t('billing.transactions.settle.succeeded')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}

export function TransactionDetailPage({
  tenantId,
  transactionId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  transactionId: string;
  tab: TransactionTab;
  onTabChange: (tab: TransactionTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const transaction = useQuery(transactionQuery(tenantId, transactionId));
  const data = transaction.data;
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('billing.transactions.detail.tabs.summary'),
      content: () =>
        data ? (
          <div className="space-y-5">
            <DefinitionList testId="transaction-summary">
              <DefinitionRow label={t('billing.transactions.columns.status')}>
                <TransactionStatusBadge status={data.status} />
              </DefinitionRow>
              <DefinitionRow label={t('billing.transactions.columns.total')}>
                <Amount value={data.total} />
              </DefinitionRow>
              <DefinitionRow label={t('billing.transactions.columns.invoice')}>
                <InvoiceLink tenantId={tenantId} invoiceId={data.invoice_id} />
              </DefinitionRow>
              <DefinitionRow label={t('billing.transactions.columns.provider')}>
                {data.provider ? t(`billing.providers.${providerKey(data.provider)}`) : '—'}
              </DefinitionRow>
              <DefinitionRow label={t('billing.transactions.detail.paymentMethod')}>
                {data.payment_method_id ? (
                  <Link
                    to={billingHref.paymentMethods(tenantId)}
                    className="font-mono text-xs text-signal-text underline underline-offset-2"
                  >
                    {data.payment_method_id}
                  </Link>
                ) : (
                  '—'
                )}
              </DefinitionRow>
              <DefinitionRow label={t('billing.transactions.detail.initiator')}>
                <span className="font-mono text-xs">{data.initiator ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('billing.common.created')}>
                {formatDate(data.created, i18n.language) ?? '—'}
              </DefinitionRow>
              <DefinitionRow label={t('billing.common.updated')}>
                {formatDate(data.updated, i18n.language) ?? '—'}
              </DefinitionRow>
            </DefinitionList>
            {data.payment_reference && (
              <div className="max-w-xl space-y-1 rounded-lg border bg-surface-1 px-4 py-3">
                <p className="text-caption text-muted-foreground uppercase">
                  {t('billing.transactions.reference')}
                </p>
                <p className="font-mono text-sm text-foreground" data-testid="transaction-reference">
                  {data.payment_reference}
                </p>
                <p className="text-2xs text-muted-foreground">{t('billing.transactions.referenceHint')}</p>
              </div>
            )}
          </div>
        ) : null,
    },
  ];
  return (
    <ResourceDetailPage
      title={t('billing.transactions.detail.title')}
      description={<span className="font-mono">{transactionId}</span>}
      status={data ? <TransactionStatusBadge status={data.status} /> : undefined}
      backTo={billingHref.transactions(tenantId)}
      backLabel={t('billing.transactions.title')}
      state={{
        isPending: transaction.isPending,
        error: transaction.error,
        found: !transaction.isSuccess || Boolean(data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(TRANSACTION_TABS.parse(next))}
      actions={
        data ? (
          <span className="inline-flex items-center gap-2">
            <SettleActions tenantId={tenantId} transaction={data} />
          </span>
        ) : undefined
      }
      testId="transaction-detail"
    />
  );
}
