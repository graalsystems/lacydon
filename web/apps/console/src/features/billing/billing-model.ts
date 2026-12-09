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
 * Règles pures de l'aire Facturation (testées par `billing-model.test.ts`) : montants, IBAN,
 * statuts et gestes permis. Aucun texte : les écrans traduisent les clés qu'elles rendent.
 */

export type BadgeTone = 'success' | 'info' | 'secondary' | 'destructive' | 'warning' | 'scheduled';

/** Le montant du contrat est une chaîne (`"1234.50"`) ; un nombre est accepté aussi. */
export function amountValue(amount: ContractAmount | undefined): number | undefined {
  if (!amount) return undefined;
  const raw = typeof amount.amount === 'number' ? amount.amount : Number.parseFloat(amount.amount ?? '');
  return Number.isFinite(raw) ? raw : undefined;
}

/** `1 234,50 €` ; `undefined` quand le contrat ne porte pas de montant lisible. */
export function formatAmount(amount: ContractAmount | undefined, locale: string): string | undefined {
  const value = amountValue(amount);
  if (value === undefined) return undefined;
  return formatMoney(value, amount?.currency || 'EUR', locale);
}

/** IBAN sans espaces, en capitales : la forme que le serveur reçoit. */
export const normalizeIban = (value: string) => value.replace(/\s+/gu, '').toUpperCase();

/**
 * Contrôle ISO 13616 (clé mod 97) avant tout aller-retour : un IBAN mal recopié se refuse ici, pas
 * au premier prélèvement.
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
 * Un IBAN tel qu'on l'AFFICHE : `FR76 •••• •••• 0189`. Le serveur le rend déjà masqué
 * (`FR76*******************0189`, fournisseur manuel ; `FR**…0189` par Stripe) : on n'en garde que le
 * pays, la clé et les 4 derniers caractères ; s'il arrivait en clair, la console le masque elle-même.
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

/** Groupes de 4 pour la lecture d'un IBAN d'opérateur (coordonnées de virement, publiques). */
export const groupIban = (value: string) => normalizeIban(value).replace(/(.{4})(?=.)/gu, '$1 ');

// --- statuts --------------------------------------------------------------------------------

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

/** Grille des statuts de la console : planifié/en attente = ambre, en cours = bleu. */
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

// --- gestes permis --------------------------------------------------------------------------

/** Seule une facture IMPAYÉE se paie. */
export const isPayable = (invoice: ContractInvoice | undefined) =>
  invoice?.kind !== 'credit_note' && invoiceStatus(invoice?.status) === 'UNPAID';

/** S'annule par un avoir : une FACTURE (pas un avoir) qui n'est pas déjà annulée (ADR 0038). */
export const isCancellable = (invoice: ContractInvoice | undefined) =>
  Boolean(invoice?.id) && invoice?.kind !== 'credit_note' && invoiceStatus(invoice?.status) !== 'CANCELLED';

/** Un moyen de paiement utilisable pour payer : valide. */
export const isUsable = (method: ContractPaymentMethod) => paymentMethodStatus(method.status) === 'succeeded';

/**
 * « Toujours une méthode » (2026-11-06) : ce qui manque au locataire pour régler ses factures.
 * `none` = aucun moyen ; `invalid` = des moyens, aucun valide ; `undefined` = au moins un valide.
 */
export function missingPaymentMethod(
  methods: ContractPaymentMethod[] | undefined,
): 'none' | 'invalid' | undefined {
  if (!methods) return undefined;
  if (methods.length === 0) return 'none';
  return methods.some(isUsable) ? undefined : 'invalid';
}

/** L'essai : sans fin (`unlimited`), ou borné par une date et un plafond. */
export type TrialState =
  | { kind: 'unlimited' }
  | { kind: 'bounded'; expire?: string | undefined; amount?: ContractAmount | undefined };

export function trialState(method: ContractPaymentMethod): TrialState | undefined {
  if (method.details?.type !== 'trial') return undefined;
  if (method.details.unlimited === true) return { kind: 'unlimited' };
  return { kind: 'bounded', expire: method.details.expire, amount: method.details.amount };
}

/** Devient favori : valide et pas déjà favori (`CAN_NOT_SET_FAVORITE` sinon). */
export const canBecomeFavorite = (method: ContractPaymentMethod) =>
  isUsable(method) && method.favorite !== true;

/**
 * Se solde à la main : une transaction encore ouverte (`scheduled`, `pending` — la liste
 * `TransactionManager.SETTLEABLE` du backend), que Stripe ne gère pas (son webhook la solde, et
 * `commited` est un prélèvement Stripe en cours). Le serveur refuse le reste en 400 ; la console ne
 * le propose pas.
 */
export function isSettleable(transaction: ContractTransaction | undefined): boolean {
  const status = transactionStatus(transaction?.status);
  // `commited` : un prélèvement présenté dans un fichier SEPA (ADR 0038), soldé une fois le relevé lu.
  if (status !== 'scheduled' && status !== 'pending' && status !== 'commited') return false;
  return transaction?.provider !== 'stripe';
}

// --- périodes -------------------------------------------------------------------------------

export const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/u;

/** Le mois à facturer par défaut : le mois PRÉCÉDENT celui de `now`, en `YYYY-MM`. */
export function previousMonth(now: Date): string {
  const year = now.getUTCFullYear();
  const month = now.getUTCMonth(); // 0 = janvier : le mois précédent, en base 1
  return month === 0 ? `${year - 1}-12` : `${year}-${String(month).padStart(2, '0')}`;
}

/** « septembre 2026 » pour une facture mensuelle, sinon la plage « 1 sept. – 15 sept. 2026 ». */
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

/** Date courte d'un horodatage du contrat, `—` géré par l'écran. */
export function formatDate(value: string | undefined, locale: string): string | undefined {
  if (!value) return undefined;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return undefined;
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(date);
}

/**
 * Le JOUR d'une échéance, lu en UTC : la fin d'un essai saisie « 2026-12-31 » part à 23:59:59 UTC, et
 * reste le 31 décembre affiché à Paris (où il est déjà le 1er janvier à 00:59).
 */
export function formatDay(value: string | undefined, locale: string): string | undefined {
  if (!value) return undefined;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return undefined;
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeZone: 'UTC' }).format(date);
}

/** Nom du fichier proposé au téléchargement : le numéro de facture, sans caractère de chemin. */
export const invoiceFilename = (invoiceId: string) => `${invoiceId.replace(/[^A-Za-z0-9._-]/gu, '_')}.pdf`;
