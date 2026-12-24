// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { billingDb, resetBillingDb } from './billing-db';
import { billingHandlers } from './billing-handlers';

/**
 * The behavior of the billing mock (lot L01), beyond the shapes that
 * `handlers.contract.test.ts` guards: what the screen must show depends on these rules, which are those
 * of the backend (`PaymentMethodManager`, `TransactionManager`, `InvoiceManager`).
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
  if (!response) throw new Error(`none handler pour ${method} ${path}`);
  const text = await response.text();
  return { status: response.status, body: text ? (JSON.parse(text) as Record<string, unknown>) : undefined };
}

beforeEach(() => resetBillingDb());
afterEach(() => sessionStorage.clear());

describe('billing mock', () => {
  it('a SEPA mandate: UMR from the server, IBAN returned masked, signed, valid', async () => {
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

  it('a wrong IBAN or a missing UMR: 400', async () => {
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

  it('the favorite cannot be deleted (CAN_NOT_DELETE_FAVORITE); another one can (202)', async () => {
    const favorite = await call('DELETE', '/paymentmethods/pm_sepa_energie');
    expect(favorite.status).toBe(400);
    expect(favorite.body?.['code']).toBe('CAN_NOT_DELETE_FAVORITE');
    expect((await call('DELETE', '/paymentmethods/pm_transfer')).status).toBe(202);
    expect(billingDb.paymentMethod('pm_transfer')).toBeUndefined();
  });

  it('changing favorite: only one favorite at a time', async () => {
    const patched = await call('PATCH', '/paymentmethods/pm_transfer', {
      contentType: 'application/json-patch+json;charset=UTF-8',
      body: [{ op: 'replace', path: '/favorite', value: true }],
    });
    expect(patched.status).toBe(200);
    expect(
      billingDb
        .paymentMethods()
        .filter((method) => method.favorite)
        .map((method) => method.id),
    ).toEqual(['pm_transfer']);
  });

  it('pay: pending transaction, reference = invoice number; settling as succeeded marks the invoice PAID', async () => {
    const paid = await call('POST', '/transactions?invoiceId=GS41&paymentMethodId=pm_transfer');
    expect(paid.status).toBe(201);
    expect(paid.body).toMatchObject({ status: 'pending', provider: 'manual', payment_reference: 'GS41' });
    const settled = await call('PATCH', `/transactions/${String(paid.body?.['id'])}`, {
      contentType: 'application/json-patch+json;charset=UTF-8',
      body: [{ op: 'replace', path: '/status', value: 'succeeded' }],
    });
    expect(settled.status).toBe(200);
    expect(billingDb.invoice('GS41')?.status).toBe('PAID');
    // Already settled: 400.
    const again = await call('PATCH', `/transactions/${String(paid.body?.['id'])}`, {
      contentType: 'application/json-patch+json;charset=UTF-8',
      body: [{ op: 'replace', path: '/status', value: 'failed' }],
    });
    expect(again.status).toBe(400);
  });

  it('ordinary member: 403 from the first read; not a platform administrator: 403 on generate and settle', async () => {
    sessionStorage.setItem('graal.mock.no-admin', '1');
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

  it('one invoice per month (INVOICE_ALREADY_EXISTS), the number follows the sequence (GS-<year>-<rank>, D7)', async () => {
    expect((await call('POST', '/invoices?month=2026-08')).body?.['code']).toBe('INVOICE_ALREADY_EXISTS');
    const created = await call('POST', '/invoices?month=2026-09');
    expect(created.status).toBe(201);
    expect(created.body).toMatchObject({
      id: 'GS-2026-0042',
      status: 'UNPAID',
      start_period: '2026-09-01T00:00:00.000Z',
    });
  });

  it('the stripe provider reports itself as is (the console shows no fake form)', async () => {
    sessionStorage.setItem('graal.mock.billing-provider', 'stripe');
    expect((await call('GET', '/stripe/public-key')).body?.['provider']).toBe('stripe');
  });

  it('cancel with a credit note: next number in the sequence, negative amounts, invoice CANCELLED, open payment canceled', async () => {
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
    // the credit note cannot be canceled or paid; a canceled invoice cannot be canceled twice
    expect((await call('POST', '/invoices/GS-2026-0042/credit-notes')).body?.['code']).toBe(
      'INVOICE_NOT_PAYABLE',
    );
    expect((await call('POST', '/invoices/GS41/credit-notes')).body?.['code']).toBe('INVOICE_CANCELLED');
    expect(
      (await call('POST', '/transactions?invoiceId=GS-2026-0042&paymentMethodId=pm_transfer')).status,
    ).toBe(400);
    // the next invoice takes the following number: no gap
    expect((await call('POST', '/invoices?month=2026-09')).body?.['id']).toBe('GS-2026-0043');
  });

  it('a paid invoice is canceled by a credit note "to be refunded"', async () => {
    expect((await call('POST', '/invoices/GS40/credit-notes')).body).toMatchObject({ status: 'REFUND_DUE' });
  });

  it('SEPA file: due direct debits become "committed", a second file is empty (204); platform only', async () => {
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
    // committed: the platform settles it once the statement is read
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

describe('trial and payment methods under Stripe (2026-11-06)', () => {
  const patch = (id: string, value: unknown) =>
    call('PATCH', `/paymentmethods/${id}`, {
      contentType: 'application/json-patch+json',
      body: [{ op: 'replace', path: '/details', value }],
    });

  it('under Stripe: the configuration also carries bank transfer and creditor; ?provider=manual draws a UMR', async () => {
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

  it('an open-ended trial: the platform sets it; a tenant administrator gets 403', async () => {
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
    // without a requested limit: the default trial, 30 days and 200 EUR
    const ordinary = await call('POST', '/paymentmethods', {
      contentType: vnd('paymentmethod'),
      body: { details: { type: 'trial' } },
    });
    expect(ordinary.body).toMatchObject({ details: { type: 'trial', amount: { amount: '200.00' } } });
    expect((ordinary.body?.['details'] as Record<string, unknown>)['unlimited']).toBeUndefined();
  });

  it('editing the trial: platform only, never a change of type', async () => {
    billingDb.seedTrial();
    const bounded = await patch('pm_trial', {
      type: 'trial',
      expire: '2026-12-31T23:59:59Z',
      amount: { amount: '500.00', currency: 'EUR' },
    });
    expect(bounded.status).toBe(200);
    expect(bounded.body).toMatchObject({ details: { type: 'trial', amount: { amount: '500.00' } } });
    expect((await patch('pm_sepa_energie', { type: 'trial', unlimited: true })).status).toBe(400);
    expect((await patch('pm_trial', { type: 'sepa' })).status).toBe(400);
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await patch('pm_trial', { type: 'trial', unlimited: true })).status).toBe(403);
  });

  it('removing the favorite trial: platform only; the favorite moves to the first remaining valid method', async () => {
    billingDb.seedTrial();
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await call('DELETE', '/paymentmethods/pm_trial')).status).toBe(403);
    sessionStorage.clear();
    expect((await call('DELETE', '/paymentmethods/pm_trial')).status).toBe(202);
    expect(billingDb.paymentMethod('pm_sepa_energie')?.favorite).toBe(true);
  });

  it('seed "no method" and "no valid method": what the banner reads', async () => {
    sessionStorage.setItem('graal.mock.payment-methods', 'empty');
    resetBillingDb();
    expect((await call('GET', '/paymentmethods')).body).toEqual([]);
    sessionStorage.setItem('graal.mock.payment-methods', 'invalid');
    resetBillingDb();
    expect(billingDb.paymentMethods().every((method) => method.status !== 'succeeded')).toBe(true);
  });
});
