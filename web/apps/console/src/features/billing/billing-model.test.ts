// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  amountValue,
  canBecomeFavorite,
  formatAmount,
  formatDay,
  formatPeriod,
  groupIban,
  invoiceFilename,
  invoiceStatus,
  isCancellable,
  isPayable,
  isSettleable,
  isValidIban,
  maskIban,
  missingPaymentMethod,
  previousMonth,
  transactionStatus,
  trialState,
} from './billing-model';

describe('amounts', () => {
  it('the contract amount is a string; a number passes too', () => {
    expect(amountValue({ amount: '1445.40', currency: 'EUR' })).toBe(1445.4);
    expect(amountValue({ amount: 12, currency: 'EUR' })).toBe(12);
    expect(amountValue({ amount: 'n/a' })).toBeUndefined();
    expect(amountValue(undefined)).toBeUndefined();
  });

  it('formatAmount follows the language, and does not guess a missing amount', () => {
    expect(formatAmount({ amount: '1445.40', currency: 'EUR' }, 'fr')).toMatch(/1\s445,40\s€/u);
    expect(formatAmount({ amount: '1445.40', currency: 'EUR' }, 'en')).toBe('€1,445.40');
    expect(formatAmount({ currency: 'EUR' }, 'fr')).toBeUndefined();
  });
});

describe('IBAN', () => {
  it('mod 97 check (ISO 13616) before any sending', () => {
    expect(isValidIban('FR76 3000 6000 0112 3456 7890 189')).toBe(true);
    expect(isValidIban('fr7630006000011234567890189')).toBe(true);
    expect(isValidIban('FR76 3000 6000 0112 3456 7890 188')).toBe(false);
    expect(isValidIban('DE89 3704 0044 0532 0130 00')).toBe(true);
    expect(isValidIban('pas un iban')).toBe(false);
  });

  it('a clear IBAN is masked on display; an already masked IBAN stays as is', () => {
    expect(maskIban('FR7630006000011234567890189')).toBe('FR76 •••• •••• 0189');
    expect(maskIban('FR76 •••• •••• 4521')).toBe('FR76 •••• •••• 4521');
    expect(maskIban('FR76*******************4521')).toBe('FR76 •••• •••• 4521');
    expect(maskIban(undefined)).toBeUndefined();
  });

  it('the operator’s details read in groups of 4', () => {
    expect(groupIban('FR7630006000011234567890189')).toBe('FR76 3000 6000 0112 3456 7890 189');
  });
});

describe('statuses and actions', () => {
  it('statuses recognized, whatever the case; unknown = undefined (displayed as is)', () => {
    expect(invoiceStatus('unpaid')).toBe('UNPAID');
    expect(invoiceStatus('DRAFT')).toBeUndefined();
    expect(transactionStatus('PENDING')).toBe('pending');
    expect(transactionStatus('refunded')).toBeUndefined();
  });

  it('only an unpaid invoice can be paid', () => {
    expect(isPayable({ status: 'UNPAID' })).toBe(true);
    expect(isPayable({ status: 'PAID' })).toBe(false);
    expect(isPayable({ status: 'UNPAID', kind: 'credit_note' })).toBe(false);
    expect(isCancellable({ id: 'GS1', status: 'PAID' })).toBe(true);
    expect(isCancellable({ id: 'GS1', status: 'CANCELLED' })).toBe(false);
    expect(isCancellable({ id: 'GS2', status: 'ISSUED', kind: 'credit_note' })).toBe(false);
    expect(isPayable({ status: 'CANCELLED' })).toBe(false);
    expect(isPayable(undefined)).toBe(false);
  });

  it('only a valid method, not already the default, becomes the default (CAN_NOT_SET_FAVORITE otherwise)', () => {
    expect(canBecomeFavorite({ status: 'succeeded', favorite: false })).toBe(true);
    expect(canBecomeFavorite({ status: 'succeeded', favorite: true })).toBe(false);
    expect(canBecomeFavorite({ status: 'failed', favorite: false })).toBe(false);
  });

  it('can be settled manually: scheduled or pending, outside Stripe (the backend’s SETTLEABLE list)', () => {
    expect(isSettleable({ status: 'pending', provider: 'manual' })).toBe(true);
    expect(isSettleable({ status: 'scheduled', provider: 'platform' })).toBe(true);
    expect(isSettleable({ status: 'pending', provider: 'stripe' })).toBe(false);
    expect(isSettleable({ status: 'commited', provider: 'stripe' })).toBe(false);
    expect(isSettleable({ status: 'commited', provider: 'manual' })).toBe(true);
    expect(isSettleable({ status: 'cancelled', provider: 'manual' })).toBe(false);
    expect(isSettleable({ status: 'succeeded', provider: 'manual' })).toBe(false);
    expect(isSettleable({ status: 'failed', provider: 'manual' })).toBe(false);
  });
});

describe('periods', () => {
  it('the default month to invoice is the previous month, January included', () => {
    expect(previousMonth(new Date('2026-10-10T12:00:00Z'))).toBe('2026-09');
    expect(previousMonth(new Date('2026-01-03T00:00:00Z'))).toBe('2025-12');
  });

  it('a monthly invoice reads “septembre 2026”, another period as a range', () => {
    expect(formatPeriod('2026-09-01T00:00:00Z', '2026-09-30T23:59:59.999Z', 'fr')).toBe('septembre 2026');
    expect(formatPeriod('2026-09-01T00:00:00Z', '2026-09-30T23:59:59.999Z', 'en')).toBe('September 2026');
    expect(formatPeriod('2026-09-03T00:00:00Z', '2026-09-10T00:00:00Z', 'fr')).toMatch(
      /3 sept\. 2026 – 10 sept\. 2026/u,
    );
    expect(formatPeriod(undefined, undefined, 'fr')).toBeUndefined();
  });

  it('the downloaded file bears the invoice number, without path characters', () => {
    expect(invoiceFilename('GS42')).toBe('GS42.pdf');
    expect(invoiceFilename('../GS42')).toBe('.._GS42.pdf');
  });
});

describe('always a method, trial (2026-11-06)', () => {
  it('no method, none valid, or nothing to say (list not yet read included)', () => {
    expect(missingPaymentMethod(undefined)).toBeUndefined();
    expect(missingPaymentMethod([])).toBe('none');
    expect(missingPaymentMethod([{ status: 'failed' }, { status: 'pending' }])).toBe('invalid');
    expect(missingPaymentMethod([{ status: 'failed' }, { status: 'succeeded' }])).toBeUndefined();
  });

  it('a trial: open-ended, or bounded by a date and a cap; another method is not one', () => {
    expect(trialState({ details: { type: 'trial', unlimited: true } })).toEqual({ kind: 'unlimited' });
    expect(
      trialState({
        details: {
          type: 'trial',
          expire: '2026-12-31T23:59:59Z',
          amount: { amount: '200.00', currency: 'EUR' },
        },
      }),
    ).toEqual({
      kind: 'bounded',
      expire: '2026-12-31T23:59:59Z',
      amount: { amount: '200.00', currency: 'EUR' },
    });
    expect(trialState({ details: { type: 'sepa' } })).toBeUndefined();
    // The end of a trial is read in UTC days: 23:59:59 UTC stays December 31.
    expect(formatDay('2026-12-31T23:59:59Z', 'fr-FR')).toBe('31 déc. 2026');
  });
});
