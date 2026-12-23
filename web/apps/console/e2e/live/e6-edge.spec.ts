// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test } from '@playwright/test';
import { LIVE, LIVE_TIMEOUT, ORIGIN, signInLive, TENANT, watchConsole } from './live';

/**
 * E6 proof of the edge (ADR 0085, `dev/devices/edge-bench/e6.sh`): the DEV console shows the edge site
 * that the script installed behind squid — offline during the outage, online when it returns.
 * Read-only: nothing is created or deleted here (the script takes care of it).
 *
 * E6_DEVICE_ID (the script's device), E6_PHASE (capture names), E6_EXPECT_PRESENCE (online|offline).
 */
const DEVICE = process.env['E6_DEVICE_ID'];
const PHASE = process.env['E6_PHASE'] ?? 'state';
const PRESENCE = process.env['E6_EXPECT_PRESENCE'];
const OUT = resolve(import.meta.dirname, '../../../../../docs/handoff/captures-e6');

test.skip(!LIVE || !DEVICE, 'GRAAL_KC_PASSWORD or E6_DEVICE_ID not set: E6 screenshot skipped');

test(`E6: the edge site in the dev console (${PHASE})`, async ({ page }) => {
  const { errors } = watchConsole(page);
  mkdirSync(OUT, { recursive: true });
  await signInLive(page, `/${TENANT}/resources/devices`);
  await expect(page.getByTestId('devices-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await page.screenshot({ path: `${OUT}/e6-devices-${PHASE}.png`, fullPage: true });

  await page.goto(`${ORIGIN}/${TENANT}/resources/devices/${DEVICE}`);
  await expect(page.getByTestId('device-summary')).toBeVisible({ timeout: LIVE_TIMEOUT });
  if (PRESENCE) {
    await expect(page.getByTestId('device-presence').first()).toHaveAttribute('data-presence', PRESENCE, {
      timeout: 30_000,
    });
  }
  await page.screenshot({ path: `${OUT}/e6-device-${PHASE}.png`, fullPage: true });
  expect(errors).toEqual([]);
});
