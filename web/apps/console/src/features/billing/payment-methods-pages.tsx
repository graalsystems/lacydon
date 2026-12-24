// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import {
  BanknoteIcon,
  CreditCardIcon,
  GiftIcon,
  LandmarkIcon,
  PencilIcon,
  PlusIcon,
  StarIcon,
  Trash2Icon,
  type LucideIcon,
} from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import {
  asPage,
  Can,
  classifyError,
  errorCode,
  errorDetail,
  PageHeader,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  ResourceStateSkeleton,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { deleteFailureMessage } from '@/features/access/delete-messages';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import {
  billingKeys,
  createPaymentSetup,
  deletePaymentMethod,
  paymentMethodsQuery,
  paymentProviderQuery,
  setFavoritePaymentMethod,
  updateTrial,
  type ContractPaymentMethod,
  type PaymentProviderConfiguration,
  type TrialInput,
} from './billing-api';
import {
  sepaMandateDefaults,
  sepaMandateFields,
  sepaMandateSchema,
  toBankTransferPayload,
  toSepaPayload,
  toTrialDetails,
  toTrialPayload,
  trialDefaults,
  trialFields,
  trialSchema,
} from './billing-forms';
import { billingHref } from './billing-href';
import { useCreatePaymentMethod, usePaymentMethodFailure, usePaymentMethodLabel } from './billing-hooks';
import { StripeCard } from './stripe-card';
import {
  canBecomeFavorite,
  formatAmount,
  formatDate,
  formatDay,
  groupIban,
  maskIban,
  paymentKind,
  trialState,
} from './billing-model';
import { BillingFrame } from './payment-method-banner';
import { billingGuard, offeredPaymentKinds, type NewPaymentKind } from './billing-shared';
import { FavoriteBadge, PaymentMethodStatusBadge } from './billing-status';

/**
 * The tenant's payment methods (lot L01). Read and write require `/tenant/admin`
 * (`PaymentMethodManager#asTenantAdministrator`): an ordinary member gets 403 from the list on,
 * rendered as "access denied" by the pattern.
 *
 * The trial (2026-11-06): a trial without end or cap, or with chosen bounds, can only be set, changed and
 * removed by the PLATFORM administrator (the backend rejects others with 403); a
 * tenant administrator sees theirs READ-ONLY.
 */
function KindIcon({ method }: { method: ContractPaymentMethod }) {
  const kind = paymentKind(method);
  const Icon =
    kind === 'sepa'
      ? LandmarkIcon
      : kind === 'credit_card'
        ? CreditCardIcon
        : kind === 'trial'
          ? GiftIcon
          : BanknoteIcon;
  return <Icon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />;
}

/** "No end or cap", or "Until … · cap …": what bounds the trial. */
function TrialTerm({ method }: { method: ContractPaymentMethod }) {
  const { t, i18n } = useTranslation();
  const trial = trialState(method);
  if (!trial) return null;
  const id = method.id ?? '';
  if (trial.kind === 'unlimited')
    return (
      <span className="text-foreground" data-testid={`trial-term-${id}`} data-trial="unlimited">
        {t('billing.paymentMethods.trial.unlimited')}
      </span>
    );
  return (
    <span className="flex flex-col" data-testid={`trial-term-${id}`} data-trial="bounded">
      <span className="text-foreground">
        {trial.expire
          ? t('billing.paymentMethods.trial.until', {
              date: formatDay(trial.expire, i18n.language) ?? trial.expire,
            })
          : t('billing.paymentMethods.trial.noEnd')}
      </span>
      <span className="text-2xs text-muted-foreground">
        {t('billing.paymentMethods.trial.cap', {
          amount: formatAmount(trial.amount, i18n.language) ?? '—',
        })}
      </span>
    </span>
  );
}

/** A refusal on a trial, in plain words: 403 = reserved for the platform, 400 = bounds rejected. */
function useTrialFailure() {
  const { t } = useTranslation();
  return (error: unknown): string => {
    const code = errorCode(error);
    if (classifyError(error) === 'forbidden' || code === 'UNAUTHORIZED')
      return t('billing.paymentMethods.trial.errors.platformOnly');
    if (code === 'INVALID_PAYMENT_METHOD') return t('billing.paymentMethods.trial.errors.invalid');
    return t('billing.paymentMethods.trial.errors.failed', {
      detail: errorDetail(error) ?? t('security.common.unknownDetail'),
    });
  };
}

/** PLATFORM administrator: make the trial endless, or bound it (`replace /details`). */
function TrialEditDialog({
  tenantId,
  method,
  open,
  onOpenChange,
}: {
  tenantId: string;
  method: ContractPaymentMethod;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const failure = useTrialFailure();
  const save = async (details: TrialInput) => {
    await updateTrial(method.id ?? '', details);
    toast.success(t('billing.paymentMethods.trial.updated'));
    onOpenChange(false);
    await queryClient.invalidateQueries({ queryKey: billingKeys.paymentMethods(tenantId) });
  };
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent data-testid="trial-edit-dialog">
        <DialogHeader>
          <DialogTitle>{t('billing.paymentMethods.trial.editTitle')}</DialogTitle>
          <DialogDescription>
            {t('billing.paymentMethods.trial.editDescription', { tenant: tenantId })}
          </DialogDescription>
        </DialogHeader>
        {open && (
          <ResourceForm
            mode="create"
            schema={trialSchema(t)}
            fields={trialFields(t)}
            initialValues={trialDefaults(method.details)}
            toPayload={toTrialDetails}
            onCreate={(payload) => save(payload as TrialInput)}
            onCancel={() => onOpenChange(false)}
            mapServerError={(error) => ({ message: failure(error) })}
            submitLabel={t('billing.paymentMethods.trial.save')}
            testId="trial-edit-form"
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

/** The actions on a trial: reserved for the platform; a tenant administrator sees it read-only. */
function TrialActions({ tenantId, method }: { tenantId: string; method: ContractPaymentMethod }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { isPlatformAdmin } = usePlatformAdmin();
  const failure = useTrialFailure();
  const [editing, setEditing] = useState(false);
  const [removing, setRemoving] = useState(false);
  const id = method.id ?? '';
  const remove = useMutation({
    mutationFn: () => deletePaymentMethod(id),
    onSuccess: async () => {
      toast.success(t('billing.paymentMethods.trial.removed'));
      await queryClient.invalidateQueries({ queryKey: billingKeys.paymentMethods(tenantId) });
    },
    onError: (error) => toast.error(failure(error)),
  });
  if (!isPlatformAdmin)
    return (
      <Badge variant="secondary" data-testid={`trial-readonly-${id}`}>
        {t('billing.paymentMethods.trial.readOnly')}
      </Badge>
    );
  return (
    <span className="inline-flex items-center justify-end gap-1">
      <Button variant="ghost" size="sm" onClick={() => setEditing(true)} data-testid={`trial-edit-${id}`}>
        <PencilIcon />
        {t('billing.paymentMethods.trial.edit')}
      </Button>
      <Button
        variant="ghost"
        size="icon-sm"
        className="text-danger-text hover:text-danger-text"
        onClick={() => setRemoving(true)}
        aria-label={t('billing.paymentMethods.trial.remove')}
        data-testid={`trial-remove-${id}`}
      >
        <Trash2Icon />
      </Button>
      <TrialEditDialog tenantId={tenantId} method={method} open={editing} onOpenChange={setEditing} />
      <ConfirmDialog
        open={removing}
        onOpenChange={setRemoving}
        title={t('billing.paymentMethods.trial.remove')}
        description={t('billing.paymentMethods.trial.confirmRemove', { tenant: tenantId })}
        confirmLabel={t('billing.paymentMethods.trial.remove')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setRemoving(false) })}
        testId="trial-remove-dialog"
      />
    </span>
  );
}

function PaymentMethodActions({ tenantId, method }: { tenantId: string; method: ContractPaymentMethod }) {
  if (paymentKind(method) === 'trial') return <TrialActions tenantId={tenantId} method={method} />;
  return <OrdinaryActions tenantId={tenantId} method={method} />;
}

function OrdinaryActions({ tenantId, method }: { tenantId: string; method: ContractPaymentMethod }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const labelOf = usePaymentMethodLabel();
  const failureMessage = usePaymentMethodFailure();
  const [removing, setRemoving] = useState(false);
  const id = method.id ?? '';
  const invalidate = () => queryClient.invalidateQueries({ queryKey: billingKeys.paymentMethods(tenantId) });

  const favorite = useMutation({
    mutationFn: () => setFavoritePaymentMethod(id),
    onSuccess: async () => {
      toast.success(t('billing.paymentMethods.favoriteSet', { name: labelOf(method) }));
      await invalidate();
    },
    onError: (error) =>
      toast.error(
        failureMessage(
          error,
          classifyError(error) === 'forbidden'
            ? t('billing.common.forbidden')
            : t('billing.paymentMethods.favoriteFailed', {
                detail: errorDetail(error) ?? t('security.common.unknownDetail'),
              }),
        ),
      ),
  });

  const remove = useMutation({
    mutationFn: () => deletePaymentMethod(id),
    onSuccess: async () => {
      toast.success(t('billing.paymentMethods.deleted', { name: labelOf(method) }));
      await invalidate();
    },
    // 400 CAN_NOT_DELETE_FAVORITE: stated plainly ("first designate another favorite"), not the contract's
    // English text; 403 and 503/504: the translated messages of `DeleteAction`.
    onError: (error) => toast.error(failureMessage(error, deleteFailureMessage(t, error))),
  });

  return (
    <span className="inline-flex items-center justify-end gap-1">
      {canBecomeFavorite(method) && (
        <Can {...billingGuard(tenantId)} mode="disable">
          <Button
            variant="ghost"
            size="sm"
            onClick={() => favorite.mutate()}
            disabled={favorite.isPending}
            data-testid={`payment-method-favorite-${id}`}
          >
            <StarIcon />
            {t('billing.paymentMethods.setFavorite')}
          </Button>
        </Can>
      )}
      <Can {...billingGuard(tenantId)} mode="disable">
        <Button
          variant="ghost"
          size="icon-sm"
          className="text-danger-text hover:text-danger-text"
          onClick={() => setRemoving(true)}
          aria-label={t('billing.paymentMethods.deleteLabel', { name: labelOf(method) })}
          data-testid={`payment-method-delete-${id}`}
        >
          <Trash2Icon />
        </Button>
      </Can>
      <ConfirmDialog
        open={removing}
        onOpenChange={setRemoving}
        title={t('billing.paymentMethods.deleteTitle')}
        description={t(
          method.favorite
            ? 'billing.paymentMethods.confirmDeleteFavorite'
            : 'billing.paymentMethods.confirmDelete',
          { name: labelOf(method) },
        )}
        confirmLabel={t('billing.paymentMethods.deleteTitle')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setRemoving(false) })}
        testId="payment-method-delete-dialog"
      />
    </span>
  );
}

export function PaymentMethodsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const methods = useQuery(paymentMethodsQuery(tenantId));
  const labelOf = usePaymentMethodLabel();
  const now = new Date();
  const columns: ListColumn<ContractPaymentMethod>[] = [
    {
      id: 'kind',
      header: t('billing.paymentMethods.columns.kind'),
      sortValue: (method) => method.details?.type ?? '',
      cell: (method) => {
        const kind = paymentKind(method);
        if (kind === 'trial')
          return (
            <span className="inline-flex min-w-0 items-center gap-2 text-foreground">
              <KindIcon method={method} />
              <Badge variant="info" data-testid={`trial-badge-${method.id ?? ''}`}>
                {t('billing.paymentMethods.kinds.trial')}
              </Badge>
            </span>
          );
        return (
          <span className="inline-flex min-w-0 items-center gap-2 text-foreground">
            <KindIcon method={method} />
            {kind ? t(`billing.paymentMethods.kinds.${kind}`) : (method.details?.type ?? '—')}
          </span>
        );
      },
    },
    {
      id: 'detail',
      header: t('billing.paymentMethods.columns.detail'),
      cell: (method) => {
        const kind = paymentKind(method);
        if (kind === 'sepa')
          return (
            <span className="flex flex-col">
              <span className="font-mono text-xs text-foreground">
                {maskIban(method.details?.iban) ?? '—'}
              </span>
              {method.details?.holder_name && (
                <span className="text-2xs text-muted-foreground">{method.details.holder_name}</span>
              )}
            </span>
          );
        if (kind === 'in_person')
          return <span className="text-muted-foreground">{t('billing.paymentMethods.transferDetail')}</span>;
        if (kind === 'trial') return <TrialTerm method={method} />;
        return <span className="font-mono text-xs text-muted-foreground">{labelOf(method)}</span>;
      },
    },
    {
      id: 'mandate',
      header: t('billing.paymentMethods.columns.mandate'),
      cell: (method) =>
        method.details?.mandate_reference ? (
          <span className="flex flex-col">
            <span className="font-mono text-xs text-foreground">{method.details.mandate_reference}</span>
            {method.details.mandate_signed_at && (
              <span className="text-2xs text-muted-foreground">
                {t('billing.paymentMethods.signedAt', {
                  date: formatDate(method.details.mandate_signed_at, i18n.language) ?? '—',
                })}
              </span>
            )}
          </span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'status',
      header: t('billing.paymentMethods.columns.status'),
      sortValue: (method) => method.status ?? '',
      cell: (method) => (
        <span className="inline-flex items-center gap-1.5">
          <PaymentMethodStatusBadge status={method.status} />
          {method.favorite && <FavoriteBadge />}
        </span>
      ),
    },
    {
      id: 'created',
      header: t('billing.common.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (method) => method.created ?? '',
      cell: (method) => (
        <span className="text-muted-foreground">
          {method.created ? formatRelative(new Date(method.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <BillingFrame tenantId={tenantId}>
      <ResourceListPage<ContractPaymentMethod>
        title={t('billing.paymentMethods.title')}
        description={t('billing.paymentMethods.subtitle')}
        state={{ isPending: methods.isPending, error: methods.error, data: asPage(methods.data) }}
        columns={columns}
        rowKey={(method) => method.id ?? ''}
        rowActions={(method) => <PaymentMethodActions tenantId={tenantId} method={method} />}
        search={{
          placeholder: t('billing.paymentMethods.searchPlaceholder'),
          text: (method) =>
            `${labelOf(method)} ${method.details?.holder_name ?? ''} ${method.details?.mandate_reference ?? ''}`,
        }}
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        pagination={{ mode: 'client', size: 20 }}
        primaryAction={{
          label: t('billing.paymentMethods.new'),
          icon: PlusIcon,
          to: billingHref.newPaymentMethod(tenantId),
          ...billingGuard(tenantId),
        }}
        empty={{
          title: t('billing.paymentMethods.empty.title'),
          description: t('billing.paymentMethods.empty.description'),
        }}
        testId="payment-methods-list"
      />
    </BillingFrame>
  );
}

// --- addition -----------------------------------------------------------------------------------

/** A "label — value" line of a box (mandate, bank details). */
function Fact({ label, value, testId }: { label: string; value: string | undefined; testId?: string }) {
  const { t } = useTranslation();
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2 last:border-b-0 last:pb-0">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="min-w-0 text-right font-mono text-xs break-all text-foreground" data-testid={testId}>
        {value || t('billing.common.notConfigured')}
      </dd>
    </div>
  );
}

/**
 * SEPA direct debit mandate (`manual` provider): the server prepares the unique mandate
 * reference (UMR) through `POST /stripe/create-setup-intent`, the console displays the mandate text,
 * the debtor enters holder and IBAN and accepts; the UMR comes back as `remote_payment_method_id`.
 *
 * The preparation is a POST without a body, read by `useQuery` (only once per visit, without
 * retry): an unused UMR costs nothing, a reused UMR would be a defect.
 */
function SepaMandate({ tenantId, provider }: { tenantId: string; provider: PaymentProviderConfiguration }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const create = useCreatePaymentMethod(tenantId);
  const setup = useQuery({
    queryKey: [...billingKeys.provider(tenantId), 'setup'],
    // Always at the MANUAL provider: the UMR of a declared mandate, even when Stripe is in service.
    queryFn: () => createPaymentSetup('manual'),
    staleTime: Number.POSITIVE_INFINITY,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
  });
  if (setup.isPending) return <ResourceStateSkeleton rows={3} />;
  if (setup.error)
    return (
      <ResourceState
        kind={classifyError(setup.error)}
        detail={errorDetail(setup.error)}
        error={setup.error}
      />
    );
  const reference = setup.data.mandate_reference ?? '';
  const creditor = setup.data.sepa_creditor_name ?? provider.sepa_creditor_name ?? '';
  const identifier = setup.data.sepa_creditor_identifier ?? provider.sepa_creditor_identifier ?? '';
  return (
    <div className="space-y-5">
      <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="sepa-mandate">
        <h2 className="text-sm font-medium text-foreground">
          {t('billing.paymentMethods.sepa.mandateTitle')}
        </h2>
        <dl className="space-y-2 text-control">
          <Fact label={t('billing.paymentMethods.sepa.creditor')} value={creditor} />
          <Fact label={t('billing.paymentMethods.sepa.identifier')} value={identifier} />
          <Fact
            label={t('billing.paymentMethods.sepa.reference')}
            value={reference}
            testId="sepa-mandate-reference"
          />
          <Fact
            label={t('billing.paymentMethods.sepa.paymentType')}
            value={t('billing.paymentMethods.sepa.recurrent')}
          />
        </dl>
        <p className="text-2xs leading-relaxed text-muted-foreground">
          {t('billing.paymentMethods.sepa.mandateText', {
            creditor: creditor || t('billing.paymentMethods.sepa.theCreditor'),
          })}
        </p>
        <p className="text-2xs leading-relaxed text-muted-foreground">
          {t('billing.paymentMethods.sepa.rights')}
        </p>
      </section>
      <ResourceForm
        mode="create"
        schema={sepaMandateSchema(t)}
        fields={sepaMandateFields(t)}
        initialValues={sepaMandateDefaults()}
        toPayload={(values) => toSepaPayload(values, reference)}
        onCreate={(payload) => create.mutateAsync(payload as ReturnType<typeof toSepaPayload>)}
        onCancel={() => void navigate({ to: billingHref.paymentMethods(tenantId) })}
        submitLabel={t('billing.paymentMethods.sepa.submit')}
        permission={billingGuard(tenantId)}
        testId="sepa-form"
      />
    </div>
  );
}

/** Bank transfer: nothing to enter; the console shows where to transfer and which reference to put. */
function BankTransfer({ tenantId, provider }: { tenantId: string; provider: PaymentProviderConfiguration }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const create = useCreatePaymentMethod(tenantId);
  const coordinates = provider.bank_transfer;
  return (
    <div className="space-y-5">
      <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="bank-transfer">
        <h2 className="text-sm font-medium text-foreground">{t('billing.paymentMethods.transfer.title')}</h2>
        <dl className="space-y-2 text-control">
          <Fact label={t('billing.paymentMethods.transfer.beneficiary')} value={coordinates?.beneficiary} />
          <Fact
            label={t('billing.paymentMethods.transfer.iban')}
            value={coordinates?.iban ? groupIban(coordinates.iban) : undefined}
            testId="bank-transfer-iban"
          />
          <Fact label={t('billing.paymentMethods.transfer.bic')} value={coordinates?.bic} />
        </dl>
        <p className="text-2xs leading-relaxed text-muted-foreground">
          {t('billing.paymentMethods.transfer.reference')}
        </p>
      </section>
      <ResourceForm
        mode="create"
        schema={z.object({})}
        fields={[]}
        initialValues={{}}
        toPayload={toBankTransferPayload}
        onCreate={(payload) => create.mutateAsync(payload as ReturnType<typeof toBankTransferPayload>)}
        onCancel={() => void navigate({ to: billingHref.paymentMethods(tenantId) })}
        submitLabel={t('billing.paymentMethods.transfer.submit')}
        permission={billingGuard(tenantId)}
        testId="bank-transfer-form"
      />
    </div>
  );
}

/**
 * PLATFORM administrator: set a trial for the tenant — without end or cap (by default), or
 * bounded by a date and a cap. The backend rejects these fields from any other caller (403).
 */
function TrialCreate({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const create = useCreatePaymentMethod(tenantId);
  const failure = useTrialFailure();
  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid="trial-create">
      <p className="text-2xs leading-relaxed text-muted-foreground">
        {t('billing.paymentMethods.trial.createHint', { tenant: tenantId })}
      </p>
      <ResourceForm
        mode="create"
        schema={trialSchema(t)}
        fields={trialFields(t)}
        initialValues={trialDefaults()}
        toPayload={toTrialPayload}
        onCreate={(payload) => create.mutateAsync(payload as ReturnType<typeof toTrialPayload>)}
        onCancel={() => void navigate({ to: billingHref.paymentMethods(tenantId) })}
        mapServerError={(error) => ({ message: failure(error) })}
        submitLabel={t('billing.paymentMethods.trial.submit')}
        testId="trial-form"
      />
    </section>
  );
}

const KIND_ICONS: Record<NewPaymentKind, LucideIcon> = {
  sepa: LandmarkIcon,
  transfer: BanknoteIcon,
  card: CreditCardIcon,
  trial: GiftIcon,
};

/**
 * Add a payment method, WHATEVER the provider (2026-11-06):
 *   - the SEPA mandate (UMR drawn at the manual provider, `?provider=manual`) and the bank transfer depend
 *     on no external service: always offered;
 *   - the card, under Stripe with a publishable key: entered in the Stripe.js element (`StripeCard`, ADR 0038);
 *     under Stripe WITHOUT a key, the screen says so and does not offer a fake form;
 *   - the trial, to the PLATFORM administrator only.
 * A `?kind=` that is not offered falls back to the first choice.
 */
export function PaymentMethodCreatePage({
  tenantId,
  kind,
  onKindChange,
}: {
  tenantId: string;
  kind: NewPaymentKind;
  onKindChange: (kind: NewPaymentKind) => void;
}) {
  const { t } = useTranslation();
  const { isPlatformAdmin } = usePlatformAdmin();
  const provider = useQuery(paymentProviderQuery(tenantId));
  const body = (() => {
    if (provider.isPending) return <ResourceStateSkeleton rows={3} />;
    if (provider.error)
      return (
        <ResourceState
          kind={classifyError(provider.error)}
          detail={errorDetail(provider.error)}
          error={provider.error}
        />
      );
    const stripe = provider.data.provider === 'stripe';
    const card = stripe && Boolean(provider.data.public_key);
    const offered = offeredPaymentKinds({ card, trial: isPlatformAdmin });
    const current = offered.includes(kind) ? kind : (offered[0] ?? 'sepa');
    return (
      <div className="space-y-5">
        {stripe && !card && (
          <p
            className="rounded-xl border bg-surface-1 px-4 py-3 text-2xs leading-relaxed text-muted-foreground"
            data-testid="stripe-unavailable"
          >
            <span className="block text-sm font-medium text-foreground">
              {t('billing.paymentMethods.stripe.title')}
            </span>
            {t('billing.paymentMethods.stripe.description')}
          </p>
        )}
        <div
          role="radiogroup"
          aria-label={t('billing.paymentMethods.chooseKind')}
          className="grid gap-3 sm:grid-cols-2"
          data-testid="payment-kind"
        >
          {offered.map((option) => {
            const Icon = KIND_ICONS[option];
            const selected = option === current;
            return (
              <button
                key={option}
                type="button"
                role="radio"
                aria-checked={selected}
                onClick={() => onKindChange(option)}
                data-testid={`payment-kind-${option}`}
                className={cn(
                  'flex items-start gap-3 rounded-xl border bg-surface-1 p-4 text-left transition-colors',
                  'focus-visible:ring-[3px] focus-visible:ring-ring/50 focus-visible:outline-none',
                  selected ? 'border-signal bg-surface-2' : 'hover:bg-surface-2',
                )}
              >
                <Icon
                  className={cn(
                    'mt-0.5 size-4 shrink-0',
                    selected ? 'text-signal-text' : 'text-muted-foreground',
                  )}
                  aria-hidden
                />
                <span className="space-y-1">
                  <span className="block text-sm font-medium text-foreground">
                    {t(`billing.paymentMethods.choices.${option}.title`)}
                  </span>
                  <span className="block text-2xs text-muted-foreground">
                    {t(`billing.paymentMethods.choices.${option}.description`)}
                  </span>
                </span>
              </button>
            );
          })}
        </div>
        {current === 'sepa' && <SepaMandate tenantId={tenantId} provider={provider.data} />}
        {current === 'transfer' && <BankTransfer tenantId={tenantId} provider={provider.data} />}
        {current === 'card' && <StripeCard tenantId={tenantId} provider={provider.data} />}
        {current === 'trial' && <TrialCreate tenantId={tenantId} />}
      </div>
    );
  })();
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5" data-testid="payment-method-new">
      <PageHeader
        title={t('billing.paymentMethods.newTitle')}
        description={t('billing.paymentMethods.newSubtitle')}
      />
      {body}
    </div>
  );
}
