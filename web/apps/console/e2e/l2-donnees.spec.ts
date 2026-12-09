// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **console L2 — données** (revue du 27/09 : §4 C11 côté front, C20, §1 « Console ») :
 * buckets et explorateur de fichiers, catalogue (catalogues > bases > tables > champs), entrepôts SQL,
 * et l'écran de requête SQL (`POST /datawarehouses/{id}/queries`).
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console**, et
 * laisse une capture `l2-*.png` dans `docs/design/routes/`. Tout passe par MSW.
 *
 * L'onglet Coûts d'un entrepôt dit « fonction indisponible » SANS appel (2026-10-05) : le backend
 * ne mesure pas les coûts par entrepôt, l'ancien `for=datawarehouse:<id>` rendait un 400.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const BUCKET = `/${TENANT}/buckets/bkt_energie_demo`;
const WAREHOUSE = `/${TENANT}/sql/dwh_trino_conso`;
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

async function shoot(page: Page, name: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/**
 * Connexion (fournisseur local du mode mock), puis la page visée. Une cible avec query est ouverte
 * APRÈS la connexion : le `returnTo` de `/callback` ne la transmet pas proprement (piège connu,
 * `apps/console/CLAUDE.md`).
 */
async function signIn(page: Page, target: string, tenant = TENANT) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

/** Une route qui valide `?tab=` réécrit l'URL avec sa query : on attend le CHEMIN. */
const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Buckets, Catalogue et Entrepôt SQL sont des liens routés — plus aucune entrée inerte du lot', async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets`);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Buckets' })).toHaveAttribute('href', `/${TENANT}/buckets`);
    await expect(nav.getByRole('link', { name: 'Catalogue' })).toHaveAttribute('href', `/${TENANT}/catalog`);
    await expect(nav.getByRole('link', { name: 'Entrepôt SQL' })).toHaveAttribute('href', `/${TENANT}/sql`);
    await nav.getByRole('link', { name: 'Catalogue' }).click();
    await page.waitForURL(`**/${TENANT}/catalog`);
    await expect(page.getByTestId('catalog-layer-list')).toBeVisible();
    await nav.getByRole('link', { name: 'Entrepôt SQL' }).click();
    await page.waitForURL(`**/${TENANT}/sql`);
    await expect(page.getByTestId('warehouses-list')).toBeVisible();
    // Palette ⌘K : les mêmes cibles.
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-buckets')).toHaveText('Buckets');
    await page.getByRole('dialog').getByTestId('palette-nav-buckets').click();
    await page.waitForURL(`**/${TENANT}/buckets`);
    expect(errors).toEqual([]);
  });
});

test.describe('buckets et explorateur', () => {
  test('/$tenant/buckets — la liste, filtrable par type', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets`);
    await expect(page.getByTestId('buckets-list')).toBeVisible();
    await expect(page.getByTestId('buckets-list-range')).toContainText('2');
    await expect(page.locator('[data-row-id="bkt_energie_demo"]')).toContainText('s3://energie-demo');
    await expect(page.locator('[data-row-id="bkt_modeles"]')).toContainText('Managé');
    await shoot(page, 'l2-buckets-liste');
    await page.getByRole('link', { name: 'energie-demo', exact: true }).click();
    await atPath(page, BUCKET);
    await expect(page.getByTestId('bucket-files')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('explorer : descendre, paginer, remonter — le dossier est dans l’URL', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, BUCKET);
    const files = page.getByTestId('bucket-files');
    // Racine : les dossiers d'abord, puis les fichiers — vérifié sur l'ordre, pas sur un indice (un
    // dossier de plus dans les données de démo, `raw/`, décalait `LISEZMOI.md`).
    await expect(files.getByRole('row').nth(1)).toContainText('curated/');
    await expect(files.getByRole('row', { name: /LISEZMOI\.md/u })).toBeVisible();
    const names = (await files.getByRole('row').allInnerTexts())
      .slice(1)
      .map((row) => row.trim().split(/\s/u)[0] ?? '');
    const firstFile = names.findIndex((name) => !name.endsWith('/'));
    expect(
      names.slice(firstFile).some((name) => name.endsWith('/')),
      `ordre : ${names.join(', ')}`,
    ).toBe(false);
    expect(names).toContain('LISEZMOI.md');
    // Supprimer vise les FICHIERS : `deleteFiles` ne parcourt pas un préfixe (limite documentée).
    await expect(
      files.getByRole('row', { name: /LISEZMOI\.md/u }).getByTestId('bucket-file-delete'),
    ).toHaveCount(1);
    await expect(
      files.getByRole('row', { name: /curated\//u }).getByTestId('bucket-file-delete'),
    ).toHaveCount(0);
    await shoot(page, 'l2-bucket-racine');

    await files.getByRole('link', { name: 'curated/' }).click();
    await expect(page).toHaveURL(/path=curated%2F/u);
    await files.getByRole('link', { name: 'conso_temperature/' }).click();
    await files.getByRole('link', { name: 'year=2024/' }).click();
    await expect(page).toHaveURL(/path=curated%2Fconso_temperature%2Fyear%3D2024%2F/u);
    await expect(page.getByTestId('bucket-breadcrumb')).toContainText('year=2024');
    // 24 parts : 20 par page, deux pages.
    await expect(page.getByTestId('bucket-files-range')).toContainText('1–20');
    await expect(page.getByTestId('bucket-files-range')).toContainText('24');
    await shoot(page, 'l2-bucket-explorateur');
    await page.getByTestId('bucket-files-next').click();
    await expect(page.getByTestId('bucket-files-range')).toContainText('21–24');
    await expect(files.getByText('part-00023-8f2c.snappy.parquet')).toBeVisible();
    await shoot(page, 'l2-bucket-pagination');

    await page.getByTestId('bucket-parent').click();
    await expect(page).toHaveURL(/path=curated%2Fconso_temperature%2F$/u);
    // Un dossier = une liste neuve : de retour sur la page 1, pas « aucun résultat ».
    await expect(files.getByRole('link', { name: 'year=2024/' })).toBeVisible();
    await page.getByTestId('bucket-breadcrumb-root').click();
    await expect(files.getByRole('link', { name: 'raw/' })).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('déposer, télécharger, supprimer — sans erreur de console', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const requests: { method: string; accept: string | null; url: string }[] = [];
    page.on('request', (request) => {
      if (request.url().includes('/buckets/bkt_energie_demo/data'))
        requests.push({
          method: request.method(),
          accept: request.headers()['accept'] ?? null,
          url: request.url(),
        });
    });
    await signIn(page, `${BUCKET}?tab=files&path=raw%2F`);
    const files = page.getByTestId('bucket-files');
    await expect(files.getByRole('link', { name: 'eco2mix/' })).toBeVisible();

    // Déposer : le bouton ouvre le sélecteur de fichiers (input caché).
    const chooser = page.waitForEvent('filechooser');
    await page.getByTestId('bucket-upload').click();
    await (
      await chooser
    ).setFiles({
      name: 'stations-meteo.csv',
      mimeType: 'text/csv',
      buffer: Buffer.from('code;nom\n1;Rennes\n'),
    });
    await expect(page.getByText('1 fichier déposé dans raw/.')).toBeVisible();
    await expect(files.getByText('stations-meteo.csv')).toBeVisible();
    await shoot(page, 'l2-bucket-depot');

    // Télécharger : Accept octet-stream (sinon le backend liste au lieu de télécharger).
    const download = page.waitForEvent('download');
    await files
      .getByRole('row', { name: /stations-meteo\.csv/u })
      .getByTestId('bucket-file-download')
      .click();
    expect((await download).suggestedFilename()).toBe('stations-meteo.csv');

    // Supprimer : confirmation, puis la ligne disparaît.
    await files
      .getByRole('row', { name: /stations-meteo\.csv/u })
      .getByTestId('bucket-file-delete')
      .click();
    await expect(page.getByTestId('bucket-file-delete-dialog')).toContainText('raw/stations-meteo.csv');
    await shoot(page, 'l2-bucket-suppression');
    await page.getByTestId('bucket-file-delete-dialog-confirm').click();
    await expect(files.getByText('stations-meteo.csv')).toHaveCount(0);

    const upload = requests.find((request) => request.method === 'POST');
    expect(upload?.accept).toBe('*/*');
    expect(upload?.url).toMatch(/path=raw%2F/u);
    const fetched = requests.find((request) => request.url.includes('download'));
    expect(fetched?.accept).toBe('application/octet-stream');
    expect(
      requests.some(
        (request) => request.method === 'DELETE' && /path=raw%2Fstations-meteo\.csv/u.test(request.url),
      ),
    ).toBe(true);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('résumé du bucket : ni clé ni secret affichés', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${BUCKET}?tab=summary`);
    await expect(page.getByTestId('bucket-summary')).toContainText('http://seaweedfs-s3.graal.svc:8333');
    await expect(page.getByTestId('bucket-summary')).not.toContainText(/secret|access_key/iu);
    await shoot(page, 'l2-bucket-resume');
    expect(errors).toEqual([]);
  });
});

test.describe('catalogue', () => {
  test('catalogues > bases > tables > champs, l’arbre déplié jusqu’au champ', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    await expect(page.getByTestId('catalog-layer-list')).toBeVisible();
    // Quatre catalogues : raw, curated, `lineage` (versé par le lignage OpenLineage, L07) et `iceberg`
    // (miroir du namespace Iceberg du locataire, gouvernance du 2026-10-19).
    await expect(page.getByTestId('catalog-layer-list-range')).toContainText('4');
    await shoot(page, 'l2-catalogue-couches');

    await page.getByRole('link', { name: /^Raw/u }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw`);
    await expect(page.getByTestId('catalog-database-list')).toBeVisible();
    await expect(page.getByRole('link', { name: /^energie-demo/u })).toBeVisible();
    await shoot(page, 'l2-catalogue-bases');
    await page.getByRole('link', { name: /^energie-demo/u }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw/energie_demo`);
    await expect(page.getByTestId('catalog-table-list')).toContainText('eco2mix');
    await shoot(page, 'l2-catalogue-tables');
    await page.getByRole('link', { name: 'eco2mix', exact: true }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw/energie_demo/eco2mix`);
    // Depuis la gouvernance (2026-10-19), une table s'ouvre sur sa Vue d'ensemble ; ses champs sont
    // dans l'onglet Schéma.
    await expect(page.getByTestId('catalog-overview')).toBeVisible();
    await page.getByTestId('tab-schema').click();
    await expect(page.getByTestId('catalog-field-list-range')).toContainText('14');
    await expect(page.getByTestId('catalog-trail')).toContainText('energie_demo');
    await shoot(page, 'l2-catalogue-champs');

    await page.getByRole('link', { name: 'consommation', exact: true }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw/energie_demo/eco2mix/consommation`);
    await expect(page.getByTestId('catalog-summary')).toContainText('double');
    await shoot(page, 'l2-catalogue-champ');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('créer une couche, une base, une table, un champ — chaque création ouvre l’entrée créée', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted: { url: string; body: unknown }[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().includes('/layers'))
        posted.push({ url: new URL(request.url()).pathname, body: request.postDataJSON() });
    });
    await signIn(page, `/${TENANT}/catalog/new`);
    // Un nom technique invalide ne part pas.
    await page.locator('#field-technicalName').fill('Gold-Layer');
    await page.getByTestId('catalog-layer-form-submit').click();
    await expect(page.locator('#field-technicalName')).toHaveAttribute('aria-invalid', 'true');
    await shoot(page, 'l2-catalogue-nouvelle-couche');
    await page.locator('#field-technicalName').fill('gold');
    await page.locator('#field-name').fill('Gold');
    await page.getByTestId('catalog-layer-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold`);
    await expect(page.getByRole('heading', { name: 'Gold' })).toBeVisible();

    // Liste vide : l'action primaire figure aussi dans l'état vide du pattern — la première suffit.
    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/new`);
    await page.locator('#field-technicalName').fill('energie');
    await shoot(page, 'l2-catalogue-nouvelle-base');
    await page.getByTestId('catalog-database-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie`);

    // Liste vide : l'action primaire figure aussi dans l'état vide du pattern — la première suffit.
    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/new`);
    await page.locator('#field-technicalName').fill('conso_mensuelle');
    await page.locator('#field-uri').fill('s3://energie-demo/gold/conso_mensuelle/');
    await shoot(page, 'l2-catalogue-nouvelle-table');
    await page.getByTestId('catalog-table-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/conso_mensuelle`);

    // Les champs d'une table sont dans l'onglet Schéma (Vue d'ensemble par défaut depuis le 2026-10-19).
    // Liste vide : l'action primaire figure aussi dans l'état vide du pattern — la première suffit.
    await page.getByTestId('tab-schema').click();
    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/conso_mensuelle/new`);
    await page.locator('#field-technicalName').fill('consommation_mw');
    await page.locator('#field-fieldType').fill('double');
    await shoot(page, 'l2-catalogue-nouveau-champ');
    await page.getByTestId('catalog-field-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/conso_mensuelle/consommation_mw`);
    await expect(page.getByTestId('catalog-summary')).toContainText('double');

    expect(posted.map((request) => request.url)).toEqual([
      '/api/v1/layers',
      '/api/v1/layers/gold/databases',
      '/api/v1/layers/gold/databases/energie/tables',
      '/api/v1/layers/gold/databases/energie/tables/conso_mensuelle/fields',
    ]);
    expect(posted[2]!.body).toEqual({
      technical_name: 'conso_mensuelle',
      name: 'conso_mensuelle',
      uri: 's3://energie-demo/gold/conso_mensuelle/',
      type: 'file',
      format: 'parquet',
    });
    expect(posted[3]!.body).toEqual({
      technical_name: 'consommation_mw',
      name: 'consommation_mw',
      type: 'double',
      nullable: true,
    });
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('définition éditée en JSON Patch, puis suppression gardée par /catalog/delete', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH') patches.push(request.postDataJSON());
    });
    await signIn(page, `/${TENANT}/catalog/curated/energie_demo/conso_temperature?tab=definition`);
    await expect(page.getByTestId('catalog-definition-form')).toBeVisible();
    await page.locator('#field-description').fill('Consommation et température mensuelles, 4 régions.');
    await shoot(page, 'l2-catalogue-definition');
    await page.getByTestId('catalog-definition-form-submit').click();
    await expect(page.getByText('Modifications enregistrées.')).toBeVisible();
    expect(patches).toEqual([
      [
        {
          op: 'replace',
          path: '/description',
          value: 'Consommation et température mensuelles, 4 régions.',
        },
      ],
    ]);

    await page.goto(`/${TENANT}/catalog/curated/energie_demo/conso_temperature/tmoy`);
    await page.getByTestId('catalog-delete').click();
    await expect(page.getByTestId('catalog-delete-dialog')).toContainText('tmoy');
    await page.getByTestId('catalog-delete-dialog-confirm').click();
    await page.waitForURL(`**/${TENANT}/catalog/curated/energie_demo/conso_temperature`);
    await page.getByTestId('tab-schema').click();
    await expect(page.getByTestId('catalog-field-list')).toContainText('consommation_mw');
    await expect(page.getByTestId('catalog-field-list')).not.toContainText('tmoy');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('entrepôts SQL', () => {
  test('/$tenant/sql — la liste, paginée au contrat', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/sql`);
    await expect(page.getByTestId('warehouses-list')).toBeVisible();
    await expect(page.getByRole('row', { name: /trino-conso/u })).toContainText('En service');
    await expect(page.getByRole('row', { name: /trino-bac-a-sable/u })).toContainText('Arrêté');
    await shoot(page, 'l2-entrepots');
    await page.getByRole('link', { name: 'trino-conso' }).click();
    await atPath(page, WAREHOUSE);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('détail : résumé, tables, migrations, journal ; Coûts « indisponible »', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, WAREHOUSE);
    await expect(page.getByTestId('warehouse-summary')).toContainText('Standard_General_D4_v1');
    await expect(page.getByTestId('warehouse-summary')).not.toContainText(/password|mot de passe/iu);
    // L'écran SQL est ouvert (queryDataWarehouse au contrat) : le bouton « Requêter » y mène.
    await expect(page.getByTestId('warehouse-query')).toBeVisible();
    await shoot(page, 'l2-entrepot-resume');

    await page.getByTestId('tab-tables').click();
    await expect(page.getByTestId('warehouse-tables')).toContainText('conso_temperature');
    await shoot(page, 'l2-entrepot-tables');
    await page.getByTestId('tab-changes').click();
    await expect(page.getByTestId('warehouse-changes')).toContainText('002-vue-conso-mensuelle.sql');
    await page.getByTestId('tab-logs').click();
    await expect(page.getByTestId('warehouse-logs')).toContainText('SERVER STARTED');
    await shoot(page, 'l2-entrepot-journal');
    await page.getByTestId('tab-costs').click();
    await expect(page.getByTestId('resource-state-unavailable')).toBeVisible();
    await expect(page).toHaveURL(/tab=costs/u);

    expect(errors).toEqual([]);
    // Plus aucun appel à `GET /costs` : donc plus aucune ressource en erreur.
    expect(resources).toEqual([]);
  });

  test('requête SQL : lecture seule, résultat en colonnes', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, WAREHOUSE);
    await page.getByTestId('warehouse-query').click();
    await atPath(page, `${WAREHOUSE}/query`);
    // Une écriture ne part pas.
    await page.locator('#field-sql').fill('DELETE FROM temperature_quotidienne');
    await page.getByTestId('sql-query-form-submit').click();
    await expect(page.locator('#field-sql')).toHaveAttribute('aria-invalid', 'true');
    await page
      .locator('#field-sql')
      .fill(
        'SELECT region, count(*) AS jours, avg(tmoy) AS tmoy\nFROM temperature_quotidienne\nGROUP BY region',
      );
    await page.locator('#field-limit').fill('3');
    await page.getByTestId('sql-query-form-submit').click();
    await expect(page.getByTestId('sql-result')).toContainText('Île-de-France');
    await expect(page.getByTestId('sql-result-meta')).toContainText('3 lignes');
    await expect(page.getByTestId('sql-result-meta')).toContainText('Résultat coupé à 3 lignes.');
    await shoot(page, 'l2-sql-requete');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('tenant sans données', () => {
  test('buckets, catalogue et entrepôts : l’état vide du pattern, jamais un squelette sans fin', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, '/collectivite-nord/catalog', 'collectivite-nord');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun catalogue');
    await shoot(page, 'l2-catalogue-vide');
    await page.goto('/collectivite-nord/buckets');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun bucket');
    await page.goto('/collectivite-nord/sql');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun entrepôt');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
