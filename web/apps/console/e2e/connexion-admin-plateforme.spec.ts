// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test } from '@playwright/test';

/**
 * Smoke de la connexion « administrateur de la plateforme » : /login porte une seconde entrée qui
 * passe `kc_idp_hint=admin` (l'IdP `admin` du realm du tenant est masqué de la page Keycloak).
 * Fournisseur local (mock) : le parcours /login -> /callback -> route est celui du vrai flow ;
 * l'indice lui-même est couvert par les tests unitaires de session. Capture dans docs/design/routes/.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';

test('/login — l’administrateur de la plateforme se connecte à un tenant avec son compte graal', async ({
  page,
}) => {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));

  await page.goto(`/login?returnTo=${encodeURIComponent(`/${TENANT}`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  const entry = page.getByTestId('login-platform-admin');
  await expect(entry).toBeVisible();
  await expect(entry).toContainText('Administrateur de la plateforme');

  mkdirSync(SHOTS, { recursive: true });
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.screenshot({ path: `${SHOTS}/login-admin-plateforme.png`, animations: 'disabled' });

  await entry.click();
  await page.waitForURL((url) => url.pathname.startsWith(`/${TENANT}`));
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  expect(errors).toEqual([]);
});
