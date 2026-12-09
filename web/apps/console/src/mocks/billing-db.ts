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
 * État MSW de la facturation (lot L01) : fournisseur de paiement, moyens de paiement, factures et
 * transactions du locataire, sur les formes du contrat. Horloge figée (`NOW`), identifiants à
 * compteur : rejouable à l'identique dans un test.
 *
 * Ce que le mock reproduit du backend (lecture de `billing/`, 2026-10-10) :
 *   - le fournisseur `manual` par défaut (virement, prélèvement SEPA sous mandat) ; `stripe` sur
 *     demande des e2e (`sessionStorage['graal.mock.billing-provider'] = 'stripe'`, ou `stripe-sans-cle`
 *     pour une installation sans clé publiable) ;
 *   - un mandat SEPA ne s'enregistre qu'avec sa RUM (émise par `POST /stripe/create-setup-intent`) ;
 *     l'IBAN revient MASQUÉ ; le premier moyen devient favori ; le favori ne se supprime pas ;
 *   - payer une facture crée une transaction `pending` (fournisseur `manual`) dont la référence est
 *     le numéro de facture ; la solder `succeeded` marque la facture `PAID`.
 */
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();

/**
 * Numéro d'un document émis par le mock, au format de graal-api depuis la décision D7 (ADR 0098) :
 * `GS-<année>-<rang>`, factures et avoirs dans la même séquence. Les factures de la graine (GS38…GS41)
 * sont « d'avant D7 » et gardent leur numéro ; le mock reprend leur compteur, comme la migration
 * `billing-updates-0.6` (dev : GS1…GS10 → GS-2026-0011).
 */
const documentNumber = (rank: number, created: string) =>
  `GS-${created.slice(0, 4)}-${String(rank).padStart(4, '0')}`;
const DAY = 86_400_000;

/** Bornes UTC d'un mois `YYYY-MM`, comme `InvoiceManager#adminCreateInvoice`. */
export function monthBounds(month: string): { start: string; end: string } {
  const [year, monthIndex] = month.split('-').map(Number) as [number, number];
  const start = Date.UTC(year, monthIndex - 1, 1);
  const end = Date.UTC(year, monthIndex, 1) - 1;
  return { start: new Date(start).toISOString(), end: new Date(end).toISOString() };
}

/** Transactions encore ouvertes : annulées avec leur facture (`cancelOpenTransactions`). */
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
  name: 'Opérateur graal (démo)',
  ics: 'FR12ZZZ123456',
  /** IBAN d'exemple public (valide au contrôle mod 97), jamais un vrai compte. */
  iban: 'FR7630006000011234567890189',
  bic: 'GRALFRPPXXX',
};

/**
 * Les moyens de paiement de départ (2026-11-06), par `sessionStorage['graal.mock.payment-methods']` :
 *   - absent : un mandat SEPA favori et le virement (la graine historique) ;
 *   - `empty` : aucun moyen (bandeau « toujours une méthode ») ;
 *   - `invalid` : un mandat SEPA en échec seulement (bandeau « aucun moyen valide ») ;
 *   - `trial` : un essai SANS FIN favori, et le virement (affichage, lecture seule, retrait).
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
        id: 'pm_essai',
        provider: 'platform',
        status: 'succeeded',
        favorite: true,
        details: { type: 'trial', unlimited: true },
        created: at(-10 * DAY),
        updated: at(-10 * DAY),
      },
      {
        id: 'pm_virement',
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
      id: 'pm_virement',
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
      payment_method_id: 'pm_virement',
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

/** Stripe actif : `stripe` (clé publiable posée) ou `stripe-sans-cle` (secret posé, clé publiable absente). */
export const stripeProvider = () => providerMode() === 'stripe' || providerMode() === 'stripe-sans-cle';

/** `GET /tenants` refusé (`graal.mock.tenants = forbidden`) : l'appelant n'est PAS administrateur de la plateforme. */
export const notPlatformAdmin = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.tenants') === 'forbidden';

const sorted = <T extends { created?: string }>(items: T[]) =>
  [...items].sort((a, b) => String(b.created ?? '').localeCompare(String(a.created ?? '')));

/** Ce que le fournisseur MANUEL apporte, quel que soit le fournisseur actif (`PaymentProviderManager#configuration`). */
const MANUAL_MEANS = {
  bank_transfer: { beneficiary: OPERATOR.name, iban: OPERATOR.iban, bic: OPERATOR.bic },
  sepa_creditor_identifier: OPERATOR.ics,
  sepa_creditor_name: OPERATOR.name,
};

export const billingDb = {
  // Sous Stripe aussi, la configuration porte le virement et le créancier SEPA du fournisseur manuel (2026-11-06).
  provider: (): PaymentProviderConfiguration =>
    stripeProvider()
      ? providerMode() === 'stripe'
        ? { provider: 'stripe', public_key: 'pk_test_mock', ...MANUAL_MEANS }
        : { provider: 'stripe', ...MANUAL_MEANS }
      : { provider: 'manual', ...MANUAL_MEANS },

  /** Une nouvelle RUM, propre à ce locataire et à ce mandat (compteur : rejouable). */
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
    // L'essai favori retiré par la plateforme : le premier moyen valide restant, par date de création,
    // devient favori (`PaymentMethodManager#passFavorite`).
    if (removed?.favorite) {
      const heir = [...state.paymentMethods]
        .filter((method) => method.status === 'succeeded')
        .sort((a, b) => String(a.created ?? '').localeCompare(String(b.created ?? '')))[0];
      if (heir?.id) billingDb.setFavorite(heir.id);
    }
  },
  /** Un essai SANS FIN favori (`pm_essai`), pour les tests qui le modifient ou le retirent. */
  seedTrial: () => {
    state.paymentMethods = [
      ...state.paymentMethods.map((method) => ({ ...method, favorite: false })),
      {
        id: 'pm_essai',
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
   * L'avoir qui annule une facture (`InvoiceManager#cancelInvoice`) : numéro suivant de la MÊME séquence,
   * montants en négatif, `ISSUED` (ou `REFUND_DUE` si la facture était payée) ; la facture passe
   * `CANCELLED` et pointe l'avoir ; ses transactions encore ouvertes sont annulées.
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
   * Le fichier SEPA (`SepaDirectDebitManager#createBatch`) : les transactions `pending` du fournisseur
   * manuel dont le moyen est un mandat SEPA, sur facture impayée, passent `commited` ; rend celles
   * présentées.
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
