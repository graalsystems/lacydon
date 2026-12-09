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
 * Cas du test de contrat pour la **facturation** (lot L01, `handlers.contract.test.ts` les ajoute à
 * `CASES`) : chaque handler de `billing-handlers.ts`, avec des corps de requête produits par les
 * MÊMES encodeurs que les écrans (`billing-forms.ts`) — ce que la console envoie est validé contre
 * le contrat, pas une forme écrite à la main pour le test.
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
    // --- fournisseur ----------------------------------------------------------------------
    { name: 'L01 fournisseur de paiement', method: 'GET', path: '/stripe/public-key', status: 200 },
    { name: 'L01 préparer un mandat SEPA', method: 'POST', path: '/stripe/create-setup-intent', status: 200 },
    // --- moyens de paiement --------------------------------------------------------------
    {
      name: 'L01 moyens de paiement',
      method: 'GET',
      path: '/paymentmethods',
      accept: vnd('paymentmethod'),
      status: 200,
    },
    {
      name: 'L01 signer un mandat SEPA',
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
      name: 'L01 ajouter le virement bancaire',
      method: 'POST',
      path: '/paymentmethods',
      body: toBankTransferPayload(),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'L01 définir le favori',
      method: 'PATCH',
      path: '/paymentmethods/pm_virement',
      body: [{ op: 'replace', path: '/favorite', value: true }],
      contentType: JSON_PATCH,
      accept: vnd('paymentmethod'),
      status: 200,
    },
    {
      name: 'L01 supprimer un moyen de paiement',
      method: 'DELETE',
      path: '/paymentmethods/pm_virement',
      status: 202,
    },
    // --- essai et moyens sans fournisseur externe (2026-11-06) ---------------------------------
    {
      name: 'Essai RUM du fournisseur manuel, quel que soit le fournisseur',
      method: 'POST',
      path: '/stripe/create-setup-intent',
      query: 'provider=manual',
      status: 200,
    },
    {
      name: 'Essai sans fin posé par la plateforme',
      method: 'POST',
      path: '/paymentmethods',
      body: toTrialPayload({ ...trialDefaults(), unlimited: true }),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'Essai borné posé par la plateforme',
      method: 'POST',
      path: '/paymentmethods',
      body: toTrialPayload({ unlimited: false, expire: '2026-12-31', amount: 500 }),
      contentType: vnd('paymentmethod'),
      accept: vnd('paymentmethod'),
      status: 201,
    },
    {
      name: 'Essai rendu borné par la plateforme',
      method: 'PATCH',
      path: '/paymentmethods/pm_essai',
      body: TRIAL_PATCH(toTrialDetails({ unlimited: false, expire: '2026-12-31', amount: 500 })),
      contentType: JSON_PATCH,
      accept: vnd('paymentmethod'),
      status: 200,
      setup: () => billingDb.seedTrial(),
    },
    {
      name: 'Essai favori retiré par la plateforme',
      method: 'DELETE',
      path: '/paymentmethods/pm_essai',
      status: 202,
      setup: () => billingDb.seedTrial(),
    },
    {
      name: 'L01 le favori ne se supprime pas',
      method: 'DELETE',
      path: '/paymentmethods/pm_sepa_energie',
      status: 400,
    },
    // --- factures ------------------------------------------------------------------------
    {
      name: 'L01 factures',
      method: 'GET',
      path: '/invoices',
      query: 'page=0&size=20',
      accept: vnd('invoice'),
      status: 200,
    },
    {
      name: 'L01 factures impayées',
      method: 'GET',
      path: '/invoices',
      query: 'page=0&size=20&status=UNPAID',
      accept: vnd('invoice'),
      status: 200,
    },
    { name: 'L01 facture', method: 'GET', path: '/invoices/GS41', accept: vnd('invoice'), status: 200 },
    {
      name: 'L01 facture inconnue',
      method: 'GET',
      path: '/invoices/GS999',
      accept: vnd('invoice'),
      status: 404,
    },
    {
      name: 'L01 PDF d’une facture',
      method: 'GET',
      path: '/invoices/GS41',
      query: 'download',
      accept: 'application/pdf, */*',
      status: 200,
    },
    {
      name: 'L01 générer la facture d’un mois',
      method: 'POST',
      path: '/invoices',
      query: 'month=2026-09',
      accept: vnd('invoice'),
      status: 201,
    },
    {
      name: 'L01 une facture par mois',
      method: 'POST',
      path: '/invoices',
      query: 'month=2026-08',
      accept: vnd('invoice'),
      status: 400,
    },
    {
      name: 'L01 annuler une facture par un avoir',
      method: 'POST',
      path: '/invoices/GS41/credit-notes',
      accept: vnd('invoice'),
      status: 201,
    },
    {
      name: 'L01 une facture annulée ne s’annule pas deux fois',
      method: 'POST',
      path: '/invoices/GS38/credit-notes',
      accept: vnd('invoice'),
      status: 400,
    },
    {
      name: 'L01 avoir d’une facture inconnue',
      method: 'POST',
      path: '/invoices/GS999/credit-notes',
      accept: vnd('invoice'),
      status: 404,
    },
    // --- prélèvements SEPA --------------------------------------------------------------
    {
      name: 'L01 fichier SEPA sans prélèvement dû',
      method: 'POST',
      path: '/sepa/direct-debits',
      query: 'collection_date=2026-10-20',
      accept: 'application/xml, */*',
      status: 204,
    },
    {
      name: 'L01 fichier SEPA, date illisible',
      method: 'POST',
      path: '/sepa/direct-debits',
      query: 'collection_date=demain',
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
      name: 'L01 transactions encaissées',
      method: 'GET',
      path: '/transactions',
      query: 'page=0&size=20&status=succeeded',
      accept: vnd('transaction'),
      status: 200,
    },
    {
      name: 'L01 payer une facture',
      method: 'POST',
      path: '/transactions',
      query: 'invoiceId=GS41&paymentMethodId=pm_virement',
      accept: vnd('transaction'),
      status: 201,
    },
    {
      name: 'L01 une facture payée ne se repaie pas',
      method: 'POST',
      path: '/transactions',
      query: 'invoiceId=GS40&paymentMethodId=pm_virement',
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
      name: 'L01 transaction déjà soldée',
      method: 'PATCH',
      path: '/transactions/txn_gs40',
      body: [{ op: 'replace', path: '/status', value: 'succeeded' }],
      contentType: JSON_PATCH,
      accept: vnd('transaction'),
      status: 400,
    },
    // --- tarifs (ADR 0089) : la grille et l'estimation, avec la demande qu'envoie la calculatrice ----------
    { name: 'ADR 0089 grille de prix', method: 'GET', path: '/prices', accept: vnd('price'), status: 200 },
    {
      name: 'ADR 0089 estimer des charges',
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
 * Écarts DU CONTRAT, pas des mocks : le backend rend le corps `Error` de tout refus métier
 * (`StandardErrorCodes.<CODE>.wrapAsException`, rendu par le gestionnaire d'erreurs commun), et le
 * contrat déclare ces 400 « Bad Request » SANS corps. Le test exige que l'écart soit toujours là.
 */
const NO_BODY_400 = (code: string, operation: string) => ({
  proof:
    `billing : \`StandardErrorCodes.${code}.wrapAsException\` rend un corps Error (média error) — ` +
    `merged.yaml déclare le 400 de \`${operation}\` sans contenu`,
  symptom: 'média type « application/vnd.graal.systems.v1.error+json » non déclaré (aucun corps)',
});

export const BILLING_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'L01 le favori ne se supprime pas': NO_BODY_400('CAN_NOT_DELETE_FAVORITE', 'deletePaymentMethodById'),
  'L01 une facture par mois': NO_BODY_400('INVOICE_ALREADY_EXISTS', 'createInvoice'),
  'L01 une facture payée ne se repaie pas': NO_BODY_400('INVOICE_ALREADY_PAID', 'createTransaction'),
};
