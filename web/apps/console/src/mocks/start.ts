// SPDX-License-Identifier: Apache-2.0
import { setupWorker } from 'msw/browser';
import { failHandlers } from './fail-500';
import { handlers } from './handlers';

/**
 * Démarre le service worker MSW. Chargé **dynamiquement** depuis main.tsx, uniquement quand
 * `GRAAL_MOCKS=1` : msw, les fixtures et cet état ne partent donc pas dans le bundle principal.
 *
 * `onUnhandledRequest: 'bypass'` — les assets Vite et les polices passent au travers sans bruit.
 * Toute requête `/api/...` non couverte, elle, remonte en erreur réseau : une route qui appelle
 * un endpoint non mocké échoue franchement au lieu de faire semblant.
 */
export async function startMocks(): Promise<void> {
  // `failHandlers` en tête et HORS de `handlers()` : une panne 500 demandée par un e2e
  // (`graal.mock.fail-500`) passe avant tout le reste, sans être une opération du contrat
  // (`handlers.contract.test.ts` exige que chaque handler de `handlers()` en soit une).
  const worker = setupWorker(...failHandlers(), ...handlers());
  await worker.start({
    serviceWorker: { url: '/mockServiceWorker.js' },
    onUnhandledRequest: 'bypass',
    quiet: true,
  });
}
