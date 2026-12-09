// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { billingDb, resetBillingDb } from './billing-db';
import { billingHandlers } from './billing-handlers';

/**
 * Le comportement du mock de facturation (lot L01), au-delà des formes que garde
 * `handlers.contract.test.ts` : ce que l'écran doit montrer dépend de ces règles, qui sont celles
 * du backend (`PaymentMethodManager`, `TransactionManager`, `InvoiceManager`).
 */
const API = 'http://localhost:3000/api/v1';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

async function call(method: string, path: string, init: { body?: unknown; contentType?: string } = {}) {
  const headers = new Headers({ 'X-Tenant': 'energie-demo', Accept: 'application/*+json' });
  if (init.contentType) headers.set('Content-Type', init.contentType);
  const response = await getResponse(
    billingHandlers(),
    new Request(`${API}${path}`, {
      method,
      headers,
      ...(init.body === undefined ? {} : { body: JSON.stringify(init.body) }),
    }),
  );
  if (!response) throw new Error(`aucun handler pour ${method} ${path}`);
  const text = await response.text();
  return { status: response.status, body: text ? (JSON.parse(text) as Record<string, unknown>) : undefined };
}

beforeEach(() => resetBillingDb());
afterEach(() => sessionStorage.clear());

describe('mock de facturation', () => {
  it('un mandat SEPA : RUM du serveur, IBAN rendu masqué, signé, valide', async () => {
    const setup = await call('POST', '/stripe/create-setup-intent');
    const reference = String(setup.body?.['mandate_reference']);
    expect(reference).toMatch(/^GRAAL-/u);
    const created = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: {
        details: { type: 'sepa', iban: 'FR7630006000011234567890189', holder_name: 'Énergie Démo SAS' },
        remote_payment_method_id: reference,
      },
    });
    expect(created.status).toBe(201);
    expect(created.body).toMatchObject({
      status: 'succeeded',
      provider: 'manual',
      favorite: false,
      details: { iban: 'FR76*******************0189', mandate_reference: reference },
    });
    expect(JSON.stringify(created.body)).not.toContain('30006000011234567890');
  });

  it('un IBAN faux ou une RUM absente : 400', async () => {
    const bad = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: {
        details: { type: 'sepa', iban: 'FR7630006000011234567890188', holder_name: 'X' },
        remote_payment_method_id: 'RUM-1',
      },
    });
    expect(bad.status).toBe(400);
    const noMandate = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: { details: { type: 'sepa', iban: 'FR7630006000011234567890189', holder_name: 'X' } },
    });
    expect(noMandate.status).toBe(400);
  });

  it('le favori ne se supprime pas (CAN_NOT_DELETE_FAVORITE) ; un autre, si (202)', async () => {
    const favorite = await call('DELETE', '/paymentmethods/pm_sepa_energie');
    expect(favorite.status).toBe(400);
    expect(favorite.body?.['code']).toBe('CAN_NOT_DELETE_FAVORITE');
    expect((await call('DELETE', '/paymentmethods/pm_virement')).status).toBe(202);
    expect(billingDb.paymentMethod('pm_virement')).toBeUndefined();
  });

  it('changer de favori : un seul favori à la fois', async () => {
    const patched = await call('PATCH', '/paymentmethods/pm_virement', {
      contentType: 'application/json-patch+json;charset=UTF-8',
      body: [{ op: 'replace', path: '/favorite', value: true }],
    });
    expect(patched.status).toBe(200);
    expect(
      billingDb
        .paymentMethods()
        .filter((method) => method.favorite)
        .map((method) => method.id),
    ).toEqual(['pm_virement']);
  });

  it('payer : transaction pending, référence = numéro de facture ; solder succeeded marque la facture PAID', async () => {
    const paid = await call('POST', '/transactions?invoiceId=GS41&paymentMethodId=pm_virement');
    expect(paid.status).toBe(201);
    expect(paid.body).toMatchObject({ status: 'pending', provider: 'manual', payment_reference: 'GS41' });
    const settled = await call('PATCH', `/transactions/${String(paid.body?.['id'])}`, {
      contentType: 'application/json-patch+json;charset=UTF-8',
      body: [{ op: 'replace', path: '/status', value: 'succeeded' }],
    });
    expect(settled.status).toBe(200);
    expect(billingDb.invoice('GS41')?.status).toBe('PAID');
    // Déjà soldée : 400.
    const again = await call('PATCH', `/transactions/${String(paid.body?.['id'])}`, {
      contentType: 'application/json-patch+json;charset=UTF-8',
      body: [{ op: 'replace', path: '/status', value: 'failed' }],
    });
    expect(again.status).toBe(400);
  });

  it('membre ordinaire : 403 dès la lecture ; non-administrateur de la plateforme : 403 sur générer et solder', async () => {
    sessionStorage.setItem('graal.mock.sans-admin', '1');
    expect((await call('GET', '/invoices')).status).toBe(403);
    expect((await call('GET', '/paymentmethods')).status).toBe(403);
    sessionStorage.clear();
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await call('POST', '/invoices?month=2026-09')).status).toBe(403);
    expect(
      (
        await call('PATCH', '/transactions/txn_gs40', {
          contentType: 'application/json-patch+json;charset=UTF-8',
          body: [{ op: 'replace', path: '/status', value: 'succeeded' }],
        })
      ).status,
    ).toBe(403);
  });

  it('une facture par mois (INVOICE_ALREADY_EXISTS), le numéro suit la séquence (GS-<année>-<rang>, D7)', async () => {
    expect((await call('POST', '/invoices?month=2026-08')).body?.['code']).toBe('INVOICE_ALREADY_EXISTS');
    const created = await call('POST', '/invoices?month=2026-09');
    expect(created.status).toBe(201);
    expect(created.body).toMatchObject({
      id: 'GS-2026-0042',
      status: 'UNPAID',
      start_period: '2026-09-01T00:00:00.000Z',
    });
  });

  it('le fournisseur stripe se signale tel quel (la console n’affiche pas de faux formulaire)', async () => {
    sessionStorage.setItem('graal.mock.billing-provider', 'stripe');
    expect((await call('GET', '/stripe/public-key')).body?.['provider']).toBe('stripe');
  });

  it('annuler par un avoir : numéro suivant de la séquence, montants négatifs, facture CANCELLED, paiement ouvert annulé', async () => {
    const paid = await call('POST', '/transactions?invoiceId=GS41&paymentMethodId=pm_sepa_energie');
    expect(paid.status).toBe(201);
    const credit = await call('POST', '/invoices/GS41/credit-notes');
    expect(credit.status).toBe(201);
    expect(credit.body).toMatchObject({
      id: 'GS-2026-0042',
      kind: 'credit_note',
      credited_invoice_id: 'GS41',
      status: 'ISSUED',
      total: { amount: '-1445.40', currency: 'EUR' },
    });
    expect(billingDb.invoice('GS41')).toMatchObject({ status: 'CANCELLED', credit_note_id: 'GS-2026-0042' });
    expect(billingDb.transaction(String(paid.body?.['id']))?.status).toBe('cancelled');
    // l'avoir ne s'annule pas, ne se paie pas ; la facture annulée ne s'annule pas deux fois
    expect((await call('POST', '/invoices/GS-2026-0042/credit-notes')).body?.['code']).toBe(
      'INVOICE_NOT_PAYABLE',
    );
    expect((await call('POST', '/invoices/GS41/credit-notes')).body?.['code']).toBe('INVOICE_CANCELLED');
    expect(
      (await call('POST', '/transactions?invoiceId=GS-2026-0042&paymentMethodId=pm_virement')).status,
    ).toBe(400);
    // la facture suivante prend le numéro d'après : aucun trou
    expect((await call('POST', '/invoices?month=2026-09')).body?.['id']).toBe('GS-2026-0043');
  });

  it('une facture payée s’annule par un avoir « à rembourser »', async () => {
    expect((await call('POST', '/invoices/GS40/credit-notes')).body).toMatchObject({ status: 'REFUND_DUE' });
  });

  it('fichier SEPA : les prélèvements dus passent « engagés », un second fichier est vide (204) ; plateforme seule', async () => {
    const paid = await call('POST', '/transactions?invoiceId=GS41&paymentMethodId=pm_sepa_energie');
    const sepa = async () =>
      getResponse(
        billingHandlers(),
        new Request(`${API}/sepa/direct-debits?collection_date=2026-10-20`, { method: 'POST' }),
      );
    const file = await sepa();
    expect(file?.status).toBe(200);
    expect(file?.headers.get('Content-Type')).toBe('application/xml');
    const xml = (await file?.text()) ?? '';
    expect(xml).toContain('pain.008.001.08');
    expect(xml).toContain('<NbOfTxs>1</NbOfTxs>');
    expect(xml).toContain('<ReqdColltnDt>2026-10-20</ReqdColltnDt>');
    expect(billingDb.transaction(String(paid.body?.['id']))?.status).toBe('commited');
    expect((await sepa())?.status).toBe(204);
    // engagée : la plateforme la solde une fois le relevé lu
    const settled = await call('PATCH', `/transactions/${String(paid.body?.['id'])}`, {
      contentType: 'application/json-patch+json',
      body: [{ op: 'replace', path: '/status', value: 'succeeded' }],
    });
    expect(settled.status).toBe(200);
    expect(billingDb.invoice('GS41')?.status).toBe('PAID');
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await sepa())?.status).toBe(403);
  });
});

describe('essai et moyens de paiement sous Stripe (2026-11-06)', () => {
  const patch = (id: string, value: unknown) =>
    call('PATCH', `/paymentmethods/${id}`, {
      contentType: 'application/json-patch+json',
      body: [{ op: 'replace', path: '/details', value }],
    });

  it('sous Stripe : la configuration porte aussi le virement et le créancier ; ?provider=manual tire une RUM', async () => {
    sessionStorage.setItem('graal.mock.billing-provider', 'stripe');
    const provider = await call('GET', '/stripe/public-key');
    expect(provider.body).toMatchObject({
      provider: 'stripe',
      public_key: 'pk_test_mock',
      bank_transfer: { iban: 'FR7630006000011234567890189' },
      sepa_creditor_identifier: 'FR12ZZZ123456',
    });
    expect((await call('POST', '/stripe/create-setup-intent')).body).toMatchObject({ provider: 'stripe' });
    const rum = await call('POST', '/stripe/create-setup-intent?provider=manual');
    expect(rum.body?.['mandate_reference']).toMatch(/^GRAAL-/u);
    expect((await call('POST', '/stripe/create-setup-intent?provider=paypal')).status).toBe(400);
    const sepa = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: {
        details: { type: 'sepa', iban: 'FR7630006000011234567890189', holder_name: 'Énergie Démo SAS' },
        remote_payment_method_id: rum.body?.['mandate_reference'],
      },
    });
    expect(sepa.body).toMatchObject({ provider: 'manual', status: 'succeeded' });
    const transfer = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: { details: { type: 'in_person' } },
    });
    expect(transfer.status).toBe(201);
  });

  it('un essai sans fin : la plateforme le pose ; un administrateur de locataire reçoit 403', async () => {
    const created = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: { details: { type: 'trial', unlimited: true } },
    });
    expect(created.status).toBe(201);
    expect(created.body).toMatchObject({ status: 'succeeded', details: { type: 'trial', unlimited: true } });
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    const refused = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: { details: { type: 'trial', unlimited: true } },
    });
    expect(refused.status).toBe(403);
    expect(refused.body?.['code']).toBe('UNAUTHORIZED');
    // sans borne demandée : l'essai par défaut, 30 jours et 200 EUR
    const ordinary = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: { details: { type: 'trial' } },
    });
    expect(ordinary.body).toMatchObject({ details: { type: 'trial', amount: { amount: '200.00' } } });
    expect((ordinary.body?.['details'] as Record<string, unknown>)['unlimited']).toBeUndefined();
  });

  it('modifier l’essai : plateforme seule, jamais un changement de type', async () => {
    billingDb.seedTrial();
    const bounded = await patch('pm_essai', {
      type: 'trial',
      expire: '2026-12-31T23:59:59Z',
      amount: { amount: '500.00', currency: 'EUR' },
    });
    expect(bounded.status).toBe(200);
    expect(bounded.body).toMatchObject({ details: { type: 'trial', amount: { amount: '500.00' } } });
    expect((await patch('pm_sepa_energie', { type: 'trial', unlimited: true })).status).toBe(400);
    expect((await patch('pm_essai', { type: 'sepa' })).status).toBe(400);
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await patch('pm_essai', { type: 'trial', unlimited: true })).status).toBe(403);
  });

  it('retirer l’essai favori : la plateforme seule ; le favori passe au premier moyen valide restant', async () => {
    billingDb.seedTrial();
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await call('DELETE', '/paymentmethods/pm_essai')).status).toBe(403);
    sessionStorage.clear();
    expect((await call('DELETE', '/paymentmethods/pm_essai')).status).toBe(202);
    expect(billingDb.paymentMethod('pm_sepa_energie')?.favorite).toBe(true);
  });

  it('graine « aucun moyen » et « aucun moyen valide » : ce que lit le bandeau', async () => {
    sessionStorage.setItem('graal.mock.payment-methods', 'empty');
    resetBillingDb();
    expect((await call('GET', '/paymentmethods')).body).toEqual([]);
    sessionStorage.setItem('graal.mock.payment-methods', 'invalid');
    resetBillingDb();
    expect(billingDb.paymentMethods().every((method) => method.status !== 'succeeded')).toBe(true);
  });
});
