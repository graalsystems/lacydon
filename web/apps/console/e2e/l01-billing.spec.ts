// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of lot **L01 — Complete billing** (2026-10-10): invoices (list, filter, PDF, detail,
 * payment), transactions (list, detail, manual settlement by the platform administrator),
 * payment methods (favorite, refused deletion of the favorite, SEPA mandate, bank transfer), Stripe
 * provider (honest state, no fake form) and a member without `/tenant/admin` (translated 403).
 *
 * Repository definition of done: every route renders **without a single console error** and leaves
 * an `l01-*.png` capture in `docs/design/routes/`. Everything goes through MSW (`billing-handlers.ts`).
 * The mock state lives in the page: after a gesture that changes it, we navigate back through the application,
 * never with `page.goto`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const BILLING = `/${TENANT}/billing`;

function watchConsole(page: Page) {
  const errors: string[] = [];
  const resources: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) resources.push(message.text());
    else errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors, resources };
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

/** Stripe.js test double: a "Numéro de carte" field, and `confirmCardSetup` returns a `pm_…`. */
const STRIPE_DOUBLE = `
window.Stripe = function (key) {
  if (!String(key).startsWith('pk_')) throw new Error('publishable key expected');
  return {
    elements: function () {
      return {
        create: function () {
          var input;
          return {
            mount: function (target) {
              input = document.createElement('input');
              input.setAttribute('aria-label', 'Numéro de carte');
              input.className = 'w-full bg-transparent text-sm outline-none';
              target.appendChild(input);
            },
            destroy: function () { if (input) input.remove(); },
          };
        },
      };
    },
    confirmCardSetup: function (secret) {
      window.graalStripeConfirmed(secret);
      return Promise.resolve({ setupIntent: { payment_method: 'pm_card_visa' } });
    },
  };
};
`;

/** No console error; only the expected failed resources (an intended 400 or 403). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('the Billing group: three entries, each opens its screen', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    const nav = page.getByRole('navigation', { name: NAV });
    const expected: [string, string][] = [
      ['Factures', `${BILLING}/invoices`],
      ['Transactions', `${BILLING}/transactions`],
      ['Moyens de paiement', `${BILLING}/payment-methods`],
    ];
    for (const [label, href] of expected) {
      const link = nav.getByRole('link', { name: label, exact: true });
      await expect(link).toHaveAttribute('href', href);
      await link.click();
      await atPath(page, href);
      await expect(page.locator('main h1').first()).toBeVisible();
      await expect(page.getByText('Not Found')).toHaveCount(0);
    }
    // 35 since lot L01, 47 after the 14/10 integration, 48 with the glossary, 49 with "Subscription" (ADR 0089:
    // the fake user is platform administrator, the mock console is self-hosted): the same
    // count as `nav-targets.test.ts`; 50 with "Pricing" (ADR 0089, any tenant member, `e2e/prices.spec.ts`);
    // 51 with "Secret store" (ADR 0095, `/tenant/admin`, `e2e/secret-vault.spec.ts`); 52 with "Kerberos"
    // (ADR 0114 KG2e, `/tenant/admin`, `e2e/kerberos.spec.ts`).
    // 2026-11-04 ("Project" block): outside a project, the 11 project entries are not listed — 40 here
    // (fresh context: no project to "resume"), 41 with "Kerberos", 43 with "Storage" and "Storage engines" (ADR 0120).
    // `nav-targets.test.ts` keeps the count of the 54.
    await expect(nav.getByRole('link')).toHaveCount(43);
    clean(watch);
  });

  test('/billing opens the invoices', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    await page.goto(BILLING);
    await atPath(page, `${BILLING}/invoices`);
    await expect(page.getByTestId('invoices-list')).toBeVisible();
    clean(watch);
  });
});

test.describe('invoices', () => {
  test('list, server filter, PDF, then pay GS41 by bank transfer and settle it as platform administrator', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    const list = page.getByTestId('invoices-list');
    await expect(list.getByRole('row', { name: /GS41/u })).toBeVisible();
    await expect(list.getByRole('row', { name: /GS41/u })).toContainText('Impayée');
    await expect(list.getByRole('row', { name: /GS41/u })).toContainText('août 2026');
    await expect(list.getByRole('row', { name: /GS40/u })).toContainText('Payée');
    // Platform administrator (GET /tenants returns 200): generation is offered.
    await expect(page.getByTestId('invoice-generate')).toBeVisible();
    await shoot(page, 'l01-invoices');

    // SERVER filter: `GET /invoices?status=UNPAID`.
    await page.getByTestId('invoices-filter-status').click();
    await page.getByRole('option', { name: 'Impayée' }).click();
    await expect(list.getByRole('row', { name: /GS40/u })).toHaveCount(0);
    await expect(list.getByRole('row', { name: /GS41/u })).toBeVisible();

    // The PDF: `GET /invoices/GS41?download`, saved by `saveBlob`.
    const download = page.waitForEvent('download');
    await page.getByTestId('invoice-download-GS41').click();
    expect((await download).suggestedFilename()).toBe('GS41.pdf');

    // Detail.
    await list.getByRole('row', { name: /GS41/u }).getByText('GS41').click();
    await atPath(page, `${BILLING}/invoices/GS41`);
    const summary = page.getByTestId('invoice-summary');
    await expect(summary).toContainText('août 2026');
    await expect(page.getByTestId('invoice-total')).toContainText('1 445,40');
    await shoot(page, 'l01-invoice-detail');

    // Pay: the favorite (SEPA mandate) is offered first; we choose the bank transfer.
    await page.getByTestId('invoice-pay').click();
    const dialog = page.getByTestId('invoice-pay-dialog');
    await expect(dialog.locator('#field-paymentMethodId')).toContainText('Prélèvement SEPA');
    await dialog.locator('#field-paymentMethodId').click();
    await page.getByRole('option', { name: 'Virement bancaire' }).click();
    await shoot(page, 'l01-invoice-payer');
    await page.getByTestId('invoice-pay-form-submit').click();
    await expect(page.getByTestId('invoice-pay-result')).toContainText('En attente');
    await expect(page.getByTestId('invoice-pay-reference')).toHaveText('GS41');
    await expect(dialog).toContainText('À indiquer en libellé du virement');
    await shoot(page, 'l01-invoice-payment-committed');

    // The transaction: pending, reference GS41; "Mark received" (platform admin).
    await dialog.getByRole('link', { name: 'Voir la transaction' }).click();
    await page.waitForURL((url) => url.pathname.startsWith(`${BILLING}/transactions/`));
    await expect(page.getByTestId('transaction-summary')).toContainText('En attente');
    await expect(page.getByTestId('transaction-reference')).toHaveText('GS41');
    await shoot(page, 'l01-transaction-detail');
    await page.getByTestId('transaction-settle-succeeded').click();
    await expect(page.getByTestId('transaction-settle-dialog')).toContainText('GS41');
    await page.getByTestId('transaction-settle-confirm').click();
    await expect(page.getByTestId('transaction-summary')).toContainText('Encaissée');
    await expect(page.getByTestId('transaction-settle-succeeded')).toHaveCount(0);

    // Back to the invoice through the link: it is paid, "Pay" is gone.
    await page.getByTestId('transaction-summary').getByRole('link', { name: 'GS41' }).click();
    await atPath(page, `${BILLING}/invoices/GS41`);
    await expect(page.getByTestId('invoice-summary')).toContainText('Payée');
    await expect(page.getByTestId('invoice-pay')).toHaveCount(0);
    await page.getByTestId('tab-transactions').click();
    await expect(
      page.getByTestId('invoice-transactions').getByRole('row', { name: /Encaissée/u }),
    ).toBeVisible();
    await shoot(page, 'l01-invoice-payee');
    clean(watch);
  });

  test('platform administrator: generate the September 2026 invoice', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    await page.getByTestId('invoice-generate').click();
    const form = page.getByTestId('invoice-generate-form');
    await form.locator('#field-month').fill('2026-09');
    await shoot(page, 'l01-invoice-generate');
    await page.getByTestId('invoice-generate-form-submit').click();
    await atPath(page, `${BILLING}/invoices/GS-2026-0042`);
    await expect(page.getByTestId('invoice-summary')).toContainText('septembre 2026');
    await expect(page.getByTestId('invoice-summary')).toContainText('Impayée');
    clean(watch);
  });

  test('tenant administrator, not platform administrator: neither generation nor manual settlement', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    await expect(page.getByTestId('invoices-list').getByRole('row', { name: /GS41/u })).toBeVisible();
    await expect(page.getByTestId('invoice-generate')).toHaveCount(0);
    // They pay anyway: `/tenant/admin` is enough.
    await expect(page.getByTestId('invoice-pay-GS41')).toBeEnabled();
    await page.goto(`${BILLING}/transactions/txn_gs40`);
    await expect(page.getByTestId('transaction-summary')).toContainText('Encaissée');
    await expect(page.getByTestId('transaction-settle-succeeded')).toHaveCount(0);
    // Not platform administrator: `GET /tenants` is not even requested anymore, the console stays clean.
    clean(watch);
  });
});

test.describe('credit notes and direct debits (wave 2)', () => {
  test('cancel GS41 with a credit note: GS-2026-0042 in the same sequence, PDF, cross links; GS41 is no longer payable', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices/GS41`);
    await page.getByTestId('invoice-cancel').click();
    const dialog = page.getByTestId('invoice-cancel-dialog');
    await expect(dialog).toContainText('Annuler la facture GS41');
    await expect(dialog).toContainText('ne se supprime pas');
    await shoot(page, 'l01-credit-confirm');
    await page.getByTestId('invoice-cancel-confirm').click();
    await atPath(page, `${BILLING}/invoices/GS-2026-0042`);
    await expect(page.locator('main h1').first()).toContainText('Credit GS-2026-0042');
    await expect(page.getByTestId('invoice-summary')).toContainText('Avoir émis');
    await expect(page.getByTestId('invoice-total')).toContainText('-1 445,40');
    await expect(page.getByTestId('credit-note-credited')).toHaveText('GS41');
    await expect(page.getByTestId('invoice-pay')).toHaveCount(0);
    await expect(page.getByTestId('invoice-cancel')).toHaveCount(0);
    await shoot(page, 'l01-credit');

    await page.getByTestId('credit-note-credited').click();
    await atPath(page, `${BILLING}/invoices/GS41`);
    await expect(page.getByTestId('invoice-summary')).toContainText('Annulée');
    await expect(page.getByTestId('invoice-credit-note-link')).toHaveText('GS-2026-0042');
    await expect(page.getByTestId('invoice-pay')).toHaveCount(0);

    await page
      .getByRole('navigation', { name: NAV })
      .getByRole('link', { name: 'Factures', exact: true })
      .click();
    const row = page.getByTestId('invoices-list').getByRole('row', { name: /GS-2026-0042/u });
    await expect(row.getByTestId('invoice-credit-note-badge')).toHaveText('Avoir');
    const download = page.waitForEvent('download');
    await page.getByTestId('invoice-download-GS-2026-0042').click();
    expect((await download).suggestedFilename()).toBe('GS-2026-0042.pdf');
    await shoot(page, 'l01-invoices-with-credit');
    clean(watch);
  });

  test('pay GS41 by SEPA mandate, platform pain.008 file, the transaction goes “Engagée” then “Encaissée”', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices/GS41`);
    await page.getByTestId('invoice-pay').click();
    const dialog = page.getByTestId('invoice-pay-dialog');
    await expect(dialog.locator('#field-paymentMethodId')).toContainText('Prélèvement SEPA');
    await page.getByTestId('invoice-pay-form-submit').click();
    await expect(page.getByTestId('invoice-pay-result')).toContainText('En attente');
    await page.keyboard.press('Escape');

    await page
      .getByRole('navigation', { name: NAV })
      .getByRole('link', { name: 'Transactions', exact: true })
      .click();
    await atPath(page, `${BILLING}/transactions`);
    await page.getByTestId('sepa-file').click();
    await expect(page.getByTestId('sepa-file-dialog')).toContainText('pain.008');
    await page.getByTestId('sepa-collection-date').fill('2026-10-20');
    await shoot(page, 'l01-sepa-file');
    const download = page.waitForEvent('download');
    await page.getByTestId('sepa-file-confirm').click();
    expect((await download).suggestedFilename()).toMatch(/^pain008-\d{4}-\d{2}-\d{2}\.xml$/u);
    const row = page.getByTestId('transactions-list').getByRole('row', { name: /GS41/u });
    await expect(row).toContainText('Engagée');
    await shoot(page, 'l01-transactions-committed');

    // A second file: nothing left to present.
    await page.getByTestId('sepa-file').click();
    await page.getByTestId('sepa-file-confirm').click();
    await expect(page.getByText('Aucun prélèvement à présenter.')).toBeVisible();

    // Statement read: the platform marks the transaction as received.
    await row.getByRole('link').first().click();
    await page.waitForURL((url) => url.pathname.startsWith(`${BILLING}/transactions/`));
    await page.getByTestId('transaction-settle-succeeded').click();
    await page.getByTestId('transaction-settle-confirm').click();
    await expect(page.getByTestId('transaction-summary')).toContainText('Encaissée');
    clean(watch);
  });

  test('tenant administrator, not platform administrator: neither credit note nor SEPA file', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices/GS41`);
    await expect(page.getByTestId('invoice-summary')).toContainText('Impayée');
    await expect(page.getByTestId('invoice-cancel')).toHaveCount(0);
    await page.goto(`${BILLING}/transactions`);
    await expect(page.getByTestId('transactions-list')).toBeVisible();
    await expect(page.getByTestId('sepa-file')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('transactions', () => {
  test('list and server filter by status', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/transactions`);
    const list = page.getByTestId('transactions-list');
    await expect(list.getByRole('row', { name: /txn_gs40/u })).toContainText('Encaissée');
    await expect(list.getByRole('row', { name: /txn_gs40/u })).toContainText('GS40');
    await shoot(page, 'l01-transactions');
    await page.getByTestId('transactions-filter-status').click();
    await page.getByRole('option', { name: 'En attente' }).click();
    await expect(
      page.getByTestId('resource-state-no-results').or(page.getByTestId('resource-state-empty')),
    ).toBeVisible();
    clean(watch);
  });
});

test.describe('payment methods', () => {
  test('list; the default cannot be deleted (translated refusal); change the default; delete the other', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods`);
    const list = page.getByTestId('payment-methods-list');
    const sepa = list.getByRole('row', { name: /Prélèvement SEPA/u });
    await expect(sepa).toContainText('FR76 •••• •••• 4521');
    await expect(sepa).toContainText('GRAAL-K7MW3QX9PZ4TB2HD');
    await expect(sepa.getByTestId('payment-method-favorite')).toBeVisible();
    await shoot(page, 'l01-payment-methods');

    // The favorite: 400 CAN_NOT_DELETE_FAVORITE, said in French, never the contract text.
    await page.getByTestId('payment-method-delete-pm_sepa_energie').click();
    await expect(page.getByTestId('payment-method-delete-dialog')).toContainText('moyen favori');
    await page.getByTestId('payment-method-delete-dialog-confirm').click();
    await expect(page.getByText('Le moyen favori ne se supprime pas')).toBeVisible();
    await expect(page.getByText(/Can not delete favorite/u)).toHaveCount(0);
    await expect(sepa).toBeVisible();

    // The bank transfer becomes favorite (JSON Patch `/favorite`); then the SEPA mandate can be deleted.
    await page.getByTestId('payment-method-favorite-pm_transfer').click();
    await expect(
      list.getByRole('row', { name: /Virement bancaire/u }).getByTestId('payment-method-favorite'),
    ).toBeVisible();
    await expect(sepa.getByTestId('payment-method-favorite')).toHaveCount(0);
    await page.getByTestId('payment-method-delete-pm_sepa_energie').click();
    await page.getByTestId('payment-method-delete-dialog-confirm').click();
    await expect(list.getByRole('row', { name: /Prélèvement SEPA/u })).toHaveCount(0);
    clean(watch, [/status of 400/u]);
  });

  test('SEPA mandate: mandate text, UMR from the server, IBAN checked, then IBAN rendered masked', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods`);
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `${BILLING}/payment-methods/new`);
    const mandate = page.getByTestId('sepa-mandate');
    await expect(mandate).toContainText('Opérateur graal (démo)');
    await expect(mandate).toContainText('FR12ZZZ123456');
    await expect(page.getByTestId('sepa-mandate-reference')).toHaveText(/^GRAAL-[A-Z0-9]{16}$/u);
    await expect(mandate).toContainText('8 semaines');
    const reference = (await page.getByTestId('sepa-mandate-reference').textContent()) ?? '';

    await page.locator('#field-holderName').fill('Énergie Démo SAS');
    await page.locator('#field-iban').fill('FR76 3000 6000 0112 3456 7890 188');
    await page.getByTestId('sepa-form-submit').click();
    await expect(page.getByText('IBAN invalide')).toBeVisible();
    await expect(page.getByText('Le mandat doit être accepté')).toBeVisible();
    await page.locator('#field-iban').fill('FR76 3000 6000 0112 3456 7890 189');
    await page.locator('#field-accept').click();
    await shoot(page, 'l01-mandate-sepa');
    await page.getByTestId('sepa-form-submit').click();
    await atPath(page, `${BILLING}/payment-methods`);
    const row = page
      .getByTestId('payment-methods-list')
      .getByRole('row', { name: new RegExp(reference, 'u') });
    await expect(row).toContainText('FR76 •••• •••• 0189');
    await expect(row).toContainText('Valide');
    await expect(row).not.toContainText('3000 6000');
    clean(watch);
  });

  test('bank transfer: the operator’s details, reference = invoice number', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods/new`);
    await page.getByTestId('payment-kind-transfer').click();
    const transfer = page.getByTestId('bank-transfer');
    await expect(page.getByTestId('bank-transfer-iban')).toHaveText('FR76 3000 6000 0112 3456 7890 189');
    await expect(transfer).toContainText('GRALFRPPXXX');
    await expect(transfer).toContainText('numéro de la facture');
    await shoot(page, 'l01-transfer');
    await page.getByTestId('bank-transfer-form-submit').click();
    await atPath(page, `${BILLING}/payment-methods`);
    await expect(
      page.getByTestId('payment-methods-list').getByRole('row', { name: /Virement bancaire/u }),
    ).toHaveCount(2);
    clean(watch);
  });

  // 2026-11-06: under Stripe, the declared SEPA mandate and the bank transfer are still offered (manual provider);
  // only the card is missing when the publishable key is missing, and the screen says so.
  test('Stripe provider without a publishable key: the card is said unavailable, SEPA and transfer still offered', async ({
    page,
  }) => {
    await page.addInitScript(() =>
      sessionStorage.setItem('graal.mock.billing-provider', 'stripe-without-key'),
    );
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods/new`);
    await expect(page.getByTestId('stripe-unavailable')).toContainText('aucune clé publiable');
    await expect(page.getByTestId('payment-kind-sepa')).toBeVisible();
    await expect(page.getByTestId('payment-kind-transfer')).toBeVisible();
    await expect(page.getByTestId('payment-kind-card')).toHaveCount(0);
    await expect(page.getByTestId('stripe-card-element')).toHaveCount(0);
    // The mandate reference (RUM) comes from the manual provider (`?provider=manual`), even under Stripe.
    await expect(page.getByTestId('sepa-mandate-reference')).toHaveText(/^GRAAL-/u);
    await expect(page.getByTestId('sepa-form')).toBeVisible();
    await shoot(page, 'l01-stripe');
    clean(watch);
  });

  test('Stripe provider: the card is entered in the Stripe.js element, graal only receives pm_…', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.billing-provider', 'stripe'));
    // Stripe.js replaced by a test double set up BEFORE the page loads: `loadStripe` finds it on
    // `window.Stripe` and loads nothing from js.stripe.com (which `page.route` does not see behind the
    // MSW service worker).
    const confirmed: string[] = [];
    await page.exposeFunction('graalStripeConfirmed', (secret: string) => confirmed.push(secret));
    await page.addInitScript(STRIPE_DOUBLE);
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods/new`);
    await expect(page.getByTestId('payment-kind-sepa')).toBeVisible();
    await page.getByTestId('payment-kind-card').click();
    const card = page.getByTestId('stripe-card');
    await expect(card).toContainText('Carte bancaire');
    await expect(card.getByLabel('Numéro de carte')).toBeVisible();
    await card.getByLabel('Numéro de carte').fill('4242 4242 4242 4242');
    await shoot(page, 'l01-stripe-card');
    await page.getByTestId('stripe-card-submit').click();
    await atPath(page, `${BILLING}/payment-methods`);
    await expect(page.getByText('**** **** **** 4242')).toBeVisible();
    // The SetupIntent prepared by the server was confirmed by Stripe.js, nothing else.
    expect(confirmed).toHaveLength(1);
    expect(confirmed[0]).toMatch(/^seti_mock_/u);
    clean(watch);
  });
});

test('member without /tenant/admin: invoices, transactions and payment methods refused with a translated 403', async ({
  page,
}) => {
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/invoices`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'l01-invoices-without-admin');
  await page.goto(`${BILLING}/transactions`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await page.goto(`${BILLING}/payment-methods`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByTestId('resource-list-primary-action')).toBeDisabled();
  await page.goto(`${BILLING}/invoices/GS41`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  clean(watch, [/status of 403/u]);
});
