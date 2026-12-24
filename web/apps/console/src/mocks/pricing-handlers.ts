// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import type { ContractEstimation } from '@/features/billing/pricing/pricing-api';
import { runtimeEnv } from '@/lib/env';
import { estimate, PRICES } from './pricing-db';

/**
 * MSW handlers of the "Pricing" page (ADR 0089): `GET /prices` (the real SaaS price list, `pricing-db.ts`) and
 * `POST /estimations` (same computation as `CostManager.getEstimation`). Like the backend, no permission is
 * required: an
 * ordinary member (`graal.mock.no-admin`) reads the price list and estimates. Paths, statuses and media types
 * validated against `merged.yaml` (`handlers.contract.billing.ts`).
 *
 * Simulation: `sessionStorage['graal.mock.prices'] = 'empty'` — no price list set (empty state of the page).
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
      // `CostManager.getEstimation`: without a request, 400 MISSING_PARAMETER (before any computation).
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
