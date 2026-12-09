// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import { ensureShots, LIVE, ORIGIN, shoot, signInLive, TENANT, watchConsole } from './live';

/**
 * Le websocket `/push` en vrai (dette 16) : après la connexion, la console ouvre
 * `ws(s)://<origine>/push?tenant=<t>` avec les sous-protocoles `graal.push.v1` et
 * `graal.bearer.<jeton>`, le serveur l'accepte (aucune fermeture), et l'interrogation de
 * `GET /notifications` toutes les 4 s s'arrête tant qu'il est ouvert.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');

test.beforeAll(ensureShots);

test('notifications : websocket /push ouvert, plus d’interrogation de GET /notifications', async ({
  page,
}) => {
  const { errors } = watchConsole(page);
  const sockets: { url: string; closed: boolean }[] = [];
  page.on('websocket', (socket) => {
    if (!new URL(socket.url()).pathname.startsWith('/push')) return;
    const entry = { url: socket.url(), closed: false };
    sockets.push(entry);
    socket.on('close', () => {
      entry.closed = true;
    });
  });
  const polls: number[] = [];
  page.on('request', (request) => {
    if (new URL(request.url()).pathname === '/api/v1/notifications') polls.push(Date.now());
  });

  await signInLive(page, `/${TENANT}/overview`);

  await expect.poll(() => sockets.length, { timeout: 15_000 }).toBeGreaterThan(0);
  // Laisser à l'ouverture le temps de couper l'interrogation, puis compter sur trois périodes.
  await page.waitForTimeout(3_000);
  // Le DERNIER websocket : la console peut rouvrir `/push` juste après la connexion (mesuré sur dev
  // le 2026-10-15 : un premier socket fermé après ~130 ms, un second qui reste ouvert). Le prendre
  // dès le premier `expect.poll` confondait cette réouverture avec une fermeture par le serveur.
  const socket = sockets.at(-1)!;
  expect(socket.url).toBe(`${ORIGIN.replace(/^http/u, 'ws')}/push?tenant=${TENANT}`);
  expect(socket.url).not.toContain('token');
  const before = polls.length;
  await page.waitForTimeout(13_000);
  expect(socket.closed, 'le serveur a fermé le websocket').toBe(false);
  expect(polls.length - before, 'GET /notifications interrogé alors que /push est ouvert').toBe(0);

  await shoot(page, 'live-push-notifications');
  expect(errors).toEqual([]);
});
