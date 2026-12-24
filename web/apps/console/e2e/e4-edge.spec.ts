// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of lot **E4 — event-driven edge console** (ADR 0085, "The user journey"): the device
 * list (online / offline dot, last contact, agent version, mode, `online` filter),
 * "Add an edge site" (command, 24 h code, network requirement, waiting for the site to be
 * online, "View the site"), the record ("trusted" switch reserved to the platform
 * administrator) and the delivery timeline of a run on an edge site (delivered, expired with its reason).
 *
 * Everything goes through MSW (`admin-handlers.ts`, `handlers.ts`): the site "pastes the command"
 * `EDGE_ARRIVAL_MS` (4 s) after the code is issued. Each route renders without a single console
 * error and leaves a screenshot `e4-*.png` in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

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
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('edge — devices (ADR 0085)', () => {
  test('list: pill, last contact, agent version, mode; “online” filter in the URL', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices`);
    const list = page.getByTestId('devices-list');
    const nantes = list.getByRole('row', { name: /substation-nantes/u });
    await expect(nantes.getByTestId('device-presence')).toHaveAttribute('data-presence', 'online');
    await expect(nantes).toContainText('1.0.0');
    await expect(nantes).toContainText('Agent (sortie 443)');
    await expect(nantes).toContainText(/il y a\s\d+\ss/u);
    const angers = list.getByRole('row', { name: /substation-angers/u });
    await expect(angers.getByTestId('device-presence')).toHaveAttribute('data-presence', 'offline');
    await expect(angers).toContainText(/il y a\s3\sh/u);
    const laval = list.getByRole('row', { name: /gateway-laval/u });
    await expect(laval.getByTestId('device-presence')).toHaveAttribute('data-presence', 'untracked');
    await expect(laval).toContainText('Kubeconfig (réseau privé)');
    await expect(page.getByTestId('resource-list-primary-action')).toContainText('Ajouter un site edge');
    await shoot(page, 'e4-devices');

    await page.getByTestId('devices-filter-online').click();
    await page.waitForURL((url) => url.searchParams.get('online') === 'true');
    await expect(list.getByRole('row', { name: /substation-angers/u })).toHaveCount(0);
    await expect(list).toContainText('substation-nantes');
    await shoot(page, 'e4-devices-online');

    await page.getByTestId('devices-filter-offline').click();
    await page.waitForURL((url) => url.searchParams.get('online') === 'false');
    await expect(list).toContainText('substation-angers');
    await expect(list.getByRole('row', { name: /substation-nantes/u })).toHaveCount(0);

    await page.getByTestId('devices-filter-all').click();
    await page.waitForURL((url) => !url.searchParams.has('online'));
    await expect(list).toContainText('gateway-laval');
    clean(watch);
  });

  test('add an edge site: command, 24 h code, outbound 443; the site goes online; “Voir le site”', async ({
    page,
    context,
  }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices`);
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/resources/devices/enroll`);
    // The kubeconfig mode (PKCS#12) is collapsed by default.
    await expect(page.getByTestId('enrollment-kubeconfig')).not.toHaveAttribute('open', '');
    await page.locator('#field-name').fill('Poste source de Saumur');
    await page.locator('#field-location').fill('Saumur, armoire A');
    await shoot(page, 'e4-site-edge-form');
    await page.getByTestId('edge-site-form-submit').click();

    const command = page.getByTestId('edge-install-command');
    await expect(command).toContainText('/api/v1/edge/install.sh | sudo sh -s -- --code ');
    const text = (await command.textContent()) ?? '';
    const code = /--code ([A-Z2-9]{4}-[A-Z2-9]{4})$/u.exec(text)?.[1];
    expect(code).toBeDefined();
    await expect(page.getByTestId('edge-install-expiry')).toContainText(`Code ${code}`);
    await expect(page.getByTestId('edge-install-expiry')).toContainText('valable 24 h');
    const host = new URL(page.url()).host;
    await expect(page.getByTestId('edge-install-network')).toContainText(
      `Seule exigence réseau : une sortie 443 vers ${host}, proxy accepté.`,
    );
    await page.getByTestId('edge-install-copy').click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(text);
    await expect(page.getByTestId('edge-waiting')).toContainText('En attente de « Poste source de Saumur »');
    await shoot(page, 'e4-site-edge-command');

    // The site "pastes the command" 4 s after issuance; the page rereads the list every 3 s.
    await expect(page.getByTestId('edge-arrived')).toContainText('« Poste source de Saumur » est en ligne', {
      timeout: 15_000,
    });
    await expect(page.getByTestId('edge-install-command')).toHaveCount(0);
    await shoot(page, 'e4-site-edge-online');

    await page.getByTestId('edge-view-site').click();
    await page.waitForURL((url) => /\/resources\/devices\/dev_\d+$/u.test(url.pathname));
    const summary = page.getByTestId('device-summary');
    await expect(summary.getByTestId('device-presence')).toHaveAttribute('data-presence', 'online');
    await expect(summary.getByTestId('device-agent-version')).toHaveText('1.0.0');
    await expect(summary.getByTestId('device-mode')).toHaveText('Agent (sortie 443)');
    await expect(summary).toContainText('Saumur, armoire A');
    await shoot(page, 'e4-site-edge-record');

    // Back through the application (the mock state lives in the page): the site is in the list.
    await page.getByRole('link', { name: 'Appareils' }).first().click();
    await expect(page.getByTestId('devices-list')).toContainText('Poste source de Saumur');
    clean(watch);
  });

  test('detail page: “trusted” reserved to the platform administrator, with the consequence stated', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices/dev_substation_nantes`);
    const trust = page.getByTestId('device-trust');
    await expect(trust).toContainText('peut recevoir l’identité des jobs');
    const toggle = page.getByTestId('device-trusted');
    await expect(toggle).toHaveAttribute('aria-checked', 'false');
    await toggle.click();
    await expect(page.getByTestId('device-trust-confirm')).toContainText('quiconque contrôle ce boîtier');
    await shoot(page, 'e4-device-trusted-confirmation');
    await page.getByTestId('device-trust-confirm-confirm').click();
    await expect(toggle).toHaveAttribute('aria-checked', 'true');
    await expect(page.getByText('Appareil marqué fiable.')).toBeVisible();
    await shoot(page, 'e4-device-trusted');

    // An ordinary user (mock: `graal.mock.tenants = forbidden`): the state, not the switch.
    await page.evaluate(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    await page.goto(`/${TENANT}/resources/devices/dev_desk_source_angers`);
    await expect(page.getByTestId('device-summary')).toContainText('Hors ligne');
    await expect(page.getByTestId('device-trusted')).toHaveCount(0);
    await expect(page.getByTestId('device-trust-readonly')).toContainText(
      'Seul l’administrateur de la plateforme peut changer ce réglage.',
    );
    await shoot(page, 'e4-device-non-admin');
    clean(watch);
  });

  test('run on an edge site: the delivery timeline, then the failure of an expired run with its reason', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    const runs = `/${TENANT}/projects/prj_conso/jobs/job_c3b5/runs`;
    await signIn(page, `${runs}/run_c3b5_204`);
    const delivery = page.getByTestId('run-delivery');
    await expect(delivery).toHaveAttribute('data-state', 'accepted');
    await expect(delivery.locator('[data-step-state="done"]')).toHaveCount(5);
    await expect(delivery).toContainText('En file');
    await expect(delivery).toContainText('Terminé');
    await shoot(page, 'e4-run-delivered');

    await page.goto(`${runs}/run_c3b5_203`);
    await expect(delivery).toHaveAttribute('data-state', 'expired');
    await expect(delivery.locator('[data-step="published"]')).toHaveAttribute('data-step-state', 'failed');
    await expect(page.getByTestId('run-delivery-failure')).toContainText('avant son échéance');
    await expect(page.getByTestId('run-delivery-reason')).toContainText(
      'Échéance passée avant la livraison.',
    );
    await expect(page.getByTestId('run-delivery-reason')).toContainText('RUN_EXPIRED');
    await shoot(page, 'e4-run-expired');

    // A run on a cluster has no timeline.
    await page.goto(`/${TENANT}/projects/prj_conso/jobs/job_8f2c/runs/run_01J8Z6K4Q2`);
    // Third full page load: under CI load, it exceeded the default 5 s (2026-11-06).
    await expect(page.getByTestId('run-detail')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('run-delivery')).toHaveCount(0);
    clean(watch);
  });
});
