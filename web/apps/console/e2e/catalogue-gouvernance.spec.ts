// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de la **gouvernance du catalogue** (2026-10-19, contrat 929e8437) sur les mocks MSW — la
 * fiche de table au standard Unity Catalog Explorer / DataHub :
 *   - onglets Vue d'ensemble, Schéma (édition d'une colonne), Aperçu, Statistiques, Historique,
 *     Lignage, Usages (501 « bientôt »), une table disparue du moteur ;
 *   - actions Requêter dans l'éditeur SQL (prérempli), Ouvrir dans un notebook (cellule préremplie),
 *     Copier un extrait, Gouvernance (propriétaire, tags, certification) ;
 *   - resynchronisation du catalogue `iceberg` ; recherche à facettes et par colonne ; glossaire.
 *
 * Definition of done : aucune erreur de console. Les SEULS échecs réseau tolérés sont ceux que
 * l'écran provoque exprès et affiche proprement (501 des usages, 404 d'une table disparue) : ils
 * sont listés, pas ignorés. Une capture par écran dans `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const CONSO = `/${TENANT}/catalog/iceberg/t_energie_demo/conso_temperature`;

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
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** Connexion (fournisseur local du mode mock), puis la page visée — query comprise, rouverte après. */
async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('fiche de table', () => {
  test('vue d’ensemble, schéma, aperçu, statistiques, historique, lignage, usages', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, CONSO);

    const overview = page.getByTestId('catalog-overview');
    await expect(overview).toBeVisible();
    await expect(page.getByTestId('catalog-qualified-name')).toContainText(
      'iceberg.t_energie_demo.conso_temperature',
    );
    await expect(page.getByTestId('catalog-certification')).toContainText('Certifiée');
    await expect(page.getByTestId('catalog-tags')).toContainText('reporting');
    await expect(page.getByTestId('catalog-glossary-terms')).toContainText('Consommation');
    await expect(overview).toContainText('Camille Martin');
    await shoot(page, 'catalogue-table-vue-ensemble');

    await page.getByTestId('tab-schema').click();
    const schema = page.getByTestId('catalog-field-list');
    await expect(schema).toContainText('consommation_mw');
    await expect(schema.locator('[data-classification="internal"]')).toBeVisible();
    await shoot(page, 'catalogue-table-schema');
    // Édition d'une colonne : classification, description, tags (JSON Patch).
    await page.getByTestId('catalog-field-edit-tmoy').click();
    const dialog = page.getByTestId('catalog-field-dialog');
    await expect(dialog).toBeVisible();
    await dialog.locator('#field-classification').click();
    await page.getByRole('option', { name: 'Sensible' }).click();
    await shoot(page, 'catalogue-table-colonne-edition');
    await dialog.getByTestId('catalog-field-form-submit').click();
    await expect(dialog).toBeHidden();
    await expect(schema.locator('[data-classification="sensitive"]')).toBeVisible();

    await page.getByTestId('tab-preview').click();
    await expect(page.getByTestId('catalog-preview-meta')).toContainText('48 lignes');
    await expect(page.getByTestId('catalog-preview')).toContainText('Bretagne');
    await shoot(page, 'catalogue-table-apercu');

    await page.getByTestId('tab-statistics').click();
    await expect(page.getByTestId('catalog-stat-records')).toContainText('240');
    await expect(page.getByTestId('catalog-partition-spec')).toContainText('bucket[4](code_insee_region)');
    await shoot(page, 'catalogue-table-statistiques');

    await page.getByTestId('tab-history').click();
    await expect(page.getByTestId('catalog-snapshot')).toHaveCount(6);
    await expect(page.getByTestId('catalog-history')).toContainText('Réécriture');
    await shoot(page, 'catalogue-table-historique');

    // Aucun run n'a émis de lignage pour cette table Iceberg : l'onglet le dit, sans graphe en 404.
    await page.getByTestId('tab-lineage').click();
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun lignage connu');

    await page.getByTestId('tab-usage').click();
    await expect(page.getByTestId('resource-state-unavailable')).toContainText('Usages : bientôt');
    await shoot(page, 'catalogue-table-usages');

    // Lignage d'une table hors couche `lineage` : retrouvée par son emplacement (s3://energie-demo/raw/eco2mix).
    await page.goto(`/${TENANT}/catalog/raw/energie_demo/eco2mix?tab=lineage`);
    // `page.goto` RECHARGE l'application entière (service worker MSW, session, route, onglet) :
    // ce n'est pas une assertion dans une page déjà prête. Sous 3 workers en CI, 5 s ne suffisaient
    // pas toujours (graal-console-szww7, graal-console-essai-v2f46) ; 15 s pour CE rechargement seul.
    await expect(page.getByTestId('catalog-lineage')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('lineage-graph')).toBeVisible();
    await expect(page.getByTestId('lineage-node-job')).toHaveCount(1);
    await shoot(page, 'catalogue-table-lignage');

    expect(errors).toEqual([]);
    // Le 501 `feature_disabled` des usages est volontaire (fonction déclarée, pas servie) : c'est le seul.
    expect(resources).toHaveLength(1);
    expect(resources[0]).toContain('501');
  });

  test('table sans moteur et table disparue du moteur', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog/raw/energie_demo/eco2mix?tab=preview`);
    await expect(page.getByTestId('resource-state-empty')).toContainText('Table sans référence moteur');

    await page.goto(`/${TENANT}/catalog/iceberg/t_energie_demo/conso_2024_tmp`);
    await expect(page.getByTestId('catalog-dropped')).toContainText('Table disparue du moteur');
    await shoot(page, 'catalogue-table-disparue');
    await page.getByTestId('tab-history').click();
    await expect(page.getByTestId('resource-state-not-found')).toContainText('Le moteur ne connaît plus');

    expect(errors).toEqual([]);
    // La table sans moteur n'interroge pas le moteur (aucune requête) ; la table disparue répond 404.
    expect(resources).toHaveLength(1);
    expect(resources[0]).toContain('404');
  });
});

test.describe('actions de table', () => {
  test('extraits, éditeur SQL prérempli, notebook prérempli', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, CONSO);

    await page.getByTestId('catalog-use').click();
    await page.getByTestId('catalog-snippets').click();
    const snippets = page.getByTestId('catalog-snippets-dialog');
    await expect(page.getByTestId('catalog-snippet-trino')).toContainText(
      'SELECT * FROM iceberg.t_energie_demo.conso_temperature LIMIT 100;',
    );
    await page.getByTestId('catalog-snippet-tab-spark').click();
    await expect(page.getByTestId('catalog-snippet-spark')).toContainText(
      'spark.table("graal.t_energie_demo.conso_temperature")',
    );
    await page.getByTestId('catalog-snippet-tab-python').click();
    await expect(page.getByTestId('catalog-snippet-python')).toContainText('graal.read_table(');
    await shoot(page, 'catalogue-table-extraits');
    await page.keyboard.press('Escape');
    await expect(snippets).toBeHidden();

    await page.getByTestId('catalog-query-sql').click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/sql/dwh_trino_conso/query`);
    await expect(page.locator('#field-sql')).toHaveValue(
      'SELECT * FROM iceberg.t_energie_demo.conso_temperature LIMIT 100',
    );
    await shoot(page, 'catalogue-requeter-editeur-sql');

    await page.goto(CONSO);
    await page.getByTestId('catalog-use').click();
    await page.getByTestId('catalog-open-notebook').click();
    await expect(page.getByTestId('catalog-notebook-dialog')).toBeVisible();
    await shoot(page, 'catalogue-ouvrir-notebook');
    await page.getByTestId('catalog-notebook-session').first().click();
    await page.waitForURL((url) => url.pathname.startsWith(`/${TENANT}/sessions/`));
    await expect(page.getByTestId('session-code')).toHaveValue(
      /graal\.read_table\("t_energie_demo\.conso_temperature"\)/u,
    );
    await shoot(page, 'catalogue-notebook-prerempli');

    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('gouvernance : propriétaire, tags et certification', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH' && request.url().includes('/tables/conso_temperature'))
        patches.push(request.postDataJSON());
    });
    await signIn(page, CONSO);
    await page.getByTestId('catalog-edit-governance').click();
    const dialog = page.getByTestId('catalog-governance-dialog');
    await expect(dialog).toBeVisible();
    await dialog.locator('#field-certification').click();
    await page.getByRole('option', { name: 'Dépréciée' }).click();
    await dialog.getByRole('button', { name: 'Ajouter' }).first().click();
    await dialog.getByRole('textbox', { name: 'Tags' }).last().fill('rte');
    await shoot(page, 'catalogue-table-gouvernance');
    await dialog.getByTestId('catalog-governance-form-submit').click();
    await expect(dialog).toBeHidden();
    await expect(page.getByTestId('catalog-tags')).toContainText('rte');
    await expect(page.getByTestId('catalog-certification')).toContainText('Dépréciée');
    expect(patches).toEqual([
      [
        { op: 'replace', path: '/tags', value: ['energie', 'mensuel', 'reporting', 'rte'] },
        { op: 'replace', path: '/certification/status', value: 'deprecated' },
      ],
    ]);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('catalogue iceberg, recherche, glossaire', () => {
  test('resynchroniser le catalogue iceberg', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog/iceberg`);
    const sync = page.getByTestId('catalog-sync');
    await expect(sync).toHaveAttribute('data-status', 'completed');
    await expect(page.getByTestId('catalog-sync-detail')).toContainText('planifiée');
    await page.getByTestId('catalog-sync-run').click();
    await expect(page.getByTestId('catalog-sync-detail')).toContainText('manuelle');
    await expect(page.getByTestId('catalog-database-list')).toContainText('t_energie_demo');
    await shoot(page, 'catalogue-iceberg-synchronisation');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('recherche à facettes et par colonne', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog?search=conso`);
    const results = page.getByTestId('catalog-search-results');
    await expect(results).toContainText('iceberg.t_energie_demo.conso_temperature');
    await page.getByTestId('catalog-facet-certification').click();
    await page.getByRole('option', { name: /^Certifiée/u }).click();
    await page.waitForURL((url) => url.searchParams.get('certification') === 'certified');
    await expect(page.getByTestId('catalog-search-meta')).toContainText('1 table');
    await shoot(page, 'catalogue-recherche-facettes');

    await page.goto(`/${TENANT}/catalog`);
    await page.getByTestId('catalog-column-search-input').fill('point_livraison');
    await page.getByTestId('catalog-column-search-submit').click();
    await expect(results).toContainText('releves_compteurs');
    await expect(results).toContainText('Dépréciée');
    await shoot(page, 'catalogue-recherche-colonne');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('glossaire : liste, création, actifs liés', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Glossaire' })).toHaveAttribute('href', `/${TENANT}/glossary`);
    await nav.getByRole('link', { name: 'Glossaire' }).click();
    await page.waitForURL(`**/${TENANT}/glossary`);
    await expect(page.getByTestId('glossary-list')).toContainText('Point de livraison');
    await shoot(page, 'glossaire-liste');

    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/glossary/new`);
    await page.locator('#field-name').fill('Consommation');
    await page.getByTestId('glossary-form-submit').click();
    await expect(page.locator('#field-name')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-name').fill('Puissance souscrite');
    await page.locator('#field-description').fill('Puissance maximale prévue au contrat, en kVA.');
    await shoot(page, 'glossaire-nouveau-terme');
    await page.getByTestId('glossary-form-submit').click();
    await page.waitForURL((url) => /\/glossary\/gls_/u.test(url.pathname));
    await expect(page.getByTestId('glossary-summary')).toContainText('kVA');

    await page.goto(`/${TENANT}/glossary/gls_consommation?tab=assets`);
    const assets = page.getByTestId('glossary-assets');
    await expect(assets).toContainText('conso_temperature.consommation_mw');
    await expect(assets).toContainText('eco2mix');
    await shoot(page, 'glossaire-terme-actifs');

    expect(errors).toEqual([]);
    // Le nom déjà pris répond 409 (affiché sous le champ) : c'est le seul échec réseau.
    expect(resources).toHaveLength(1);
    expect(resources[0]).toContain('409');
  });
});
