// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **L01 — Facturation complète** (2026-10-10) : factures (liste, filtre, PDF, détail,
 * paiement), transactions (liste, détail, solde à la main par l'administrateur de la plateforme),
 * moyens de paiement (favori, suppression refusée du favori, mandat SEPA, virement), fournisseur
 * Stripe (état honnête, sans faux formulaire) et membre sans `/tenant/admin` (403 traduit).
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console** et laisse
 * une capture `l01-*.png` dans `docs/design/routes/`. Tout passe par MSW (`billing-handlers.ts`).
 * L'état du mock vit dans la page : après un geste qui le modifie, on revient par l'application,
 * jamais par `page.goto`.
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

/** Double de Stripe.js : un champ « Numéro de carte », et `confirmCardSetup` rend un `pm_…`. */
const STRIPE_DOUBLE = `
window.Stripe = function (key) {
  if (!String(key).startsWith('pk_')) throw new Error('clé publiable attendue');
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

/** Aucune erreur de console ; les ressources en échec attendues seulement (un 400 ou un 403 voulu). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('le groupe Facturation : trois entrées, chacune ouvre son écran', async ({ page }) => {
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
    // 35 depuis le lot L01, 47 après l'intégration du 14/10, 48 avec le glossaire, 49 avec « Abonnement » (ADR 0089 :
    // l'utilisateur fictif est administrateur de la plateforme, la console des mocks est self-hosted) : le même
    // compte que `nav-targets.test.ts` ; 50 avec « Tarifs » (ADR 0089, tout membre du locataire, `e2e/tarifs.spec.ts`) ;
    // 51 avec « Coffre des secrets » (ADR 0095, `/tenant/admin`, `e2e/coffre-secrets.spec.ts`) ; 52 avec « Kerberos »
    // (ADR 0114 KG2e, `/tenant/admin`, `e2e/kerberos.spec.ts`).
    // 2026-11-04 (bloc « Projet ») : hors projet, les 11 entrées du projet ne sont pas listées — 40 ici
    // (contexte neuf : aucun projet à « reprendre »), 41 avec « Kerberos », 43 avec « Stockage » et « Moteurs de stockage » (ADR 0120).
    // `nav-targets.test.ts` garde le compte des 54.
    await expect(nav.getByRole('link')).toHaveCount(43);
    clean(watch);
  });

  test('/billing ouvre les factures', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    await page.goto(BILLING);
    await atPath(page, `${BILLING}/invoices`);
    await expect(page.getByTestId('invoices-list')).toBeVisible();
    clean(watch);
  });
});

test.describe('factures', () => {
  test('liste, filtre serveur, PDF, puis payer GS41 par virement et le solder en administrateur de la plateforme', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    const list = page.getByTestId('invoices-list');
    await expect(list.getByRole('row', { name: /GS41/u })).toBeVisible();
    await expect(list.getByRole('row', { name: /GS41/u })).toContainText('Impayée');
    await expect(list.getByRole('row', { name: /GS41/u })).toContainText('août 2026');
    await expect(list.getByRole('row', { name: /GS40/u })).toContainText('Payée');
    // Administrateur de la plateforme (GET /tenants rend 200) : la génération est proposée.
    await expect(page.getByTestId('invoice-generate')).toBeVisible();
    await shoot(page, 'l01-factures');

    // Filtre SERVEUR : `GET /invoices?status=UNPAID`.
    await page.getByTestId('invoices-filter-status').click();
    await page.getByRole('option', { name: 'Impayée' }).click();
    await expect(list.getByRole('row', { name: /GS40/u })).toHaveCount(0);
    await expect(list.getByRole('row', { name: /GS41/u })).toBeVisible();

    // Le PDF : `GET /invoices/GS41?download`, enregistré par `saveBlob`.
    const download = page.waitForEvent('download');
    await page.getByTestId('invoice-download-GS41').click();
    expect((await download).suggestedFilename()).toBe('GS41.pdf');

    // Détail.
    await list.getByRole('row', { name: /GS41/u }).getByText('GS41').click();
    await atPath(page, `${BILLING}/invoices/GS41`);
    const summary = page.getByTestId('invoice-summary');
    await expect(summary).toContainText('août 2026');
    await expect(page.getByTestId('invoice-total')).toContainText('1 445,40');
    await shoot(page, 'l01-facture-detail');

    // Payer : le favori (mandat SEPA) est proposé d'abord ; on choisit le virement.
    await page.getByTestId('invoice-pay').click();
    const dialog = page.getByTestId('invoice-pay-dialog');
    await expect(dialog.locator('#field-paymentMethodId')).toContainText('Prélèvement SEPA');
    await dialog.locator('#field-paymentMethodId').click();
    await page.getByRole('option', { name: 'Virement bancaire' }).click();
    await shoot(page, 'l01-facture-payer');
    await page.getByTestId('invoice-pay-form-submit').click();
    await expect(page.getByTestId('invoice-pay-result')).toContainText('En attente');
    await expect(page.getByTestId('invoice-pay-reference')).toHaveText('GS41');
    await expect(dialog).toContainText('À indiquer en libellé du virement');
    await shoot(page, 'l01-facture-paiement-engage');

    // La transaction : en attente, référence GS41 ; « Marquer reçu » (admin plateforme).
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

    // Retour à la facture par le lien : elle est payée, « Payer » a disparu.
    await page.getByTestId('transaction-summary').getByRole('link', { name: 'GS41' }).click();
    await atPath(page, `${BILLING}/invoices/GS41`);
    await expect(page.getByTestId('invoice-summary')).toContainText('Payée');
    await expect(page.getByTestId('invoice-pay')).toHaveCount(0);
    await page.getByTestId('tab-transactions').click();
    await expect(
      page.getByTestId('invoice-transactions').getByRole('row', { name: /Encaissée/u }),
    ).toBeVisible();
    await shoot(page, 'l01-facture-payee');
    clean(watch);
  });

  test('administrateur de la plateforme : générer la facture de septembre 2026', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    await page.getByTestId('invoice-generate').click();
    const form = page.getByTestId('invoice-generate-form');
    await form.locator('#field-month').fill('2026-09');
    await shoot(page, 'l01-facture-generer');
    await page.getByTestId('invoice-generate-form-submit').click();
    await atPath(page, `${BILLING}/invoices/GS-2026-0042`);
    await expect(page.getByTestId('invoice-summary')).toContainText('septembre 2026');
    await expect(page.getByTestId('invoice-summary')).toContainText('Impayée');
    clean(watch);
  });

  test('administrateur du locataire, pas de la plateforme : ni génération, ni solde à la main', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices`);
    await expect(page.getByTestId('invoices-list').getByRole('row', { name: /GS41/u })).toBeVisible();
    await expect(page.getByTestId('invoice-generate')).toHaveCount(0);
    // Il paie quand même : `/tenant/admin` suffit.
    await expect(page.getByTestId('invoice-pay-GS41')).toBeEnabled();
    await page.goto(`${BILLING}/transactions/txn_gs40`);
    await expect(page.getByTestId('transaction-summary')).toContainText('Encaissée');
    await expect(page.getByTestId('transaction-settle-succeeded')).toHaveCount(0);
    // Non administrateur de la plateforme : `GET /tenants` n'est même plus demandé, la console reste propre.
    clean(watch);
  });
});

test.describe('avoirs et prélèvements (vague 2)', () => {
  test('annuler GS41 par un avoir : GS-2026-0042 dans la même séquence, PDF, liens croisés ; GS41 ne se paie plus', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/invoices/GS41`);
    await page.getByTestId('invoice-cancel').click();
    const dialog = page.getByTestId('invoice-cancel-dialog');
    await expect(dialog).toContainText('Annuler la facture GS41');
    await expect(dialog).toContainText('ne se supprime pas');
    await shoot(page, 'l01-avoir-confirmer');
    await page.getByTestId('invoice-cancel-confirm').click();
    await atPath(page, `${BILLING}/invoices/GS-2026-0042`);
    await expect(page.locator('main h1').first()).toContainText('Avoir GS-2026-0042');
    await expect(page.getByTestId('invoice-summary')).toContainText('Avoir émis');
    await expect(page.getByTestId('invoice-total')).toContainText('-1 445,40');
    await expect(page.getByTestId('credit-note-credited')).toHaveText('GS41');
    await expect(page.getByTestId('invoice-pay')).toHaveCount(0);
    await expect(page.getByTestId('invoice-cancel')).toHaveCount(0);
    await shoot(page, 'l01-avoir');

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
    await shoot(page, 'l01-factures-avec-avoir');
    clean(watch);
  });

  test('payer GS41 par le mandat SEPA, fichier pain.008 de la plateforme, la transaction passe « Engagée » puis « Encaissée »', async ({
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
    await shoot(page, 'l01-sepa-fichier');
    const download = page.waitForEvent('download');
    await page.getByTestId('sepa-file-confirm').click();
    expect((await download).suggestedFilename()).toMatch(/^pain008-\d{4}-\d{2}-\d{2}\.xml$/u);
    const row = page.getByTestId('transactions-list').getByRole('row', { name: /GS41/u });
    await expect(row).toContainText('Engagée');
    await shoot(page, 'l01-transactions-engagees');

    // Un second fichier : plus rien à présenter.
    await page.getByTestId('sepa-file').click();
    await page.getByTestId('sepa-file-confirm').click();
    await expect(page.getByText('Aucun prélèvement à présenter.')).toBeVisible();

    // Relevé lu : la plateforme marque la transaction reçue.
    await row.getByRole('link').first().click();
    await page.waitForURL((url) => url.pathname.startsWith(`${BILLING}/transactions/`));
    await page.getByTestId('transaction-settle-succeeded').click();
    await page.getByTestId('transaction-settle-confirm').click();
    await expect(page.getByTestId('transaction-summary')).toContainText('Encaissée');
    clean(watch);
  });

  test('administrateur du locataire, pas de la plateforme : ni avoir, ni fichier SEPA', async ({ page }) => {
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
  test('liste et filtre serveur par statut', async ({ page }) => {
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

test.describe('moyens de paiement', () => {
  test('liste ; le favori ne se supprime pas (refus traduit) ; changer de favori ; supprimer l’autre', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods`);
    const list = page.getByTestId('payment-methods-list');
    const sepa = list.getByRole('row', { name: /Prélèvement SEPA/u });
    await expect(sepa).toContainText('FR76 •••• •••• 4521');
    await expect(sepa).toContainText('GRAAL-K7MW3QX9PZ4TB2HD');
    await expect(sepa.getByTestId('payment-method-favorite')).toBeVisible();
    await shoot(page, 'l01-moyens-de-paiement');

    // Le favori : 400 CAN_NOT_DELETE_FAVORITE, dit en français, jamais le texte du contrat.
    await page.getByTestId('payment-method-delete-pm_sepa_energie').click();
    await expect(page.getByTestId('payment-method-delete-dialog')).toContainText('moyen favori');
    await page.getByTestId('payment-method-delete-dialog-confirm').click();
    await expect(page.getByText('Le moyen favori ne se supprime pas')).toBeVisible();
    await expect(page.getByText(/Can not delete favorite/u)).toHaveCount(0);
    await expect(sepa).toBeVisible();

    // Le virement devient favori (JSON Patch `/favorite`) ; puis le mandat SEPA se supprime.
    await page.getByTestId('payment-method-favorite-pm_virement').click();
    await expect(
      list.getByRole('row', { name: /Virement bancaire/u }).getByTestId('payment-method-favorite'),
    ).toBeVisible();
    await expect(sepa.getByTestId('payment-method-favorite')).toHaveCount(0);
    await page.getByTestId('payment-method-delete-pm_sepa_energie').click();
    await page.getByTestId('payment-method-delete-dialog-confirm').click();
    await expect(list.getByRole('row', { name: /Prélèvement SEPA/u })).toHaveCount(0);
    clean(watch, [/status of 400/u]);
  });

  test('mandat SEPA : texte du mandat, RUM du serveur, IBAN contrôlé, puis IBAN rendu masqué', async ({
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
    await shoot(page, 'l01-mandat-sepa');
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

  test('virement bancaire : coordonnées de l’opérateur, référence = numéro de facture', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods/new`);
    await page.getByTestId('payment-kind-transfer').click();
    const transfer = page.getByTestId('bank-transfer');
    await expect(page.getByTestId('bank-transfer-iban')).toHaveText('FR76 3000 6000 0112 3456 7890 189');
    await expect(transfer).toContainText('GRALFRPPXXX');
    await expect(transfer).toContainText('numéro de la facture');
    await shoot(page, 'l01-virement');
    await page.getByTestId('bank-transfer-form-submit').click();
    await atPath(page, `${BILLING}/payment-methods`);
    await expect(
      page.getByTestId('payment-methods-list').getByRole('row', { name: /Virement bancaire/u }),
    ).toHaveCount(2);
    clean(watch);
  });

  // 2026-11-06 : sous Stripe, le mandat SEPA déclaré et le virement restent proposés (fournisseur manuel) ;
  // seule la carte manque quand la clé publiable manque, et l'écran le dit.
  test('fournisseur Stripe sans clé publiable : la carte est dite indisponible, SEPA et virement restent proposés', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.billing-provider', 'stripe-sans-cle'));
    const watch = watchConsole(page);
    await signIn(page, `${BILLING}/payment-methods/new`);
    await expect(page.getByTestId('stripe-unavailable')).toContainText('aucune clé publiable');
    await expect(page.getByTestId('payment-kind-sepa')).toBeVisible();
    await expect(page.getByTestId('payment-kind-transfer')).toBeVisible();
    await expect(page.getByTestId('payment-kind-card')).toHaveCount(0);
    await expect(page.getByTestId('stripe-card-element')).toHaveCount(0);
    // La RUM vient du fournisseur manuel (`?provider=manual`), même sous Stripe.
    await expect(page.getByTestId('sepa-mandate-reference')).toHaveText(/^GRAAL-/u);
    await expect(page.getByTestId('sepa-form')).toBeVisible();
    await shoot(page, 'l01-stripe');
    clean(watch);
  });

  test('fournisseur Stripe : la carte se saisit dans l’élément Stripe.js, graal ne reçoit que pm_…', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.billing-provider', 'stripe'));
    // Stripe.js remplacé par un double posé AVANT le chargement de la page : `loadStripe` le trouve sur
    // `window.Stripe` et ne charge rien depuis js.stripe.com (que `page.route` ne voit pas derrière le
    // service worker de MSW).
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
    await shoot(page, 'l01-stripe-carte');
    await page.getByTestId('stripe-card-submit').click();
    await atPath(page, `${BILLING}/payment-methods`);
    await expect(page.getByText('**** **** **** 4242')).toBeVisible();
    // Le SetupIntent préparé par le serveur a été confirmé par Stripe.js, rien d'autre.
    expect(confirmed).toHaveLength(1);
    expect(confirmed[0]).toMatch(/^seti_mock_/u);
    clean(watch);
  });
});

test('membre sans /tenant/admin : factures, transactions et moyens de paiement refusés en 403 traduit', async ({
  page,
}) => {
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.sans-admin', '1'));
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/invoices`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'l01-factures-sans-admin');
  await page.goto(`${BILLING}/transactions`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await page.goto(`${BILLING}/payment-methods`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByTestId('resource-list-primary-action')).toBeDisabled();
  await page.goto(`${BILLING}/invoices/GS41`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  clean(watch, [/status of 403/u]);
});
