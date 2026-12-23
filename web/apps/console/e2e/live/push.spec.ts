// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import { ensureShots, LIVE, ORIGIN, shoot, signInLive, TENANT, watchConsole } from './live';

/**
 * The `/push` websocket for real (debt 16): after sign-in, the console opens
 * `ws(s)://<origin>/push?tenant=<t>` with the subprotocols `graal.push.v1` and
 * `graal.bearer.<token>`, the server accepts it (no closing), and the polling of
 * `GET /notifications` every 4 s stops while it is open.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');

test.beforeAll(ensureShots);

test('notifications: /push websocket open, no more polling of GET /notifications', async ({ page }) => {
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
  // Give the opening time to cut the polling, then count over three periods.
  await page.waitForTimeout(3_000);
  // The LAST websocket: the console may reopen `/push` right after sign-in (measured on dev
  // on 2026-10-15: a first socket closed after ~130 ms, a second one that stays open). Taking it
  // at the first `expect.poll` confused this reopening with a closing by the server.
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
