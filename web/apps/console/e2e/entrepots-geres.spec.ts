// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des entrepôts GÉRÉS par graal (ADR 0100, 2026-10-28) : une base PostgreSQL, MySQL ou MariaDB
 * déployée par graal-api dans le namespace d'une infrastructure fiable et privée du locataire.
 *
 *   - création : choix « Géré par graal », infrastructures écartées nommées avec leur raison, type
 *     d'instance de l'infrastructure, volume 10Gi et classe csi-rbd-sc par défaut ;
 *   - détail : `host:port` posé par le serveur, état, Démarrer / Arrêter ;
 *   - suppression : volume gardé par défaut, `purge=true` derrière une case ET la saisie du nom ;
 *   - refus du serveur rendus par leur code (400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED, 501 feature_disabled).
 *
 * Tout passe par MSW. Captures `entrepots-geres-*.png` dans `docs/porting/captures/`. Aucune erreur de
 * console ; seules les réponses 4xx/5xx VOULUES d'un scénario de refus sont tolérées, et nommées.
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
  await page.screenshot({ path: `${SHOTS}/entrepots-geres-${name}.png`, animations: 'disabled' });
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

/** Remplit le début du formulaire jusqu'au choix « Géré par graal ». */
async function startManaged(page: Page, name: string) {
  await page.locator('#field-name').fill(name);
  await choose(page, 'engine', 'PostgreSQL');
  await choose(page, 'hosting', 'Géré par graal');
}

const overlayGone = (page: Page) => expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('entrepôts gérés (ADR 0100)', () => {
  test('aucune infrastructure ne convient : le formulaire le dit, avec la raison de chacune', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, DEMO, `/${DEMO}/sql/new`);
    await startManaged(page, 'analytics');
    // Ni hôte, ni compte, ni mot de passe : le serveur les pose.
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
    await shoot(page, 'sans-infrastructure');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('créer une base PostgreSQL gérée, l’arrêter, la redémarrer, la supprimer avec son volume', async ({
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
    // La base gérée de la démo : adresse posée par le serveur, en service.
    await expect(page.getByRole('row', { name: /referentiel-pg/u })).toContainText('En service');
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `/${ADMIN}/sql/new`);
    await startManaged(page, 'analytics-pg');

    const form = page.getByTestId('warehouse-form');
    // Écartée et dite : le cluster écrit par l'admin du locataire (non fiable), le global (partagé).
    await expect(form).toContainText('cluster-client (non fiable');
    await expect(form).toContainText('graal-run (partagée entre organisations)');
    await expect(form).toContainText('graal-run-gpu (partagée entre organisations)');
    await page.locator('#field-infrastructure').click();
    await expect(page.getByRole('option')).toHaveText([
      'entrepots-prives — namespace graal-entrepots',
      'prive-execution — namespace graal-run',
    ]);
    await page.getByRole('option', { name: /entrepots-prives/u }).click();
    // Types d'instance : ceux qu'autorise CETTE infrastructure.
    await page.locator('#field-instanceType_0').click();
    await expect(page.getByRole('option')).toHaveCount(2);
    await page.getByRole('option', { name: /Standard_General_D4_v1/u }).click();
    await expect(page.locator('#field-storageSize')).toHaveValue('10Gi');
    await expect(page.locator('#field-storageClass')).toHaveValue('csi-rbd-sc');
    await expect(form).toContainText('jamais un disque local du nœud');
    await page.locator('#field-database').fill('analytics');
    await page.locator('#field-database').blur();
    await shoot(page, 'nouveau');

    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/graal-admin\/sql\/(?!new)[^/]+$/u);
    expect(posted).toEqual([
      {
        name: 'analytics-pg',
        type: 'managed',
        infrastructure_id: 'inf_entrepots_prives',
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
      /^dw-[0-9a-f]+\.graal-entrepots\.svc:5432$/u,
    );
    // Démarrage, puis en service (fiche relue toutes les 3 s tant qu'elle démarre).
    await expect(detail.locator('[data-status="running"]')).toBeVisible({ timeout: 10_000 });
    await expect(page.getByTestId('warehouse-start')).toBeDisabled();
    await expect(page.getByTestId('warehouse-stop')).toBeEnabled();
    await expect(page.getByTestId('warehouse-summary')).toContainText('csi-rbd-sc');
    await shoot(page, 'detail');

    await page.getByTestId('warehouse-stop').click();
    await expect(detail.locator('[data-status="stopped"]')).toBeVisible();
    await expect(page.getByTestId('warehouse-start')).toBeEnabled();
    await expect(page.getByTestId('warehouse-stop')).toBeDisabled();
    await shoot(page, 'arrete');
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
    await shoot(page, 'suppression-volume');
    await confirm.click();
    await atPath(page, `/${ADMIN}/sql`);
    await overlayGone(page);
    expect(deleted).toHaveLength(1);
    expect(deleted[0]).toMatch(/\/datawarehouses\/[^/?]+\?purge=true$/u);
    await expect(page.getByTestId('warehouses-list')).not.toContainText('analytics-pg');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('ADR 0104 : plus de « Trino (plateforme) » — un Trino exige une infrastructure, puis se crée dédié', async ({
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
    await expect(page.getByRole('option', { name: /plateforme/u })).toHaveCount(0);
    await page.getByRole('option', { name: 'Trino du locataire (dédié, sur votre infrastructure)' }).click();
    // Pas de choix d'hébergement ni de volume : un Trino est toujours dédié.
    await expect(page.locator('#field-hosting')).toHaveCount(0);
    await expect(page.locator('#field-storageClass')).toHaveCount(0);
    // Sans infrastructure : refusé avant l'envoi, rien ne part.
    await page.getByTestId('warehouse-form-submit').click();
    await expect(page.locator('#field-infrastructure')).toHaveAttribute('aria-invalid', 'true');
    expect(posted).toEqual([]);
    await choose(page, 'infrastructure', /entrepots-prives/u);
    await choose(page, 'instanceType_0', /Standard_General_D4_v1/u);
    await shoot(page, 'trino-dedie');
    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/graal-admin\/sql\/(?!new)[^/]+$/u);
    expect(posted).toEqual([
      {
        name: 'conso-sql',
        type: 'managed',
        infrastructure_id: 'inf_entrepots_prives',
        options: { type: 'trino', instance_type: 'Standard_General_D4_v1' },
      },
    ]);
    await expect(page.getByTestId('warehouse-detail')).toContainText('conso-sql');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('supprimer sans cocher la case garde le volume (pas de purge)', async ({ page }) => {
    const watch = watchConsole(page);
    const deleted: string[] = [];
    page.on('request', (request) => {
      const url = new URL(request.url());
      if (request.method() === 'DELETE') deleted.push(`${url.pathname}${url.search}`);
    });
    await signIn(page, ADMIN, `/${ADMIN}/sql/dwh_pg_geree`);
    await expect(page.getByTestId('warehouse-address')).toHaveText(
      'dw-5f1c0a9e2b7d.graal-entrepots.svc:5432',
    );
    await page.getByTestId('warehouse-delete').click();
    const confirm = page.getByTestId('warehouse-delete-dialog-confirm');
    await expect(confirm).toBeEnabled();
    await expect(confirm).toHaveText('Supprimer');
    await confirm.click();
    await atPath(page, `/${ADMIN}/sql`);
    expect(deleted).toEqual(['/api/v1/datawarehouses/dwh_pg_geree']);
    await expect(page.getByText('Entrepôt « referentiel-pg » supprimé ; volume conservé.')).toBeVisible();
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('refus du serveur : 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED dit par son code', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/sql/new`);
    await startManaged(page, 'analytics-pg');
    // Le namespace des runs : seul le serveur sait le refuser.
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
    await shoot(page, 'refus-infrastructure');
    expect(watch.errors).toEqual([]);
    // La seule réponse en échec est le 400 voulu.
    expect(watch.resources).toHaveLength(1);
    expect(watch.resources[0]).toContain('400');
  });

  test('installation sans bases gérées : 501 feature_disabled, « fonction indisponible », sans rouge', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.managed-databases-off', '1'));
    const watch = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/sql/new`);
    await startManaged(page, 'analytics-pg');
    await choose(page, 'infrastructure', /entrepots-prives/u);
    await page.locator('#field-database').fill('analytics');
    await page.locator('#field-database').blur();
    await page.getByTestId('warehouse-form-submit').click();
    const banner = page.getByTestId('warehouse-form-error');
    await expect(banner).toHaveAttribute('data-kind', 'unavailable');
    await expect(banner).toContainText('Fonction indisponible');
    await shoot(page, 'fonction-indisponible');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toHaveLength(1);
    expect(watch.resources[0]).toContain('501');
  });
});
