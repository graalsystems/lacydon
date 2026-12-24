// SPDX-License-Identifier: Apache-2.0
// A console session, for e6.sh where the "password" grant is closed (prod:
// uiDirectAccessGrants false): login through the real form (Playwright), then ONLY the session's refresh
// token is written, in 0600, into E6_REFRESH_TOKEN_FILE; e6.sh then renews it.
// Nothing is displayed. Run from web/apps/console (resolution of @playwright/test):
//   E6_ORIGIN=https://app.graal.systems E6_TENANT=graal-admin E6_USER=platform-admin \
//   E6_CONSOLE_PASSWORD=… E6_REFRESH_TOKEN_FILE=… node ../../../dev/devices/edge-bench/console-token.mjs
import { writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';

// Playwright is that of the console: resolved from the CURRENT folder (web/apps/console), not from this file.
const { chromium } = createRequire(`${process.cwd()}/`)('@playwright/test');

const origin = process.env.E6_ORIGIN ?? 'https://app.graal.systems';
const tenant = process.env.E6_TENANT ?? 'graal-admin';
const user = process.env.E6_USER ?? 'platform-admin';
const password = process.env.E6_CONSOLE_PASSWORD ?? '';
const out = process.env.E6_REFRESH_TOKEN_FILE ?? '';
if (!password || !out) {
  process.stderr.write('E6_CONSOLE_PASSWORD and E6_REFRESH_TOKEN_FILE are required\n');
  process.exit(2);
}

const step = (m) => process.stderr.write(`console-token : ${m}\n`);
const browser = await chromium.launch();
// French locale: the labels searched for ("Organization", "Continue") are those of the console in fr.
const page = await browser.newPage({ locale: 'fr-FR' });
try {
  await page.goto(`${origin}/login?returnTo=${encodeURIComponent(`/${tenant}/resources/devices`)}`);
  step(`login page ${page.url()}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  step(`Keycloak form ${new URL(page.url()).host}`);
  await page.locator('#username').fill(user);
  await page.locator('#password').fill(password);
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.href.startsWith(origin), { timeout: 30_000 });
  step(`back on the console ${new URL(page.url()).pathname}`);
  await page.getByRole('navigation', { name: 'Navigation main' }).waitFor({ timeout: 30_000 });
  const refresh = await page.evaluate(() => {
    for (let i = 0; i < window.sessionStorage.length; i += 1) {
      const key = window.sessionStorage.key(i) ?? '';
      if (key.startsWith('oidc.user:')) return JSON.parse(window.sessionStorage.getItem(key) ?? '{}').refresh_token ?? '';
    }
    return '';
  });
  if (!refresh) throw new Error('no refresh token in the console session');
  writeFileSync(out, refresh, { mode: 0o600 });
  process.stderr.write('console session: refresh token written\n');
} catch (e) {
  // No secret on screen: the capture shows the page, never the password field filled in clear text.
  if (process.env.E6_CONSOLE_SHOT) await page.screenshot({ path: process.env.E6_CONSOLE_SHOT, fullPage: true }).catch(() => {});
  step(`failed at ${page.url()}: ${String(e).split('\n')[0]}`);
  process.exitCode = 1;
} finally {
  await browser.close();
}
