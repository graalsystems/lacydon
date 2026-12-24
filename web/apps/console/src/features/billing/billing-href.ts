// SPDX-License-Identifier: Apache-2.0
/**
 * Addresses of the **Billing** area (lot L01), a single place: an invoice links to its
 * transactions, a transaction to its invoice and its payment method.
 *
 * At the tenant level, as in the contract (`/invoices`, `/transactions`, `/paymentmethods` are
 * not carried by a project), under a `billing/` prefix that groups them.
 */
const enc = encodeURIComponent;

export const billingHref = {
  root: (tenant: string) => `/${tenant}/billing`,
  /** ADR 0089: the per-minute price list and the calculator, readable by any member of the tenant. */
  pricing: (tenant: string) => `/${tenant}/billing/pricing`,
  invoices: (tenant: string) => `/${tenant}/billing/invoices`,
  invoice: (tenant: string, id: string) => `/${tenant}/billing/invoices/${enc(id)}`,
  transactions: (tenant: string) => `/${tenant}/billing/transactions`,
  transaction: (tenant: string, id: string) => `/${tenant}/billing/transactions/${enc(id)}`,
  paymentMethods: (tenant: string) => `/${tenant}/billing/payment-methods`,
  newPaymentMethod: (tenant: string) => `/${tenant}/billing/payment-methods/new`,
};
