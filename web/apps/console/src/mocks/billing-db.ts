// SPDX-License-Identifier: Apache-2.0
import { NOW } from '@/features/design-lab/fixtures';
import type {
  ContractInvoice,
  ContractPaymentMethod,
  ContractTransaction,
  PaymentProviderConfiguration,
} from '@/features/billing/billing-api';
import { CURRENT_USER } from './db';

/**
 * MSW billing state (lot L01): payment provider, payment methods, invoices and
 * transactions of the tenant, on the contract shapes. Frozen clock (`NOW`), counter
 * ids: replayable identically in a test.
 *
 * What the mock reproduces from the backend (reading of `billing/`, 2026-10-10):
 *   - the `manual` provider by default (bank transfer, SEPA direct debit under mandate); `stripe` on
 *     e2e request (`sessionStorage['graal.mock.billing-provider'] = 'stripe'`, or `stripe-without-key`
 *     for an installation without a publishable key);
 *   - a SEPA mandate is saved only with its UMR (issued by `POST /stripe/create-setup-intent`);
 *     the IBAN comes back MASKED; the first method becomes favorite; the favorite cannot be deleted;
 *   - paying an invoice creates a `pending` transaction (`manual` provider) whose reference is
 *     the invoice number; settling it `succeeded` marks the invoice `PAID`.
 */
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();

/**
 * Number of a document issued by the mock, in graal-api's format since decision D7 (ADR 0098):
 * `GS-<year>-<rank>`, invoices and credit notes in the same sequence. The seed invoices (GS38…GS41)
 * are "from before D7" and keep their number; the mock resumes their counter, like the
 * `billing-updates-0.6` migration (dev: GS1…GS10 → GS-2026-0011).
 */
const documentNumber = (rank: number, created: string) =>
  `GS-${created.slice(0, 4)}-${String(rank).padStart(4, '0')}`;
const DAY = 86_400_000;

/** UTC bounds of a `YYYY-MM` month, like `InvoiceManager#adminCreateInvoice`. */
export function monthBounds(month: string): { start: string; end: string } {
  const [year, monthIndex] = month.split('-').map(Number) as [number, number];
  const start = Date.UTC(year, monthIndex - 1, 1);
  const end = Date.UTC(year, monthIndex, 1) - 1;
  return { start: new Date(start).toISOString(), end: new Date(end).toISOString() };
}

/** Transactions still open: canceled with their invoice (`cancelOpenTransactions`). */
const OPEN = new Set(['scheduled', 'pending', 'commited']);

const eur = (amount: string) => ({ amount, currency: 'EUR' });

function invoice(id: string, month: string, status: string, subTotal: number): ContractInvoice {
  const { start, end } = monthBounds(month);
  const taxes = Math.round(subTotal * 20) / 100;
  return {
    id,
    tenant_id: 'energie-demo',
    status,
    created: new Date(new Date(end).getTime() + 1 + 2 * 3_600_000).toISOString(),
    start_period: start,
    end_period: end,
    sub_total: eur(subTotal.toFixed(2)),
    taxes_total: eur(taxes.toFixed(2)),
    total: eur((subTotal + taxes).toFixed(2)),
  };
}

export const OPERATOR = {
  name: 'graal operator (demo)',
  ics: 'FR12ZZZ123456',
  /** Public example IBAN (passes the mod 97 check), never a real account. */
  iban: 'FR7630006000011234567890189',
  bic: 'GRALFRPPXXX',
};

/**
 * The initial payment methods (2026-11-06), through `sessionStorage['graal.mock.payment-methods']`:
 *   - absent: a favorite SEPA mandate and bank transfer (the historical seed);
 *   - `empty`: no method ("always one method" banner);
 *   - `invalid`: only a failed SEPA mandate ("no valid method" banner);
 *   - `trial`: a favorite ENDLESS trial, and bank transfer (display, read-only, removal).
 */
const seedMode = () =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.payment-methods');

function seededPaymentMethods(): ContractPaymentMethod[] | undefined {
  const mode = seedMode();
  if (mode === 'empty') return [];
  if (mode === 'invalid')
    return [
      {
        id: 'pm_sepa_rejete',
        provider: 'manual',
        status: 'failed',
        favorite: false,
        remote_payment_method_id: 'GRAAL-K7MW3QX9PZ4TB2HE',
        details: {
          type: 'sepa',
          iban: 'FR76*******************4521',
          country: 'FR',
          holder_name: 'Énergie Démo SAS',
          mandate_reference: 'GRAAL-K7MW3QX9PZ4TB2HE',
          mandate_signed_at: at(-30 * DAY),
        },
        created: at(-30 * DAY),
        updated: at(-2 * DAY),
      },
    ];
  if (mode === 'trial')
    return [
      {
        id: 'pm_trial',
        provider: 'platform',
        status: 'succeeded',
        favorite: true,
        details: { type: 'trial', unlimited: true },
        created: at(-10 * DAY),
        updated: at(-10 * DAY),
      },
      {
        id: 'pm_transfer',
        provider: 'platform',
        status: 'succeeded',
        favorite: false,
        details: { type: 'in_person' },
        created: at(-5 * DAY),
        updated: at(-5 * DAY),
      },
    ];
  return undefined;
}

function fresh() {
  const paymentMethods: ContractPaymentMethod[] = seededPaymentMethods() ?? [
    {
      id: 'pm_sepa_energie',
      provider: 'manual',
      status: 'succeeded',
      favorite: true,
      remote_payment_method_id: 'GRAAL-K7MW3QX9PZ4TB2HD',
      details: {
        type: 'sepa',
        iban: 'FR76*******************4521',
        country: 'FR',
        holder_name: 'Énergie Démo SAS',
        mandate_reference: 'GRAAL-K7MW3QX9PZ4TB2HD',
        mandate_signed_at: at(-120 * DAY),
      },
      created: at(-120 * DAY),
      updated: at(-120 * DAY),
    },
    {
      id: 'pm_transfer',
      provider: 'platform',
      status: 'succeeded',
      favorite: false,
      details: { type: 'in_person' },
      created: at(-60 * DAY),
      updated: at(-60 * DAY),
    },
  ];
  const invoices: ContractInvoice[] = [
    invoice('GS38', '2026-05', 'CANCELLED', 0),
    invoice('GS39', '2026-06', 'PAID', 412.6),
    invoice('GS40', '2026-07', 'PAID', 538.25),
    invoice('GS41', '2026-08', 'UNPAID', 1_204.5),
  ];
  const transactions: ContractTransaction[] = [
    {
      id: 'txn_gs39',
      type: 'payment',
      status: 'succeeded',
      provider: 'manual',
      invoice_id: 'GS39',
      payment_method_id: 'pm_sepa_energie',
      payment_reference: 'GS39',
      initiator: CURRENT_USER.id,
      total: invoices[1]!.total!,
      created: at(-80 * DAY),
      updated: at(-78 * DAY),
    },
    {
      id: 'txn_gs40',
      type: 'payment',
      status: 'succeeded',
      provider: 'manual',
      invoice_id: 'GS40',
      payment_method_id: 'pm_transfer',
      payment_reference: 'GS40',
      initiator: CURRENT_USER.id,
      total: invoices[2]!.total!,
      created: at(-50 * DAY),
      updated: at(-47 * DAY),
    },
  ];
  return {
    sequence: 0,
    invoiceNumber: 41,
    paymentMethods,
    invoices,
    transactions,
  };
}

let state = fresh();

export function resetBillingDb(): void {
  state = fresh();
}

const next = () => {
  state.sequence += 1;
  return state.sequence;
};
const stamp = () => at(state.sequence * 60_000);

const providerMode = () =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.billing-provider');

/** Stripe active: `stripe` (publishable key set) or `stripe-without-key` (secret set, publishable key absent). */
export const stripeProvider = () => providerMode() === 'stripe' || providerMode() === 'stripe-without-key';

/** `GET /tenants` refused (`graal.mock.tenants = forbidden`): the caller is NOT a platform administrator. */
export const notPlatformAdmin = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.tenants') === 'forbidden';

const sorted = <T extends { created?: string }>(items: T[]) =>
  [...items].sort((a, b) => String(b.created ?? '').localeCompare(String(a.created ?? '')));

/** What the MANUAL provider brings, whatever the active provider (`PaymentProviderManager#configuration`). */
const MANUAL_MEANS = {
  bank_transfer: { beneficiary: OPERATOR.name, iban: OPERATOR.iban, bic: OPERATOR.bic },
  sepa_creditor_identifier: OPERATOR.ics,
  sepa_creditor_name: OPERATOR.name,
};

export const billingDb = {
  // Under Stripe too, the configuration carries the manual provider's bank transfer and SEPA creditor
  // (2026-11-06).
  provider: (): PaymentProviderConfiguration =>
    stripeProvider()
      ? providerMode() === 'stripe'
        ? { provider: 'stripe', public_key: 'pk_test_mock', ...MANUAL_MEANS }
        : { provider: 'stripe', ...MANUAL_MEANS }
      : { provider: 'manual', ...MANUAL_MEANS },

  /** A new UMR, specific to this tenant and this mandate (counter: replayable). */
  issueMandate: () => `GRAAL-K7MW3QX9PZ4T${String(next() + 1).padStart(4, '0')}`,

  paymentMethods: () => state.paymentMethods,
  paymentMethod: (id: string) => state.paymentMethods.find((method) => method.id === id),
  addPaymentMethod: (method: ContractPaymentMethod) => {
    const created = stamp();
    const stored: ContractPaymentMethod = {
      ...method,
      ...(method.details?.type === 'sepa'
        ? { details: { ...method.details, mandate_signed_at: created } }
        : {}),
      id: `pm_${String(next()).padStart(3, '0')}`,
      favorite: state.paymentMethods.length === 0,
      created,
      updated: created,
    };
    state.paymentMethods = [...state.paymentMethods, stored];
    return stored;
  },
  setFavorite: (id: string) => {
    state.paymentMethods = state.paymentMethods.map((method) => ({ ...method, favorite: method.id === id }));
    return billingDb.paymentMethod(id);
  },
  removePaymentMethod: (id: string) => {
    const removed = billingDb.paymentMethod(id);
    state.paymentMethods = state.paymentMethods.filter((method) => method.id !== id);
    // The favorite trial removed by the platform: the first remaining valid method, by creation date,
    // becomes favorite (`PaymentMethodManager#passFavorite`).
    if (removed?.favorite) {
      const heir = [...state.paymentMethods]
        .filter((method) => method.status === 'succeeded')
        .sort((a, b) => String(a.created ?? '').localeCompare(String(b.created ?? '')))[0];
      if (heir?.id) billingDb.setFavorite(heir.id);
    }
  },
  /** A favorite ENDLESS trial (`pm_trial`), for the tests that modify or remove it. */
  seedTrial: () => {
    state.paymentMethods = [
      ...state.paymentMethods.map((method) => ({ ...method, favorite: false })),
      {
        id: 'pm_trial',
        provider: 'platform',
        status: 'succeeded',
        favorite: true,
        details: { type: 'trial', unlimited: true },
        created: at(-10 * DAY),
        updated: at(-10 * DAY),
      },
    ];
  },
  updatePaymentMethod: (id: string, patch: Partial<ContractPaymentMethod>) => {
    state.paymentMethods = state.paymentMethods.map((method) =>
      method.id === id ? { ...method, ...patch, updated: at((next() + 1) * 60_000) } : method,
    );
    return billingDb.paymentMethod(id);
  },

  invoices: (status?: string | null) =>
    [...state.invoices]
      .filter((item) => !status || item.status === status)
      .sort((a, b) => String(b.start_period ?? '').localeCompare(String(a.start_period ?? ''))),
  invoice: (id: string) => state.invoices.find((item) => item.id === id),
  invoiceForMonth: (month: string) => {
    const { start } = monthBounds(month);
    return state.invoices.find((item) => item.start_period === start);
  },
  addInvoice: (month: string) => {
    state.invoiceNumber += 1;
    next();
    const issuedAt = stamp();
    const created = invoice(documentNumber(state.invoiceNumber, issuedAt), month, 'UNPAID', 987.4);
    created.created = issuedAt;
    state.invoices = [...state.invoices, created];
    return created;
  },
  markInvoice: (id: string, status: string) => {
    state.invoices = state.invoices.map((item) => (item.id === id ? { ...item, status } : item));
  },
  /**
   * The credit note that cancels an invoice (`InvoiceManager#cancelInvoice`): next number of the SAME sequence,
   * negative amounts, `ISSUED` (or `REFUND_DUE` if the invoice was paid); the invoice becomes
   * `CANCELLED` and points to the credit note; its still open transactions are canceled.
   */
  cancelInvoice: (id: string) => {
    const original = billingDb.invoice(id);
    if (!original) return undefined;
    state.invoiceNumber += 1;
    next();
    const created = stamp();
    const negate = (money: ContractInvoice['total']) =>
      money ? { ...money, amount: (-Number(money.amount)).toFixed(2) } : undefined;
    const subTotal = negate(original.sub_total);
    const taxes = negate(original.taxes_total);
    const total = negate(original.total);
    const credit: ContractInvoice = {
      id: documentNumber(state.invoiceNumber, created),
      tenant_id: original.tenant_id ?? 'energie-demo',
      kind: 'credit_note',
      credited_invoice_id: id,
      status: original.status === 'PAID' ? 'REFUND_DUE' : 'ISSUED',
      created,
      ...(original.start_period ? { start_period: original.start_period } : {}),
      ...(original.end_period ? { end_period: original.end_period } : {}),
      ...(subTotal ? { sub_total: subTotal } : {}),
      ...(taxes ? { taxes_total: taxes } : {}),
      ...(total ? { total } : {}),
    };
    state.invoices = [
      ...state.invoices.map((item) =>
        item.id === id ? { ...item, status: 'CANCELLED', credit_note_id: credit.id } : item,
      ),
      credit,
    ];
    state.transactions = state.transactions.map((item) =>
      item.invoice_id === id && OPEN.has(item.status ?? '')
        ? { ...item, status: 'cancelled', updated: created }
        : item,
    );
    return credit;
  },

  transactions: (status?: string | null) =>
    sorted(state.transactions).filter((item) => !status || item.status === status),
  transaction: (id: string) => state.transactions.find((item) => item.id === id),
  addTransaction: (transaction: ContractTransaction) => {
    const created = stamp();
    const stored: ContractTransaction = {
      ...transaction,
      id: `txn_${String(next()).padStart(3, '0')}`,
      created,
      updated: created,
    };
    state.transactions = [...state.transactions, stored];
    return stored;
  },
  /**
   * The SEPA file (`SepaDirectDebitManager#createBatch`): the `pending` transactions of the manual
   * provider whose method is a SEPA mandate, on an unpaid invoice, become `commited`; returns those
   * presented.
   */
  presentDirectDebits: () => {
    const due = state.transactions.filter((item) => {
      const method = item.payment_method_id ? billingDb.paymentMethod(item.payment_method_id) : undefined;
      const invoice = item.invoice_id ? billingDb.invoice(item.invoice_id) : undefined;
      return (
        item.status === 'pending' &&
        item.provider === 'manual' &&
        method?.details?.type === 'sepa' &&
        invoice?.status === 'UNPAID'
      );
    });
    const ids = new Set(due.map((item) => item.id));
    const updated = at((next() + 1) * 60_000);
    state.transactions = state.transactions.map((item) =>
      ids.has(item.id) ? { ...item, status: 'commited', updated } : item,
    );
    return due.map((item) => ({ ...item, status: 'commited' }));
  },
  updateTransaction: (id: string, patch: Partial<ContractTransaction>) => {
    state.transactions = state.transactions.map((item) =>
      item.id === id ? { ...item, ...patch, updated: at((next() + 1) * 60_000) } : item,
    );
    return billingDb.transaction(id);
  },
};
