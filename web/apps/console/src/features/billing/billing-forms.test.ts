// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import {
  defaultPaymentMethodId,
  generateInvoiceSchema,
  payInvoiceSchema,
  sepaMandateDefaults,
  sepaMandateSchema,
  toBankTransferPayload,
  toSepaPayload,
  toTrialDetails,
  trialDefaults,
  trialSchema,
} from './billing-forms';
import { offeredPaymentKinds, parseNewPaymentKind } from './billing-shared';

const t = ((key: string) => key) as unknown as TFunction;

describe('mandate SEPA', () => {
  const schema = sepaMandateSchema(t);

  it('holder, valid IBAN and acceptance required', () => {
    expect(schema.safeParse(sepaMandateDefaults()).success).toBe(false);
    expect(
      schema.safeParse({
        holderName: 'Énergie Démo SAS',
        iban: 'FR76 3000 6000 0112 3456 7890 189',
        accept: true,
      }).success,
    ).toBe(true);
  });

  it('a wrong IBAN is refused before the network, with the translated text', () => {
    const result = schema.safeParse({
      holderName: 'X',
      iban: 'FR76 3000 6000 0112 3456 7890 188',
      accept: true,
    });
    expect(result.success).toBe(false);
    expect(result.error?.issues.map((issue) => issue.message)).toContain(
      'billing.paymentMethods.sepa.errors.iban',
    );
  });

  it('without accepting the mandate, nothing is sent', () => {
    const result = schema.safeParse({ holderName: 'X', iban: 'FR7630006000011234567890189', accept: false });
    expect(result.error?.issues.map((issue) => issue.message)).toContain(
      'billing.paymentMethods.sepa.errors.accept',
    );
  });

  it('the body: normalized IBAN, holder, and the server UMR as remote_payment_method_id', () => {
    expect(
      toSepaPayload(
        { holderName: '  Énergie Démo SAS ', iban: 'fr76 3000 6000 0112 3456 7890 189', accept: true },
        'GRAAL-K7MW3QX9PZ4TB2HE',
      ),
    ).toEqual({
      details: { type: 'sepa', iban: 'FR7630006000011234567890189', holder_name: 'Énergie Démo SAS' },
      remote_payment_method_id: 'GRAAL-K7MW3QX9PZ4TB2HE',
    });
  });

  it('bank transfer has nothing to type', () => {
    expect(toBankTransferPayload()).toEqual({ details: { type: 'in_person' } });
  });
});

describe('pay an invoice', () => {
  const methods = [
    { id: 'pm_a', status: 'succeeded', favorite: false },
    { id: 'pm_b', status: 'succeeded', favorite: true },
  ];

  it('the default is offered first, otherwise the first one', () => {
    expect(defaultPaymentMethodId(methods)).toBe('pm_b');
    expect(defaultPaymentMethodId([methods[0]!])).toBe('pm_a');
    expect(defaultPaymentMethodId([])).toBe('');
  });

  it('only the offered methods are accepted', () => {
    const schema = payInvoiceSchema(methods);
    expect(schema.safeParse({ paymentMethodId: 'pm_a' }).success).toBe(true);
    expect(schema.safeParse({ paymentMethodId: 'pm_unknown' }).success).toBe(false);
  });
});

describe('generate a month’s invoice', () => {
  const schema = generateInvoiceSchema(t);
  it('AAAA-MM seulement', () => {
    expect(schema.safeParse({ month: '2026-09' }).success).toBe(true);
    expect(schema.safeParse({ month: '2026-13' }).success).toBe(false);
    expect(schema.safeParse({ month: 'septembre' }).success).toBe(false);
    expect(schema.safeParse({ month: '' }).success).toBe(false);
  });
});

describe('trial and offered choices (2026-11-06)', () => {
  it('open-ended: `unlimited` alone; bounded: end of UTC day and cap in euros', () => {
    expect(toTrialDetails({ ...trialDefaults(), unlimited: true })).toEqual({
      type: 'trial',
      unlimited: true,
    });
    expect(toTrialDetails({ unlimited: false, expire: '2026-12-31', amount: 500 })).toEqual({
      type: 'trial',
      expire: '2026-12-31T23:59:59Z',
      amount: { amount: '500.00', currency: 'EUR' },
    });
  });

  it('bounds are required only for a bounded trial', () => {
    const schema = trialSchema(t);
    expect(schema.safeParse({ unlimited: true, expire: '', amount: undefined }).success).toBe(true);
    expect(schema.safeParse({ unlimited: false, expire: '2026-12-31', amount: 0 }).success).toBe(true);
    expect(schema.safeParse({ unlimited: false, expire: '31/12/2026', amount: 10 }).success).toBe(false);
    expect(schema.safeParse({ unlimited: false, expire: '2026-12-31', amount: -1 }).success).toBe(false);
  });

  it('the trial in place prefills the edit', () => {
    expect(
      trialDefaults({
        type: 'trial',
        expire: '2026-12-31T23:59:59Z',
        amount: { amount: '200.00', currency: 'EUR' },
      }),
    ).toEqual({ unlimited: false, expire: '2026-12-31', amount: 200 });
  });

  it('SEPA and bank transfer always; card with a publishable key; trial for the platform', () => {
    expect(offeredPaymentKinds({ card: false, trial: false })).toEqual(['sepa', 'transfer']);
    expect(offeredPaymentKinds({ card: true, trial: true })).toEqual(['sepa', 'transfer', 'card', 'trial']);
    expect(parseNewPaymentKind('card')).toBe('card');
    expect(parseNewPaymentKind('other')).toBe('sepa');
  });
});
