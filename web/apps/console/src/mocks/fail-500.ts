// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * Panne serveur à la demande (e2e, mocks seulement) : `sessionStorage['graal.mock.fail-500'] =
 * '/secrets'` fait répondre **500** à toute requête dont le chemin finit par cette valeur, avec la
 * référence de corrélation que graal-api posera : `traceId` dans le corps `Error` ET en-tête
 * `X-Request-Id`. `sessionStorage['graal.mock.fail-500-trace'] = 'header'` retire le champ du corps
 * (l'API d'avant le champ `traceId` : seul l'en-tête porte la référence).
 *
 * Sans la clé, le gestionnaire ne répond rien et la requête passe aux suivants.
 */
export const MOCK_TRACE_ID = '4bf92f3577b34da6a3ce929d0e0e4736';

const read = (key: string) => (typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem(key));

export function failHandlers() {
  const base = runtimeEnv().apiUrl.replace(/\/+$/, '');
  return [
    // 2026-11-06 : `sessionStorage['graal.mock.fail-501'] = '/projects/prj_conso/endpoints'` coupe UNE sorte
    // (501 `feature_disabled`, la réponse d'une fonction coupée) — la vue d'ensemble d'un projet le montre dans
    // sa section, sans rien casser d'autre (`e2e/projet-vue-ensemble.spec.ts`).
    http.all(`${base}/*`, ({ request }) => {
      const target = read('graal.mock.fail-501');
      if (!target || !new URL(request.url).pathname.endsWith(target)) return undefined;
      return HttpResponse.json(
        { code: 'feature_disabled', message: 'This feature is disabled on this installation' },
        { status: 501, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    }),
    http.all(`${base}/*`, ({ request }) => {
      const target = read('graal.mock.fail-500');
      if (!target || !new URL(request.url).pathname.endsWith(target)) return undefined;
      const headerOnly = read('graal.mock.fail-500-trace') === 'header';
      return HttpResponse.json(
        {
          code: 'INTERNAL_ERROR',
          message: 'Internal server error',
          ...(headerOnly ? {} : { traceId: MOCK_TRACE_ID }),
        },
        {
          status: 500,
          headers: {
            'Content-Type': 'application/vnd.graal.systems.v1.error+json',
            'X-Request-Id': MOCK_TRACE_ID,
          },
        },
      );
    }),
  ];
}
