// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, vndMediaType, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Facturation (lot L01, 2026-10-10) — tags `paymentmethod`, `invoice`, `transaction`, `stripe` du
 * contrat. Appels typés locaux, comme les aires récentes (le client orval n'est ni versionné ni
 * exporté par `@graal/api`).
 *
 * Ce que le contrat et le backend disent (lecture de `billing/`, contrat du 2026-10-10) :
 *   - lectures ET écritures exigent `/tenant/admin` sur le locataire (`PaymentMethodManager`,
 *     `TransactionManager#asTenantAdministrator`) : un membre ordinaire reçoit 403 dès la lecture ;
 *   - générer la facture d'un mois (`POST /invoices?month=`) et solder une transaction à la main
 *     (`PATCH /transactions/{id}`) sont réservés à l'administrateur de la PLATEFORME
 *     (`RbacService#isPlatformAdministrator`) ;
 *   - le fournisseur de paiement par défaut est `manual` (aucun service externe) : prélèvement SEPA
 *     sous un mandat signé dans la console, ou virement aux coordonnées de l'opérateur, la référence
 *     du virement étant le numéro de facture ; `stripe` seulement quand l'opérateur l'a configuré ;
 *   - le favori ne se supprime pas (400 `CAN_NOT_DELETE_FAVORITE`) ; seul un moyen valide
 *     (`succeeded`) devient favori (400 `CAN_NOT_SET_FAVORITE`).
 */

/** `common-v100.yaml#/components/schemas/Amount` : le montant est une CHAÎNE au contrat. */
export type ContractAmount = { amount?: string | number; currency?: string };

/** `ISSUED` et `REFUND_DUE` : les statuts d'un avoir (ADR 0038). */
export const INVOICE_STATUSES = ['UNPAID', 'PAID', 'CANCELLED', 'ISSUED', 'REFUND_DUE'] as const;
export type InvoiceStatus = (typeof INVOICE_STATUSES)[number];

export type ContractInvoice = {
  /** Numéro de facture ou d'avoir (`GS-2026-0042` depuis D7, `GS42` avant) : c'est aussi la référence d'un virement. */
  id?: string;
  tenant_id?: string;
  status?: string;
  created?: string;
  start_period?: string;
  end_period?: string;
  total?: ContractAmount;
  sub_total?: ContractAmount;
  taxes_total?: ContractAmount;
  /** `invoice` ou `credit_note` : une facture émise s'annule par un avoir, jamais supprimée (ADR 0038). */
  kind?: 'invoice' | 'credit_note' | string;
  /** Sur un avoir : la facture qu'il annule. */
  credited_invoice_id?: string;
  /** Sur une facture annulée : son avoir. */
  credit_note_id?: string;
  metadata?: Record<string, unknown>;
};

export const TRANSACTION_STATUSES = [
  'scheduled',
  'pending',
  'commited',
  'succeeded',
  'failed',
  'cancelled',
] as const;
export type TransactionStatus = (typeof TRANSACTION_STATUSES)[number];

export type ContractTransaction = {
  id?: string;
  tenant_id?: string;
  type?: string;
  total?: ContractAmount;
  invoice_id?: string;
  /** `manual`, `stripe` ou `platform`. */
  provider?: string;
  status?: string;
  remote_transaction_id?: string;
  payment_method_id?: string;
  /** Référence à porter sur le virement (le numéro de facture), ou la RUM d'un prélèvement SEPA. */
  payment_reference?: string;
  initiator?: string;
  metadata?: Record<string, unknown>;
  created?: string;
  updated?: string;
};

/** `Details` du contrat (discriminant `type`) : `sepa`, `in_person`, `credit_card`, `trial`, `paypal`. */
export type PaymentDetails = {
  type?: string;
  iban?: string;
  holder_name?: string;
  mandate_reference?: string;
  mandate_signed_at?: string;
  country?: string;
  bank_code?: string;
  branch_code?: string;
  number?: string;
  expiration_month?: string;
  expiration_year?: string;
  /** Essai (`trial`) : fin de l'essai (ISO) ; absent sur un essai sans fin. */
  expire?: string;
  /** Essai : plafond consommable pendant l'essai ; absent sur un essai sans fin. */
  amount?: ContractAmount;
  /** Essai sans fin ni plafond, posé par l'administrateur de la PLATEFORME seul (2026-11-06). */
  unlimited?: boolean;
};

export type ContractPaymentMethod = {
  id?: string;
  details?: PaymentDetails;
  provider?: string;
  status?: string;
  remote_payment_method_id?: string;
  favorite?: boolean;
  metadata?: Record<string, unknown>;
  created?: string;
  updated?: string;
};

export type BankTransferCoordinates = { beneficiary?: string; iban?: string; bic?: string };

/** `GET /stripe/public-key` : le fournisseur de paiement en service et ce qu'il faut à la console. */
export type PaymentProviderConfiguration = {
  provider?: 'manual' | 'stripe';
  public_key?: string;
  bank_transfer?: BankTransferCoordinates;
  sepa_creditor_identifier?: string;
  sepa_creditor_name?: string;
};

/** `POST /stripe/create-setup-intent` : avec `manual`, la référence unique de mandat (RUM) à signer. */
export type PaymentSetup = {
  provider?: 'manual' | 'stripe';
  client_secret?: string;
  mandate_reference?: string;
  sepa_creditor_identifier?: string;
  sepa_creditor_name?: string;
};

/** Corps de `POST /paymentmethods` que la console sait produire (fournisseur `manual`). */
export type PaymentMethodInput =
  | { details: { type: 'sepa'; iban: string; holder_name: string }; remote_payment_method_id: string }
  | { details: { type: 'in_person' } }
  /** Fournisseur `stripe` : la carte confirmée par Stripe.js, connue de graal par son seul `pm_…`. */
  | { details: { type: 'credit_card' }; remote_payment_method_id: string }
  /**
   * Essai : borné (`expire`, `amount`) ou sans fin (`unlimited`). Les bornes et `unlimited` ne sont
   * acceptés que de l'administrateur de la PLATEFORME (403 `UNAUTHORIZED` sinon).
   */
  | { details: TrialInput };

export type TrialInput = { type: 'trial'; unlimited?: boolean; expire?: string; amount?: ContractAmount };

const enc = encodeURIComponent;
/** Média des éditions : JSON Patch, tel que le contrat l'écrit pour `updatePaymentMethod` et `updateTransaction`. */
export const JSON_PATCH = 'application/json-patch+json;charset=UTF-8';

type PageQuery = { page?: number; size?: number; status?: string | undefined };
const pageParams = ({ page, size, status }: PageQuery) => ({
  page: page ?? 0,
  size: size ?? BILLING_PAGE_SIZE,
  ...(status ? { status } : {}),
});

export const BILLING_PAGE_SIZE = 20;

// --- fournisseur de paiement ---------------------------------------------------------------

export const getPaymentProvider = (signal?: AbortSignal) =>
  apiFetch<PaymentProviderConfiguration>({ url: '/stripe/public-key', method: 'GET', signal });

/**
 * Sans corps : le serveur prépare la RUM (manual) ou un SetupIntent (stripe). `provider: 'manual'`
 * tire une RUM même quand Stripe est en service : le mandat SEPA déclaré et le virement ne dépendent
 * d'aucun fournisseur externe (2026-11-06).
 */
export const createPaymentSetup = (provider?: 'manual') =>
  apiFetch<PaymentSetup>({
    url: '/stripe/create-setup-intent',
    method: 'POST',
    ...(provider ? { params: { provider } } : {}),
  });

// --- moyens de paiement --------------------------------------------------------------------

export const listPaymentMethods = (signal?: AbortSignal) =>
  apiFetch<ContractPaymentMethod[]>({
    url: '/paymentmethods',
    method: 'GET',
    resource: 'paymentmethod',
    signal,
  });

/** Média `application/vnd.graal.systems.v1.paymentmethod+json`, exigé par le routeur. */
export const createPaymentMethod = (input: PaymentMethodInput) =>
  apiFetch<ContractPaymentMethod>({
    url: '/paymentmethods',
    method: 'POST',
    data: input,
    resource: 'paymentmethod',
  });

/** Le favori change par un JSON Patch sur `/favorite` (jamais un PUT complet). */
export const setFavoritePaymentMethod = (paymentMethodId: string) =>
  apiFetch<ContractPaymentMethod>({
    url: `/paymentmethods/${enc(paymentMethodId)}`,
    method: 'PATCH',
    data: [{ op: 'replace', path: '/favorite', value: true }],
    headers: { 'Content-Type': JSON_PATCH, Accept: vndMediaType('paymentmethod') },
  });

/**
 * Administrateur de la PLATEFORME : changer l'essai d'un locataire (sans fin, ou borné). Les détails se
 * remplacent d'un bloc : `replace /details` (JSON Patch) ; un autre appelant reçoit 403.
 */
export const updateTrial = (paymentMethodId: string, details: TrialInput) =>
  apiFetch<ContractPaymentMethod>({
    url: `/paymentmethods/${enc(paymentMethodId)}`,
    method: 'PATCH',
    data: [{ op: 'replace', path: '/details', value: details }],
    headers: { 'Content-Type': JSON_PATCH, Accept: vndMediaType('paymentmethod') },
  });

/** 202 sans corps ; 400 `CAN_NOT_DELETE_FAVORITE` sur le favori (sauf l'essai, retiré par la plateforme). */
export const deletePaymentMethod = (paymentMethodId: string) =>
  apiFetch<void>({ url: `/paymentmethods/${enc(paymentMethodId)}`, method: 'DELETE' });

// --- factures ------------------------------------------------------------------------------

export const listInvoices = async (query: PageQuery, signal?: AbortSignal) =>
  toPage(
    await apiFetch<SpringPage<ContractInvoice> | ContractInvoice[]>({
      url: '/invoices',
      method: 'GET',
      params: pageParams(query),
      resource: 'invoice',
      signal,
    }),
  );

export const getInvoice = (invoiceId: string, signal?: AbortSignal) =>
  apiFetch<ContractInvoice>({
    url: `/invoices/${enc(invoiceId)}`,
    method: 'GET',
    resource: 'invoice',
    signal,
  });

/**
 * Le PDF d'une facture : `GET /invoices/{id}?download`. Le routeur choisit cette route sur la
 * PRÉSENCE de `download` (sinon il rend la facture en JSON) ; `responseType: 'blob'` pose
 * `Accept: *\/*`, ce que le contrat admet (`application/octet-stream`).
 */
export const downloadInvoice = (invoiceId: string) =>
  apiFetch<Blob>({
    url: `/invoices/${enc(invoiceId)}?download`,
    method: 'GET',
    responseType: 'blob',
    headers: { Accept: 'application/pdf, */*' },
  });

/** Administrateur de la plateforme : la facture d'un mois (`YYYY-MM`) du locataire courant. */
export const createInvoice = (month: string) =>
  apiFetch<ContractInvoice>({ url: '/invoices', method: 'POST', params: { month }, resource: 'invoice' });

/**
 * Administrateur de la plateforme : annuler une facture émise par un AVOIR, numéroté dans la même séquence
 * (`POST /invoices/{id}/credit-notes`, 201 avec l'avoir ; ADR 0038). Une facture ne se supprime plus.
 */
export const cancelInvoice = (invoiceId: string) =>
  apiFetch<ContractInvoice>({
    url: `/invoices/${enc(invoiceId)}/credit-notes`,
    method: 'POST',
    resource: 'invoice',
  });

/**
 * Administrateur de la plateforme : le fichier de prélèvement SEPA `pain.008.001.08` des factures dues, tous
 * locataires (`POST /sepa/direct-debits`). `undefined` sur 204 : rien à prélever.
 */
export const createSepaDirectDebits = (collectionDate?: string) =>
  apiFetch<Blob | undefined>({
    url: '/sepa/direct-debits',
    method: 'POST',
    params: collectionDate ? { collection_date: collectionDate } : {},
    responseType: 'blob',
    headers: { Accept: 'application/xml, */*' },
  });

export const isCreditNote = (invoice: ContractInvoice | undefined) => invoice?.kind === 'credit_note';

// --- transactions --------------------------------------------------------------------------

export const listTransactions = async (query: PageQuery, signal?: AbortSignal) =>
  toPage(
    await apiFetch<SpringPage<ContractTransaction> | ContractTransaction[]>({
      url: '/transactions',
      method: 'GET',
      params: pageParams(query),
      resource: 'transaction',
      signal,
    }),
  );

export const getTransaction = (transactionId: string, signal?: AbortSignal) =>
  apiFetch<ContractTransaction>({
    url: `/transactions/${enc(transactionId)}`,
    method: 'GET',
    resource: 'transaction',
    signal,
  });

/** Payer une facture : la transaction naît `pending` avec le fournisseur `manual`. */
export const payInvoice = (invoiceId: string, paymentMethodId: string) =>
  apiFetch<ContractTransaction>({
    url: '/transactions',
    method: 'POST',
    params: { invoiceId, paymentMethodId },
    resource: 'transaction',
  });

/** Administrateur de la plateforme : solder une transaction encaissée hors de graal-api. */
export const settleTransaction = (transactionId: string, status: 'succeeded' | 'failed') =>
  apiFetch<ContractTransaction>({
    url: `/transactions/${enc(transactionId)}`,
    method: 'PATCH',
    data: [{ op: 'replace', path: '/status', value: status }],
    headers: { 'Content-Type': JSON_PATCH, Accept: vndMediaType('transaction') },
  });

// --- cache ---------------------------------------------------------------------------------

export const billingKeys = {
  provider: (tenant: string) => [tenant, 'billing', 'provider'] as const,
  paymentMethods: (tenant: string) => [tenant, 'billing', 'payment-methods'] as const,
  invoices: (tenant: string) => [tenant, 'billing', 'invoices'] as const,
  invoicePage: (tenant: string, page: number, status: string) =>
    [tenant, 'billing', 'invoices', page, status] as const,
  invoice: (tenant: string, id: string) => [tenant, 'billing', 'invoice', id] as const,
  transactions: (tenant: string) => [tenant, 'billing', 'transactions'] as const,
  transactionPage: (tenant: string, page: number, status: string) =>
    [tenant, 'billing', 'transactions', page, status] as const,
  transaction: (tenant: string, id: string) => [tenant, 'billing', 'transaction', id] as const,
};

export const paymentProviderQuery = (tenant: string) =>
  queryOptions({
    queryKey: billingKeys.provider(tenant),
    queryFn: ({ signal }) => getPaymentProvider(signal),
  });

export const paymentMethodsQuery = (tenant: string) =>
  queryOptions({
    queryKey: billingKeys.paymentMethods(tenant),
    queryFn: ({ signal }) => listPaymentMethods(signal),
  });

export const invoicesQuery = (tenant: string, page: number, status = '') =>
  queryOptions<NormalizedPage<ContractInvoice>>({
    queryKey: billingKeys.invoicePage(tenant, page, status),
    queryFn: ({ signal }) => listInvoices({ page, status }, signal),
    placeholderData: keepPreviousData,
  });

export const invoiceQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: billingKeys.invoice(tenant, id),
    queryFn: ({ signal }) => getInvoice(id, signal),
  });

export const transactionsQuery = (tenant: string, page: number, status = '') =>
  queryOptions<NormalizedPage<ContractTransaction>>({
    queryKey: billingKeys.transactionPage(tenant, page, status),
    queryFn: ({ signal }) => listTransactions({ page, status }, signal),
    placeholderData: keepPreviousData,
  });

/** Les transactions d'UNE facture : le contrat n'a pas de filtre `invoiceId`, on lit une page large. */
export const invoiceTransactionsQuery = (tenant: string) =>
  queryOptions({
    queryKey: [...billingKeys.transactions(tenant), 'all'] as const,
    queryFn: ({ signal }) => listTransactions({ page: 0, size: 200 }, signal),
  });

export const transactionQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: billingKeys.transaction(tenant, id),
    queryFn: ({ signal }) => getTransaction(id, signal),
  });
