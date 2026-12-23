// SPDX-License-Identifier: Apache-2.0
import { defineTabs } from '@/features/admin/shared/tabs';

/**
 * Shared constants of the billing screens (outside the `.tsx` files, so that Vite's hot
 * reload keeps components alone in their files).
 */

/**
 * Guard of the actions: `/tenant/admin`, like the backend (`PaymentMethodManager`,
 * `TransactionManager#asTenantAdministrator`). Reads included: an ordinary member gets 403.
 */
export const billingGuard = (tenantId: string) => ({
  permission: '/tenant/admin',
  resource: { type: 'tenant', id: tenantId },
});

/** Contract codes that have a translated text (`billing.paymentMethods.errors.<CODE>`). */
export const PAYMENT_METHOD_CODES = ['CAN_NOT_DELETE_FAVORITE', 'CAN_NOT_SET_FAVORITE'] as const;

export const INVOICE_TABS = defineTabs(['summary', 'transactions'] as const);
export type InvoiceTab = (typeof INVOICE_TABS.ids)[number];

export const TRANSACTION_TABS = defineTabs(['summary'] as const);
export type TransactionTab = (typeof TRANSACTION_TABS.ids)[number];

/**
 * What the console can add (`?kind=` of the add screen), WHATEVER the provider (2026-11-06):
 * the declared SEPA mandate and the bank transfer depend on no external service; the card is only offered
 * under Stripe with a publishable key; the trial, to the PLATFORM administrator only.
 */
export const NEW_PAYMENT_KINDS = ['sepa', 'transfer', 'card', 'trial'] as const;
export type NewPaymentKind = (typeof NEW_PAYMENT_KINDS)[number];
export const parseNewPaymentKind = (value: unknown): NewPaymentKind =>
  NEW_PAYMENT_KINDS.find((kind) => kind === value) ?? 'sepa';

/** The choices offered: card if Stripe has a publishable key, trial for the platform. */
export function offeredPaymentKinds(options: { card: boolean; trial: boolean }): NewPaymentKind[] {
  return NEW_PAYMENT_KINDS.filter(
    (kind) => (kind !== 'card' || options.card) && (kind !== 'trial' || options.trial),
  );
}
