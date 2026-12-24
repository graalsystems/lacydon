// SPDX-License-Identifier: Apache-2.0
import { JSON_PATCH } from '@/features/billing/billing-api';
import {
  sepaMandateDefaults,
  toBankTransferPayload,
  toSepaPayload,
  toTrialDetails,
  toTrialPayload,
  trialDefaults,
} from '@/features/billing/billing-forms';
import { billingDb } from './billing-db';
import { toEstimationRequest } from '@/features/billing/pricing/pricing-model';

/**
 * Contract test cases for **billing** (lot L01, `handlers.contract.test.ts` adds them to
 * `CASES`): each handler of `billing-handlers.ts`, with request bodies produced by the
 * SAME encoders as the screens (`billing-forms.ts`) — what the console sends is validated against
 * the contract, not a shape written by hand for the test.
 */
export type BillingCase = {
  name: string;
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  status: number;
  setup?: () => void;
};

const TRIAL_PATCH = (details: unknown) => [{ op: 'replace', path: '/details', value: details }];

const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

export function billingCases(): BillingCase[] {
  return [
    // --- supplier ----------------------------------------------------------------------
    { name: 'L01 payment provider', method: 'GET', path: '/stripe/public-key', status: 200 },
    { name: 'L01 prepare a SEPA mandate', method: 'POST', path: '/stripe/create-setup-intent', status: 200 },
    // --- payment methods -----------------------------------------------------------------
    {
      name: 'L01 payment methods',
      method: 'GET',
      path: '/paymentmethods',
      accept: vnd('paymentmethod'),
      status: 200,
    },
    {
      name: 'L01 sign a SEPA mandate',
      method: 'POST',
      path: '/paymentmethods',
      body: toSepaPayload(
        {
          ...sepaMandateDefaults(),
          holderName: 'Énergie Démo SAS',
          iban: 'FR76 3000 6000 0112 3456 7890 189',
          accept: true,
        },
        'GRAAL-K7MW3QX9PZ4TB2HE',
      ),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'L01 add bank transfer',
      method: 'POST',
      path: '/paymentmethods',
      body: toBankTransferPayload(),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'L01 set the favorite',
      method: 'PATCH',
      path: '/paymentmethods/pm_transfer',
      body: [{ op: 'replace', path: '/favorite', value: true }],
      contentType: JSON_PATCH,
      accept: vnd('paymentmethod'),
      status: 200,
    },
    {
      name: 'L01 delete a payment method',
      method: 'DELETE',
      path: '/paymentmethods/pm_transfer',
      status: 202,
    },
    // --- trial and methods without an external provider (2026-11-06) ---------------------------
    {
      name: 'Trial: UMR from the manual provider, whatever the provider',
      method: 'POST',
      path: '/stripe/create-setup-intent',
      query: 'provider=manual',
      status: 200,
    },
    {
      name: 'Open-ended trial set by the platform',
      method: 'POST',
      path: '/paymentmethods',
      body: toTrialPayload({ ...trialDefaults(), unlimited: true }),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'Time-limited trial set by the platform',
      method: 'POST',
      path: '/paymentmethods',
      body: toTrialPayload({ unlimited: false, expire: '2026-12-31', amount: 500 }),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'Trial made time-limited by the platform',
      method: 'PATCH',
      path: '/paymentmethods/pm_trial',
      body: TRIAL_PATCH(toTrialDetails({ unlimited: false, expire: '2026-12-31', amount: 500 })),
      contentType: JSON_PATCH,
      accept: vnd('paymentmethod'),
      status: 200,
      setup: () => billingDb.seedTrial(),
    },
    {
      name: 'Favorite trial removed by the platform',
      method: 'DELETE',
      path: '/paymentmethods/pm_trial',
      status: 202,
      setup: () => billingDb.seedTrial(),
    },
    {
      name: 'L01 the favorite cannot be deleted',
      method: 'DELETE',
      path: '/paymentmethods/pm_sepa_energie',
      status: 400,
    },
    // --- invoices ------------------------------------------------------------------------
    {
      name: 'L01 invoices',
      method: 'GET',
      path: '/invoices',
      query: 'page=0&size=20',
      accept: vnd('invoice'),
      status: 200,
    },
    {
      name: 'L01 unpaid invoices',
      method: 'GET',
      path: '/invoices',
      query: 'page=0&size=20&status=UNPAID',
      accept: vnd('invoice'),
      status: 200,
    },
    { name: 'L01 invoice', method: 'GET', path: '/invoices/GS41', accept: vnd('invoice'), status: 200 },
    {
      name: 'L01 unknown invoice',
      method: 'GET',
      path: '/invoices/GS999',
      accept: vnd('invoice'),
      status: 404,
    },
    {
      name: 'L01 PDF of an invoice',
      method: 'GET',
      path: '/invoices/GS41',
      query: 'download',
      accept: 'application/pdf, */*',
      status: 200,
    },
    {
      name: 'L01 generate a month’s invoice',
      method: 'POST',
      path: '/invoices',
      query: 'month=2026-09',
      accept: vnd('invoice'),
      status: 201,
    },
    {
      name: 'L01 one invoice per month',
      method: 'POST',
      path: '/invoices',
      query: 'month=2026-08',
      accept: vnd('invoice'),
      status: 400,
    },
    {
      name: 'L01 cancel an invoice with a credit note',
      method: 'POST',
      path: '/invoices/GS41/credit-notes',
      accept: vnd('invoice'),
      status: 201,
    },
    {
      name: 'L01 a canceled invoice cannot be canceled twice',
      method: 'POST',
      path: '/invoices/GS38/credit-notes',
      accept: vnd('invoice'),
      status: 400,
    },
    {
      name: 'L01 credit note for an unknown invoice',
      method: 'POST',
      path: '/invoices/GS999/credit-notes',
      accept: vnd('invoice'),
      status: 404,
    },
    // --- SEPA direct debits ------------------------------------------------------------
    {
      name: 'L01 SEPA file with no direct debit due',
      method: 'POST',
      path: '/sepa/direct-debits',
      query: 'collection_date=2026-10-20',
      accept: 'application/xml, */*',
      status: 204,
    },
    {
      name: 'L01 SEPA file, unreadable date',
      method: 'POST',
      path: '/sepa/direct-debits',
      query: 'collection_date=tomorrow',
      accept: 'application/xml, */*',
      status: 400,
    },
    // --- transactions --------------------------------------------------------------------
    {
      name: 'L01 transactions',
      method: 'GET',
      path: '/transactions',
      query: 'page=0&size=20',
      accept: vnd('transaction'),
      status: 200,
    },
    {
      name: 'L01 collected transactions',
      method: 'GET',
      path: '/transactions',
      query: 'page=0&size=20&status=succeeded',
      accept: vnd('transaction'),
      status: 200,
    },
    {
      name: 'L01 pay an invoice',
      method: 'POST',
      path: '/transactions',
      query: 'invoiceId=GS41&paymentMethodId=pm_transfer',
      accept: vnd('transaction'),
      status: 201,
    },
    {
      name: 'L01 a paid invoice cannot be paid again',
      method: 'POST',
      path: '/transactions',
      query: 'invoiceId=GS40&paymentMethodId=pm_transfer',
      accept: vnd('transaction'),
      status: 400,
    },
    {
      name: 'L01 transaction',
      method: 'GET',
      path: '/transactions/txn_gs40',
      accept: vnd('transaction'),
      status: 200,
    },
    {
      name: 'L01 transaction already settled',
      method: 'PATCH',
      path: '/transactions/txn_gs40',
      body: [{ op: 'replace', path: '/status', value: 'succeeded' }],
      contentType: JSON_PATCH,
      accept: vnd('transaction'),
      status: 400,
    },
    // --- pricing (ADR 0089): the price list and the estimate, with the request the calculator sends --------
    { name: 'ADR 0089 price grid', method: 'GET', path: '/prices', accept: vnd('price'), status: 200 },
    {
      name: 'ADR 0089 estimate charges',
      method: 'POST',
      path: '/estimations',
      body: toEstimationRequest(
        [
          { id: 'charge-1', reference: 'Standard_Compute_C1_v1', instances: 2, minutes: 90 },
          { id: 'charge-2', reference: 'Standard_GPU_N1_v1', instances: 1, minutes: 1440 },
        ],
        new Set(['Standard_Compute_C1_v1', 'Standard_GPU_N1_v1']),
      ),
      contentType: vnd('estimation'),
      accept: vnd('estimation'),
      status: 200,
    },
  ];
}

/**
 * Deviations OF THE CONTRACT, not of the mocks: the backend returns the `Error` body for every business
 * refusal (`StandardErrorCodes.<CODE>.wrapAsException`, rendered by the common error handler), and the
 * contract declares these 400 "Bad Request" WITHOUT a body. The test requires the deviation to still be there.
 */
const NO_BODY_400 = (code: string, operation: string) => ({
  proof:
    `billing: \`StandardErrorCodes.${code}.wrapAsException\` returns an Error body (error media type) — ` +
    `merged.yaml declares the 400 of \`${operation}\` without content`,
  symptom: 'media type "application/vnd.graal.systems.v1.error+json" not declared (no body)',
});

export const BILLING_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'L01 the favorite cannot be deleted': NO_BODY_400('CAN_NOT_DELETE_FAVORITE', 'deletePaymentMethodById'),
  'L01 one invoice per month': NO_BODY_400('INVOICE_ALREADY_EXISTS', 'createInvoice'),
  'L01 a paid invoice cannot be paid again': NO_BODY_400('INVOICE_ALREADY_PAID', 'createTransaction'),
};
