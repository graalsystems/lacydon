// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of managed Kerberos (ADR 0114, lot KG2e): the administration page `/$tenant/kerberos` (KDC state, creation,
 * deletion, `sso_users` switch, principals: declare a service, its keytab, a new key, revoke a
 * member) and the member’s "Kerberos" card (`/$tenant/me?tab=kerberos`: realm, principal, authority, krb5.conf,
 * `graal` CLI commands for this tenant), with their explicit refusals (no KDC, SSO closed, non-human, 501).
 * Everything goes through MSW (`kerberos-handlers.ts`, scenarios `graal.mock.kerberos`).
 *
 * Definition of done: each route renders without a single console error (the mock’s INTENDED 4xx/5xx are counted
 * separately, `expected`) and leaves a screenshot `kg2e-*.png` in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const ADMIN = `/${TENANT}/kerberos`;
const CARD = `/${TENANT}/me`;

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

/** No console error; `expected` = the number of error responses INTENDED by the scenario. */
function clean(watch: ReturnType<typeof watchConsole>, expected = 0) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toHaveLength(expected);
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, path: string, search = '') {
  await page.goto(`/login?returnTo=${encodeURIComponent(`${path}${search}`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function scenario(page: Page, values: Record<string, string>) {
  await page.addInitScript((entries) => {
    for (const [key, value] of Object.entries(entries)) sessionStorage.setItem(key, value);
  }, values);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('managed Kerberos: tenant administration (ADR 0114, KG2e)', () => {
  test('KDC state, principals, tickets through SSO, keytab, new key, declared service, revoked member', async ({
    page,
  }) => {
    await scenario(page, { 'graal.mock.kerberos': 'demo' });
    const watch = watchConsole(page);
    await signIn(page, ADMIN);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Kerberos', exact: true })).toHaveAttribute('href', ADMIN);

    await expect(page.getByTestId('kerberos-realm')).toContainText('ENERGIE-DEMO.GRAAL');
    await expect(page.getByTestId('kerberos-state')).toContainText('Prêt');
    await expect(page.getByTestId('kerberos-infrastructure')).toContainText('kerberos-energie');
    await expect(page.getByTestId('kerberos-address')).toContainText(
      'graal-kdc.graal-kerberos.svc.cluster.local:88',
    );
    await expect(page.getByTestId('kerberos-sso-switch')).toHaveAttribute('data-state', 'checked');

    const list = page.getByTestId('kerberos-principals-list');
    await expect(list).toContainText('camille.martin@ENERGIE-DEMO.GRAAL');
    await expect(list).toContainText('hive/metastore.energie.internal@ENERGIE-DEMO.GRAAL');
    await expect(list).toContainText('run/prj_conso@ENERGIE-DEMO.GRAAL');
    // A member is attached by their `sub`: their NAME, link to their record; a run, its project.
    await expect(list.getByRole('link', { name: 'Camille Martin' })).toBeVisible();
    // No run or member keytab: only those of services.
    await expect(page.getByTestId('kerberos-keytab-kp_run')).toHaveCount(0);
    await expect(page.getByTestId('kerberos-keytab-kp_camille')).toHaveCount(0);
    await expect(page.getByTestId('kerberos-revoke-kp_run')).toHaveCount(0);
    await shoot(page, 'kg2e-kerberos-admin');

    const download = page.waitForEvent('download');
    await page.getByTestId('kerberos-keytab-kp_hive').click();
    expect((await download).suggestedFilename()).toBe('hive_metastore.energie.internal.keytab');

    await page.getByTestId('kerberos-rotate-kp_hive').click();
    await expect(page.getByText('nouvelle clé (kvno 3)')).toBeVisible();

    await page.locator('#field-name').fill('nn/namenode.energie.internal');
    await page.getByTestId('kerberos-service-form-submit').click();
    await expect(list).toContainText('nn/namenode.energie.internal@ENERGIE-DEMO.GRAAL');
    await expect(page.locator('#field-name')).toHaveValue('');
    // Refusal before the round trip: a reserved name.
    await page.locator('#field-name').fill('krbtgt/ENERGIE-DEMO.GRAAL');
    await page.getByTestId('kerberos-service-form-submit').click();
    await expect(page.getByText('Nom réservé')).toBeVisible();

    await page.getByTestId('kerberos-revoke-kp_yanis').click();
    await expect(page.getByTestId('kerberos-principal-dialog')).toContainText(
      'son nom reste le sien, jamais donné à un autre',
    );
    await page.getByTestId('kerberos-principal-dialog-confirm').click();
    await expect(page.getByText('yanis.benali@ENERGIE-DEMO.GRAAL révoqué')).toBeVisible();
    // KG2c: the revoked member stays listed, marked, and is RESTORED (same principal, same name).
    await expect(page.getByTestId('kerberos-revoke-kp_yanis')).toHaveCount(0);
    await expect(list.locator('[data-retired="true"]')).toHaveCount(1);
    await shoot(page, 'kg2e-kerberos-revoked');
    await page.getByTestId('kerberos-restore-kp_yanis').click();
    await expect(page.getByText('yanis.benali@ENERGIE-DEMO.GRAAL rétabli')).toBeVisible();
    await expect(page.getByTestId('kerberos-revoke-kp_yanis')).toBeVisible();
    await expect(list.locator('[data-retired="true"]')).toHaveCount(0);

    await page.getByTestId('kerberos-sso-switch').click();
    await expect(page.getByText('Tickets par SSO fermés : plus aucun certificat n’est émis.')).toBeVisible();
    await expect(page.getByTestId('kerberos-sso-switch')).toHaveAttribute('data-state', 'unchecked');
    await expect(page.getByTestId('kerberos-sso-state')).toContainText('Fermé');
    await page.getByTestId('kerberos-sso-switch').click();
    await expect(page.getByTestId('kerberos-sso-switch')).toHaveAttribute('data-state', 'checked');
    clean(watch);
  });

  test('no KDC: create on the private infrastructure (realm refused before sending), then delete', async ({
    page,
  }) => {
    await scenario(page, { 'graal.mock.kerberos': 'empty' });
    const watch = watchConsole(page);
    await signIn(page, ADMIN);
    await expect(page.getByTestId('kerberos-create')).toContainText('Aucun KDC géré');
    // The discarded infrastructures are named with their reason.
    await expect(page.getByTestId('kerberos-create')).toContainText(
      'graal-run (partagée entre organisations)',
    );
    await expect(page.locator('#field-realm')).toHaveAttribute('placeholder', 'ENERGIE-DEMO.GRAAL');
    await shoot(page, 'kg2e-kerberos-creation');

    await page.locator('#field-realm').fill('energie');
    await page.getByTestId('kerberos-create-form-submit').click();
    await expect(page.getByText('Un realm en majuscules')).toBeVisible();
    await page.locator('#field-realm').fill('');
    await page.getByTestId('kerberos-create-form-submit').click();
    await expect(page.getByTestId('kerberos-state')).toContainText('Démarrage');
    await expect(page.getByTestId('kerberos-state')).toContainText('Prêt', { timeout: 15_000 });
    await expect(page.getByTestId('kerberos-realm')).toContainText('ENERGIE-DEMO.GRAAL');
    await expect(page.getByTestId('kerberos-sso-switch')).toHaveAttribute('data-state', 'unchecked');

    await page.getByTestId('kerberos-remove').click();
    await expect(page.getByTestId('kerberos-remove-dialog')).toContainText('les keytabs déjà émises cessent');
    await page.getByTestId('kerberos-remove-dialog-confirm').click();
    await expect(page.getByTestId('kerberos-create')).toBeVisible();
    // The "no KDC" 404 on arrival, then the one after deletion: intended.
    clean(watch, 2);
  });

  test('image missing (501): the action is refused explicitly, without a generic red error', async ({
    page,
  }) => {
    await scenario(page, { 'graal.mock.kerberos': 'off' });
    const watch = watchConsole(page);
    await signIn(page, ADMIN);
    await page.getByTestId('kerberos-sso-switch').click();
    await expect(page.getByText('Le KDC géré n’est pas disponible sur cette installation.')).toBeVisible();
    await expect(page.getByTestId('kerberos-sso-switch')).toHaveAttribute('data-state', 'checked');
    clean(watch, 1);
  });

  test('ORDINARY member: entry hidden, “accès refusé” screen', async ({ page }) => {
    await scenario(page, {
      'graal.mock.kerberos': 'demo',
      'graal.mock.no-admin': '1',
      'graal.mock.tenants': 'forbidden',
    });
    const watch = watchConsole(page);
    await signIn(page, ADMIN);
    await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
    await expect(
      page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Kerberos', exact: true }),
    ).toHaveCount(0);
    clean(watch, 1);
  });
});

test.describe('managed Kerberos: the member card (ADR 0114, KG2e)', () => {
  test('realm, principal, authority and krb5.conf, CLI commands for THIS tenant', async ({ page }) => {
    await scenario(page, { 'graal.mock.kerberos': 'demo' });
    const watch = watchConsole(page);
    await signIn(page, CARD, '?tab=kerberos');
    await expect(page.getByRole('tab', { name: 'Kerberos' })).toHaveAttribute('aria-selected', 'true');
    await expect(page.getByTestId('kerberos-card-realm')).toContainText('ENERGIE-DEMO.GRAAL');
    await expect(page.getByTestId('kerberos-card-principal')).toContainText(
      'camille.martin@ENERGIE-DEMO.GRAAL',
    );
    await expect(page.getByTestId('kerberos-card-reach')).toContainText('relais HTTPS qui l’ouvrira');
    const origin = new URL(page.url()).origin;
    await expect(page.getByTestId('kerberos-card-cli')).toHaveText(
      `graal login --url ${origin} --tenant ${TENANT}\neval "$(graal kinit)"\nklist`,
    );
    await expect(page.getByTestId('kerberos-card-krb5-text')).toContainText(
      'pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@',
    );
    await shoot(page, 'kg2e-kerberos-card');

    const download = page.waitForEvent('download');
    await page.getByTestId('kerberos-card-ca-download').click();
    expect((await download).suggestedFilename()).toBe('energie-demo.graal-ca.pem');
    clean(watch);
  });

  test('SSO closed: an explicit state, without commands', async ({ page }) => {
    await scenario(page, { 'graal.mock.kerberos': 'sso-off' });
    const watch = watchConsole(page);
    await signIn(page, CARD, '?tab=kerberos');
    await expect(page.getByText('Tickets par SSO fermés')).toBeVisible();
    await expect(page.getByTestId('kerberos-card-cli')).toHaveCount(0);
    await shoot(page, 'kg2e-kerberos-card-sso-closed');
    clean(watch, 1);
  });

  for (const [mode, text] of [
    ['me-forbidden', 'Réservé aux membres de l’organisation'],
    ['off', 'Kerberos géré non disponible'],
  ] as const) {
    test(`refusal '${mode}': ${text}`, async ({ page }) => {
      await scenario(page, { 'graal.mock.kerberos': mode });
      const watch = watchConsole(page);
      await signIn(page, CARD, '?tab=kerberos');
      await expect(page.getByText(text)).toBeVisible();
      await expect(page.getByTestId('kerberos-card-cli')).toHaveCount(0);
      clean(watch, 1);
    });
  }

  test('no KDC in the organization', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, CARD, '?tab=kerberos');
    await expect(page.getByText('Pas de KDC Kerberos')).toBeVisible();
    clean(watch, 1);
  });
});
