// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { classifyError, errorCode, errorDetail } from '@/components/patterns';
import { saveBlob } from '@/lib/download';
import { billingKeys, createPaymentMethod, downloadInvoice, type ContractPaymentMethod } from './billing-api';
import { billingHref } from './billing-href';
import { invoiceFilename, maskIban, paymentKind } from './billing-model';
import { PAYMENT_METHOD_CODES } from './billing-shared';

/** `SEPA direct debit · FR76 •••• •••• 0189`, `Bank transfer`… — a method's label, the same everywhere. */
export function usePaymentMethodLabel() {
  const { t } = useTranslation();
  return (method: ContractPaymentMethod): string => {
    const kind = paymentKind(method);
    const name = kind ? t(`billing.paymentMethods.kinds.${kind}`) : (method.details?.type ?? method.id ?? '');
    if (kind === 'sepa') {
      const iban = maskIban(method.details?.iban);
      return iban ? `${name} · ${iban}` : name;
    }
    if (kind === 'credit_card' && method.details?.number) return `${name} · ${method.details.number}`;
    return name;
  };
}

/**
 * The text of a refusal on a payment method: a code known to the contract has its translation
 * (`CAN_NOT_DELETE_FAVORITE` → "first designate another favorite"), otherwise `fallback`.
 */
export function usePaymentMethodFailure() {
  const { t } = useTranslation();
  return (error: unknown, fallback: string): string => {
    const code = PAYMENT_METHOD_CODES.find((known) => known === errorCode(error));
    return code ? t(`billing.paymentMethods.errors.${code}`) : fallback;
  };
}

/**
 * Download an invoice's PDF: the whole blob in memory (the call carries the token), then
 * `saveBlob`, which only revokes the object URL afterwards. A 501 `feature_disabled` (PDF rendering
 * switched off on the installation) is "feature unavailable", in a neutral tone — never a red toast.
 */
export function useInvoiceDownload() {
  const { t } = useTranslation();
  return async (invoiceId: string) => {
    try {
      saveBlob(await downloadInvoice(invoiceId), invoiceFilename(invoiceId));
    } catch (error) {
      const kind = classifyError(error);
      if (kind === 'unavailable')
        toast.info(t('patterns.states.unavailable.title'), {
          description: t('billing.invoices.downloadUnavailable'),
        });
      else if (kind === 'forbidden') toast.error(t('billing.common.forbidden'));
      else
        toast.error(
          t('billing.invoices.downloadFailed', {
            detail: errorDetail(error) ?? t('security.common.unknownDetail'),
          }),
        );
    }
  };
}

/** Saves a payment method, then returns to the list (SEPA mandate, bank transfer, Stripe card). */
export function useCreatePaymentMethod(tenantId: string) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: createPaymentMethod,
    onSuccess: async () => {
      toast.success(t('billing.paymentMethods.created'));
      await queryClient.invalidateQueries({ queryKey: billingKeys.paymentMethods(tenantId) });
      await navigate({ to: billingHref.paymentMethods(tenantId) });
    },
  });
}
