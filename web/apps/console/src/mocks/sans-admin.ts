// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';

/**
 * Membre ORDINAIRE (e2e, mocks seulement : `sessionStorage['graal.mock.sans-admin'] = '1'`) : ni
 * `/tenant/admin` ni `/audit/read`. Sert aux handlers qui, comme le backend, refusent alors une
 * lecture ou un geste.
 */
export const sansAdmin = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.sans-admin') === '1';

/** Le 403 du vrai backend : son corps et son texte anglais, que la console ne doit jamais afficher. */
export const forbiddenFor = (actions: string) =>
  HttpResponse.json(
    { code: 'UNAUTHORIZED', message: `You need at one of the following action: ${actions}` },
    { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
  );
