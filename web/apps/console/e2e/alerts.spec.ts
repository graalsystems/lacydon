// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of a job’s alerts (workstream P2 "product alerts", 2026-10-19): Alerts tab of the
 * job page — adding a webhook (JSON Patch `add /notifications`), signing secret displayed
 * ONCE with the Copy button, signature noted "Signed" on rereading (without secret), last
 * deliveries with their outcome. Without a single console error; screenshots `alerts-*.png` in
 * `docs/design/routes/`. Everything goes through MSW (`alerts-handlers.ts`).
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const JOB = `/${TENANT}/projects/prj_conso/jobs/job_8f2c`;
const NAV = 'Navigation principale';

test.use({ permissions: ['clipboard-read', 'clipboard-write'] });

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('Alerts tab: webhook added, secret shown once and copied, latest deliveries', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}?tab=notifications`);

  const deliveries = page.getByTestId('job-alert-deliveries');
  await expect(deliveries).toBeVisible();
  await expect(deliveries.locator('[data-outcome="failed"]')).toContainText('échec');
  await expect(deliveries).toContainText('HTTP 503');
  await expect(page.getByTestId('job-alerts')).toContainText('Aucune alerte');

  await page.getByRole('button', { name: 'Ajouter une alerte' }).first().click();
  const dialog = page.getByTestId('alert-dialog');
  await expect(dialog).toBeVisible();
  await dialog.getByLabel('URL du webhook').fill('https://hooks.example.com/graal?token=dummy-token');
  await dialog.getByRole('switch').click();
  await shoot(page, 'alerts-addition-webhook');
  await dialog.getByRole('button', { name: 'Ajouter une alerte' }).click();

  const reveal = page.getByTestId('alert-secret-dialog');
  await expect(reveal).toBeVisible();
  const secret = (await reveal.getByTestId('alert-secret-value').textContent()) ?? '';
  expect(secret).toMatch(/^[0-9a-f]{64}$/u);
  await expect(reveal).not.toContainText('dummy-token');
  await shoot(page, 'alerts-secret-once');
  await reveal.getByTestId('alert-secret-copy').click();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(secret);
  await reveal.getByTestId('alert-secret-done').click();
  await expect(reveal).toHaveCount(0);

  const alerts = page.getByTestId('job-alerts');
  await expect(alerts.getByTestId('alert-signed')).toBeVisible();
  await expect(alerts).toContainText('https://hooks.example.com/graal');
  await expect(alerts).not.toContainText('dummy-token');
  await expect(page.getByText(secret)).toHaveCount(0);
  await shoot(page, 'alerts-tab-job');

  await alerts.getByTestId('alert-remove').click();
  await expect(alerts).toContainText('Aucune alerte');
  expect(errors).toEqual([]);
});
