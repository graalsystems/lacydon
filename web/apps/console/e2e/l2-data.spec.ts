// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the **console L2 lot — data** (27/09 review: §4 front-end side of C11, C20, §1 "Console"):
 * buckets and file explorer, catalog (catalogs > databases > tables > fields), SQL warehouses,
 * and the SQL query screen (`POST /datawarehouses/{id}/queries`).
 *
 * Repository definition of done: every route renders **without a single console error**, and
 * leaves an `l2-*.png` capture in `docs/design/routes/`. Everything goes through MSW.
 *
 * A warehouse's Costs tab says "feature unavailable" WITHOUT any call (2026-10-05): the backend
 * does not measure costs per warehouse, the old `for=datawarehouse:<id>` returned a 400.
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
 * Sign-in (mock mode local provider), then the target page. A target with a query is opened
 * AFTER signing in: the `returnTo` of `/callback` does not pass it properly (known pitfall,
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

/** A route that validates `?tab=` rewrites the URL with its query: we wait for the PATH. */
const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Buckets, Catalog and SQL Warehouse are routed links — no more inert entry from the lot', async ({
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
    // ⌘K palette: the same targets.
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-buckets')).toHaveText('Buckets');
    await page.getByRole('dialog').getByTestId('palette-nav-buckets').click();
    await page.waitForURL(`**/${TENANT}/buckets`);
    expect(errors).toEqual([]);
  });
});

test.describe('buckets and explorer', () => {
  test('/$tenant/buckets — the list, filterable by type', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets`);
    await expect(page.getByTestId('buckets-list')).toBeVisible();
    await expect(page.getByTestId('buckets-list-range')).toContainText('2');
    await expect(page.locator('[data-row-id="bkt_energie_demo"]')).toContainText('s3://energie-demo');
    await expect(page.locator('[data-row-id="bkt_models"]')).toContainText('Managé');
    await shoot(page, 'l2-buckets-list');
    await page.getByRole('link', { name: 'energie-demo', exact: true }).click();
    await atPath(page, BUCKET);
    await expect(page.getByTestId('bucket-files')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('explore: go down, paginate, go up — the folder is in the URL', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, BUCKET);
    const files = page.getByTestId('bucket-files');
    // Root: folders first, then files — checked on the order, not on an index (one more
    // folder in the demo data, `raw/`, shifted `README.md`).
    await expect(files.getByRole('row').nth(1)).toContainText('curated/');
    await expect(files.getByRole('row', { name: /LISEZMOI\.md/u })).toBeVisible();
    const names = (await files.getByRole('row').allInnerTexts())
      .slice(1)
      .map((row) => row.trim().split(/\s/u)[0] ?? '');
    const firstFile = names.findIndex((name) => !name.endsWith('/'));
    expect(
      names.slice(firstFile).some((name) => name.endsWith('/')),
      `order : ${names.join(', ')}`,
    ).toBe(false);
    expect(names).toContain('README.md');
    // Delete targets FILES: `deleteFiles` does not walk a prefix (documented limit).
    await expect(
      files.getByRole('row', { name: /LISEZMOI\.md/u }).getByTestId('bucket-file-delete'),
    ).toHaveCount(1);
    await expect(
      files.getByRole('row', { name: /curated\//u }).getByTestId('bucket-file-delete'),
    ).toHaveCount(0);
    await shoot(page, 'l2-bucket-root');

    await files.getByRole('link', { name: 'curated/' }).click();
    await expect(page).toHaveURL(/path=curated%2F/u);
    await files.getByRole('link', { name: 'conso_temperature/' }).click();
    await files.getByRole('link', { name: 'year=2024/' }).click();
    await expect(page).toHaveURL(/path=curated%2Fconso_temperature%2Fyear%3D2024%2F/u);
    await expect(page.getByTestId('bucket-breadcrumb')).toContainText('year=2024');
    // 24 parts: 20 per page, two pages.
    await expect(page.getByTestId('bucket-files-range')).toContainText('1–20');
    await expect(page.getByTestId('bucket-files-range')).toContainText('24');
    await shoot(page, 'l2-bucket-explorer');
    await page.getByTestId('bucket-files-next').click();
    await expect(page.getByTestId('bucket-files-range')).toContainText('21–24');
    await expect(files.getByText('part-00023-8f2c.snappy.parquet')).toBeVisible();
    await shoot(page, 'l2-bucket-pagination');

    await page.getByTestId('bucket-parent').click();
    await expect(page).toHaveURL(/path=curated%2Fconso_temperature%2F$/u);
    // A folder = a fresh list: back to page 1, not "no results".
    await expect(files.getByRole('link', { name: 'year=2024/' })).toBeVisible();
    await page.getByTestId('bucket-breadcrumb-root').click();
    await expect(files.getByRole('link', { name: 'raw/' })).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('upload, download, delete — without console errors', async ({ page }) => {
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

    // Upload: the button opens the file picker (hidden input).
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
    await shoot(page, 'l2-bucket-upload');

    // Download: Accept octet-stream (otherwise the backend lists instead of downloading).
    const download = page.waitForEvent('download');
    await files
      .getByRole('row', { name: /stations-meteo\.csv/u })
      .getByTestId('bucket-file-download')
      .click();
    expect((await download).suggestedFilename()).toBe('stations-meteo.csv');

    // Delete: confirmation, then the row disappears.
    await files
      .getByRole('row', { name: /stations-meteo\.csv/u })
      .getByTestId('bucket-file-delete')
      .click();
    await expect(page.getByTestId('bucket-file-delete-dialog')).toContainText('raw/stations-meteo.csv');
    await shoot(page, 'l2-bucket-deletion');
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

  test('bucket summary: neither key nor secret displayed', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${BUCKET}?tab=summary`);
    await expect(page.getByTestId('bucket-summary')).toContainText('http://seaweedfs-s3.graal.svc:8333');
    await expect(page.getByTestId('bucket-summary')).not.toContainText(/secret|access_key/iu);
    await shoot(page, 'l2-bucket-summary');
    expect(errors).toEqual([]);
  });
});

test.describe('catalogue', () => {
  test('catalogs > databases > tables > fields, the tree expanded down to the field', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    await expect(page.getByTestId('catalog-layer-list')).toBeVisible();
    // Four catalogs: raw, curated, `lineage` (fed by OpenLineage lineage, L07) and `iceberg`
    // (mirror of the tenant's Iceberg namespace, 2026-10-19 governance).
    await expect(page.getByTestId('catalog-layer-list-range')).toContainText('4');
    await shoot(page, 'l2-catalog-layers');

    await page.getByRole('link', { name: /^Raw/u }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw`);
    await expect(page.getByTestId('catalog-database-list')).toBeVisible();
    await expect(page.getByRole('link', { name: /^energie-demo/u })).toBeVisible();
    await shoot(page, 'l2-catalog-databases');
    await page.getByRole('link', { name: /^energie-demo/u }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw/energie_demo`);
    await expect(page.getByTestId('catalog-table-list')).toContainText('eco2mix');
    await shoot(page, 'l2-catalog-tables');
    await page.getByRole('link', { name: 'eco2mix', exact: true }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw/energie_demo/eco2mix`);
    // Since governance (2026-10-19), a table opens on its Overview; its fields are
    // in the Schema tab.
    await expect(page.getByTestId('catalog-overview')).toBeVisible();
    await page.getByTestId('tab-schema').click();
    await expect(page.getByTestId('catalog-field-list-range')).toContainText('14');
    await expect(page.getByTestId('catalog-trail')).toContainText('energie_demo');
    await shoot(page, 'l2-catalog-fields');

    await page.getByRole('link', { name: 'consommation', exact: true }).click();
    await page.waitForURL(`**/${TENANT}/catalog/raw/energie_demo/eco2mix/consommation`);
    await expect(page.getByTestId('catalog-summary')).toContainText('double');
    await shoot(page, 'l2-catalog-field');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('create a layer, a database, a table, a field — each creation opens the created entry', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted: { url: string; body: unknown }[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().includes('/layers'))
        posted.push({ url: new URL(request.url()).pathname, body: request.postDataJSON() });
    });
    await signIn(page, `/${TENANT}/catalog/new`);
    // An invalid technical name is not sent.
    await page.locator('#field-technicalName').fill('Gold-Layer');
    await page.getByTestId('catalog-layer-form-submit').click();
    await expect(page.locator('#field-technicalName')).toHaveAttribute('aria-invalid', 'true');
    await shoot(page, 'l2-catalog-new-layer');
    await page.locator('#field-technicalName').fill('gold');
    await page.locator('#field-name').fill('Gold');
    await page.getByTestId('catalog-layer-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold`);
    await expect(page.getByRole('heading', { name: 'Gold' })).toBeVisible();

    // Empty list: the primary action also appears in the pattern's empty state — the first one is enough.
    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/new`);
    await page.locator('#field-technicalName').fill('energie');
    await shoot(page, 'l2-catalog-new-base');
    await page.getByTestId('catalog-database-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie`);

    // Empty list: the primary action also appears in the pattern's empty state — the first one is enough.
    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/new`);
    await page.locator('#field-technicalName').fill('conso_monthly');
    await page.locator('#field-uri').fill('s3://energie-demo/gold/conso_monthly/');
    await shoot(page, 'l2-catalog-new-table');
    await page.getByTestId('catalog-table-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/conso_monthly`);

    // A table's fields are in the Schema tab (Overview by default since 2026-10-19).
    // Empty list: the primary action also appears in the pattern's empty state — the first one is enough.
    await page.getByTestId('tab-schema').click();
    await page.getByTestId('resource-list-primary-action').first().click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/conso_monthly/new`);
    await page.locator('#field-technicalName').fill('consommation_mw');
    await page.locator('#field-fieldType').fill('double');
    await shoot(page, 'l2-catalog-new-field');
    await page.getByTestId('catalog-field-form-submit').click();
    await page.waitForURL(`**/${TENANT}/catalog/gold/energie/conso_monthly/consommation_mw`);
    await expect(page.getByTestId('catalog-summary')).toContainText('double');

    expect(posted.map((request) => request.url)).toEqual([
      '/api/v1/layers',
      '/api/v1/layers/gold/databases',
      '/api/v1/layers/gold/databases/energie/tables',
      '/api/v1/layers/gold/databases/energie/tables/conso_monthly/fields',
    ]);
    expect(posted[2]!.body).toEqual({
      technical_name: 'conso_monthly',
      name: 'conso_monthly',
      uri: 's3://energie-demo/gold/conso_monthly/',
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

  test('definition edited as JSON Patch, then deletion guarded by /catalog/delete', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH') patches.push(request.postDataJSON());
    });
    await signIn(page, `/${TENANT}/catalog/curated/energie_demo/conso_temperature?tab=definition`);
    await expect(page.getByTestId('catalog-definition-form')).toBeVisible();
    await page.locator('#field-description').fill('Consommation et température mensuelles, 4 régions.');
    await shoot(page, 'l2-catalog-definition');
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

test.describe('SQL warehouses', () => {
  test('/$tenant/sql — the list, paginated per the contract', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/sql`);
    await expect(page.getByTestId('warehouses-list')).toBeVisible();
    await expect(page.getByRole('row', { name: /trino-conso/u })).toContainText('En service');
    await expect(page.getByRole('row', { name: /trino-bac-a-sable/u })).toContainText('Arrêté');
    await shoot(page, 'l2-warehouses');
    await page.getByRole('link', { name: 'trino-conso' }).click();
    await atPath(page, WAREHOUSE);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('detail: summary, tables, migrations, log; Costs “unavailable”', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, WAREHOUSE);
    await expect(page.getByTestId('warehouse-summary')).toContainText('Standard_General_D4_v1');
    await expect(page.getByTestId('warehouse-summary')).not.toContainText(/password|mot de passe/iu);
    // The SQL screen is open (queryDataWarehouse in the contract): the "Query" button leads to it.
    await expect(page.getByTestId('warehouse-query')).toBeVisible();
    await shoot(page, 'l2-warehouse-summary');

    await page.getByTestId('tab-tables').click();
    await expect(page.getByTestId('warehouse-tables')).toContainText('conso_temperature');
    await shoot(page, 'l2-warehouse-tables');
    await page.getByTestId('tab-changes').click();
    await expect(page.getByTestId('warehouse-changes')).toContainText('002-vue-conso-monthly.sql');
    await page.getByTestId('tab-logs').click();
    await expect(page.getByTestId('warehouse-logs')).toContainText('SERVER STARTED');
    await shoot(page, 'l2-warehouse-journal');
    await page.getByTestId('tab-costs').click();
    await expect(page.getByTestId('resource-state-unavailable')).toBeVisible();
    await expect(page).toHaveURL(/tab=costs/u);

    expect(errors).toEqual([]);
    // No more calls to `GET /costs`: so no more failed resources.
    expect(resources).toEqual([]);
  });

  test('SQL query: read-only, result in columns', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, WAREHOUSE);
    await page.getByTestId('warehouse-query').click();
    await atPath(page, `${WAREHOUSE}/query`);
    // A write is not sent.
    await page.locator('#field-sql').fill('DELETE FROM temperature_quotidienne');
    await page.getByTestId('sql-query-form-submit').click();
    await expect(page.locator('#field-sql')).toHaveAttribute('aria-invalid', 'true');
    await page
      .locator('#field-sql')
      .fill(
        'SELECT region, count(*) AS days, avg(tmoy) AS tmoy\nFROM temperature_quotidienne\nGROUP BY region',
      );
    await page.locator('#field-limit').fill('3');
    await page.getByTestId('sql-query-form-submit').click();
    await expect(page.getByTestId('sql-result')).toContainText('Île-de-France');
    await expect(page.getByTestId('sql-result-meta')).toContainText('3 lines');
    await expect(page.getByTestId('sql-result-meta')).toContainText('Résultat coupé à 3 lignes.');
    await shoot(page, 'l2-sql-query');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('tenant without data', () => {
  test('buckets, catalog and warehouses: the empty state of the pattern, never an endless skeleton', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, '/northern-council/catalog', 'northern-council');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun catalogue');
    await shoot(page, 'l2-catalog-empty');
    await page.goto('/northern-council/buckets');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun bucket');
    await page.goto('/northern-council/sql');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun entrepôt');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
