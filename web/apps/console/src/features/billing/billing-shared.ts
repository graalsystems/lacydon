// SPDX-License-Identifier: Apache-2.0
import { defineTabs } from '@/features/admin/shared/tabs';

/**
 * Constantes partagées des écrans de facturation (hors des `.tsx`, pour que le rechargement à
 * chaud de Vite garde les composants seuls dans leurs fichiers).
 */

/**
 * Garde des gestes : `/tenant/admin`, comme le backend (`PaymentMethodManager`,
 * `TransactionManager#asTenantAdministrator`). Lectures comprises : un membre ordinaire reçoit 403.
 */
export const billingGuard = (tenantId: string) => ({
  permission: '/tenant/admin',
  resource: { type: 'tenant', id: tenantId },
});

/** Codes du contrat qui ont un texte traduit (`billing.paymentMethods.errors.<CODE>`). */
export const PAYMENT_METHOD_CODES = ['CAN_NOT_DELETE_FAVORITE', 'CAN_NOT_SET_FAVORITE'] as const;

export const INVOICE_TABS = defineTabs(['summary', 'transactions'] as const);
export type InvoiceTab = (typeof INVOICE_TABS.ids)[number];

export const TRANSACTION_TABS = defineTabs(['summary'] as const);
export type TransactionTab = (typeof TRANSACTION_TABS.ids)[number];

/**
 * Ce que la console sait ajouter (`?kind=` de l'écran d'ajout), QUEL QUE SOIT le fournisseur (2026-11-06) :
 * le mandat SEPA déclaré et le virement ne dépendent d'aucun service externe ; la carte n'est proposée que
 * sous Stripe avec une clé publiable ; l'essai, à l'administrateur de la PLATEFORME seul.
 */
export const NEW_PAYMENT_KINDS = ['sepa', 'transfer', 'card', 'trial'] as const;
export type NewPaymentKind = (typeof NEW_PAYMENT_KINDS)[number];
export const parseNewPaymentKind = (value: unknown): NewPaymentKind =>
  NEW_PAYMENT_KINDS.find((kind) => kind === value) ?? 'sepa';

/** Les choix offerts : carte si Stripe a une clé publiable, essai pour la plateforme. */
export function offeredPaymentKinds(options: { card: boolean; trial: boolean }): NewPaymentKind[] {
  return NEW_PAYMENT_KINDS.filter(
    (kind) => (kind !== 'card' || options.card) && (kind !== 'trial' || options.trial),
  );
}
