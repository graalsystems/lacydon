// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test } from '@playwright/test';
import { LIVE, LIVE_TIMEOUT, ORIGIN, signInLive, TENANT, watchConsole } from './live';

/**
 * Preuve E6 de l'edge (ADR 0085, `dev/devices/edge-bench/e6.sh`) : la console de DEV montre le site
 * edge que le script a installé derrière squid — hors ligne pendant la coupure, en ligne au retour.
 * Lecture seule : rien n'est créé ni supprimé ici (le script s'en charge).
 *
 * E6_DEVICE_ID (le device du script), E6_PHASE (nom des captures), E6_EXPECT_PRESENCE (online|offline).
 */
const DEVICE = process.env['E6_DEVICE_ID'];
const PHASE = process.env['E6_PHASE'] ?? 'etat';
const PRESENCE = process.env['E6_EXPECT_PRESENCE'];
const OUT = resolve(import.meta.dirname, '../../../../../docs/handoff/captures-e6');

test.skip(!LIVE || !DEVICE, 'GRAAL_KC_PASSWORD ou E6_DEVICE_ID absent : capture E6 sautée');

test(`E6 : le site edge dans la console de dev (${PHASE})`, async ({ page }) => {
  const { errors } = watchConsole(page);
  mkdirSync(OUT, { recursive: true });
  await signInLive(page, `/${TENANT}/resources/devices`);
  await expect(page.getByTestId('devices-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await page.screenshot({ path: `${OUT}/e6-appareils-${PHASE}.png`, fullPage: true });

  await page.goto(`${ORIGIN}/${TENANT}/resources/devices/${DEVICE}`);
  await expect(page.getByTestId('device-summary')).toBeVisible({ timeout: LIVE_TIMEOUT });
  if (PRESENCE) {
    await expect(page.getByTestId('device-presence').first()).toHaveAttribute('data-presence', PRESENCE, {
      timeout: 30_000,
    });
  }
  await page.screenshot({ path: `${OUT}/e6-appareil-${PHASE}.png`, fullPage: true });
  expect(errors).toEqual([]);
});
