// SPDX-License-Identifier: Apache-2.0
import { StarIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import {
  INVOICE_TONE,
  invoiceStatus,
  PAYMENT_METHOD_TONE,
  paymentMethodStatus,
  TRANSACTION_TONE,
  transactionStatus,
} from './billing-model';

/**
 * Pastilles de statut de la facturation. Le contrat laisse les statuts en `string` : une valeur
 * inconnue s'affiche TELLE QUELLE en ton neutre, jamais maquillée en « payée ».
 */
function Unknown({ value }: { value: string | undefined }) {
  const { t } = useTranslation();
  return (
    <Badge variant="secondary" data-status={value ?? ''}>
      {value || t('billing.common.unknown')}
    </Badge>
  );
}

export function InvoiceStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = invoiceStatus(status);
  if (!known) return <Unknown value={status} />;
  return (
    <Badge variant={INVOICE_TONE[known]} data-status={known}>
      {t(`billing.invoices.statuses.${known}`)}
    </Badge>
  );
}

export function TransactionStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = transactionStatus(status);
  if (!known) return <Unknown value={status} />;
  return (
    <Badge variant={TRANSACTION_TONE[known]} data-status={known}>
      {t(`billing.transactions.statuses.${known}`)}
    </Badge>
  );
}

export function PaymentMethodStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = paymentMethodStatus(status);
  if (!known) return <Unknown value={status} />;
  return (
    <Badge variant={PAYMENT_METHOD_TONE[known]} data-status={known}>
      {t(`billing.paymentMethods.statuses.${known}`)}
    </Badge>
  );
}

export function FavoriteBadge() {
  const { t } = useTranslation();
  return (
    <Badge variant="default" data-testid="payment-method-favorite">
      <StarIcon aria-hidden />
      {t('billing.paymentMethods.favorite')}
    </Badge>
  );
}
