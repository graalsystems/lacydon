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

/** `Prélèvement SEPA · FR76 •••• •••• 0189`, `Virement bancaire`… — le libellé d'un moyen, partout le même. */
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
 * Le texte d'un refus sur un moyen de paiement : un code connu du contrat a sa traduction
 * (`CAN_NOT_DELETE_FAVORITE` → « désignez d'abord un autre favori »), sinon `fallback`.
 */
export function usePaymentMethodFailure() {
  const { t } = useTranslation();
  return (error: unknown, fallback: string): string => {
    const code = PAYMENT_METHOD_CODES.find((known) => known === errorCode(error));
    return code ? t(`billing.paymentMethods.errors.${code}`) : fallback;
  };
}

/**
 * Télécharger le PDF d'une facture : le blob entier en mémoire (l'appel porte le jeton), puis
 * `saveBlob`, qui ne révoque l'URL d'objet qu'après coup. Un 501 `feature_disabled` (rendu PDF
 * coupé sur l'installation) est « fonction indisponible », en ton neutre — jamais un toast rouge.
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

/** Enregistre un moyen de paiement, puis revient à la liste (mandat SEPA, virement, carte Stripe). */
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
