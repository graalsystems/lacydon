// SPDX-License-Identifier: Apache-2.0
import { setupWorker } from 'msw/browser';
import { failHandlers } from './fail-500';
import { handlers } from './handlers';

/**
 * Starts the MSW service worker. Loaded **dynamically** from main.tsx, only when
 * `GRAAL_MOCKS=1`: msw, the fixtures and this state therefore do not go into the main bundle.
 *
 * `onUnhandledRequest: 'bypass'` — Vite assets and fonts pass through silently.
 * Any uncovered `/api/...` request, however, surfaces as a network error: a route that calls
 * an unmocked endpoint fails outright instead of pretending.
 */
export async function startMocks(): Promise<void> {
  // `failHandlers` first and OUTSIDE `handlers()`: a 500 failure requested by an e2e
  // (`graal.mock.fail-500`) comes before everything else, without being an operation of the contract
  // (`handlers.contract.test.ts` requires each handler of `handlers()` to be one).
  const worker = setupWorker(...failHandlers(), ...handlers());
  await worker.start({
    serviceWorker: { url: '/mockServiceWorker.js' },
    onUnhandledRequest: 'bypass',
    quiet: true,
  });
}
