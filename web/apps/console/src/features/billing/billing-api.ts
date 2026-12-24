// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, vndMediaType, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Billing (lot L01, 2026-10-10) — tags `paymentmethod`, `invoice`, `transaction`, `stripe` of the
 * contract. Local typed calls, like the recent areas (the orval client is neither versioned nor
 * exported by `@graal/api`).
 *
 * What the contract and the backend say (reading `billing/`, contract of 2026-10-10):
 *   - reads AND writes require `/tenant/admin` on the tenant (`PaymentMethodManager`,
 *     `TransactionManager#asTenantAdministrator`): an ordinary member gets 403 from the first read;
 *   - generating a month's invoice (`POST /invoices?month=`) and settling a transaction by hand
 *     (`PATCH /transactions/{id}`) are reserved for the PLATFORM administrator
 *     (`RbacService#isPlatformAdministrator`);
 *   - the default payment provider is `manual` (no external service): SEPA direct debit
 *     under a mandate signed in the console, or bank transfer to the operator's bank details, the transfer
 *     reference being the invoice number; `stripe` only when the operator has configured it;
 *   - the favorite cannot be deleted (400 `CAN_NOT_DELETE_FAVORITE`); only a valid method
 *     (`succeeded`) becomes favorite (400 `CAN_NOT_SET_FAVORITE`).
 */

/** `common-v100.yaml#/components/schemas/Amount`: the amount is a STRING in the contract. */
export type ContractAmount = { amount?: string | number; currency?: string };

/** `ISSUED` and `REFUND_DUE`: the statuses of a credit note (ADR 0038). */
export const INVOICE_STATUSES = ['UNPAID', 'PAID', 'CANCELLED', 'ISSUED', 'REFUND_DUE'] as const;
export type InvoiceStatus = (typeof INVOICE_STATUSES)[number];

export type ContractInvoice = {
  /** Invoice or credit note number (`GS-2026-0042` since D7, `GS42` before): it is also a transfer's reference. */
  id?: string;
  tenant_id?: string;
  status?: string;
  created?: string;
  start_period?: string;
  end_period?: string;
  total?: ContractAmount;
  sub_total?: ContractAmount;
  taxes_total?: ContractAmount;
  /** `invoice` or `credit_note`: an issued invoice is canceled by a credit note, never deleted (ADR 0038). */
  kind?: 'invoice' | 'credit_note' | string;
  /** On a credit note: the invoice it cancels. */
  credited_invoice_id?: string;
  /** On a canceled invoice: its credit note. */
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
  /** Reference to put on the bank transfer (the invoice number), or the UMR of a SEPA direct debit. */
  payment_reference?: string;
  initiator?: string;
  metadata?: Record<string, unknown>;
  created?: string;
  updated?: string;
};

/** The contract's `Details` (discriminant `type`): `sepa`, `in_person`, `credit_card`, `trial`, `paypal`. */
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
  /** Trial (`trial`): end of the trial (ISO); absent on a trial without end. */
  expire?: string;
  /** Trial: cap consumable during the trial; absent on a trial without end. */
  amount?: ContractAmount;
  /** Trial without end or cap, set by the PLATFORM administrator only (2026-11-06). */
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

/** `GET /stripe/public-key`: the payment provider in service and what the console needs. */
export type PaymentProviderConfiguration = {
  provider?: 'manual' | 'stripe';
  public_key?: string;
  bank_transfer?: BankTransferCoordinates;
  sepa_creditor_identifier?: string;
  sepa_creditor_name?: string;
};

/** `POST /stripe/create-setup-intent`: with `manual`, the unique mandate reference (UMR) to sign. */
export type PaymentSetup = {
  provider?: 'manual' | 'stripe';
  client_secret?: string;
  mandate_reference?: string;
  sepa_creditor_identifier?: string;
  sepa_creditor_name?: string;
};

/** Body of `POST /paymentmethods` that the console can produce (`manual` provider). */
export type PaymentMethodInput =
  | { details: { type: 'sepa'; iban: string; holder_name: string }; remote_payment_method_id: string }
  | { details: { type: 'in_person' } }
  /** `stripe` provider: the card confirmed by Stripe.js, known to graal only by its `pm_…`. */
  | { details: { type: 'credit_card' }; remote_payment_method_id: string }
  /**
   * Trial: bounded (`expire`, `amount`) or without end (`unlimited`). The bounds and `unlimited` are only
   * accepted from the PLATFORM administrator (403 `UNAUTHORIZED` otherwise).
   */
  | { details: TrialInput };

export type TrialInput = { type: 'trial'; unlimited?: boolean; expire?: string; amount?: ContractAmount };

const enc = encodeURIComponent;
/** Media type of edits: JSON Patch, as the contract writes it for `updatePaymentMethod` and `updateTransaction`. */
export const JSON_PATCH = 'application/json-patch+json;charset=UTF-8';

type PageQuery = { page?: number; size?: number; status?: string | undefined };
const pageParams = ({ page, size, status }: PageQuery) => ({
  page: page ?? 0,
  size: size ?? BILLING_PAGE_SIZE,
  ...(status ? { status } : {}),
});

export const BILLING_PAGE_SIZE = 20;

// --- payment provider ----------------------------------------------------------------------

export const getPaymentProvider = (signal?: AbortSignal) =>
  apiFetch<PaymentProviderConfiguration>({ url: '/stripe/public-key', method: 'GET', signal });

/**
 * Without a body: the server prepares the UMR (manual) or a SetupIntent (stripe). `provider: 'manual'`
 * draws a UMR even when Stripe is in service: the declared SEPA mandate and the bank transfer depend
 * on no external provider (2026-11-06).
 */
export const createPaymentSetup = (provider?: 'manual') =>
  apiFetch<PaymentSetup>({
    url: '/stripe/create-setup-intent',
    method: 'POST',
    ...(provider ? { params: { provider } } : {}),
  });

// --- payment methods -----------------------------------------------------------------------

export const listPaymentMethods = (signal?: AbortSignal) =>
  apiFetch<ContractPaymentMethod[]>({
    url: '/paymentmethods',
    method: 'GET',
    resource: 'paymentmethod',
    signal,
  });

/** Media type `application/vnd.graal.systems.v1.paymentmethod+json`, required by the router. */
export const createPaymentMethod = (input: PaymentMethodInput) =>
  apiFetch<ContractPaymentMethod>({
    url: '/paymentmethods',
    method: 'POST',
    data: input,
    resource: 'paymentmethod',
  });

/** The favorite changes through a JSON Patch on `/favorite` (never a full PUT). */
export const setFavoritePaymentMethod = (paymentMethodId: string) =>
  apiFetch<ContractPaymentMethod>({
    url: `/paymentmethods/${enc(paymentMethodId)}`,
    method: 'PATCH',
    data: [{ op: 'replace', path: '/favorite', value: true }],
    headers: { 'Content-Type': JSON_PATCH, Accept: vndMediaType('paymentmethod') },
  });

/**
 * PLATFORM administrator: change a tenant's trial (without end, or bounded). The details are
 * replaced as a whole: `replace /details` (JSON Patch); another caller gets 403.
 */
export const updateTrial = (paymentMethodId: string, details: TrialInput) =>
  apiFetch<ContractPaymentMethod>({
    url: `/paymentmethods/${enc(paymentMethodId)}`,
    method: 'PATCH',
    data: [{ op: 'replace', path: '/details', value: details }],
    headers: { 'Content-Type': JSON_PATCH, Accept: vndMediaType('paymentmethod') },
  });

/** 202 without a body; 400 `CAN_NOT_DELETE_FAVORITE` on the favorite (except the trial, removed by the platform). */
export const deletePaymentMethod = (paymentMethodId: string) =>
  apiFetch<void>({ url: `/paymentmethods/${enc(paymentMethodId)}`, method: 'DELETE' });

// --- invoices ------------------------------------------------------------------------------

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
 * The PDF of an invoice: `GET /invoices/{id}?download`. The router picks this route on the
 * PRESENCE of `download` (otherwise it returns the invoice as JSON); `responseType: 'blob'` sets
 * `Accept: *\/*`, which the contract allows (`application/octet-stream`).
 */
export const downloadInvoice = (invoiceId: string) =>
  apiFetch<Blob>({
    url: `/invoices/${enc(invoiceId)}?download`,
    method: 'GET',
    responseType: 'blob',
    headers: { Accept: 'application/pdf, */*' },
  });

/** Platform administrator: a month's invoice (`YYYY-MM`) for the current tenant. */
export const createInvoice = (month: string) =>
  apiFetch<ContractInvoice>({ url: '/invoices', method: 'POST', params: { month }, resource: 'invoice' });

/**
 * Platform administrator: cancel an issued invoice with a CREDIT NOTE, numbered in the same sequence
 * (`POST /invoices/{id}/credit-notes`, 201 with the credit note; ADR 0038). An invoice is no longer deleted.
 */
export const cancelInvoice = (invoiceId: string) =>
  apiFetch<ContractInvoice>({
    url: `/invoices/${enc(invoiceId)}/credit-notes`,
    method: 'POST',
    resource: 'invoice',
  });

/**
 * Platform administrator: the SEPA direct debit file `pain.008.001.08` of the invoices due, all
 * tenants (`POST /sepa/direct-debits`). `undefined` on 204: nothing to collect.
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

/** Pay an invoice: the transaction is born `pending` with the `manual` provider. */
export const payInvoice = (invoiceId: string, paymentMethodId: string) =>
  apiFetch<ContractTransaction>({
    url: '/transactions',
    method: 'POST',
    params: { invoiceId, paymentMethodId },
    resource: 'transaction',
  });

/** Platform administrator: settle a transaction collected outside graal-api. */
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

/** The transactions of ONE invoice: the contract has no `invoiceId` filter, we read a large page. */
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
