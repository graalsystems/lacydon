// SPDX-License-Identifier: Apache-2.0
// Une session de la console, pour e6.sh là où le grant « mot de passe » est fermé (prod :
// uiDirectAccessGrants false) : connexion par le vrai formulaire (Playwright), puis SEUL le refresh
// token de la session est écrit, en 0600, dans E6_REFRESH_TOKEN_FILE ; e6.sh le renouvelle ensuite.
// Rien n'est affiché. Lancer depuis web/apps/console (résolution de @playwright/test) :
//   E6_ORIGIN=https://app.graal.systems E6_TENANT=graal-admin E6_USER=platform-admin \
//   E6_CONSOLE_PASSWORD=… E6_REFRESH_TOKEN_FILE=… node ../../../dev/devices/edge-bench/console-token.mjs
import { writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';

// Playwright est celui de la console : résolu depuis le dossier COURANT (web/apps/console), pas depuis ce fichier.
const { chromium } = createRequire(`${process.cwd()}/`)('@playwright/test');

const origin = process.env.E6_ORIGIN ?? 'https://app.graal.systems';
const tenant = process.env.E6_TENANT ?? 'graal-admin';
const user = process.env.E6_USER ?? 'platform-admin';
const password = process.env.E6_CONSOLE_PASSWORD ?? '';
const out = process.env.E6_REFRESH_TOKEN_FILE ?? '';
if (!password || !out) {
  process.stderr.write('E6_CONSOLE_PASSWORD et E6_REFRESH_TOKEN_FILE sont requis\n');
  process.exit(2);
}

const step = (m) => process.stderr.write(`console-token : ${m}\n`);
const browser = await chromium.launch();
// Locale française : les libellés cherchés (« Organisation », « Continuer ») sont ceux de la console en fr.
const page = await browser.newPage({ locale: 'fr-FR' });
try {
  await page.goto(`${origin}/login?returnTo=${encodeURIComponent(`/${tenant}/resources/devices`)}`);
  step(`page de connexion ${page.url()}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  step(`formulaire Keycloak ${new URL(page.url()).host}`);
  await page.locator('#username').fill(user);
  await page.locator('#password').fill(password);
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.href.startsWith(origin), { timeout: 30_000 });
  step(`retour sur la console ${new URL(page.url()).pathname}`);
  await page.getByRole('navigation', { name: 'Navigation principale' }).waitFor({ timeout: 30_000 });
  const refresh = await page.evaluate(() => {
    for (let i = 0; i < window.sessionStorage.length; i += 1) {
      const key = window.sessionStorage.key(i) ?? '';
      if (key.startsWith('oidc.user:')) return JSON.parse(window.sessionStorage.getItem(key) ?? '{}').refresh_token ?? '';
    }
    return '';
  });
  if (!refresh) throw new Error('pas de refresh token dans la session de la console');
  writeFileSync(out, refresh, { mode: 0o600 });
  process.stderr.write('session de la console : refresh token écrit\n');
} catch (e) {
  // Pas de secret à l'écran : la capture montre la page, jamais le champ mot de passe rempli en clair.
  if (process.env.E6_CONSOLE_SHOT) await page.screenshot({ path: process.env.E6_CONSOLE_SHOT, fullPage: true }).catch(() => {});
  step(`échec à ${page.url()} : ${String(e).split('\n')[0]}`);
  process.exitCode = 1;
} finally {
  await browser.close();
}
