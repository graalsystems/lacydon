// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test } from '@playwright/test';

/**
 * Smoke of the "platform administrator" login: /login carries a second entry that
 * passes `kc_idp_hint=admin` (the `admin` IdP of the tenant’s realm is hidden from the Keycloak page).
 * Local provider (mock): the /login -> /callback -> route journey is that of the real flow;
 * the hint itself is covered by the session unit tests. Screenshot in docs/design/routes/.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';

test('/login — the platform administrator signs in to a tenant with their graal account', async ({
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
  await page.screenshot({ path: `${SHOTS}/login-admin-platform.png`, animations: 'disabled' });

  await entry.click();
  await page.waitForURL((url) => url.pathname.startsWith(`/${TENANT}`));
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  expect(errors).toEqual([]);
});
