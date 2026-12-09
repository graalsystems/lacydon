// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de l'ADR 0089, chantiers 4 et 5 (2026-10-26) : la colonne « Utilisation » des coûts par projet (taux mesuré ÷
 * alloué, alerte douce sous 30 %, infobulle alloué / utilisé / mémoire / couverture) et la page « Abonnement » d'une
 * installation self-hosted (vCPU souscrits, quota du namespace des runs, pic alloué ; inconnus dits, jamais 0).
 *
 * Definition of done : chaque route se rend sans une seule erreur de console et laisse une capture `adr0089-*.png`
 * dans `docs/design/routes/`. Tout passe par MSW (`admin-handlers.ts`). Simulations : `graal.mock.billing-mode =
 * 'saas'` (l'entrée disparaît, l'URL ouverte à la main rend « fonction indisponible »), `graal.mock.subscription =
 * 'quota-forbidden'` (graal-api ne peut pas lire le ResourceQuota), `graal.mock.tenants = 'forbidden'` (pas
 * administrateur de la plateforme).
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

test.describe('coûts par projet : taux d’utilisation (chantier 4)', () => {
  test('colonne « Utilisation » : pourcentage CPU, alerte douce sous 30 %, « non mesurée » plutôt que 0 %', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const table = page.getByTestId('usage-projects');
    await expect(table.getByRole('columnheader', { name: 'Utilisation' })).toBeVisible();
    // prj_conso : 62 % (normal) ; prj_meteo : 18 % (alerte douce) ; prj_reseau : jamais relevé.
    await expect(page.getByTestId('usage-utilization-prj_conso')).toHaveText('62 %');
    await expect(page.getByTestId('usage-utilization-prj_conso')).toHaveAttribute('data-level', 'normal');
    await expect(page.getByTestId('usage-utilization-prj_meteo')).toHaveAttribute('data-level', 'low');
    await expect(page.getByTestId('usage-utilization-prj_reseau')).toHaveText('non mesurée');
    // L'infobulle : alloué et utilisé, CPU et mémoire, couverture — au clavier comme à la souris.
    await page.getByTestId('usage-utilization-prj_meteo').focus();
    const details = page.getByRole('tooltip');
    await expect(details).toContainText('vCPU·h utilisés sur');
    await expect(details).toContainText('Gio·h utilisés sur');
    await expect(details).toContainText('surdimensionnée');
    await page.getByTestId('usage-utilization-prj_meteo').hover();
    await page.waitForTimeout(200);
    await page.screenshot({ path: `${SHOTS}/adr0089-usage-utilisation.png`, animations: 'disabled' });
    clean(watch);
  });
});

test.describe('page « Abonnement » (chantier 5)', () => {
  test('self-hosted, administrateur de la plateforme : l’entrée de menu, les trois indicateurs', async ({
    page,
  }) => {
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
    await shoot(page, 'adr0089-abonnement');
    clean(watch);
  });

  test('quota illisible (403 sur resourcequotas) : « Inconnu » et le geste d’infrastructure, jamais 0', async ({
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
    await shoot(page, 'adr0089-abonnement-quota-inconnu');
    clean(watch);
  });

  test('saas : pas d’entrée de menu ; l’URL ouverte à la main rend « fonction indisponible » (501), sans rouge', async ({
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

  test('administrateur du locataire, pas de la plateforme : pas d’entrée de menu', async ({ page }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    const watch = watchConsole(page);
    await signIn(page, USAGE);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Factures', exact: true })).toBeVisible();
    await expect(nav.getByRole('link', { name: 'Abonnement', exact: true })).toHaveCount(0);
    clean(watch);
  });
});
