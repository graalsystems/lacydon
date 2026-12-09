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

describe('mandat SEPA', () => {
  const schema = sepaMandateSchema(t);

  it('titulaire, IBAN valide et acceptation exigés', () => {
    expect(schema.safeParse(sepaMandateDefaults()).success).toBe(false);
    expect(
      schema.safeParse({
        holderName: 'Énergie Démo SAS',
        iban: 'FR76 3000 6000 0112 3456 7890 189',
        accept: true,
      }).success,
    ).toBe(true);
  });

  it('un IBAN faux se refuse avant le réseau, avec le texte traduit', () => {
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

  it('sans acceptation du mandat, rien ne part', () => {
    const result = schema.safeParse({ holderName: 'X', iban: 'FR7630006000011234567890189', accept: false });
    expect(result.error?.issues.map((issue) => issue.message)).toContain(
      'billing.paymentMethods.sepa.errors.accept',
    );
  });

  it('le corps : IBAN normalisé, titulaire, et la RUM du serveur en remote_payment_method_id', () => {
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

  it('le virement bancaire n’a rien à saisir', () => {
    expect(toBankTransferPayload()).toEqual({ details: { type: 'in_person' } });
  });
});

describe('payer une facture', () => {
  const methods = [
    { id: 'pm_a', status: 'succeeded', favorite: false },
    { id: 'pm_b', status: 'succeeded', favorite: true },
  ];

  it('le favori est proposé d’abord, sinon le premier', () => {
    expect(defaultPaymentMethodId(methods)).toBe('pm_b');
    expect(defaultPaymentMethodId([methods[0]!])).toBe('pm_a');
    expect(defaultPaymentMethodId([])).toBe('');
  });

  it('seuls les moyens proposés sont acceptés', () => {
    const schema = payInvoiceSchema(methods);
    expect(schema.safeParse({ paymentMethodId: 'pm_a' }).success).toBe(true);
    expect(schema.safeParse({ paymentMethodId: 'pm_inconnu' }).success).toBe(false);
  });
});

describe('générer la facture d’un mois', () => {
  const schema = generateInvoiceSchema(t);
  it('AAAA-MM seulement', () => {
    expect(schema.safeParse({ month: '2026-09' }).success).toBe(true);
    expect(schema.safeParse({ month: '2026-13' }).success).toBe(false);
    expect(schema.safeParse({ month: 'septembre' }).success).toBe(false);
    expect(schema.safeParse({ month: '' }).success).toBe(false);
  });
});

describe('essai et choix offerts (2026-11-06)', () => {
  it('sans fin : `unlimited` seul ; borné : fin de journée UTC et plafond en euros', () => {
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

  it('les bornes ne sont exigées que d’un essai borné', () => {
    const schema = trialSchema(t);
    expect(schema.safeParse({ unlimited: true, expire: '', amount: undefined }).success).toBe(true);
    expect(schema.safeParse({ unlimited: false, expire: '2026-12-31', amount: 0 }).success).toBe(true);
    expect(schema.safeParse({ unlimited: false, expire: '31/12/2026', amount: 10 }).success).toBe(false);
    expect(schema.safeParse({ unlimited: false, expire: '2026-12-31', amount: -1 }).success).toBe(false);
  });

  it('l’essai en place pré-remplit la modification', () => {
    expect(
      trialDefaults({
        type: 'trial',
        expire: '2026-12-31T23:59:59Z',
        amount: { amount: '200.00', currency: 'EUR' },
      }),
    ).toEqual({ unlimited: false, expire: '2026-12-31', amount: 200 });
  });

  it('SEPA et virement toujours ; carte avec une clé publiable ; essai pour la plateforme', () => {
    expect(offeredPaymentKinds({ card: false, trial: false })).toEqual(['sepa', 'transfer']);
    expect(offeredPaymentKinds({ card: true, trial: true })).toEqual(['sepa', 'transfer', 'card', 'trial']);
    expect(parseNewPaymentKind('card')).toBe('card');
    expect(parseNewPaymentKind('autre')).toBe('sepa');
  });
});
