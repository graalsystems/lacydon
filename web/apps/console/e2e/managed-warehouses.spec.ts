// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the warehouses MANAGED by graal (ADR 0100, 2026-10-28): a PostgreSQL, MySQL or MariaDB
 * database deployed by graal-api in the namespace of a trusted and private infrastructure of the tenant.
 *
 *   - creation: "Managed by graal" choice, discarded infrastructures named with their reason, instance
 *     type of the infrastructure, 10Gi volume and class csi-rbd-sc by default;
 *   - detail: `host:port` set by the server, state, Start / Stop (and Restart for a dedicated Trino);
 *   - deletion: volume kept by default, `purge=true` behind a checkbox AND typing the name;
 *   - server refusals rendered by their code (400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED, 501 feature_disabled).
 *
 * Everything goes through MSW. Screenshots `warehouses-managed-*.png` in `docs/porting/captures/`. No console
 * error; only the INTENDED 4xx/5xx responses of a refusal scenario are tolerated, and named.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const ADMIN = 'graal-admin';
const DEMO = 'energie-demo';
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
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/warehouses-managed-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, tenant: string, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

/** Fills in the beginning of the form up to the "Managed by graal" choice. */
async function startManaged(page: Page, name: string) {
  await page.locator('#field-name').fill(name);
  await choose(page, 'engine', 'PostgreSQL');
  await choose(page, 'hosting', 'Géré par graal');
}

const overlayGone = (page: Page) => expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('managed warehouses (ADR 0100)', () => {
  test('no infrastructure fits: the form says so, with the reason for each one', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, DEMO, `/${DEMO}/sql/new`);
    await startManaged(page, 'analytics');
    // No host, account or password: the server sets them.
    await expect(page.locator('#field-host')).toHaveCount(0);
    await expect(page.locator('#field-password')).toHaveCount(0);
    const form = page.getByTestId('warehouse-form');
    await expect(form).toContainText(
      'Aucune infrastructure ne peut accueillir une base gérée ni un Trino dédié.',
    );
    await expect(form).toContainText('graal-run (partagée entre organisations)');
    await page.locator('#field-infrastructure').click();
    await expect(page.getByRole('option')).toHaveCount(0);
    await page.keyboard.press('Escape');
    await shoot(page, 'without-infrastructure');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('create a managed PostgreSQL database, stop it, restart it, delete it with its volume', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    const posted: unknown[] = [];
    const deleted: string[] = [];
    page.on('request', (request) => {
      const url = new URL(request.url());
      if (request.method() === 'POST' && url.pathname.endsWith('/datawarehouses'))
        posted.push(request.postDataJSON());
      if (request.method() === 'DELETE' && url.pathname.includes('/datawarehouses/'))
        deleted.push(`${url.pathname}${url.search}`);
    });
    await signIn(page, ADMIN, `/${ADMIN}/sql`);
    // The demo’s managed database: address set by the server, in service.
    await expect(page.getByRole('row', { name: /referentiel-pg/u })).toContainText('En service');
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `/${ADMIN}/sql/new`);
    await startManaged(page, 'analytics-pg');

    const form = page.getByTestId('warehouse-form');
    // Discarded and said: the cluster written by the tenant admin (untrusted), the global one (shared).
    await expect(form).toContainText('cluster-client (non fiable');
    await expect(form).toContainText('graal-run (partagée entre organisations)');
    await expect(form).toContainText('graal-run-gpu (partagée entre organisations)');
    await page.locator('#field-infrastructure').click();
    await expect(page.getByRole('option')).toHaveText([
      'private-warehouses — namespace graal-warehouses',
      'prive-execution — namespace graal-run',
    ]);
    await page.getByRole('option', { name: /private-warehouses/u }).click();
    // Instance types: the ones THIS infrastructure allows.
    await page.locator('#field-instanceType_0').click();
    await expect(page.getByRole('option')).toHaveCount(2);
    await page.getByRole('option', { name: /Standard_General_D4_v1/u }).click();
    await expect(page.locator('#field-storageSize')).toHaveValue('10Gi');
    await expect(page.locator('#field-storageClass')).toHaveValue('csi-rbd-sc');
    await expect(form).toContainText('jamais un disque local du nœud');
    await page.locator('#field-database').fill('analytics');
    await page.locator('#field-database').blur();
    await shoot(page, 'new');

    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/graal-admin\/sql\/(?!new)[^/]+$/u);
    expect(posted).toEqual([
      {
        name: 'analytics-pg',
        type: 'managed',
        infrastructure_id: 'inf_private_warehouses',
        options: {
          type: 'postgresql',
          database: 'analytics',
          instance_type: 'Standard_General_D4_v1',
          storage_size: '10Gi',
          storage_class: 'csi-rbd-sc',
        },
      },
    ]);
    const detail = page.getByTestId('warehouse-detail');
    await expect(page.getByTestId('warehouse-address')).toHaveText(
      /^dw-[0-9a-f]+\.graal-warehouses\.svc:5432$/u,
    );
    // Startup, then in service (record reread every 3 s while it is starting).
    await expect(detail.locator('[data-status="running"]')).toBeVisible({ timeout: 10_000 });
    await expect(page.getByTestId('warehouse-start')).toBeDisabled();
    await expect(page.getByTestId('warehouse-stop')).toBeEnabled();
    await expect(page.getByTestId('warehouse-summary')).toContainText('csi-rbd-sc');
    await shoot(page, 'detail');

    await page.getByTestId('warehouse-stop').click();
    await expect(detail.locator('[data-status="stopped"]')).toBeVisible();
    await expect(page.getByTestId('warehouse-start')).toBeEnabled();
    await expect(page.getByTestId('warehouse-stop')).toBeDisabled();
    await shoot(page, 'stopped');
    await page.getByTestId('warehouse-start').click();
    await expect(detail.locator('[data-status="starting"], [data-status="running"]')).toBeVisible();

    await page.getByTestId('warehouse-delete').click();
    const dialog = page.getByTestId('warehouse-delete-dialog');
    await expect(dialog).toContainText('le volume est conservé');
    await page.getByTestId('warehouse-delete-purge').click();
    const confirm = page.getByTestId('warehouse-delete-dialog-confirm');
    await expect(confirm).toBeDisabled();
    await page.getByTestId('warehouse-delete-name').fill('analytics');
    await expect(confirm).toBeDisabled();
    await page.getByTestId('warehouse-delete-name').fill('analytics-pg');
    await expect(confirm).toBeEnabled();
    await expect(confirm).toHaveText('Supprimer avec le volume');
    await shoot(page, 'deletion-volume');
    await confirm.click();
    await atPath(page, `/${ADMIN}/sql`);
    await overlayGone(page);
    expect(deleted).toHaveLength(1);
    expect(deleted[0]).toMatch(/\/datawarehouses\/[^/?]+\?purge=true$/u);
    await expect(page.getByTestId('warehouses-list')).not.toContainText('analytics-pg');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('ADR 0104: no more “Trino (platform)” — a Trino requires an infrastructure, then is created dedicated', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    const posted: unknown[] = [];
    page.on('request', (request) => {
      const url = new URL(request.url());
      if (request.method() === 'POST' && url.pathname.endsWith('/datawarehouses'))
        posted.push(request.postDataJSON());
    });
    await signIn(page, ADMIN, `/${ADMIN}/sql/new`);
    await page.locator('#field-name').fill('conso-sql');
    await page.locator('#field-engine').click();
    await expect(page.getByRole('option', { name: /platform/u })).toHaveCount(0);
    await page.getByRole('option', { name: 'Trino du locataire (dédié, sur votre infrastructure)' }).click();
    // No choice of hosting or volume: a Trino is always dedicated.
    await expect(page.locator('#field-hosting')).toHaveCount(0);
    await expect(page.locator('#field-storageClass')).toHaveCount(0);
    // Without infrastructure: refused before sending, nothing goes out.
    await page.getByTestId('warehouse-form-submit').click();
    await expect(page.locator('#field-infrastructure')).toHaveAttribute('aria-invalid', 'true');
    expect(posted).toEqual([]);
    await choose(page, 'infrastructure', /private-warehouses/u);
    await choose(page, 'instanceType_0', /Standard_General_D4_v1/u);
    await shoot(page, 'trino-dedicated');
    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/graal-admin\/sql\/(?!new)[^/]+$/u);
    expect(posted).toEqual([
      {
        name: 'conso-sql',
        type: 'managed',
        infrastructure_id: 'inf_private_warehouses',
        options: { type: 'trino', instance_type: 'Standard_General_D4_v1' },
      },
    ]);
    await expect(page.getByTestId('warehouse-detail')).toContainText('conso-sql');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('a dedicated Trino is stopped, started and restarted from its page', async ({ page }) => {
    const watch = watchConsole(page);
    const posted: string[] = [];
    page.on('request', (request) => {
      const action = /\/datawarehouses\/[^/]+\/(start|stop|rotate)$/u.exec(
        new URL(request.url()).pathname,
      )?.[1];
      if (request.method() === 'POST' && action) posted.push(action);
    });
    await signIn(page, ADMIN, `/${ADMIN}/sql/new`);
    await page.locator('#field-name').fill('conso-sql');
    await choose(page, 'engine', 'Trino du locataire (dédié, sur votre infrastructure)');
    await choose(page, 'infrastructure', /private-warehouses/u);
    await choose(page, 'instanceType_0', /Standard_General_D4_v1/u);
    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/graal-admin\/sql\/(?!new)[^/]+$/u);

    const detail = page.getByTestId('warehouse-detail');
    const running = detail.locator('[data-status="running"]');
    const restart = page.getByTestId('warehouse-restart');
    // Read again while it starts, without a reload.
    await expect(running).toBeVisible({ timeout: 10_000 });
    await expect(page.getByTestId('warehouse-start')).toBeDisabled();

    await page.getByTestId('warehouse-stop').click();
    await expect(detail.locator('[data-status="stopped"]')).toBeVisible();
    await expect(restart).toBeDisabled();
    await page.getByTestId('warehouse-start').click();
    await expect(running).toBeVisible({ timeout: 10_000 });

    await restart.click();
    const dialog = page.getByTestId('warehouse-restart-dialog');
    await expect(dialog).toContainText('Les requêtes en cours sont coupées');
    await page.getByTestId('warehouse-restart-dialog-confirm').click();
    await expect(page.getByText('Redémarrage de « conso-sql » demandé.')).toBeVisible();
    await expect(detail.locator('[data-status="starting"]')).toBeVisible();
    await expect(restart).toBeDisabled();
    await expect(running).toBeVisible({ timeout: 10_000 });
    expect(posted).toEqual(['stop', 'start', 'rotate']);
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('deleting without ticking the box keeps the volume (no purge)', async ({ page }) => {
    const watch = watchConsole(page);
    const deleted: string[] = [];
    page.on('request', (request) => {
      const url = new URL(request.url());
      if (request.method() === 'DELETE') deleted.push(`${url.pathname}${url.search}`);
    });
    await signIn(page, ADMIN, `/${ADMIN}/sql/dwh_pg_managed`);
    await expect(page.getByTestId('warehouse-address')).toHaveText(
      'dw-5f1c0a9e2b7d.graal-warehouses.svc:5432',
    );
    await page.getByTestId('warehouse-delete').click();
    const confirm = page.getByTestId('warehouse-delete-dialog-confirm');
    await expect(confirm).toBeEnabled();
    await expect(confirm).toHaveText('Supprimer');
    await confirm.click();
    await atPath(page, `/${ADMIN}/sql`);
    expect(deleted).toEqual(['/api/v1/datawarehouses/dwh_pg_managed']);
    await expect(page.getByText('Entrepôt « referentiel-pg » supprimé ; volume conservé.')).toBeVisible();
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('server refusal: 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED told by its code', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/sql/new`);
    await startManaged(page, 'analytics-pg');
    // The runs namespace: only the server knows how to refuse it.
    await choose(page, 'infrastructure', /prive-execution/u);
    await page.locator('#field-database').fill('analytics');
    await page.locator('#field-database').blur();
    await page.getByTestId('warehouse-form-submit').click();
    const banner = page.getByTestId('warehouse-form-error');
    await expect(banner).toHaveAttribute('data-kind', 'error');
    await expect(banner).toContainText('Cette infrastructure ne peut pas accueillir une base gérée');
    await expect(banner).toContainText('namespace graal-run is the run namespace');
    await expect(page.getByTestId('warehouse-form')).toContainText(
      'Infrastructure refusée par le serveur pour une base gérée.',
    );
    await shoot(page, 'refusal-infrastructure');
    expect(watch.errors).toEqual([]);
    // The only failed response is the intended 400.
    expect(watch.resources).toHaveLength(1);
    expect(watch.resources[0]).toContain('400');
  });

  test('installation without managed databases: 501 feature_disabled, “fonction indisponible”, without red', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.managed-databases-off', '1'));
    const watch = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/sql/new`);
    await startManaged(page, 'analytics-pg');
    await choose(page, 'infrastructure', /private-warehouses/u);
    await page.locator('#field-database').fill('analytics');
    await page.locator('#field-database').blur();
    await page.getByTestId('warehouse-form-submit').click();
    const banner = page.getByTestId('warehouse-form-error');
    await expect(banner).toHaveAttribute('data-kind', 'unavailable');
    await expect(banner).toContainText('Fonction indisponible');
    await shoot(page, 'function-unavailable');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toHaveLength(1);
    expect(watch.resources[0]).toContain('501');
  });
});
