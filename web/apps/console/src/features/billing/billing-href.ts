// SPDX-License-Identifier: Apache-2.0
/**
 * Adresses de l'aire **Facturation** (lot L01), un seul endroit : une facture renvoie à ses
 * transactions, une transaction à sa facture et à son moyen de paiement.
 *
 * Au niveau du tenant, comme au contrat (`/invoices`, `/transactions`, `/paymentmethods` ne sont
 * pas portés par un projet), sous un préfixe `billing/` qui les regroupe.
 */
const enc = encodeURIComponent;

export const billingHref = {
  root: (tenant: string) => `/${tenant}/billing`,
  /** ADR 0089 : la grille à la minute et la calculatrice, lisibles par tout membre du locataire. */
  pricing: (tenant: string) => `/${tenant}/billing/pricing`,
  invoices: (tenant: string) => `/${tenant}/billing/invoices`,
  invoice: (tenant: string, id: string) => `/${tenant}/billing/invoices/${enc(id)}`,
  transactions: (tenant: string) => `/${tenant}/billing/transactions`,
  transaction: (tenant: string, id: string) => `/${tenant}/billing/transactions/${enc(id)}`,
  paymentMethods: (tenant: string) => `/${tenant}/billing/payment-methods`,
  newPaymentMethod: (tenant: string) => `/${tenant}/billing/payment-methods/new`,
};
