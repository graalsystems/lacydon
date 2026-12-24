// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of ADR 0089, workstreams 4 and 5 (2026-10-26): the "Utilization" column of per-project costs (measured ÷
 * allocated rate, soft alert below 30%, allocated / used / memory / coverage tooltip) and the "Subscription" page of a
 * self-hosted installation (subscribed vCPUs, quota of the runs namespace, allocated peak; unknowns said, never 0).
 *
 * Definition of done: each route renders without a single console error and leaves a screenshot `adr0089-*.png`
 * in `docs/design/routes/`. Everything goes through MSW (`admin-handlers.ts`). Simulations: `graal.mock.billing-mode =
 * 'saas'` (the entry disappears, the URL opened by hand renders "feature unavailable"), `graal.mock.subscription =
 * 'quota-forbidden'` (graal-api cannot read the ResourceQuota), `graal.mock.tenants = 'forbidden'` (not a
 * platform administrator).
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const USAGE = `/${TENANT}/usage`;
const SUBSCRIPTION = `/${TENANT}/subscription`;

function watchConsole(page: Page) {
  const errors: string[] = [];
  const resources: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) resources.push(message.text());
    else errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors, resources };
}

function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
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

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('costs per project: utilization rate (workstream 4)', () => {
  test('“Usage” column: CPU percentage, soft alert below 30%, “non mesurée” rather than 0%', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const table = page.getByTestId('usage-projects');
    await expect(table.getByRole('columnheader', { name: 'Utilisation' })).toBeVisible();
    // prj_conso: 62% (normal); prj_meteo: 18% (soft alert); prj_reseau: never measured.
    await expect(page.getByTestId('usage-utilization-prj_conso')).toHaveText('62 %');
    await expect(page.getByTestId('usage-utilization-prj_conso')).toHaveAttribute('data-level', 'normal');
    await expect(page.getByTestId('usage-utilization-prj_meteo')).toHaveAttribute('data-level', 'low');
    await expect(page.getByTestId('usage-utilization-prj_reseau')).toHaveText('non mesurée');
    // The tooltip: allocated and used, CPU and memory, coverage — with the keyboard as with the mouse.
    await page.getByTestId('usage-utilization-prj_meteo').focus();
    const details = page.getByRole('tooltip');
    await expect(details).toContainText('vCPU·h utilisés sur');
    await expect(details).toContainText('Gio·h utilisés sur');
    await expect(details).toContainText('surdimensionnée');
    await page.getByTestId('usage-utilization-prj_meteo').hover();
    await page.waitForTimeout(200);
    await page.screenshot({ path: `${SHOTS}/adr0089-usage-usage.png`, animations: 'disabled' });
    clean(watch);
  });
});

test.describe('“Subscription” page (workstream 5)', () => {
  test('self-hosted, platform administrator: the menu entry, the three indicators', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const nav = page.getByRole('navigation', { name: NAV });
    const entry = nav.getByRole('link', { name: 'Abonnement', exact: true });
    await expect(entry).toHaveAttribute('href', SUBSCRIPTION);
    await entry.click();
    await page.waitForURL((url) => url.pathname === SUBSCRIPTION);
    await expect(page.getByRole('heading', { name: 'Abonnement' })).toBeVisible();
    await expect(page.getByTestId('subscription-subscribed')).toContainText('64');
    await expect(page.getByTestId('subscription-quota')).toContainText('48');
    await expect(page.getByTestId('subscription-quota')).toContainText('limits.cpu');
    await expect(page.getByTestId('subscription-peak')).toContainText('36');
    await expect(page.getByTestId('subscription-peak')).toContainText('Alloué en ce moment');
    await expect(page.getByTestId('subscription-peak-meter')).toBeVisible();
    await expect(page.getByTestId('subscription-unsized')).toContainText('Standard_GPU_N16_v2');
    await shoot(page, 'adr0089-subscription');
    clean(watch);
  });

  test('monthly statement: one line per month, the open one marked, and its CSV file', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, SUBSCRIPTION);
    const statement = page.getByTestId('subscription-statement');
    const rows = statement.getByTestId(/^subscription-month-/u);
    await expect(rows.first()).toContainText('36 vCPU');
    await expect(rows.first()).toContainText('partiel');
    await expect(rows.nth(1)).not.toContainText('partiel');
    await expect(rows.nth(1)).toContainText('Standard_GPU_N16_v2');
    const lines = await rows.count();
    const downloading = page.waitForEvent('download');
    await page.getByTestId('subscription-statement-download').click();
    const file = await downloading;
    expect(file.suggestedFilename()).toMatch(/^graal-usage-energie-demo-\d{4}-\d{2}-\d{4}-\d{2}\.csv$/u);
    const csv = readFileSync(await file.path(), 'utf8')
      .trimEnd()
      .split('\r\n');
    expect(csv).toHaveLength(lines + 1);
    expect(csv.at(-1)).toContain(',false,36,');
    await statement.scrollIntoViewIfNeeded();
    await shoot(page, 'adr0089-subscription-statement');
    clean(watch);
  });

  test('unreadable quota (403 on resourcequotas): “Unknown” and the infrastructure action, never 0', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.subscription', 'quota-forbidden'));
    const watch = watchConsole(page);
    await signIn(page, SUBSCRIPTION);
    const quota = page.getByTestId('subscription-quota');
    await expect(quota).toHaveAttribute('data-known', 'false');
    await expect(quota).toContainText('Inconnu');
    await expect(quota).toContainText('resourcequotas');
    await expect(page.getByTestId('subscription-peak')).toHaveAttribute('data-known', 'true');
    await shoot(page, 'adr0089-subscription-quota-unknown');
    clean(watch);
  });

  test('saas: no menu entry; the URL opened by hand renders “fonction indisponible” (501), without red', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.billing-mode', 'saas'));
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Factures', exact: true })).toBeVisible();
    await expect(nav.getByRole('link', { name: 'Abonnement', exact: true })).toHaveCount(0);
    await page.goto(SUBSCRIPTION);
    await expect(page.getByTestId('subscription-page')).toContainText(/indisponible/iu);
    await expect(page.getByTestId('subscription-subscribed')).toHaveCount(0);
    clean(watch, [/501/u]);
  });

  test('tenant administrator, not platform administrator: no menu entry', async ({ page }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Factures', exact: true })).toBeVisible();
    await expect(nav.getByRole('link', { name: 'Abonnement', exact: true })).toHaveCount(0);
    clean(watch);
  });
});
