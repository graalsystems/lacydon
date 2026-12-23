// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import type {
  ContractPaymentMethod,
  ContractTransaction,
  PaymentDetails,
} from '@/features/billing/billing-api';
import { NOW } from '@/features/design-lab/fixtures';
import { isValidIban, MONTH, normalizeIban } from '@/features/billing/billing-model';
import { runtimeEnv } from '@/lib/env';
import { billingDb, notPlatformAdmin, stripeProvider } from './billing-db';
import { CURRENT_USER, page } from './db';
import { forbiddenFor, withoutAdmin } from './no-admin';

/**
 * MSW handlers of **billing** (lot L01): payment provider, payment methods,
 * invoices (PDF included), transactions. Paths, statuses and media types of the contract, validated against
 * `merged.yaml` by `handlers.contract.test.ts` (cases of `handlers.contract.billing.ts`).
 *
 * Permissions, like the backend: everything requires `/tenant/admin` (ordinary member of the e2e: 403);
 * generating an invoice and settling a transaction require the PLATFORM administrator (same e2e as
 * `GET /tenants`: `graal.mock.tenants = forbidden` → 403).
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const JSON_MEDIA = { 'Content-Type': 'application/json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const error = (status: number, code: string, reason: string) =>
  HttpResponse.json({ code, message: reason, reason }, { status, headers: MEDIA('error') });
const forbiddenAdmin = () => forbiddenFor('/tenant/admin');
const forbiddenPlatform = () => forbiddenFor('platform administrator');

type Operations = { op?: unknown; path?: unknown; value?: unknown }[];

async function readJson(request: Request): Promise<unknown> {
  const text = await request.text();
  if (!text) return undefined;
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return undefined;
  }
}

const pageOf = <T>(request: Request, items: T[]) => {
  const url = new URL(request.url);
  return page(items, Number(url.searchParams.get('page') ?? 0), Number(url.searchParams.get('size') ?? 200));
};

/** A minimal PDF, enough for a reader to open it (one blank page). */
const PDF = `%PDF-1.4
1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj
2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj
3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 595 842]>>endobj
trailer<</Root 1 0 R>>
%%EOF
`;

/** A reduced `pain.008.001.08` (header and one `DrctDbtTxInf` per debit), enough for a download. */
function sepaFile(presented: ContractTransaction[], collectionDate: string): string {
  const total = presented.reduce((sum, item) => sum + Number(item.total?.amount ?? 0), 0).toFixed(2);
  const debits = presented
    .map(
      (item) =>
        `<DrctDbtTxInf><PmtId><EndToEndId>${item.invoice_id ?? ''}</EndToEndId></PmtId>` +
        `<InstdAmt Ccy="EUR">${item.total?.amount ?? '0.00'}</InstdAmt></DrctDbtTxInf>`,
    )
    .join('');
  return (
    `<?xml version="1.0" encoding="UTF-8"?>\n<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.008.001.08">` +
    `<CstmrDrctDbtInitn><GrpHdr><MsgId>GRAAL-SDD-MOCK</MsgId><NbOfTxs>${presented.length}</NbOfTxs>` +
    `<CtrlSum>${total}</CtrlSum></GrpHdr><PmtInf><ReqdColltnDt>${collectionDate}</ReqdColltnDt>${debits}</PmtInf>` +
    `</CstmrDrctDbtInitn></Document>\n`
  );
}

/**
 * The details of a trial, like `PaymentMethodManager#prepareTrial`: `unlimited`, `expire` and `amount` are
 * reserved to the PLATFORM administrator (403 `UNAUTHORIZED` otherwise); without them, 30 days and 200 EUR.
 */
function trialFrom(raw: unknown): PaymentDetails | Response {
  const details = (raw ?? {}) as { unlimited?: unknown; expire?: unknown; amount?: { amount?: unknown } };
  const privileged =
    details.unlimited !== undefined || details.expire !== undefined || details.amount !== undefined;
  if (privileged && notPlatformAdmin()) return forbiddenPlatform();
  if (details.unlimited === true) return { type: 'trial', unlimited: true };
  const amount = details.amount?.amount === undefined ? 200 : Number(details.amount.amount);
  if (!Number.isFinite(amount) || amount < 0)
    return error(400, 'INVALID_PAYMENT_METHOD', 'Invalid payment method: negative trial amount');
  const expire =
    typeof details.expire === 'string' && !Number.isNaN(new Date(details.expire).getTime())
      ? new Date(details.expire).toISOString()
      : new Date(NOW.getTime() + 30 * 86_400_000).toISOString();
  return { type: 'trial', expire, amount: { amount: amount.toFixed(2), currency: 'EUR' } };
}

export function billingHandlers() {
  return [
    // --- payment provider ------------------------------------------------------------------
    http.get(route('/stripe/public-key'), () =>
      withoutAdmin() ? forbiddenAdmin() : HttpResponse.json(billingDb.provider(), { headers: JSON_MEDIA }),
    ),

    http.post(route('/stripe/create-setup-intent'), ({ request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const provider = billingDb.provider();
      // `?provider=manual`: the UMR of a declared mandate, even under Stripe (2026-11-06); any other value: 400.
      const wanted = new URL(request.url).searchParams.get('provider');
      if (wanted && wanted !== 'manual')
        return error(
          400,
          'PAYMENT_PROVIDER_UNSUPPORTED',
          `Payment method setup is not supported by provider ${wanted}`,
        );
      // Stripe: the `client_secret` of a SetupIntent, which Stripe.js confirms (fake, never a real secret).
      if (provider.provider === 'stripe' && wanted !== 'manual')
        return HttpResponse.json(
          {
            provider: 'stripe',
            client_secret: `seti_mock_${String(billingDb.issueMandate().slice(-4))}_secret_mock`,
          },
          { headers: JSON_MEDIA },
        );
      return HttpResponse.json(
        {
          provider: 'manual',
          mandate_reference: billingDb.issueMandate(),
          ...(provider.sepa_creditor_identifier
            ? { sepa_creditor_identifier: provider.sepa_creditor_identifier }
            : {}),
          ...(provider.sepa_creditor_name ? { sepa_creditor_name: provider.sepa_creditor_name } : {}),
        },
        { headers: JSON_MEDIA },
      );
    }),

    // --- payment methods -----------------------------------------------------------------
    http.get(route('/paymentmethods'), () =>
      withoutAdmin()
        ? forbiddenAdmin()
        : HttpResponse.json(billingDb.paymentMethods(), { headers: MEDIA('paymentmethod') }),
    ),

    http.post(route('/paymentmethods'), async ({ request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const body = (await readJson(request)) as
        | {
            details?: { type?: unknown; iban?: unknown; holder_name?: unknown };
            remote_payment_method_id?: unknown;
          }
        | undefined;
      const type = body?.details?.type;
      let method: ContractPaymentMethod;
      if (type === 'sepa') {
        const iban = typeof body?.details?.iban === 'string' ? normalizeIban(body.details.iban) : '';
        const holder = typeof body?.details?.holder_name === 'string' ? body.details.holder_name.trim() : '';
        const reference =
          typeof body?.remote_payment_method_id === 'string' ? body.remote_payment_method_id : '';
        if (!isValidIban(iban) || !holder)
          return error(
            400,
            'INVALID_PAYMENT_METHOD',
            'Invalid payment method: IBAN and holder name are required',
          );
        // The UMR (`remote_payment_method_id`) comes from `create-setup-intent`; without it, the backend
        // refuses a SEPA method (`PaymentMethodManager#createPaymentMethod`, "Missing remote id").
        if (!reference) return error(400, 'UNKNOWN', 'Missing remote id when creating payment method');
        method = {
          // A `GRAAL-` UMR comes from the manual provider, even under Stripe (`PaymentMethodManager#providerFor`).
          provider: reference.startsWith('GRAAL-') || !stripeProvider() ? 'manual' : 'stripe',
          status: 'succeeded',
          remote_payment_method_id: reference,
          details: {
            type: 'sepa',
            // like ManualPaymentProviderAdapterImpl.maskIban: country, check digits, last 4 characters
            iban: `${iban.slice(0, 4)}${'*'.repeat(Math.max(0, iban.length - 8))}${iban.slice(-4)}`,
            country: iban.slice(0, 2),
            holder_name: holder,
            // `mandate_signed_at`: set by `addPaymentMethod`, on the mock clock.
            mandate_reference: reference,
          },
        };
      } else if (type === 'credit_card') {
        // Stripe: graal receives only the `pm_…` id confirmed by Stripe.js, and re-reads the card from
        // Stripe (`StripePaymentProviderAdapterImpl`): last four digits and expiry only.
        const remote =
          typeof body?.remote_payment_method_id === 'string' ? body.remote_payment_method_id : '';
        if (!stripeProvider() || !remote.startsWith('pm_'))
          return error(
            400,
            'PAYMENT_PROVIDER_UNSUPPORTED',
            'Payment method credit_card is not supported by provider manual',
          );
        method = {
          provider: 'stripe',
          status: 'succeeded',
          remote_payment_method_id: remote,
          details: {
            type: 'credit_card',
            number: '**** **** **** 4242',
            expiration_month: '12',
            expiration_year: '2030',
          },
        };
      } else if (type === 'in_person') {
        method = { provider: 'platform', status: 'succeeded', details: { type: 'in_person' } };
      } else if (type === 'trial') {
        const trial = trialFrom(body?.details);
        if (trial instanceof Response) return trial;
        method = { provider: 'platform', status: 'succeeded', details: trial };
      } else {
        return error(400, 'INVALID_PAYMENT_METHOD', `Invalid payment method ${String(type)}`);
      }
      const stored = billingDb.addPaymentMethod(method);
      return HttpResponse.json(stored, {
        status: 201,
        headers: { ...MEDIA('paymentmethod'), Location: `/api/v1/paymentmethods/${stored.id ?? ''}` },
      });
    }),

    http.patch(route('/paymentmethods/:paymentMethodId'), async ({ params, request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const id = String(params['paymentMethodId']);
      const method = billingDb.paymentMethod(id);
      if (!method) return error(404, 'PAYMENT_METHOD_NOT_FOUND', `Payment method ${id} not found`);
      const operations = ((await readJson(request)) ?? []) as Operations;
      // The trial is changed in one block (`replace /details`): platform only, same type (2026-11-06).
      const details = operations.find((operation) => operation.path === '/details');
      if (
        details &&
        (method.details?.type === 'trial' || (details.value as { type?: unknown })?.type === 'trial')
      ) {
        const value = details.value as { type?: unknown } | undefined;
        if (method.details?.type !== 'trial' || value?.type !== 'trial')
          return error(400, 'INVALID_PAYMENT_METHOD', 'Invalid payment method: a trial does not change type');
        if (notPlatformAdmin()) return forbiddenPlatform();
        const trial = trialFrom(value);
        if (trial instanceof Response) return trial;
        return HttpResponse.json(billingDb.updatePaymentMethod(id, { details: trial, status: 'succeeded' }), {
          headers: MEDIA('paymentmethod'),
        });
      }
      const favorite = operations.find((operation) => operation.path === '/favorite');
      if (favorite?.op === 'replace' && favorite.value === true) {
        if (method.status !== 'succeeded')
          return error(400, 'CAN_NOT_SET_FAVORITE', 'Can not set favorite payment method');
        return HttpResponse.json(billingDb.setFavorite(id), { headers: MEDIA('paymentmethod') });
      }
      return HttpResponse.json(method, { headers: MEDIA('paymentmethod') });
    }),

    http.delete(route('/paymentmethods/:paymentMethodId'), ({ params }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const id = String(params['paymentMethodId']);
      const method = billingDb.paymentMethod(id);
      if (!method) return error(404, 'PAYMENT_METHOD_NOT_FOUND', `Payment method ${id} not found`);
      // The favorite trial is removed by the platform; favorite status passes to the first remaining valid method.
      if (method.details?.type === 'trial' && method.favorite && notPlatformAdmin())
        return forbiddenPlatform();
      if (method.favorite && method.details?.type !== 'trial')
        return error(400, 'CAN_NOT_DELETE_FAVORITE', 'Can not delete favorite payment method');
      billingDb.removePaymentMethod(id);
      return new HttpResponse(null, { status: 202 });
    }),

    // --- invoices ------------------------------------------------------------------------
    http.get(route('/invoices'), ({ request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const status = new URL(request.url).searchParams.get('status');
      return HttpResponse.json(pageOf(request, billingDb.invoices(status)), { headers: MEDIA('invoice') });
    }),

    http.post(route('/invoices'), ({ request }) => {
      if (notPlatformAdmin()) return forbiddenPlatform();
      const month = new URL(request.url).searchParams.get('month') ?? '';
      if (!MONTH.test(month)) return error(400, 'WRONG_TYPE_PARAMETER', `Invalid month ${month}`);
      const existing = billingDb.invoiceForMonth(month);
      if (existing)
        return error(
          400,
          'INVOICE_ALREADY_EXISTS',
          `Invoice ${existing.id ?? ''} already exists for ${month}`,
        );
      const created = billingDb.addInvoice(month);
      return HttpResponse.json(created, {
        status: 201,
        headers: { ...MEDIA('invoice'), Location: `/api/v1/invoices/${created.id ?? ''}` },
      });
    }),

    // `GET /invoices/{id}` and `GET /invoices/{id}?download`: the router chooses on the PRESENCE of
    // `download` (the backend's `RestApiConfig`), MSW does not distinguish the query — a single handler.
    http.get(route('/invoices/:invoiceId'), ({ params, request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const id = String(params['invoiceId']);
      const invoice = billingDb.invoice(id);
      if (!invoice) return error(404, 'INVOICE_NOT_FOUND', `Invoice ${id} not found`);
      if (new URL(request.url).searchParams.has('download'))
        return new HttpResponse(PDF, {
          headers: {
            'Content-Type': 'application/octet-stream',
            'Content-Disposition': `attachment; filename="${id}.pdf"`,
          },
        });
      return HttpResponse.json(invoice, { headers: MEDIA('invoice') });
    }),

    // Cancel through a CREDIT NOTE (`POST /invoices/{id}/credit-notes`, ADR 0038): platform only; an issued
    // invoice is no longer deleted.
    http.post(route('/invoices/:invoiceId/credit-notes'), ({ params }) => {
      if (notPlatformAdmin()) return forbiddenPlatform();
      const id = String(params['invoiceId']);
      const invoice = billingDb.invoice(id);
      if (!invoice) return error(404, 'INVOICE_NOT_FOUND', `Invoice ${id} not found`);
      if (invoice.kind === 'credit_note')
        return error(
          400,
          'INVOICE_NOT_PAYABLE',
          `Invoice ${id} can not be paid: a credit note is not cancelled`,
        );
      if (invoice.status === 'CANCELLED') return error(400, 'INVOICE_CANCELLED', `Invoice ${id} cancelled`);
      const credit = billingDb.cancelInvoice(id);
      return HttpResponse.json(credit, {
        status: 201,
        headers: { ...MEDIA('invoice'), Location: `/api/v1/invoices/${credit?.id ?? ''}` },
      });
    }),

    // --- SEPA direct debits (platform) --------------------------------------------------
    http.post(route('/sepa/direct-debits'), ({ request }) => {
      if (notPlatformAdmin()) return forbiddenPlatform();
      const date = new URL(request.url).searchParams.get('collection_date');
      if (date && !/^\d{4}-\d{2}-\d{2}$/u.test(date))
        return error(400, 'WRONG_TYPE_PARAMETER', `Invalid collection_date ${date}`);
      const presented = billingDb.presentDirectDebits();
      if (presented.length === 0) return new HttpResponse(null, { status: 204 });
      return new HttpResponse(sepaFile(presented, date ?? '2026-10-13'), {
        headers: {
          'Content-Type': 'application/xml',
          'Content-Disposition': 'attachment; filename="GRAAL-SDD-MOCK.xml"',
        },
      });
    }),

    // --- transactions --------------------------------------------------------------------
    http.get(route('/transactions'), ({ request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const status = new URL(request.url).searchParams.get('status');
      return HttpResponse.json(pageOf(request, billingDb.transactions(status)), {
        headers: MEDIA('transaction'),
      });
    }),

    http.post(route('/transactions'), ({ request }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const url = new URL(request.url);
      const invoiceId = url.searchParams.get('invoiceId') ?? '';
      const paymentMethodId = url.searchParams.get('paymentMethodId') ?? '';
      const invoice = billingDb.invoice(invoiceId);
      if (!invoice) return error(404, 'INVOICE_NOT_FOUND', `Invoice ${invoiceId} not found`);
      const method = billingDb.paymentMethod(paymentMethodId);
      if (!method)
        return error(404, 'PAYMENT_METHOD_NOT_FOUND', `Payment method ${paymentMethodId} not found`);
      if (invoice.status === 'PAID')
        return error(400, 'INVOICE_ALREADY_PAID', `Invoice ${invoiceId} already paid`);
      if (invoice.status === 'CANCELLED')
        return error(400, 'INVOICE_CANCELLED', `Invoice ${invoiceId} cancelled`);
      if (invoice.kind === 'credit_note')
        return error(400, 'INVOICE_NOT_PAYABLE', `Invoice ${invoiceId} can not be paid: a credit note`);
      // `manual` provider (bank transfer, declared SEPA): `pending`, reference = the invoice number.
      const transaction = billingDb.addTransaction({
        type: 'payment',
        status: 'pending',
        provider: 'manual',
        invoice_id: invoiceId,
        payment_method_id: paymentMethodId,
        payment_reference: invoiceId,
        initiator: CURRENT_USER.id,
        ...(invoice.total ? { total: invoice.total } : {}),
      });
      return HttpResponse.json(transaction, {
        status: 201,
        headers: { ...MEDIA('transaction'), Location: `/api/v1/transactions/${transaction.id ?? ''}` },
      });
    }),

    http.get(route('/transactions/:transactionId'), ({ params }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const id = String(params['transactionId']);
      const transaction = billingDb.transaction(id);
      if (!transaction) return error(404, 'TRANSACTION_NOT_FOUND', `Transaction ${id} not found`);
      return HttpResponse.json(transaction, { headers: MEDIA('transaction') });
    }),

    http.patch(route('/transactions/:transactionId'), async ({ params, request }) => {
      if (notPlatformAdmin()) return forbiddenPlatform();
      const id = String(params['transactionId']);
      const transaction = billingDb.transaction(id);
      if (!transaction) return error(404, 'TRANSACTION_NOT_FOUND', `Transaction ${id} not found`);
      const operations = ((await readJson(request)) ?? []) as Operations;
      const [operation] = operations;
      const status = operation?.value;
      if (
        operations.length !== 1 ||
        operation?.op !== 'replace' ||
        operation.path !== '/status' ||
        (status !== 'succeeded' && status !== 'failed')
      )
        return error(400, 'INVALID_PATCH', 'Only replace /status with succeeded or failed is accepted');
      if (transaction.provider === 'stripe')
        return error(400, 'TRANSACTION_NOT_SETTLEABLE', 'A Stripe transaction is settled by its webhook');
      if (
        transaction.status !== 'pending' &&
        transaction.status !== 'scheduled' &&
        transaction.status !== 'commited'
      )
        return error(
          400,
          'TRANSACTION_NOT_SETTLEABLE',
          `Transaction ${id} is already ${transaction.status ?? ''}`,
        );
      const settled = billingDb.updateTransaction(id, { status });
      if (status === 'succeeded' && transaction.invoice_id)
        billingDb.markInvoice(transaction.invoice_id, 'PAID');
      return HttpResponse.json(settled, { headers: MEDIA('transaction') });
    }),
  ];
}
