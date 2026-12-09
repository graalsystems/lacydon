// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { ContractAmount } from '../billing-api';

/**
 * La page « Tarifs » (ADR 0089) : trois opérations, toutes ouvertes à un membre ORDINAIRE du locataire (vérifié au
 * backend, `rbac/lectures-sans-droit.tsv` et `PricingMemberContextTest`) :
 *
 * - `GET /prices` (`findPrices`) — la grille (prix MENSUEL d'un type d'instance), lue par tout utilisateur authentifié
 *   (décision du 2026-10-05 : la grille est la même pour tous et publiée sur le site) ; l'écrire est réservé à
 *   l'administrateur de la plateforme (403 sinon) ;
 * - `GET /instance-types` (`findInstanceTypes`) — le catalogue GLOBAL : vCPU, mémoire, GPU de chaque type ;
 * - `POST /estimations` (`createEstimation`) — le coût d'une quantité (minutes × instances) à la grille, calculé par
 *   `CostManager` comme les coûts et la facture. N'écrit rien.
 *
 * Appels typés locaux sur `merged.yaml` (« TODO client généré »), comme le reste de l'aire Facturation.
 */
export type ContractPrice = {
  id?: string;
  amount?: ContractAmount;
  product_type?: string;
  product_reference?: string;
  created?: string;
  metadata?: Record<string, unknown>;
};

export type ContractEstimationRequest = {
  name?: string;
  currency?: string;
  /** `BigDecimal` du backend : nombre JSON ; le contrat dit chaîne. */
  amount?: string | number;
  product_type?: 'INSTANCE' | 'BANDWIDTH' | 'SUPPORT';
  product_reference?: string;
  /** Minutes × instances pour un type d'instance (`Usage.quantity`). */
  quantity?: number;
};

export type ContractEstimation = {
  currency?: string;
  amount?: string | number;
  requests?: ContractEstimationRequest[];
};

export const listPrices = (signal?: AbortSignal) =>
  apiFetch<ContractPrice[]>({ url: '/prices', method: 'GET', resource: 'price', signal });

export const createEstimation = (estimation: ContractEstimation, signal?: AbortSignal) =>
  apiFetch<ContractEstimation>({
    url: '/estimations',
    method: 'POST',
    resource: 'estimation',
    data: estimation,
    signal,
  });

export const pricingKeys = {
  prices: (tenant: string) => [tenant, 'prices'] as const,
  estimation: (tenant: string, estimation: ContractEstimation) =>
    [tenant, 'estimation', JSON.stringify(estimation.requests ?? [])] as const,
};

export const pricesQuery = (tenant: string) =>
  queryOptions({
    queryKey: pricingKeys.prices(tenant),
    queryFn: ({ signal }) => listPrices(signal),
  });

/** Une estimation est un calcul pur : même demande, même réponse — gardée 5 min, jamais relancée en boucle. */
export const estimationQuery = (tenant: string, estimation: ContractEstimation) =>
  queryOptions({
    queryKey: pricingKeys.estimation(tenant, estimation),
    queryFn: ({ signal }) => createEstimation(estimation, signal),
    staleTime: 5 * 60_000,
    retry: false,
  });
