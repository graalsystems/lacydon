// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the "Pricing" page (ADR 0089, per-minute billing): the grid read through the API (`GET /prices` joined
 * to the `GET /instance-types` catalog), displayed in € excl. tax per minute and per hour; the calculator, whose total
 * comes from `POST /estimations` (the backend); the label depending on `billingMode`; the "started minute" help line
 * of the
 * "Usage and costs" screen.
 *
 * Definition of done: every route renders without a single console error and leaves a `rates-*.png` capture in
 * `docs/design/routes/`. Everything goes through MSW (`pricing-handlers.ts`, the REAL grid of `dev/billing/saas-price-grid.csv`).
 * Simulations: `graal.mock.instance-catalog = 'graal'` (the real catalog of instance types), `graal.mock.billing-mode
 * = 'saas'`, `graal.mock.no-admin = '1'` + `graal.mock.tenants = 'forbidden'` (ORDINARY tenant member), and
 * `graal.mock.prices = 'empty'` (no grid set).
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const PRICING = `/${TENANT}/billing/pricing`;
const USAGE = `/${TENANT}/usage`;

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

function clean(watch: ReturnType<typeof watchConsole>) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toEqual([]);
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

/** The mock scenarios, set before the first load. */
async function scenario(page: Page, values: Record<string, string>) {
  await page.addInitScript((entries) => {
    for (const [key, value] of Object.entries(entries)) sessionStorage.setItem(key, value);
  }, values);
}

/** Chooses an instance type in a row's selector (Radix Select). */
async function chooseType(page: Page, index: number, reference: string) {
  await page.getByTestId(`pricing-line-${index}-type`).click();
  await page.getByRole('option', { name: new RegExp(`^${reference}\\b`, 'u') }).click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('“Rates” page (ADR 0089)', () => {
  test('SaaS, ORDINARY tenant member: the entry, the per-minute price list and an estimate computed by the API', async ({
    page,
  }) => {
    await scenario(page, {
      'graal.mock.billing-mode': 'saas',
      'graal.mock.instance-catalog': 'graal',
      'graal.mock.no-admin': '1',
      'graal.mock.tenants': 'forbidden',
    });
    const watch = watchConsole(page);
    await signIn(page, PRICING);
    // The "Pricing" entry of the Billing group exists for them (no permission required), and it is the active entry.
    const nav = page.getByRole('navigation', { name: NAV });
    const entry = nav.getByRole('link', { name: 'Tarifs', exact: true });
    await expect(entry).toHaveAttribute('href', PRICING);
    await expect(entry).toHaveAttribute('data-active', 'true');

    await expect(page.getByRole('heading', { name: 'Tarifs à la minute' })).toBeVisible();
    await expect(page.getByTestId('pricing-page')).toHaveAttribute('data-mode', 'saas');
    await expect(page.getByTestId('pricing-rule')).toContainText(
      'minute entamée, du démarrage effectif à la fin',
    );
    // The grid: 20 types, monthly price ÷ 43,200 to 4 decimals, and the hourly equivalent.
    const grid = page.getByTestId('pricing-grid');
    await expect(grid.getByRole('row')).toHaveCount(21);
    await expect(page.getByTestId('pricing-minute-Standard_General_G1_v1')).toHaveText('0,0022 €');
    await expect(page.getByTestId('pricing-hour-Standard_General_G1_v1')).toHaveText('0,132 €');
    await expect(page.getByTestId('pricing-minute-Standard_Development_D0_v1')).toHaveText('0,0002 €');
    await expect(grid.getByRole('row', { name: /Standard_GPU_N2_v1/u })).toContainText('2 GPU');
    await expect(grid.getByRole('row', { name: /Standard_Development_D0_v1/u })).toContainText('512 Mo');

    // The calculator: G1 × 1 × 60 min by default = 60 × €0.0022 = €0.132 → €0.13 excl. tax, computed by the API.
    await expect(page.getByTestId('pricing-total')).toHaveAttribute('data-state', 'ready');
    await expect(page.getByTestId('pricing-total')).toHaveText('0,13 €');
    await expect(page.getByTestId('pricing-total-exact')).toContainText('0,132 €');

    // C1, 2 instances, 89.5 min (started minute → 90): 180 × €0.0016 = €0.288.
    await chooseType(page, 0, 'Standard_Compute_C1_v1');
    await page.getByTestId('pricing-line-0-instances').fill('2');
    await page.getByTestId('pricing-line-0-minutes').fill('89.5');
    await expect(page.getByTestId('pricing-line-0')).toContainText('90 min facturées');
    await expect(page.getByTestId('pricing-line-0-per-minute')).toHaveText('0,0032 €');
    await expect(page.getByTestId('pricing-line-0-cost')).toHaveText('0,288 €');

    // A second workload: an N1 GPU for one day (shortcut) = 1,440 × €0.0144 = €20.736.
    const estimation = page.waitForRequest(
      (request) => request.url().endsWith('/api/v1/estimations') && request.method() === 'POST',
    );
    await page.getByTestId('pricing-add-line').click();
    await chooseType(page, 1, 'Standard_GPU_N1_v1');
    await page.getByTestId('pricing-line-1-oneDay').click();
    const sent = (await estimation).postDataJSON() as { requests: { quantity: number }[] };
    expect(sent.requests.length).toBeGreaterThan(0);
    await expect(page.getByTestId('pricing-line-1-cost')).toHaveText('20,736 €');
    await expect(page.getByTestId('pricing-total-per-minute')).toHaveText('0,0176 €');
    await expect(page.getByTestId('pricing-total')).toHaveText('21,02 €');
    await expect(page.getByTestId('pricing-total-exact')).toContainText('21,024 €');
    await expect(page.getByTestId('pricing-mismatch')).toHaveCount(0);
    await shoot(page, 'rates-saas');
    clean(watch);
  });

  test('self-hosted: “Grille de refacturation interne”, same calculation', async ({ page }) => {
    await scenario(page, { 'graal.mock.instance-catalog': 'graal' });
    const watch = watchConsole(page);
    await signIn(page, PRICING);
    await expect(page.getByRole('heading', { name: 'Grille de refacturation interne' })).toBeVisible();
    await expect(page.getByTestId('pricing-page')).toHaveAttribute('data-mode', 'selfHosted');
    await expect(page.getByTestId('pricing-page')).toContainText('se paie au vCPU');
    await expect(page.getByTestId('pricing-total')).toHaveText('0,13 €');
    await shoot(page, 'rates-self-hosted');
    clean(watch);
  });

  test('self-hosted without a price list set: the empty state says who sets it, no calculator', async ({
    page,
  }) => {
    await scenario(page, { 'graal.mock.prices': 'empty' });
    const watch = watchConsole(page);
    await signIn(page, PRICING);
    await expect(page.getByTestId('pricing-grid')).toContainText('Aucun prix interne');
    await expect(page.getByTestId('pricing-calculator')).toHaveCount(0);
    clean(watch);
  });

  test('“Usage et coûts” states the rule (started minute) and leads to the rates', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const rule = page.getByTestId('usage-tenant-rule');
    await expect(rule).toContainText('Facturé à la minute entamée, du démarrage effectif à la fin.');
    await rule.getByRole('link', { name: 'Voir les tarifs' }).click();
    await page.waitForURL((url) => url.pathname === PRICING);
    clean(watch);
  });
});
