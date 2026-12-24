// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import { nonEmpty, oneOf, requiredText, text } from '@/features/admin/shared/form-helpers';
import type { ContractPaymentMethod, PaymentMethodInput, TrialInput } from './billing-api';
import { amountValue, isValidIban, MONTH, normalizeIban } from './billing-model';

/**
 * Billing forms (lot L01): SEPA direct debit mandate, payment of an invoice,
 * generation of a month's invoice. Pure, tested by `billing-forms.test.ts`; what they
 * produce is also validated against the contract (`handlers.contract.billing.ts`).
 */

/** Account holder: the debtor named on the mandate. 70 characters, the limit of the SEPA schema. */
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
 * The body of `POST /paymentmethods` for a SEPA mandate: the UMR prepared by the server comes back as
 * `remote_payment_method_id` (`PaymentSetup` contract), the IBAN is sent normalized.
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

/** The bank transfer has nothing to enter: the reference is the number of each invoice. */
export const toBankTransferPayload = (): PaymentMethodInput => ({ details: { type: 'in_person' } });

/** Choose an invoice's payment method among the VALID methods of the tenant. */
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

/** The favorite first, otherwise the first one: the choice `GET /paymentmethods?favorite|random` also makes. */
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

// --- trial (PLATFORM administrator, 2026-11-06) -------------------------------------------------

/** `YYYY-MM-DD`: the end of a bounded trial, entered as a date (end of day UTC). */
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

/** Initial values: a trial WITHOUT end (the action the operator comes to do), or those of the current trial. */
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

/** The details of a trial: without end (`unlimited` alone) or bounded (end of day UTC, cap in euros). */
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
