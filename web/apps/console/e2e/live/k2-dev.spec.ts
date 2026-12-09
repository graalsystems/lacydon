// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';
import { LIVE, LIVE_TIMEOUT, ORIGIN, signInLive, TENANT, watchConsole } from './live';

/**
 * Console du lot K2 de l'ADR 0114 contre la VRAIE API de dev (`dev/smoke/k2-dev.sh`, étape 7) : l'onglet « Realms » de
 * `/$tenant/kerberos` (le realm du KDC géré en projection, le realm déclaré de la preuve) et la liste des identités d'un
 * projet (keytab et managed), lues par un utilisateur temporaire Tenant Administrator. Le script pose l'état (KDC, realm,
 * projet, identités), les variables et supprime tout ensuite :
 *
 *   GRAAL_K2D_PROJECT, GRAAL_K2D_REALM_GERE, GRAAL_K2D_REALM_DECLARE, GRAAL_K2D_ETIQUETTE,
 *   GRAAL_LIVE_ORIGIN=https://app.dev.graal.systems, GRAAL_KC_URL, GRAAL_LIVE_TENANT, GRAAL_LIVE_REALM,
 *   GRAAL_KC_USER, GRAAL_KC_PASSWORD
 *
 * Sans `GRAAL_K2D_PROJECT`, le test se saute. Erreurs de console relevées ; les « Failed to load resource » (4xx/5xx) sont
 * comptés à part et doivent être absents aussi. Captures réelles `docs/design/routes/k2-dev-*.png`.
 */
test.skip(
  !LIVE || !process.env['GRAAL_K2D_PROJECT'],
  'GRAAL_KC_PASSWORD ou GRAAL_K2D_PROJECT absent : smoke live sauté',
);

const SHOTS = resolve(import.meta.dirname, '../../../../../docs/design/routes');
const PROJECT = process.env['GRAAL_K2D_PROJECT'] ?? '';
const REALM_GERE = process.env['GRAAL_K2D_REALM_GERE'] ?? '';
const REALM_DECLARE = process.env['GRAAL_K2D_REALM_DECLARE'] ?? '';
const ETIQUETTE = process.env['GRAAL_K2D_ETIQUETTE'] ?? '';

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

/** Les réponses 4xx/5xx vues par la page, nommées (méthode, chemin) : Chromium ne dit pas lesquelles dans la console. */
function watchFailures(page: Page): string[] {
  const failed: string[] = [];
  page.on('response', (response) => {
    // Le 404 de `GET /domains/<hôte>` est la recherche d'un domaine personnalisé de la page de connexion (app.dev n'en est
    // pas un) : il précède toute session et ne vient d'aucun écran K2, il est compté à part (voir `resources`).
    const path = new URL(response.url()).pathname;
    if (response.status() >= 400 && !path.startsWith('/api/v1/domains/'))
      failed.push(`${response.status()} ${response.request().method()} ${new URL(response.url()).pathname}`);
  });
  return failed;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/k2-dev-${name}.png`, animations: 'disabled', fullPage: true });
}

test.describe('K2 sur dev : realms et identités Kerberos, API réelle', () => {
  test('onglet Realms : projection du KDC géré et realm déclaré', async ({ page }) => {
    const watch = watchConsole(page);
    const failed = watchFailures(page);
    await signInLive(page, `/${TENANT}/kerberos?tab=realms`);
    await expect(page.getByTestId('tab-realms')).toHaveAttribute('data-state', 'active', {
      timeout: LIVE_TIMEOUT,
    });
    const list = page.getByTestId('kerberos-realms-list');
    await expect(list).toContainText(REALM_GERE, { timeout: LIVE_TIMEOUT });
    await expect(list.locator('[data-managed="true"]')).toHaveCount(1);
    await expect(list).toContainText(REALM_DECLARE);
    await expect(list).toContainText('kdc.example.com:88');
    await shoot(page, 'realms');
    expect(watch.errors).toEqual([]);
    expect(failed).toEqual([]);
    // « Failed to load resource » : seuls les 404 de la recherche de domaine de la page de connexion sont admis (au plus 2).
    expect(watch.resources.length).toBeLessThanOrEqual(2);
  });

  test('liste des identités du projet : keytab et managed, détail', async ({ page }) => {
    const watch = watchConsole(page);
    const failed = watchFailures(page);
    const list = `/${TENANT}/projects/${PROJECT}/kerberos-identities`;
    await signInLive(page, list);
    const table = page.getByTestId('kerberos-identities-list');
    await expect(table).toContainText(`keytab-${ETIQUETTE}`, { timeout: LIVE_TIMEOUT });
    await expect(table).toContainText(`managed-${ETIQUETTE}`);
    await expect(table).toContainText(REALM_GERE);
    await expect(table.getByRole('row').filter({ hasText: `keytab-${ETIQUETTE}` })).toContainText('Keytab');
    await shoot(page, 'identites');
    await table
      .getByRole('link', { name: `keytab-${ETIQUETTE}` })
      .first()
      .click();
    await page.waitForURL((url) => url.href.startsWith(`${ORIGIN}${list}/`));
    await expect(page.getByTestId('identity-summary')).toContainText(REALM_DECLARE, {
      timeout: LIVE_TIMEOUT,
    });
    await expect(page.getByTestId('identity-used-by')).toContainText(`hdfs-kt-${ETIQUETTE}`);
    await shoot(page, 'identite-detail');
    expect(watch.errors).toEqual([]);
    expect(failed).toEqual([]);
    // « Failed to load resource » : seuls les 404 de la recherche de domaine de la page de connexion sont admis (au plus 2).
    expect(watch.resources.length).toBeLessThanOrEqual(2);
  });
});
