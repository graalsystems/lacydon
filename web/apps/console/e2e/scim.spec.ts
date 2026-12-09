// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du provisionnement SCIM d'un locataire (ADR 0121, §6 console) : la section « Provisionnement SCIM » de
 * `/$tenant/identity-providers` (état, URL du locataire, jeton montré UNE fois, rotation confirmée, désarmement, IdP
 * de liaison, consigne Entra), ses refus (501 `feature_disabled`, membre sans `/tenant/admin`), et les marques
 * « SCIM » des membres et des groupes (groupe en lecture seule). Tout passe par MSW (`scim-handlers.ts`, scénarios
 * `graal.mock.scim`).
 *
 * Definition of done : chaque route se rend sans une seule erreur de console (les 4xx/5xx VOULUS du mock sont comptés
 * à part, `expected`) et laisse une capture `scim-*.png` dans `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const PROVIDERS = `/${TENANT}/identity-providers`;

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

/** Aucune erreur de console ; `expected` = le nombre de réponses en erreur VOULUES par le scénario. */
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

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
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

/** Un jeton SCIM en clair : préfixe `graal_scim_` puis 43 caractères base64url (256 bits). */
const TOKEN = /graal_scim_[A-Za-z0-9_-]{43}/u;

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('Provisionnement SCIM : section des fournisseurs d’identité (ADR 0121)', () => {
  test('armé : état, URL du locataire, rotation confirmée (jeton montré une fois), désarmement', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, PROVIDERS);
    const section = page.getByTestId('scim-section');
    await expect(section.getByTestId('scim-state')).toHaveText('Armé');
    await expect(section.getByTestId('scim-url-value')).toContainText(`/api/v1/scim/v2/${TENANT}`);
    await expect(section.getByTestId('scim-token-last4')).toHaveText('••••Q7xK');
    await expect(section.getByTestId('scim-identity-provider')).toContainText('Entra ID — energie-demo');
    await expect(section.getByTestId('scim-entra')).toContainText('objectId → externalId');
    await expect(section.getByTestId('scim-entra')).toContainText('utilisateurs et les groupes affectés');
    expect(await page.locator('body').innerText()).not.toMatch(TOKEN);
    await shoot(page, 'scim-fournisseurs');

    // L'IdP de liaison ne propose pas la fédération AD (400 au backend) : « Aucun » et Entra seulement.
    await section.getByTestId('scim-identity-provider').click();
    await expect(page.getByRole('option')).toHaveText(['Aucun', 'Entra ID — energie-demo']);
    await page.keyboard.press('Escape');

    // Rotation : confirmation d'abord, l'ancien cesse aussitôt.
    await section.getByTestId('scim-rotate').click();
    await expect(page.getByTestId('scim-rotate-dialog')).toContainText('cesse AUSSITÔT');
    await page.getByTestId('scim-rotate-dialog-confirm').click();
    const secret = page.getByTestId('scim-token-secret');
    await expect(secret).toHaveText(TOKEN);
    const token = (await secret.textContent()) ?? '';
    await expect(section.getByTestId('scim-token-last4')).toHaveText(`••••${token.slice(-4)}`);
    await shoot(page, 'scim-jeton-une-fois');

    await page.getByTestId('scim-token-done').click();
    await expect(page.getByTestId('scim-token-secret')).toHaveCount(0);
    expect(await page.locator('body').innerText()).not.toContain(token);

    // Désarmer : confirmation, puis « Non armé » ; les comptes provisionnés restent.
    await section.getByTestId('scim-disarm').click();
    await expect(page.getByTestId('scim-disarm-dialog')).toContainText('restent');
    await page.getByTestId('scim-disarm-dialog-confirm').click();
    await expect(section.getByTestId('scim-state')).toHaveText('Non armé');
    await expect(section.getByTestId('scim-disarm')).toHaveCount(0);
    await expect(section.getByTestId('scim-identity-provider-none')).toBeVisible();
    await shoot(page, 'scim-desarme');
    clean(watch);
  });

  test('non armé : créer le jeton sans confirmation, puis lier l’IdP Entra', async ({ page }) => {
    await scenario(page, { 'graal.mock.scim': 'disarmed' });
    const watch = watchConsole(page);
    await signIn(page, PROVIDERS);
    const section = page.getByTestId('scim-section');
    await expect(section.getByTestId('scim-state')).toHaveText('Non armé');
    await expect(section.getByTestId('scim-last-used')).toContainText('Jamais');
    await section.getByTestId('scim-rotate').click();
    await expect(page.getByTestId('scim-rotate-dialog')).toHaveCount(0);
    await expect(page.getByTestId('scim-token-secret')).toHaveText(TOKEN);
    await expect(section.getByTestId('scim-state')).toHaveText('Armé');

    await section.getByTestId('scim-identity-provider').click();
    await page.getByRole('option', { name: 'Entra ID — energie-demo' }).click();
    await expect(section.getByTestId('scim-identity-provider-none')).toHaveCount(0);
    clean(watch);
  });

  test('501 `feature_disabled` : « désactivé sur cette installation »', async ({ page }) => {
    await scenario(page, { 'graal.mock.scim': 'off' });
    const watch = watchConsole(page);
    await signIn(page, PROVIDERS);
    await expect(page.getByTestId('scim-disabled')).toContainText('désactivé sur cette installation');
    await expect(page.getByTestId('scim-rotate')).toHaveCount(0);
    await shoot(page, 'scim-coupe');
    clean(watch, 1);
  });

  test('membre sans `/tenant/admin` : la section n’existe pas', async ({ page }) => {
    await scenario(page, { 'graal.mock.sans-admin': '1' });
    const watch = watchConsole(page);
    await signIn(page, PROVIDERS);
    await expect(page.getByTestId('identity-providers-list')).toContainText('Entra ID');
    await expect(page.getByTestId('scim-section')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('Marques SCIM : membres et groupes provisionnés (ADR 0121)', () => {
  test('badge « SCIM » sur Inès et sur « Analystes Énergie », groupe en lecture seule', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    await expect(page.getByTestId('member-scim-usr_ines_moreau')).toHaveText('SCIM');
    await page.getByRole('link', { name: 'Inès Moreau' }).click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/members/usr_ines_moreau`);
    await expect(page.getByTestId('member-summary-scim')).toBeVisible();
    await expect(page.getByTestId('member-external-id')).toHaveText('9b2e4f60-3c1d-4a8e-b7f5-2d6c8e0a1f34');
    await shoot(page, 'scim-membre');

    await page.goto(`/${TENANT}/groups`);
    await expect(page.getByTestId('group-scim-grp_entra_analystes')).toHaveText('SCIM');
    await page.getByRole('link', { name: 'Analystes Énergie' }).click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/groups/grp_entra_analystes`);
    await expect(page.getByTestId('group-scim-note')).toContainText('Microsoft Entra ID');
    await expect(page.getByTestId('group-delete')).toHaveCount(0);
    await shoot(page, 'scim-groupe');
    clean(watch);
  });
});
