// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **L07 — éditeur low-code** : les boîtes de connecteurs du moteur (SQL cinq SGBD,
 * SFTP, HDFS, API REST, SAS, JSON, Iceberg, CDC) et la tâche « Contrôles qualité » dans la palette,
 * et le choix d'une **connexion** du projet qui pré-remplit les champs d'une boîte (le DAG recopie
 * ces champs, il ne référence pas la connexion).
 *
 * Definition of done du dépôt : la route se rend **sans une seule erreur de console**, et laisse
 * ses captures `l07-editeur-*.png` dans `docs/design/routes/`. Tout passe par MSW (connexions
 * `pg-conso` et `sftp-meteo` du projet `prj_conso`).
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
 * Connexion, puis l'éditeur. Le projet retenu sur ce poste (`recallProject`) est posé AVANT le
 * chargement : c'est lui dont l'éditeur, qui vit au niveau du locataire, propose les connexions.
 */
async function signIn(page: Page) {
  await page.addInitScript(
    ([tenant, project]) => {
      try {
        window.localStorage.setItem(`graal.project.${tenant}`, project);
      } catch {
        // Stockage bloqué : l'éditeur retombe sur le premier projet, `prj_conso` dans la graine.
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

test.describe('éditeur low-code — boîtes du lot L07', () => {
  test('la palette range les 49 boîtes par nature, dont les connecteurs et les contrôles qualité', async ({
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

  test('lecture SQL : la connexion pg-conso pré-remplit SGBD, hôte, base, utilisateur et ${secret:…}', async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    await page.getByTestId('editor-add-readSql').click();
    const properties = page.getByTestId('editor-properties');
    await expect(properties).toContainText('Lire SQL');
    const picker = page.getByTestId('editor-connection');
    await expect(picker).toBeVisible();
    // Le projet d'où viennent les connexions est nommé.
    await expect(picker).toContainText('conso');
    await page.locator('#field-projectConnection').click();
    // Seules les connexions de type SGBD sont proposées : pas de sftp-meteo ici.
    await expect(page.getByRole('option', { name: /sftp-meteo/u })).toHaveCount(0);
    await page.getByRole('option', { name: /pg-conso/u }).click();
    await expect(page.locator('#field-host')).toHaveValue('pg-conso.energie-demo.internal');
    await expect(page.locator('#field-port')).toHaveValue('5432');
    await expect(page.locator('#field-database')).toHaveValue('conso');
    await expect(page.locator('#field-user')).toHaveValue('lecteur');
    await expect(page.locator('#field-password')).toHaveValue(/^\$\{secret:[^}]+\}$/u);
    await expect(page.locator('#field-dbms')).toHaveText('PostgreSQL');
    await expect(page.locator('#field-sslMode')).toHaveText('Exigé (certificat non vérifié)');
    // La table n'est pas dans la connexion : elle reste à saisir.
    await expect(page.locator('#field-table')).toHaveValue('');
    await shoot(page, 'l07-editeur-connexion-sql');
    expect(errors).toEqual([]);
  });

  test('SFTP : la connexion sftp-meteo pré-remplit hôte, port, utilisateur et dossier ; l’empreinte reste exigée', async ({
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
    // Format SAS : l'encodage apparaît ; JSON : « une ligne par enregistrement ».
    await expect(page.locator('#field-encoding')).toHaveCount(0);
    await page.locator('#field-format').click();
    await page.getByRole('option', { name: 'SAS (sas7bdat)' }).click();
    await expect(page.locator('#field-encoding')).toBeVisible();
    await shoot(page, 'l07-editeur-connexion-sftp');
    expect(errors).toEqual([]);
  });

  test('API REST et contrôles qualité : champs selon la pagination, un contrôle par ligne', async ({
    page,
  }) => {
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
    // Pas de connexion pour une boîte sans connecteur.
    await expect(page.getByTestId('editor-connection')).toHaveCount(0);
    await page
      .locator('#field-checks')
      .fill(
        "not_null(region)\nbetween(consommation_mw, min=0)\nin_set(region, 'Bretagne', 'Occitanie', severity=warning)",
      );
    await expect(page.getByTestId('editor-save')).toBeEnabled();
    await shoot(page, 'l07-editeur-controles-qualite');
    expect(errors).toEqual([]);
  });
});
