// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { defineTool } from './types.ts';
import { fileContent, id, items, pageQuery, pageShape, paged, pick, withForbiddenHint } from './shared.ts';

/**
 * Lecture — facturation du locataire (lot L01, 2026-10-10) : factures, transactions, moyens de
 * paiement, fournisseur de paiement. LECTURE SEULE : payer une facture, ajouter un mandat ou
 * solder une transaction restent des gestes humains (console).
 *
 * Toutes ces opérations exigent `/tenant/admin` sur le locataire (`PaymentMethodManager`,
 * `TransactionManager#asTenantAdministrator`) : une Application d'agent sans ce rôle reçoit 403,
 * et le hint dit lequel manque. Un IBAN ne sort que masqué (le serveur le masque déjà ; la
 * projection repasse derrière).
 */
export const BILLING_FORBIDDEN_HINT =
  'La facturation du locataire (factures, transactions, moyens de paiement) exige le rôle /tenant/admin sur le locataire. ' +
  "Ne pas réessayer : le dire à l'utilisateur, un administrateur l'accorde à l'Application de l'agent.";

const withBillingHint = <T>(call: Promise<T>) => withForbiddenHint(call, BILLING_FORBIDDEN_HINT);

const INVOICE_FIELDS = [
  'id',
  'kind',
  'status',
  'credited_invoice_id',
  'credit_note_id',
  'start_period',
  'end_period',
  'sub_total',
  'taxes_total',
  'total',
  'created',
] as const;

const TRANSACTION_FIELDS = [
  'id',
  'status',
  'type',
  'total',
  'invoice_id',
  'provider',
  'payment_method_id',
  'payment_reference',
  'initiator',
  'created',
  'updated',
] as const;

/** Un IBAN en clair (défense en profondeur : le serveur le rend déjà masqué) garde pays, clé et 4 derniers. */
export function maskIban(value: unknown): unknown {
  if (typeof value !== 'string' || /[*•]/u.test(value)) return value;
  const iban = value.replace(/\s+/gu, '').toUpperCase();
  return iban.length < 10 ? value : `${iban.slice(0, 4)} •••• •••• ${iban.slice(-4)}`;
}

function paymentMethodOf(method: unknown) {
  const out = pick(method, ['id', 'provider', 'status', 'favorite', 'created']);
  const details = (method as { details?: Record<string, unknown> } | null)?.details;
  if (details && typeof details === 'object') {
    const projected = pick(details, [
      'type',
      'iban',
      'holder_name',
      'country',
      'mandate_reference',
      'mandate_signed_at',
      'number',
      'expiration_month',
      'expiration_year',
    ]);
    if (projected['iban'] !== undefined) projected['iban'] = maskIban(projected['iban']);
    out['details'] = projected;
  }
  return out;
}

const INVOICE_STATUS = z
  .enum(['UNPAID', 'PAID', 'CANCELLED', 'ISSUED', 'REFUND_DUE'])
  .optional()
  .describe(
    'Only invoices with this status (ISSUED, REFUND_DUE: credit notes; CANCELLED: invoices cancelled by one). Omitted: all.',
  );

const TRANSACTION_STATUS = z
  .enum(['scheduled', 'pending', 'commited', 'succeeded', 'failed', 'cancelled'])
  .optional()
  .describe(
    'Only transactions with this status (`pending`: waiting for a transfer or a debit; `commited`: in a SEPA ' +
      'direct debit file sent to the bank; `cancelled`: its invoice was cancelled by a credit note). Omitted: all.',
  );

export const listInvoices = defineTool({
  name: 'list_invoices',
  title: 'List invoices',
  description:
    'Monthly invoices and credit notes of the tenant, newest period first: number (e.g. GS-2026-0042, also the bank ' +
    'transfer reference), kind (invoice or credit_note), status (UNPAID, PAID, CANCELLED; a credit note: ISSUED ' +
    'or REFUND_DUE), period, amounts excluding and including tax (negative for a credit note). An issued ' +
    'invoice is never deleted: it is cancelled by a credit note numbered in the same sequence ' +
    '(credit_note_id on the invoice, credited_invoice_id on the credit note). Paginated. Requires the ' +
    '/tenant/admin role on the tenant.',
  readOnly: true,
  inputShape: { status: INVOICE_STATUS, ...pageShape },
  operations: [{ method: 'GET', path: '/invoices', operationId: 'findInvoices' }],
  async run(context, args) {
    const { data } = await withBillingHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/invoices',
        query: { ...pageQuery(args), ...(args.status ? { status: args.status } : {}) },
        accept: MEDIA.invoice,
      }),
    );
    return paged(items<unknown>(data), 'invoices', (invoice) => pick(invoice, INVOICE_FIELDS));
  },
});

export const getInvoice = defineTool({
  name: 'get_invoice',
  title: 'Get an invoice',
  description:
    'One invoice or credit note by its number (e.g. GS-2026-0042), with its kind, status, period, amounts and the ' +
    'credit note that cancels it (or the invoice a credit note cancels). With `include_pdf`, also the ' +
    'signed Factur-X PDF as base64 (one more call; bounded by `max_bytes`, default 1 MiB). A 501 feature_disabled on ' +
    'the PDF means rendering is off on this installation: do not retry.',
  readOnly: true,
  inputShape: {
    invoice_id: id('Invoice number, e.g. GS-2026-0042 (GS<n> before 2026-10-27).'),
    include_pdf: z.boolean().optional().describe('Also return the PDF, base64-encoded.'),
    max_bytes: z
      .number()
      .int()
      .min(1)
      .max(4_194_304)
      .optional()
      .describe('Maximum PDF bytes returned (default 1 MiB).'),
  },
  operations: [
    { method: 'GET', path: '/invoices/{invoiceId}', operationId: 'findInvoiceById' },
    {
      method: 'GET',
      path: '/invoices/{invoiceId}?download',
      operationId: 'downloadInvoiceById',
      when: 'include_pdf',
    },
  ],
  async run(context, args) {
    const path = `/invoices/${encodeURIComponent(args.invoice_id)}`;
    const { data } = await withBillingHint(
      context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.invoice }),
    );
    const invoice = pick(data, INVOICE_FIELDS);
    if (!args.include_pdf) return { invoice };
    const { bytes } = await withBillingHint(
      context.api.bytes({ method: 'GET', path: `${path}?download`, accept: 'application/pdf, */*' }),
    );
    return { invoice, pdf: fileContent(bytes, args.max_bytes ?? 1_048_576) };
  },
});

export const listTransactions = defineTool({
  name: 'list_transactions',
  title: 'List transactions',
  description:
    'Payments of the invoices of the tenant, newest first: status (pending = waiting for a bank transfer or ' +
    'a direct debit to be recorded, commited = in a SEPA direct debit file, succeeded, failed, cancelled), invoice number, amount, provider and the payment ' +
    'reference to quote on a transfer. Paginated. Requires the /tenant/admin role on the tenant.',
  readOnly: true,
  inputShape: { status: TRANSACTION_STATUS, ...pageShape },
  operations: [{ method: 'GET', path: '/transactions', operationId: 'findTransactions' }],
  async run(context, args) {
    const { data } = await withBillingHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/transactions',
        query: { ...pageQuery(args), ...(args.status ? { status: args.status } : {}) },
        accept: MEDIA.transaction,
      }),
    );
    return paged(items<unknown>(data), 'transactions', (transaction) =>
      pick(transaction, TRANSACTION_FIELDS),
    );
  },
});

export const getTransaction = defineTool({
  name: 'get_transaction',
  title: 'Get a transaction',
  description:
    'One payment transaction by id: status, amount, the invoice it pays, the payment method used, the payment ' +
    'reference and who initiated it. Requires the /tenant/admin role on the tenant.',
  readOnly: true,
  inputShape: { transaction_id: id('Transaction id.') },
  operations: [{ method: 'GET', path: '/transactions/{transactionId}', operationId: 'findTransactionById' }],
  async run(context, args) {
    const { data } = await withBillingHint(
      context.api.call<unknown>({
        method: 'GET',
        path: `/transactions/${encodeURIComponent(args.transaction_id)}`,
        accept: MEDIA.transaction,
      }),
    );
    return { transaction: pick(data, TRANSACTION_FIELDS) };
  },
});

export const listPaymentMethods = defineTool({
  name: 'list_payment_methods',
  title: 'List payment methods',
  description:
    'Payment methods of the tenant: kind (sepa direct debit, in_person bank transfer, credit_card, trial), ' +
    'status, which one is the favorite (it settles the invoices), and for a SEPA mandate its holder, masked IBAN ' +
    'and unique mandate reference. Requires the /tenant/admin role on the tenant.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/paymentmethods', operationId: 'findPaymentMethods' }],
  async run(context) {
    const { data } = await withBillingHint(
      context.api.call<unknown>({ method: 'GET', path: '/paymentmethods', accept: MEDIA.paymentmethod }),
    );
    const methods = items<unknown>(data).items.map(paymentMethodOf);
    return {
      total: methods.length,
      favorite: (methods.find((method) => method['favorite'] === true)?.['id'] as string | undefined) ?? null,
      payment_methods: methods,
    };
  },
});

export const getPaymentProvider = defineTool({
  name: 'get_payment_provider',
  title: 'Get the payment provider',
  description:
    'Which payment provider the installation uses. `manual` (default, no external service): SEPA direct debit ' +
    'under a mandate, or bank transfer to the returned coordinates with the invoice number as reference. ' +
    '`stripe`: card payments through Stripe. Requires the /tenant/admin role on the tenant.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/stripe/public-key', operationId: 'stripePublicKey' }],
  async run(context) {
    const { data } = await withBillingHint(
      context.api.call<unknown>({ method: 'GET', path: '/stripe/public-key', accept: 'application/json' }),
    );
    // La clé publiable Stripe est PUBLIQUE par nature (elle part dans le navigateur) ; on ne la
    // rend pas pour autant : un agent n'en a pas l'usage.
    const configuration = pick(data, [
      'provider',
      'bank_transfer',
      'sepa_creditor_identifier',
      'sepa_creditor_name',
    ]);
    return { ...configuration, provider: configuration['provider'] ?? 'manual' };
  },
});

/** Les 6 outils de lecture de la facturation (lot L01). */
export const billingReadTools = [
  listInvoices,
  getInvoice,
  listTransactions,
  getTransaction,
  listPaymentMethods,
  getPaymentProvider,
];
