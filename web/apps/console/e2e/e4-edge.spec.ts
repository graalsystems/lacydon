// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **E4 — console de l'edge événementiel** (ADR 0085, « Le parcours ») : la liste des
 * appareils (pastille en ligne / hors ligne, dernier contact, version de l'agent, mode, filtre
 * `online`), « Ajouter un site edge » (commande, code de 24 h, exigence réseau, attente du site en
 * ligne, « Voir le site »), la fiche (bascule « fiable » réservée à l'administrateur de la
 * plateforme) et la frise de livraison d'un run sur un site edge (livré, expiré avec sa raison).
 *
 * Tout passe par MSW (`admin-handlers.ts`, `handlers.ts`) : le site « colle la commande »
 * `EDGE_ARRIVAL_MS` (4 s) après l'émission du code. Chaque route se rend sans une seule erreur de
 * console et laisse une capture `e4-*.png` dans `docs/design/routes/`.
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

test.describe('edge — appareils (ADR 0085)', () => {
  test('liste : pastille, dernier contact, version de l’agent, mode ; filtre « en ligne » dans l’URL', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices`);
    const list = page.getByTestId('devices-list');
    const nantes = list.getByRole('row', { name: /poste-source-nantes/u });
    await expect(nantes.getByTestId('device-presence')).toHaveAttribute('data-presence', 'online');
    await expect(nantes).toContainText('1.0.0');
    await expect(nantes).toContainText('Agent (sortie 443)');
    await expect(nantes).toContainText(/il y a\s\d+\ss/u);
    const angers = list.getByRole('row', { name: /poste-source-angers/u });
    await expect(angers.getByTestId('device-presence')).toHaveAttribute('data-presence', 'offline');
    await expect(angers).toContainText(/il y a\s3\sh/u);
    const laval = list.getByRole('row', { name: /passerelle-laval/u });
    await expect(laval.getByTestId('device-presence')).toHaveAttribute('data-presence', 'untracked');
    await expect(laval).toContainText('Kubeconfig (réseau privé)');
    await expect(page.getByTestId('resource-list-primary-action')).toContainText('Ajouter un site edge');
    await shoot(page, 'e4-appareils');

    await page.getByTestId('devices-filter-online').click();
    await page.waitForURL((url) => url.searchParams.get('online') === 'true');
    await expect(list.getByRole('row', { name: /poste-source-angers/u })).toHaveCount(0);
    await expect(list).toContainText('poste-source-nantes');
    await shoot(page, 'e4-appareils-en-ligne');

    await page.getByTestId('devices-filter-offline').click();
    await page.waitForURL((url) => url.searchParams.get('online') === 'false');
    await expect(list).toContainText('poste-source-angers');
    await expect(list.getByRole('row', { name: /poste-source-nantes/u })).toHaveCount(0);

    await page.getByTestId('devices-filter-all').click();
    await page.waitForURL((url) => !url.searchParams.has('online'));
    await expect(list).toContainText('passerelle-laval');
    clean(watch);
  });

  test('ajouter un site edge : commande, code de 24 h, sortie 443 ; le site passe en ligne ; « Voir le site »', async ({
    page,
    context,
  }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices`);
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/resources/devices/enroll`);
    // Le mode kubeconfig (PKCS#12) est replié par défaut.
    await expect(page.getByTestId('enrollment-kubeconfig')).not.toHaveAttribute('open', '');
    await page.locator('#field-name').fill('Poste source de Saumur');
    await page.locator('#field-location').fill('Saumur, armoire A');
    await shoot(page, 'e4-site-edge-formulaire');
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
    await shoot(page, 'e4-site-edge-commande');

    // Le site « colle la commande » 4 s après l'émission ; la page relit la liste toutes les 3 s.
    await expect(page.getByTestId('edge-arrived')).toContainText('« Poste source de Saumur » est en ligne', {
      timeout: 15_000,
    });
    await expect(page.getByTestId('edge-install-command')).toHaveCount(0);
    await shoot(page, 'e4-site-edge-en-ligne');

    await page.getByTestId('edge-view-site').click();
    await page.waitForURL((url) => /\/resources\/devices\/dev_\d+$/u.test(url.pathname));
    const summary = page.getByTestId('device-summary');
    await expect(summary.getByTestId('device-presence')).toHaveAttribute('data-presence', 'online');
    await expect(summary.getByTestId('device-agent-version')).toHaveText('1.0.0');
    await expect(summary.getByTestId('device-mode')).toHaveText('Agent (sortie 443)');
    await expect(summary).toContainText('Saumur, armoire A');
    await shoot(page, 'e4-site-edge-fiche');

    // Retour par l'application (l'état du mock vit dans la page) : le site est dans la liste.
    await page.getByRole('link', { name: 'Appareils' }).first().click();
    await expect(page.getByTestId('devices-list')).toContainText('Poste source de Saumur');
    clean(watch);
  });

  test('fiche : « fiable » réservé à l’administrateur de la plateforme, avec la conséquence dite', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices/dev_poste_source_nantes`);
    const trust = page.getByTestId('device-trust');
    await expect(trust).toContainText('peut recevoir l’identité des jobs');
    const toggle = page.getByTestId('device-trusted');
    await expect(toggle).toHaveAttribute('aria-checked', 'false');
    await toggle.click();
    await expect(page.getByTestId('device-trust-confirm')).toContainText('quiconque contrôle ce boîtier');
    await shoot(page, 'e4-appareil-fiable-confirmation');
    await page.getByTestId('device-trust-confirm-confirm').click();
    await expect(toggle).toHaveAttribute('aria-checked', 'true');
    await expect(page.getByText('Appareil marqué fiable.')).toBeVisible();
    await shoot(page, 'e4-appareil-fiable');

    // Un utilisateur ordinaire (mock : `graal.mock.tenants = forbidden`) : l'état, pas la bascule.
    await page.evaluate(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    await page.goto(`/${TENANT}/resources/devices/dev_poste_source_angers`);
    await expect(page.getByTestId('device-summary')).toContainText('Hors ligne');
    await expect(page.getByTestId('device-trusted')).toHaveCount(0);
    await expect(page.getByTestId('device-trust-readonly')).toContainText(
      'Seul l’administrateur de la plateforme peut changer ce réglage.',
    );
    await shoot(page, 'e4-appareil-non-admin');
    clean(watch);
  });

  test('run sur un site edge : la frise de livraison, puis l’échec d’un run expiré avec sa raison', async ({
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
    await shoot(page, 'e4-run-livre');

    await page.goto(`${runs}/run_c3b5_203`);
    await expect(delivery).toHaveAttribute('data-state', 'expired');
    await expect(delivery.locator('[data-step="published"]')).toHaveAttribute('data-step-state', 'failed');
    await expect(page.getByTestId('run-delivery-failure')).toContainText('avant son échéance');
    await expect(page.getByTestId('run-delivery-reason')).toContainText(
      'Échéance passée avant la livraison.',
    );
    await expect(page.getByTestId('run-delivery-reason')).toContainText('RUN_EXPIRED');
    await shoot(page, 'e4-run-expire');

    // Un run sur cluster n'a pas de frise.
    await page.goto(`/${TENANT}/projects/prj_conso/jobs/job_8f2c/runs/run_01J8Z6K4Q2`);
    // Troisième chargement complet de la page : sous la charge de la CI, il a dépassé les 5 s par défaut (2026-11-06).
    await expect(page.getByTestId('run-detail')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('run-delivery')).toHaveCount(0);
    clean(watch);
  });
});
