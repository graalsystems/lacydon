// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des écarts avec la console Angular comblés le 2026-10-23 (`feat/console-ecarts-legacy`) :
 * réglages et métriques d'un projet, gestes sur les entrepôts et les buckets (dont « Nouveau
 * dossier »), définition d'un endpoint, préférences.
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console** et laisse
 * une capture `ecarts-*.png` dans `docs/porting/captures/`. Tout passe par MSW. L'état du mock vit
 * dans la page : après un geste qui le modifie, on revient par l'application, jamais par `page.goto`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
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

/** Aucune erreur de console, aucune ressource en échec. */
function clean(watch: ReturnType<typeof watchConsole>) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toEqual([]);
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/ecarts-${name}.png`, animations: 'disabled' });
}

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

const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

/** Un dialogue Radix qui se ferme laisse son voile le temps de l'animation : on attend qu'il parte. */
const overlayGone = (page: Page) => expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

/** Clés du champ `keyvalue` des étiquettes (une ligne par étiquette). */
const labelKeys = (page: Page) => page.getByTestId('keyvalue-labels').getByLabel('Clé', { exact: true });

/** Remplace les étiquettes du formulaire par `pairs`, ligne par ligne, comme un utilisateur. */
async function fillLabels(page: Page, pairs: [string, string][]) {
  const field = page.getByTestId('keyvalue-labels');
  const remove = field.getByRole('button', { name: 'Retirer l’entrée' });
  while ((await remove.count()) > 0) await remove.first().click();
  for (const [index, [key, value]] of pairs.entries()) {
    await field.getByRole('button', { name: 'Ajouter une entrée' }).click();
    await field.getByLabel('Clé', { exact: true }).nth(index).fill(key);
    await field.getByLabel('Valeur', { exact: true }).nth(index).fill(value);
  }
}

test.describe('projet', () => {
  test('réglages : la vue d’ensemble y mène, la définition part en JSON Patch', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    await page.getByTestId('overview-settings').click();
    await atPath(page, `${PROJECT}/settings`);
    const form = page.getByTestId('project-settings-form');
    await expect(page.locator('#field-name')).toHaveValue('conso-energie');
    await page.locator('#field-description').fill('Consommation électrique régionale, prévisions J+1.');
    await fillLabels(page, [
      ['domaine', 'energie'],
      ['criticite', 'haute'],
      ['equipe', 'prevision'],
    ]);
    await form.getByTestId('project-settings-form-submit').click();
    await expect(page.getByText('Projet enregistré.')).toBeVisible();
    await expect(labelKeys(page)).toHaveCount(3);
    await expect(labelKeys(page).nth(2)).toHaveValue('equipe');
    // Une clé d'étiquette invalide est refusée avant tout envoi.
    await labelKeys(page).nth(2).fill('clé invalide');
    await labelKeys(page).nth(2).blur();
    await expect(form).toContainText('Clé d’étiquette invalide');
    await fillLabels(page, [['domaine', 'energie']]);
    await expect(page.getByTestId('project-danger')).toBeVisible();
    await shoot(page, 'projet-reglages');
    clean(watch);
  });

  test('suppression : confirmation explicite, retour à la liste, le projet n’y est plus', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/projects/prj_bac_a_sable/settings`);
    await page.getByTestId('project-delete').click();
    const dialog = page.getByTestId('project-delete-dialog');
    await expect(dialog).toContainText('bac-a-sable');
    await shoot(page, 'projet-suppression');
    await dialog.getByTestId('project-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/projects`);
    await expect(page.getByText('Projet « bac-a-sable » supprimé.')).toBeVisible();
    await expect(page.getByRole('row', { name: /bac-a-sable/u })).toHaveCount(0);
    await expect(page.getByRole('row', { name: /conso-energie/u })).toHaveCount(1);
    clean(watch);
  });

  test('métriques : séries CPU et mémoire, période dans l’URL', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    await page.getByTestId('overview-metrics').click();
    await atPath(page, `${PROJECT}/metrics`);
    const panel = page.getByTestId('usage-panel');
    await expect(panel.getByTestId('run-metric')).toHaveCount(2);
    await page.getByTestId('project-metrics-window-week').click();
    await page.waitForURL((url) => url.searchParams.get('window') === 'week');
    await expect(page.getByTestId('project-metrics-window-week')).toHaveAttribute('data-state', 'on');
    await expect(panel.locator('svg[role="img"]')).toHaveCount(2);
    await shoot(page, 'projet-metriques');
    clean(watch);
  });
});

test.describe('entrepôts SQL', () => {
  test('déclarer une base PostgreSQL, la renommer, la supprimer', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/sql`);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `/${TENANT}/sql/new`);
    await page.locator('#field-name').fill('referentiel-postes');
    await choose(page, 'engine', 'PostgreSQL');
    // Base existante : l'hébergement par défaut (ADR 0100 ajoute « Géré par graal »).
    await expect(page.locator('#field-hosting')).toContainText('Base existante');
    await page.locator('#field-host').fill('pg.interne.example');
    await page.locator('#field-database').fill('referentiel');
    await page.locator('#field-username').fill('lecteur');
    await page.locator('#field-password').fill('valeur-factice');
    await choose(page, 'sslMode', 'Chiffré et certificat vérifié');
    await page.locator('#field-description').fill('Référentiel des postes sources.');
    await page.locator('#field-description').blur();
    await expect(page.locator('#field-password')).toHaveAttribute('type', 'password');
    await shoot(page, 'entrepot-nouveau');
    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/energie-demo\/sql\/(?!new)[^/]+$/u);
    await expect(page.getByTestId('warehouse-summary')).toContainText('PostgreSQL');
    await page.getByTestId('tab-definition').click();
    await page.locator('#field-name').fill('referentiel-postes-sources');
    await fillLabels(page, [['domaine', 'reseau']]);
    await page.getByTestId('warehouse-definition-submit').click();
    await expect(page.getByText('Entrepôt enregistré.')).toBeVisible();
    await expect(page.getByTestId('warehouse-detail')).toContainText('referentiel-postes-sources');
    await shoot(page, 'entrepot-definition');
    await page.getByTestId('warehouse-delete').click();
    await page.getByTestId('warehouse-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/sql`);
    await expect(page.getByTestId('warehouses-list')).not.toContainText('referentiel-postes-sources');
    await expect(page.getByTestId('warehouses-list')).toContainText('trino-conso');
    clean(watch);
  });
});

test.describe('buckets', () => {
  test('déclarer un bucket S3, y créer un dossier, le modifier, le supprimer', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets`);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `/${TENANT}/buckets/new`);
    await page.locator('#field-name').fill('mesures-brutes');
    await page.locator('#field-path').fill('s3://mesures-brutes');
    await page.locator('#field-endpoint').fill('https://s3.fr-par.example.com');
    await page.locator('#field-region').fill('fr-par');
    await page.locator('#field-accessKey').fill('cle-factice');
    await page.locator('#field-secretKey').fill('valeur-factice');
    await fillLabels(page, [['domaine', 'reseau']]);
    await expect(page.locator('#field-secretKey')).toHaveAttribute('type', 'password');
    await shoot(page, 'bucket-nouveau');
    await page.getByTestId('bucket-form-submit').click();
    await atPath(page, /^\/energie-demo\/buckets\/(?!new)[^/]+$/u);
    await expect(page.getByTestId('bucket-files')).toBeVisible();

    // Nouveau dossier : un fichier vide `keep` sous `archives/`, comme le legacy.
    await page.getByTestId('bucket-new-folder').click();
    await page.getByTestId('bucket-folder-dialog').locator('#field-name').fill('archives');
    await shoot(page, 'bucket-dossier');
    await page.getByTestId('bucket-folder-form-submit').click();
    await overlayGone(page);
    await expect(page.getByText('Dossier /archives/ créé.')).toBeVisible();
    await page.getByTestId('bucket-files').getByRole('link', { name: 'archives/' }).click();
    await expect(page.getByTestId('bucket-files')).toContainText('keep');
    await page.getByTestId('bucket-breadcrumb-root').click();

    await page.getByTestId('tab-definition').click();
    await page.locator('#field-endpoint').fill('https://s3.gra.example.com');
    await page.getByTestId('bucket-definition-submit').click();
    await expect(page.getByText('Bucket enregistré.')).toBeVisible();
    await shoot(page, 'bucket-definition');
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('bucket-summary')).toContainText('https://s3.gra.example.com');

    await page.getByTestId('bucket-delete').click();
    await page.getByTestId('bucket-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/buckets`);
    await expect(page.getByTestId('buckets-list')).not.toContainText('mesures-brutes');
    clean(watch);
  });

  test('déclarer un conteneur Azure Blob (clé du compte ou principal de service), l’ouvrir, le supprimer', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets/new`);
    await page.locator('#field-name').fill('mesures-azure');
    await page.locator('#field-type').click();
    await page.getByRole('option', { name: 'Azure Blob Storage' }).click();
    // Les champs S3 disparaissent, ceux d'Azure apparaissent.
    await expect(page.locator('#field-accessKey')).toHaveCount(0);
    await page
      .locator('#field-azurePath')
      .fill('https://compteexemple.blob.core.windows.net/graal-preuve/mesures');

    // Principal de service : tenant, client, secret masqué.
    await page.locator('#field-azureAuth').click();
    await page.getByRole('option', { name: 'Principal de service Entra ID' }).click();
    await expect(page.locator('#field-accountKey')).toHaveCount(0);
    await page.locator('#field-tenantId').fill('00000000-0000-0000-0000-000000000000');
    await page.locator('#field-clientId').fill('00000000-0000-0000-0000-000000000001');
    await page.locator('#field-clientSecret').fill('valeur-factice');
    await expect(page.locator('#field-clientSecret')).toHaveAttribute('type', 'password');
    await shoot(page, 'bucket-azure-principal');

    // Clé du compte : un seul champ secret.
    await page.locator('#field-azureAuth').click();
    await page.getByRole('option', { name: 'Clé du compte de stockage' }).click();
    await expect(page.locator('#field-tenantId')).toHaveCount(0);
    await page.locator('#field-accountKey').fill('cle-factice');
    await expect(page.locator('#field-accountKey')).toHaveAttribute('type', 'password');
    await shoot(page, 'bucket-azure-nouveau');
    await page.getByTestId('bucket-form-submit').click();
    await atPath(page, /^\/energie-demo\/buckets\/(?!new)[^/]+$/u);
    await expect(page.getByTestId('bucket-files')).toBeVisible();
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('bucket-summary')).toContainText('compteexemple.blob.core.windows.net');

    await page.getByTestId('bucket-delete').click();
    await page.getByTestId('bucket-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/buckets`);
    await expect(page.getByTestId('buckets-list')).not.toContainText('mesures-azure');
    clean(watch);
  });
});

test('endpoint : répliques et description dans l’onglet Définition (la version servie ne change pas)', async ({
  page,
}) => {
  const watch = watchConsole(page);
  await signIn(page, `${PROJECT}/endpoints/ept_prevision_conso`);
  await page.getByTestId('tab-definition').click();
  await page.locator('#field-replicas').fill('2');
  await page.locator('#field-description').fill('Prévision J+1, deux répliques pour la pointe.');
  await page.getByTestId('endpoint-definition-submit').click();
  await page.getByTestId('tab-summary').click();
  await expect(page.getByTestId('endpoint-summary')).toContainText('2');
  await page.getByTestId('tab-definition').click();
  await expect(page.locator('#field-replicas')).toHaveValue('2');
  await shoot(page, 'endpoint-definition');
  clean(watch);
});

test('préférences : le menu utilisateur y mène ; mode et langue appliqués aussitôt', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, PROJECT);
  await page.getByRole('button', { name: 'Menu utilisateur' }).click();
  await page.getByTestId('user-menu-preferences').click();
  await atPath(page, `/${TENANT}/preferences`);
  await page.getByTestId('preferences-theme-light').click();
  await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
  await shoot(page, 'preferences');
  await page.getByTestId('preferences-language-en').click();
  await expect(page.getByRole('heading', { name: 'Preferences', level: 1 })).toBeVisible();
  await page.reload();
  await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
  await expect(page.getByRole('heading', { name: 'Preferences', level: 1 })).toBeVisible();
  clean(watch);
});
