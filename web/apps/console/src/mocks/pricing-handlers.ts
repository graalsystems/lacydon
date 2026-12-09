// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import type { ContractEstimation } from '@/features/billing/pricing/pricing-api';
import { runtimeEnv } from '@/lib/env';
import { estimate, PRICES } from './pricing-db';

/**
 * Handlers MSW de la page « Tarifs » (ADR 0089) : `GET /prices` (la vraie grille SaaS, `pricing-db.ts`) et
 * `POST /estimations` (même calcul que `CostManager.getEstimation`). Comme le backend, aucun droit n'est exigé : un
 * membre ordinaire (`graal.mock.sans-admin`) lit la grille et estime. Chemins, statuts et médias types validés contre
 * `merged.yaml` (`handlers.contract.billing.ts`).
 *
 * Simulation : `sessionStorage['graal.mock.prices'] = 'empty'` — aucune grille posée (état vide de la page).
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

const emptyGrid = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.prices') === 'empty';

export function pricingHandlers() {
  return [
    http.get(route('/prices'), () =>
      HttpResponse.json(emptyGrid() ? [] : PRICES, { headers: MEDIA('price') }),
    ),

    http.post(route('/estimations'), async ({ request }) => {
      let input: ContractEstimation | undefined;
      try {
        input = (await request.json()) as ContractEstimation;
      } catch {
        input = undefined;
      }
      // `CostManager.getEstimation` : sans demande, 400 MISSING_PARAMETER (avant tout calcul).
      if (!input?.requests?.length) {
        return HttpResponse.json(
          { code: 'MISSING_PARAMETER', message: 'Missing parameter: requests', reason: 'requests' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(estimate(input, emptyGrid() ? [] : PRICES), {
        headers: MEDIA('estimation'),
      });
    }),
  ];
}
