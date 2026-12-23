// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of lot **L07 — low-code editor**: the engine's connector blocks (SQL five DBMS,
 * SFTP, HDFS, REST API, SAS, JSON, Iceberg, CDC) and the "Quality checks" task in the palette,
 * and the choice of a project **connection** that prefills a block's fields (the DAG copies
 * these fields, it does not reference the connection).
 *
 * Repository definition of done: the route renders **without a single console error**, and leaves
 * its `l07-editeur-*.png` captures in `docs/design/routes/`. Everything goes through MSW (connections
 * `pg-conso` and `sftp-meteo` of project `prj_conso`).
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const EDITOR = `/${TENANT}/editor/gph_conso`;

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors };
}

async function shoot(page: Page, name: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/**
 * Sign-in, then the editor. The project remembered on this workstation (`recallProject`) is set BEFORE
 * loading: it is the one whose connections the editor, which lives at tenant level, offers.
 */
async function signIn(page: Page) {
  await page.addInitScript(
    ([tenant, project]) => {
      try {
        window.localStorage.setItem(`graal.project.${tenant}`, project);
      } catch {
        // Storage blocked: the editor falls back to the first project, `prj_conso` in the seed.
      }
    },
    [TENANT, PROJECT] as const,
  );
  await page.goto(`/login?returnTo=${encodeURIComponent(EDITOR)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === EDITOR);
  await expect(page.getByTestId('editor-canvas')).toBeVisible();
}

const NEW_BOXES = [
  'readSql',
  'writeTable',
  'readSftp',
  'writeSftp',
  'readHdfs',
  'writeHdfs',
  'readHttp',
  'readSas',
  'readJson',
  'writeJson',
  'readIceberg',
  'writeIceberg',
  'readCdc',
  'expect',
] as const;

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('low-code editor — blocks of lot L07', () => {
  test('the palette sorts the 49 blocks by kind, including connectors and quality checks', async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    const palette = page.getByTestId('editor-palette');
    await expect(palette.getByRole('button')).toHaveCount(49);
    for (const id of NEW_BOXES) await expect(page.getByTestId(`editor-add-${id}`)).toBeVisible();
    await expect(page.getByTestId('editor-palette-source').getByRole('button')).toHaveCount(13);
    await expect(page.getByTestId('editor-palette-sink').getByRole('button')).toHaveCount(10);
    expect(errors).toEqual([]);
  });

  test('SQL read: the pg-conso connection prefills DBMS, host, database, user and ${secret:…}', async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    await page.getByTestId('editor-add-readSql').click();
    const properties = page.getByTestId('editor-properties');
    await expect(properties).toContainText('Lire SQL');
    const picker = page.getByTestId('editor-connection');
    await expect(picker).toBeVisible();
    // The project the connections come from is named.
    await expect(picker).toContainText('conso');
    await page.locator('#field-projectConnection').click();
    // Only DBMS-type connections are offered: no sftp-meteo here.
    await expect(page.getByRole('option', { name: /sftp-meteo/u })).toHaveCount(0);
    await page.getByRole('option', { name: /pg-conso/u }).click();
    await expect(page.locator('#field-host')).toHaveValue('pg-conso.energie-demo.internal');
    await expect(page.locator('#field-port')).toHaveValue('5432');
    await expect(page.locator('#field-database')).toHaveValue('conso');
    await expect(page.locator('#field-user')).toHaveValue('reader');
    await expect(page.locator('#field-password')).toHaveValue(/^\$\{secret:[^}]+\}$/u);
    await expect(page.locator('#field-dbms')).toHaveText('PostgreSQL');
    await expect(page.locator('#field-sslMode')).toHaveText('Exigé (certificat non vérifié)');
    // The table is not in the connection: it still has to be typed.
    await expect(page.locator('#field-table')).toHaveValue('');
    await shoot(page, 'l07-editor-connection-sql');
    expect(errors).toEqual([]);
  });

  test('SFTP: the sftp-meteo connection prefills host, port, user and folder; the fingerprint is still required', async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    await page.getByTestId('editor-add-readSftp').click();
    await expect(page.getByTestId('editor-properties')).toContainText('Empreinte de la clé d’hôte');
    await page.locator('#field-projectConnection').click();
    await expect(page.getByRole('option', { name: /pg-conso/u })).toHaveCount(0);
    await page.getByRole('option', { name: /sftp-meteo/u }).click();
    await expect(page.locator('#field-host')).toHaveValue('sftp.meteo.example.fr');
    await expect(page.locator('#field-port')).toHaveValue('22');
    await expect(page.locator('#field-user')).toHaveValue('graal');
    await expect(page.locator('#field-path')).toHaveValue('/depot');
    // SAS format: the encoding appears; JSON: "one record per line".
    await expect(page.locator('#field-encoding')).toHaveCount(0);
    await page.locator('#field-format').click();
    await page.getByRole('option', { name: 'SAS (sas7bdat)' }).click();
    await expect(page.locator('#field-encoding')).toBeVisible();
    await shoot(page, 'l07-editor-connection-sftp');
    expect(errors).toEqual([]);
  });

  test('REST API and quality checks: fields depend on pagination, one check per line', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    await page.getByTestId('editor-add-readHttp').click();
    await expect(page.locator('#field-cursorPath')).toHaveCount(0);
    await page.locator('#field-pagination').click();
    await page.getByRole('option', { name: 'Par curseur' }).click();
    await expect(page.locator('#field-cursorPath')).toBeVisible();
    await expect(page.locator('#field-pageSize')).toHaveCount(0);

    await page.getByTestId('editor-add-expect').click();
    const properties = page.getByTestId('editor-properties');
    await expect(properties).toContainText('Contrôles qualité');
    // No connection for a block without a connector.
    await expect(page.getByTestId('editor-connection')).toHaveCount(0);
    await page
      .locator('#field-checks')
      .fill(
        "not_null(region)\nbetween(consommation_mw, min=0)\nin_set(region, 'Bretagne', 'Occitanie', severity=warning)",
      );
    await expect(page.getByTestId('editor-save')).toBeEnabled();
    await shoot(page, 'l07-editor-checks-quality');
    expect(errors).toEqual([]);
  });
});
