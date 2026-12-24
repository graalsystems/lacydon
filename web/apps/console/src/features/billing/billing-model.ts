// SPDX-License-Identifier: Apache-2.0
import { formatMoney } from '@/features/admin/usage/usage-model';
import {
  INVOICE_STATUSES,
  TRANSACTION_STATUSES,
  type ContractAmount,
  type ContractInvoice,
  type ContractPaymentMethod,
  type ContractTransaction,
  type InvoiceStatus,
  type TransactionStatus,
} from './billing-api';

/**
 * Pure rules of the Billing area (tested by `billing-model.test.ts`): amounts, IBAN,
 * statuses and allowed actions. No text: the screens translate the keys they return.
 */

export type BadgeTone = 'success' | 'info' | 'secondary' | 'destructive' | 'warning' | 'scheduled';

/** The contract's amount is a string (`"1234.50"`); a number is accepted too. */
export function amountValue(amount: ContractAmount | undefined): number | undefined {
  if (!amount) return undefined;
  const raw = typeof amount.amount === 'number' ? amount.amount : Number.parseFloat(amount.amount ?? '');
  return Number.isFinite(raw) ? raw : undefined;
}

/** `€1,234.50`; `undefined` when the contract carries no readable amount. */
export function formatAmount(amount: ContractAmount | undefined, locale: string): string | undefined {
  const value = amountValue(amount);
  if (value === undefined) return undefined;
  return formatMoney(value, amount?.currency || 'EUR', locale);
}

/** IBAN without spaces, in capitals: the form the server receives. */
export const normalizeIban = (value: string) => value.replace(/\s+/gu, '').toUpperCase();

/**
 * ISO 13616 check (mod 97 check digits) before any round trip: a mistyped IBAN is rejected here, not
 * at the first direct debit.
 */
export function isValidIban(value: string): boolean {
  const iban = normalizeIban(value);
  if (!/^[A-Z]{2}\d{2}[A-Z0-9]{11,30}$/u.test(iban)) return false;
  const rearranged = `${iban.slice(4)}${iban.slice(0, 4)}`;
  let remainder = 0;
  for (const char of rearranged) {
    const digits = /[A-Z]/u.test(char) ? String(char.charCodeAt(0) - 55) : char;
    for (const digit of digits) remainder = (remainder * 10 + Number(digit)) % 97;
  }
  return remainder === 1;
}

/**
 * An IBAN as it is DISPLAYED: `FR76 •••• •••• 0189`. The server already returns it masked
 * (`FR76*******************0189`, manual provider; `FR**…0189` by Stripe): we keep only the
 * country, the check digits and the last 4 characters; if it arrived in clear, the console masks it itself.
 */
export function maskIban(value: string | undefined): string | undefined {
  if (!value) return undefined;
  if (/[*•]/u.test(value)) {
    const raw = value.replace(/\s/gu, '');
    return raw.length >= 8 ? `${raw.slice(0, 4)} •••• •••• ${raw.slice(-4)}` : value;
  }
  const iban = normalizeIban(value);
  if (iban.length < 10) return value;
  return `${iban.slice(0, 4)} •••• •••• ${iban.slice(-4)}`;
}

/** Groups of 4 for reading an operator's IBAN (bank transfer details, public). */
export const groupIban = (value: string) => normalizeIban(value).replace(/(.{4})(?=.)/gu, '$1 ');

// --- statuses --------------------------------------------------------------------------------

export const invoiceStatus = (value: string | undefined): InvoiceStatus | undefined =>
  INVOICE_STATUSES.find((status) => status === value?.toUpperCase());

export const INVOICE_TONE: Record<InvoiceStatus, BadgeTone> = {
  PAID: 'success',
  UNPAID: 'warning',
  CANCELLED: 'secondary',
  ISSUED: 'info',
  REFUND_DUE: 'warning',
};

export const transactionStatus = (value: string | undefined): TransactionStatus | undefined =>
  TRANSACTION_STATUSES.find((status) => status === value?.toLowerCase());

/** The console's status grid: scheduled/pending = amber, in progress = blue. */
export const TRANSACTION_TONE: Record<TransactionStatus, BadgeTone> = {
  scheduled: 'scheduled',
  pending: 'scheduled',
  commited: 'info',
  succeeded: 'success',
  failed: 'destructive',
  cancelled: 'secondary',
};

export const PAYMENT_METHOD_STATUSES = ['succeeded', 'pending', 'failed'] as const;
export type PaymentMethodStatus = (typeof PAYMENT_METHOD_STATUSES)[number];
export const paymentMethodStatus = (value: string | undefined): PaymentMethodStatus | undefined =>
  PAYMENT_METHOD_STATUSES.find((status) => status === value?.toLowerCase());
export const PAYMENT_METHOD_TONE: Record<PaymentMethodStatus, BadgeTone> = {
  succeeded: 'success',
  pending: 'scheduled',
  failed: 'destructive',
};

export const PAYMENT_KINDS = ['sepa', 'in_person', 'credit_card', 'trial', 'paypal'] as const;
export type PaymentKind = (typeof PAYMENT_KINDS)[number];
export const paymentKind = (method: ContractPaymentMethod): PaymentKind | undefined =>
  PAYMENT_KINDS.find((kind) => kind === method.details?.type);

// --- allowed gestures -------------------------------------------------------------------------

/** Only an UNPAID invoice can be paid. */
export const isPayable = (invoice: ContractInvoice | undefined) =>
  invoice?.kind !== 'credit_note' && invoiceStatus(invoice?.status) === 'UNPAID';

/** Canceled by a credit note: an INVOICE (not a credit note) that is not already canceled (ADR 0038). */
export const isCancellable = (invoice: ContractInvoice | undefined) =>
  Boolean(invoice?.id) && invoice?.kind !== 'credit_note' && invoiceStatus(invoice?.status) !== 'CANCELLED';

/** A payment method usable to pay: valid. */
export const isUsable = (method: ContractPaymentMethod) => paymentMethodStatus(method.status) === 'succeeded';

/**
 * "Always a method" (2026-11-06): what the tenant lacks to settle its invoices.
 * `none` = no method; `invalid` = methods, none valid; `undefined` = at least one valid.
 */
export function missingPaymentMethod(
  methods: ContractPaymentMethod[] | undefined,
): 'none' | 'invalid' | undefined {
  if (!methods) return undefined;
  if (methods.length === 0) return 'none';
  return methods.some(isUsable) ? undefined : 'invalid';
}

/** The trial: without end (`unlimited`), or bounded by a date and a cap. */
export type TrialState =
  | { kind: 'unlimited' }
  | { kind: 'bounded'; expire?: string | undefined; amount?: ContractAmount | undefined };

export function trialState(method: ContractPaymentMethod): TrialState | undefined {
  if (method.details?.type !== 'trial') return undefined;
  if (method.details.unlimited === true) return { kind: 'unlimited' };
  return { kind: 'bounded', expire: method.details.expire, amount: method.details.amount };
}

/** Becomes favorite: valid and not already favorite (`CAN_NOT_SET_FAVORITE` otherwise). */
export const canBecomeFavorite = (method: ContractPaymentMethod) =>
  isUsable(method) && method.favorite !== true;

/**
 * Settled by hand: a transaction still open (`scheduled`, `pending` — the backend's
 * `TransactionManager.SETTLEABLE` list), which Stripe does not manage (its webhook settles it, and
 * `commited` is a Stripe direct debit in progress). The server rejects the rest with 400; the console does not
 * offer it.
 */
export function isSettleable(transaction: ContractTransaction | undefined): boolean {
  const status = transactionStatus(transaction?.status);
  // `commited`: a direct debit presented in a SEPA file (ADR 0038), settled once the statement is read.
  if (status !== 'scheduled' && status !== 'pending' && status !== 'commited') return false;
  return transaction?.provider !== 'stripe';
}

// --- periods --------------------------------------------------------------------------------

export const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/u;

/** The default month to invoice: the month BEFORE that of `now`, as `YYYY-MM`. */
export function previousMonth(now: Date): string {
  const year = now.getUTCFullYear();
  const month = now.getUTCMonth(); // 0 = January: the previous month, 1-based
  return month === 0 ? `${year - 1}-12` : `${year}-${String(month).padStart(2, '0')}`;
}

/** "September 2026" for a monthly invoice, otherwise the range "Sep 1 – Sep 15, 2026". */
export function formatPeriod(
  start: string | undefined,
  end: string | undefined,
  locale: string,
): string | undefined {
  if (!start) return undefined;
  const from = new Date(start);
  if (Number.isNaN(from.getTime())) return undefined;
  const to = end ? new Date(end) : undefined;
  const monthly =
    to !== undefined &&
    !Number.isNaN(to.getTime()) &&
    from.getUTCDate() === 1 &&
    to.getTime() - from.getTime() >= 27 * 86_400_000 &&
    to.getTime() - from.getTime() <= 32 * 86_400_000;
  if (monthly || !to || Number.isNaN(to.getTime()))
    return new Intl.DateTimeFormat(locale, { month: 'long', year: 'numeric', timeZone: 'UTC' }).format(from);
  const day = new Intl.DateTimeFormat(locale, {
    day: 'numeric',
    month: 'short',
    year: 'numeric',
    timeZone: 'UTC',
  });
  return `${day.format(from)} – ${day.format(to)}`;
}

/** Short date of a contract timestamp, `—` handled by the screen. */
export function formatDate(value: string | undefined, locale: string): string | undefined {
  if (!value) return undefined;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return undefined;
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(date);
}

/**
 * The DAY of a due date, read in UTC: the end of a trial entered as "2026-12-31" is sent at 23:59:59 UTC, and
 * stays December 31 as displayed in Paris (where it is already January 1 at 00:59).
 */
export function formatDay(value: string | undefined, locale: string): string | undefined {
  if (!value) return undefined;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return undefined;
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeZone: 'UTC' }).format(date);
}

/** File name offered for download: the invoice number, without path characters. */
export const invoiceFilename = (invoiceId: string) => `${invoiceId.replace(/[^A-Za-z0-9._-]/gu, '_')}.pdf`;
