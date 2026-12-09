// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import { nonEmpty, oneOf, requiredText, text } from '@/features/admin/shared/form-helpers';
import type { ContractPaymentMethod, PaymentMethodInput, TrialInput } from './billing-api';
import { amountValue, isValidIban, MONTH, normalizeIban } from './billing-model';

/**
 * Formulaires de la facturation (lot L01) : mandat de prélèvement SEPA, paiement d'une facture,
 * génération de la facture d'un mois. Purs, testés par `billing-forms.test.ts` ; ce qu'ils
 * produisent est aussi validé contre le contrat (`handlers.contract.billing.ts`).
 */

/** Titulaire du compte : le débiteur nommé sur le mandat. 70 caractères, la limite du schéma SEPA. */
export const HOLDER_MAX = 70;

export function sepaMandateSchema(t: TFunction) {
  return z.object({
    holderName: requiredText(HOLDER_MAX),
    iban: z
      .custom<string>(nonEmpty, 'required')
      .refine((value) => isValidIban(text(value)), t('billing.paymentMethods.sepa.errors.iban')),
    accept: z.custom<boolean>((value) => value === true, t('billing.paymentMethods.sepa.errors.accept')),
  });
}

export const sepaMandateDefaults = (): FormValues => ({ holderName: '', iban: '', accept: false });

export function sepaMandateFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'holderName',
      kind: 'text',
      label: t('billing.paymentMethods.sepa.fields.holderName'),
      description: t('billing.paymentMethods.sepa.fields.holderNameHint'),
      required: true,
    },
    {
      name: 'iban',
      kind: 'text',
      label: t('billing.paymentMethods.sepa.fields.iban'),
      placeholder: 'FR76 3000 6000 0112 3456 7890 189',
      required: true,
    },
    {
      name: 'accept',
      kind: 'switch',
      label: t('billing.paymentMethods.sepa.fields.accept'),
      description: t('billing.paymentMethods.sepa.fields.acceptHint'),
      required: true,
      wide: true,
    },
  ];
}

/**
 * Le corps de `POST /paymentmethods` d'un mandat SEPA : la RUM préparée par le serveur revient en
 * `remote_payment_method_id` (contrat `PaymentSetup`), l'IBAN part normalisé.
 */
export function toSepaPayload(values: FormValues, mandateReference: string): PaymentMethodInput {
  return {
    details: {
      type: 'sepa',
      iban: normalizeIban(text(values['iban'])),
      holder_name: text(values['holderName']),
    },
    remote_payment_method_id: mandateReference,
  };
}

/** Le virement bancaire n'a rien à saisir : la référence est le numéro de chaque facture. */
export const toBankTransferPayload = (): PaymentMethodInput => ({ details: { type: 'in_person' } });

/** Choisir le moyen de paiement d'une facture parmi les moyens VALIDES du locataire. */
export function payInvoiceSchema(methods: ContractPaymentMethod[]) {
  return z.object({ paymentMethodId: oneOf(methods.map((method) => method.id ?? '').filter(Boolean)) });
}

export function payInvoiceFields(
  t: TFunction,
  methods: ContractPaymentMethod[],
  labelOf: (method: ContractPaymentMethod) => string,
): FieldSpec[] {
  return [
    {
      name: 'paymentMethodId',
      kind: 'select',
      label: t('billing.invoices.pay.field'),
      required: true,
      wide: true,
      options: methods
        .filter((method) => method.id)
        .map((method) => ({ value: method.id ?? '', label: labelOf(method) })),
    },
  ];
}

/** Le favori d'abord, sinon le premier : le choix que fait aussi `GET /paymentmethods?favorite|random`. */
export const defaultPaymentMethodId = (methods: ContractPaymentMethod[]) =>
  (methods.find((method) => method.favorite) ?? methods[0])?.id ?? '';

export function generateInvoiceSchema(t: TFunction) {
  return z.object({
    month: z
      .custom<string>(nonEmpty, 'required')
      .refine((value) => MONTH.test(text(value)), t('billing.invoices.generate.errors.month')),
  });
}

export function generateInvoiceFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'month',
      kind: 'text',
      label: t('billing.invoices.generate.field'),
      description: t('billing.invoices.generate.fieldHint'),
      placeholder: '2026-09',
      required: true,
      wide: true,
    },
  ];
}

// --- essai (administrateur de la PLATEFORME, 2026-11-06) ----------------------------------------

/** `YYYY-MM-DD` : la fin d'un essai borné, saisie comme une date (fin de journée UTC). */
export const DAY = /^\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])$/u;

const bounded = (values: Record<string, unknown>) => values['unlimited'] !== true;
const numeric = (value: unknown) =>
  typeof value === 'number' ? value : typeof value === 'string' && value.trim() !== '' ? Number(value) : NaN;

export function trialSchema(t: TFunction) {
  return z
    .object({
      unlimited: z.unknown().optional(),
      expire: z.unknown().optional(),
      amount: z.unknown().optional(),
    })
    .superRefine((values, ctx) => {
      if (!bounded(values)) return;
      if (!DAY.test(text(values.expire)))
        ctx.addIssue({
          code: 'custom',
          path: ['expire'],
          message: t('billing.paymentMethods.trial.errors.expire'),
        });
      const amount = numeric(values.amount);
      if (!Number.isFinite(amount) || amount < 0)
        ctx.addIssue({
          code: 'custom',
          path: ['amount'],
          message: t('billing.paymentMethods.trial.errors.amount'),
        });
    });
}

/** Valeurs de départ : un essai SANS fin (le geste que l'opérateur vient faire), ou celles de l'essai en place. */
export function trialDefaults(details?: ContractPaymentMethod['details']): FormValues {
  const amount = amountValue(details?.amount);
  return {
    unlimited: details ? details.unlimited === true : true,
    expire: details?.expire ? details.expire.slice(0, 10) : '',
    ...(amount === undefined ? {} : { amount }),
  };
}

export function trialFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'unlimited',
      kind: 'switch',
      label: t('billing.paymentMethods.trial.fields.unlimited'),
      description: t('billing.paymentMethods.trial.fields.unlimitedHint'),
      wide: true,
    },
    {
      name: 'expire',
      kind: 'text',
      label: t('billing.paymentMethods.trial.fields.expire'),
      description: t('billing.paymentMethods.trial.fields.expireHint'),
      placeholder: '2026-12-31',
      required: true,
      visibleWhen: bounded,
    },
    {
      name: 'amount',
      kind: 'number',
      label: t('billing.paymentMethods.trial.fields.amount'),
      description: t('billing.paymentMethods.trial.fields.amountHint'),
      min: 0,
      required: true,
      visibleWhen: bounded,
    },
  ];
}

/** Les détails d'un essai : sans fin (`unlimited` seul) ou borné (fin de journée UTC, plafond en euros). */
export function toTrialDetails(values: FormValues): TrialInput {
  if (!bounded(values)) return { type: 'trial', unlimited: true };
  return {
    type: 'trial',
    expire: `${text(values['expire'])}T23:59:59Z`,
    amount: { amount: numeric(values['amount']).toFixed(2), currency: 'EUR' },
  };
}

export const toTrialPayload = (values: FormValues): PaymentMethodInput => ({
  details: toTrialDetails(values),
});
