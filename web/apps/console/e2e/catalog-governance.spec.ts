// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the **catalog governance** (2026-10-19, contract 929e8437) on the MSW mocks — the
 * table record to the standard of Unity Catalog Explorer / DataHub:
 *   - tabs Overview, Schema (editing a column), Preview, Statistics, History,
 *     Lineage, Usages (501 "coming soon"), a table gone from the engine;
 *   - actions Query in the SQL editor (prefilled), Open in a notebook (prefilled cell),
 *     Copy a snippet, Governance (owner, tags, certification);
 *   - resynchronization of the `iceberg` catalog; faceted and per-column search; glossary.
 *
 * Definition of done: no console error. The ONLY network failures tolerated are those that
 * the screen provokes on purpose and displays cleanly (501 of the usages, 404 of a gone table): they
 * are listed, not ignored. One screenshot per screen in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const CONSUMPTION_PATH = `/${TENANT}/catalog/iceberg/t_energie_demo/conso_temperature`;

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

/** Login (local provider of mock mode), then the target page — query included, reopened afterwards. */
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

test.describe('table record', () => {
  test('overview, schema, preview, statistics, history, lineage, usage', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, CONSUMPTION_PATH);

    const overview = page.getByTestId('catalog-overview');
    await expect(overview).toBeVisible();
    await expect(page.getByTestId('catalog-qualified-name')).toContainText(
      'iceberg.t_energie_demo.conso_temperature',
    );
    await expect(page.getByTestId('catalog-certification')).toContainText('Certifiée');
    await expect(page.getByTestId('catalog-tags')).toContainText('reporting');
    await expect(page.getByTestId('catalog-glossary-terms')).toContainText('Consommation');
    await expect(overview).toContainText('Camille Martin');
    await shoot(page, 'catalog-table-overview');

    await page.getByTestId('tab-schema').click();
    const schema = page.getByTestId('catalog-field-list');
    await expect(schema).toContainText('consommation_mw');
    await expect(schema.locator('[data-classification="internal"]')).toBeVisible();
    await shoot(page, 'catalog-table-schema');
    // Editing a column: classification, description, tags (JSON Patch).
    await page.getByTestId('catalog-field-edit-tmoy').click();
    const dialog = page.getByTestId('catalog-field-dialog');
    await expect(dialog).toBeVisible();
    await dialog.locator('#field-classification').click();
    await page.getByRole('option', { name: 'Sensible' }).click();
    await shoot(page, 'catalog-table-column-edition');
    await dialog.getByTestId('catalog-field-form-submit').click();
    await expect(dialog).toBeHidden();
    await expect(schema.locator('[data-classification="sensitive"]')).toBeVisible();

    await page.getByTestId('tab-preview').click();
    await expect(page.getByTestId('catalog-preview-meta')).toContainText('48 lignes');
    await expect(page.getByTestId('catalog-preview')).toContainText('Bretagne');
    await shoot(page, 'catalog-table-preview');

    await page.getByTestId('tab-statistics').click();
    await expect(page.getByTestId('catalog-stat-records')).toContainText('240');
    await expect(page.getByTestId('catalog-partition-spec')).toContainText('bucket[4](code_insee_region)');
    await shoot(page, 'catalog-table-statistics');

    await page.getByTestId('tab-history').click();
    await expect(page.getByTestId('catalog-snapshot')).toHaveCount(6);
    await expect(page.getByTestId('catalog-history')).toContainText('Réécriture');
    await shoot(page, 'catalog-table-history');

    // No run has emitted lineage for this Iceberg table: the tab says so, without a graph on a 404.
    await page.getByTestId('tab-lineage').click();
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun lignage connu');

    await page.getByTestId('tab-usage').click();
    await expect(page.getByTestId('resource-state-unavailable')).toContainText('Usages : bientôt');
    await shoot(page, 'catalog-table-usages');

    // Lineage of a table outside the `lineage` layer: found by its location (s3://energie-demo/raw/eco2mix).
    await page.goto(`/${TENANT}/catalog/raw/energie_demo/eco2mix?tab=lineage`);
    // `page.goto` RELOADS the whole application (MSW service worker, session, route, tab):
    // this is not an assertion on an already ready page. With 3 workers in CI, 5 s were not
    // always enough (graal-console-szww7, graal-console-trial-v2f46); 15 s for THIS reload only.
    await expect(page.getByTestId('catalog-lineage')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('lineage-graph')).toBeVisible();
    await expect(page.getByTestId('lineage-node-job')).toHaveCount(1);
    await shoot(page, 'catalog-table-lineage');

    expect(errors).toEqual([]);
    // The 501 `feature_disabled` of the usages is deliberate (function declared, not served): it is the only one.
    expect(resources).toHaveLength(1);
    expect(resources[0]).toContain('501');
  });

  test('table without an engine and table gone from the engine', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog/raw/energie_demo/eco2mix?tab=preview`);
    await expect(page.getByTestId('resource-state-empty')).toContainText('Table sans référence moteur');

    await page.goto(`/${TENANT}/catalog/iceberg/t_energie_demo/conso_2024_tmp`);
    await expect(page.getByTestId('catalog-dropped')).toContainText('Table disparue du moteur');
    await shoot(page, 'catalog-table-vanished');
    await page.getByTestId('tab-history').click();
    await expect(page.getByTestId('resource-state-not-found')).toContainText('Le moteur ne connaît plus');

    expect(errors).toEqual([]);
    // The table without an engine does not query the engine (no request); the gone table answers 404.
    expect(resources).toHaveLength(1);
    expect(resources[0]).toContain('404');
  });
});

test.describe('actions de table', () => {
  test('snippets, prefilled SQL editor, prefilled notebook', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, CONSUMPTION_PATH);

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
    await shoot(page, 'catalog-table-excerpts');
    await page.keyboard.press('Escape');
    await expect(snippets).toBeHidden();

    await page.getByTestId('catalog-query-sql').click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/sql/dwh_trino_conso/query`);
    await expect(page.locator('#field-sql')).toHaveValue(
      'SELECT * FROM iceberg.t_energie_demo.conso_temperature LIMIT 100',
    );
    await shoot(page, 'catalog-query-editor-sql');

    await page.goto(CONSUMPTION_PATH);
    await page.getByTestId('catalog-use').click();
    await page.getByTestId('catalog-open-notebook').click();
    await expect(page.getByTestId('catalog-notebook-dialog')).toBeVisible();
    await shoot(page, 'catalog-open-notebook');
    await page.getByTestId('catalog-notebook-session').first().click();
    await page.waitForURL((url) => url.pathname.startsWith(`/${TENANT}/sessions/`));
    await expect(page.getByTestId('session-code')).toHaveValue(
      /graal\.read_table\("t_energie_demo\.conso_temperature"\)/u,
    );
    await shoot(page, 'catalog-notebook-prefilled');

    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('governance: owner, tags and certification', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH' && request.url().includes('/tables/conso_temperature'))
        patches.push(request.postDataJSON());
    });
    await signIn(page, CONSUMPTION_PATH);
    await page.getByTestId('catalog-edit-governance').click();
    const dialog = page.getByTestId('catalog-governance-dialog');
    await expect(dialog).toBeVisible();
    await dialog.locator('#field-certification').click();
    await page.getByRole('option', { name: 'Dépréciée' }).click();
    await dialog.getByRole('button', { name: 'Ajouter' }).first().click();
    await dialog.getByRole('textbox', { name: 'Tags' }).last().fill('rte');
    await shoot(page, 'catalog-table-governance');
    await dialog.getByTestId('catalog-governance-form-submit').click();
    await expect(dialog).toBeHidden();
    await expect(page.getByTestId('catalog-tags')).toContainText('rte');
    await expect(page.getByTestId('catalog-certification')).toContainText('Dépréciée');
    expect(patches).toEqual([
      [
        { op: 'replace', path: '/tags', value: ['energie', 'monthly', 'reporting', 'rte'] },
        { op: 'replace', path: '/certification/status', value: 'deprecated' },
      ],
    ]);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('Iceberg catalog, search, glossary', () => {
  test('resync the iceberg catalog', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog/iceberg`);
    const sync = page.getByTestId('catalog-sync');
    await expect(sync).toHaveAttribute('data-status', 'completed');
    await expect(page.getByTestId('catalog-sync-detail')).toContainText('planifiée');
    await page.getByTestId('catalog-sync-run').click();
    await expect(page.getByTestId('catalog-sync-detail')).toContainText('manuelle');
    await expect(page.getByTestId('catalog-database-list')).toContainText('t_energie_demo');
    await shoot(page, 'catalog-iceberg-synchronization');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('faceted and per-column search', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog?search=conso`);
    const results = page.getByTestId('catalog-search-results');
    await expect(results).toContainText('iceberg.t_energie_demo.conso_temperature');
    await page.getByTestId('catalog-facet-certification').click();
    await page.getByRole('option', { name: /^Certifiée/u }).click();
    await page.waitForURL((url) => url.searchParams.get('certification') === 'certified');
    await expect(page.getByTestId('catalog-search-meta')).toContainText('1 table');
    await shoot(page, 'catalog-search-facets');

    await page.goto(`/${TENANT}/catalog`);
    await page.getByTestId('catalog-column-search-input').fill('point_delivery');
    await page.getByTestId('catalog-column-search-submit').click();
    await expect(results).toContainText('meter_readings');
    await expect(results).toContainText('Dépréciée');
    await shoot(page, 'catalog-search-column');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('glossary: list, creation, linked assets', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Glossaire' })).toHaveAttribute('href', `/${TENANT}/glossary`);
    await nav.getByRole('link', { name: 'Glossaire' }).click();
    await page.waitForURL(`**/${TENANT}/glossary`);
    await expect(page.getByTestId('glossary-list')).toContainText('Point de livraison');
    await shoot(page, 'glossary-list');

    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/glossary/new`);
    await page.locator('#field-name').fill('Consommation');
    await page.getByTestId('glossary-form-submit').click();
    await expect(page.locator('#field-name')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-name').fill('Puissance souscrite');
    await page.locator('#field-description').fill('Puissance maximale prévue au contrat, en kVA.');
    await shoot(page, 'glossary-new-term');
    await page.getByTestId('glossary-form-submit').click();
    await page.waitForURL((url) => /\/glossary\/gls_/u.test(url.pathname));
    await expect(page.getByTestId('glossary-summary')).toContainText('kVA');

    await page.goto(`/${TENANT}/glossary/gls_consommation?tab=assets`);
    const assets = page.getByTestId('glossary-assets');
    await expect(assets).toContainText('conso_temperature.consommation_mw');
    await expect(assets).toContainText('eco2mix');
    await shoot(page, 'glossary-term-active');

    expect(errors).toEqual([]);
    // The name already taken answers 409 (displayed under the field): this is the only network failure.
    expect(resources).toHaveLength(1);
    expect(resources[0]).toContain('409');
  });
});
