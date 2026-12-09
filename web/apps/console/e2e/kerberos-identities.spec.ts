// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des identités Kerberos d'un projet (ADR 0114, lot K2 ; PR 4 du plan K2/K3) :
 * `/$tenant/projects/$projectId/kerberos-identities` (liste : nom, principal, realm, source, kvno, expiration
 * « expire bientôt » / « expirée »), création PAR SOURCE (keytab, Secret du cluster — keytab et jetons de délégation,
 * servis depuis le lot K3 (#954), refus nommés —, KDC géré), détail,
 * suppression refusée en 409 (une connexion la désigne), états nommés 501 / 403 ; puis, côté connexions : le sélecteur
 * « Identité Kerberos » d'une connexion HDFS et la conversion d'un métastore Hive de l'ANCIEN mode. Tout passe par
 * MSW (`kerberos-k2-handlers.ts`, `graal.mock.kerberos-k2`).
 *
 * Definition of done : aucune erreur de console (les 4xx/5xx VOULUS du mock comptés à part), captures `k2-*.png` et
 * `k3-*.png`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const NAV = 'Navigation principale';
const LIST = `/${TENANT}/projects/${PROJECT}/kerberos-identities`;
const CONNECTIONS = `/${TENANT}/projects/${PROJECT}/connections`;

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

function clean(watch: ReturnType<typeof watchConsole>, expected = 0) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toHaveLength(expected);
}

async function shoot(page: Page, name: string, overlay = false) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  if (!overlay) await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: !overlay });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function scenario(page: Page, values: Record<string, string>) {
  await page.addInitScript((entries) => {
    for (const [key, value] of Object.entries(entries)) sessionStorage.setItem(key, value);
  }, values);
}

async function choose(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

const DEMO = { 'graal.mock.kerberos': 'demo', 'graal.mock.kerberos-k2': 'demo' };

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('Kerberos : identités d’un projet (ADR 0114, lot K2)', () => {
  test('liste : realm, source, kvno, « expire bientôt » et « expirée » ; entrée de navigation du projet', async ({
    page,
  }) => {
    await scenario(page, DEMO);
    const watch = watchConsole(page);
    await signIn(page, LIST);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Identités Kerberos', exact: true })).toHaveAttribute(
      'href',
      LIST,
    );

    const list = page.getByTestId('kerberos-identities-list');
    const row = (name: string) => list.getByRole('row').filter({ hasText: name });
    await expect(row('svc-graal')).toContainText('svc-graal@AD.ENERGIE.FR');
    await expect(row('svc-graal')).toContainText('AD.ENERGIE.FR');
    await expect(row('svc-graal')).toContainText('Keytab');
    await expect(row('svc-graal').locator('[data-expiry="soon"]')).toContainText('Expire bientôt');
    await expect(row('svc-batch')).toContainText('Mot de passe');
    await expect(row('svc-batch').locator('[data-expiry="expired"]')).toContainText('Expirée');
    await expect(row('lac-ingest')).toContainText('LAC.INTERNAL');
    await expect(row('lac-ingest').locator('[data-expiry="ok"]')).toHaveCount(1);
    await shoot(page, 'k2-identites-liste');

    // Détail : la connexion qui la désigne, puis la suppression refusée (409 traduit).
    await row('svc-graal').getByRole('link', { name: 'svc-graal' }).first().click();
    await page.waitForURL((url) => url.pathname === `${LIST}/kid_svc_graal`);
    const summary = page.getByTestId('identity-summary');
    await expect(summary).toContainText('KRB_SVC_GRAAL_KEYTAB');
    await expect(summary).toContainText('aes256-cts-hmac-sha1-96');
    await expect(page.getByTestId('identity-used-by')).toContainText('hdfs-ad');
    await shoot(page, 'k2-identite-detail');
    await page.getByTestId('identity-delete').click();
    await page.getByTestId('identity-delete-dialog-confirm').click();
    await expect(
      page.getByText('Une connexion désigne encore cette identité : changez son mode Kerberos d’abord.'),
    ).toBeVisible();
    clean(watch, 1);
  });

  test('créer par source : keytab (secret étiqueté), Secret du cluster (refus nommés puis 201), KDC géré', async ({
    page,
  }) => {
    await scenario(page, DEMO);
    const watch = watchConsole(page);
    await signIn(page, LIST);
    await page.getByTestId('resource-list-primary-action').click();
    await page.waitForURL((url) => url.pathname === `${LIST}/new`);

    // Keytab : le principal doit être du realm choisi (refus avant l'envoi), le secret porte le label keytab.
    await expect(page.getByTestId('identity-source-keytab')).toHaveAttribute('data-state', 'on');
    await page.locator('#field-name').fill('svc-ingest');
    await choose(page, 'realm', 'AD.ENERGIE.FR');
    await page.locator('#field-principal').fill('svc-ingest@LAC.INTERNAL');
    await page.locator('#field-secret').click();
    // Seuls les secrets du projet ÉTIQUETÉS keytab : ni le mot de passe, ni les secrets de connexion.
    await expect(page.getByRole('option')).toHaveCount(3);
    await page.getByRole('option', { name: 'KRB_SVC_GRAAL_KEYTAB', exact: true }).click();
    await page.getByTestId('identity-form-submit').click();
    await expect(
      page.getByText('Le principal doit finir par @AD.ENERGIE.FR, le realm choisi.'),
    ).toBeVisible();
    await page.locator('#field-principal').fill('svc-ingest@AD.ENERGIE.FR');
    await page.locator('#field-expiresAt').fill('2027-06-30');
    await shoot(page, 'k2-identite-creer-keytab');
    await page.getByTestId('identity-form-submit').click();
    await expect(page.getByText('Identité svc-ingest créée')).toBeVisible();
    await page.waitForURL((url) => url.pathname.startsWith(`${LIST}/kid_`));
    await expect(page.getByTestId('identity-summary')).toContainText('svc-ingest@AD.ENERGIE.FR');

    // Secret du cluster (lot K3, servi) : le guide côté cluster, puis les refus — avant l'envoi, puis du serveur.
    await page.getByRole('link', { name: 'Identités Kerberos' }).first().click();
    await page.getByTestId('resource-list-primary-action').click();
    await page.getByTestId('identity-source-cluster-secret').click();
    const guide = page.getByTestId('identity-cluster-guide');
    await guide.locator('summary').click();
    await expect(guide).toContainText('N’y mettez QUE les keytabs et jetons destinés à graal');
    await expect(guide).toContainText('kubectl -n <namespace> create secret generic svc-graal-keytab');
    // Infrastructures : la partagée est écartée et nommée ; une non fiable est proposée (rien ne part de graal).
    const infrastructureHelp = page.getByTestId('identity-form').getByText('Non proposées : graal-run');
    await expect(infrastructureHelp).toContainText('graal-run (partagée entre organisations)');
    await page.locator('#field-name').fill('svc-cluster');
    await choose(page, 'realm', 'AD.ENERGIE.FR');
    await page.locator('#field-principal').fill('svc-cluster@AD.ENERGIE.FR');
    await choose(page, 'infrastructure', 'prive-runs — namespace graal-run');
    // Un nom que graal crée : refusé AVANT l'envoi.
    await page.locator('#field-secretName').fill('svc-cluster-run-credentials');
    await page.locator('#field-secretKey').fill('svc-cluster.keytab');
    await page.locator('#field-kvno').fill('3');
    await page.getByTestId('identity-form-submit').click();
    await expect(page.locator('#field-secretName-error')).toContainText('C’est un nom que graal crée');
    await page.locator('#field-secretName').fill('svc-cluster-keytab');
    // La capture attend la fin du toast de la création précédente.
    await expect(page.getByText('Identité svc-ingest créée')).toHaveCount(0, { timeout: 10_000 });
    await shoot(page, 'k3-identite-secret-cluster-guide');
    // Le namespace des runs : seul le serveur le sait — refus NOMMÉ, sous le champ.
    await page.getByTestId('identity-form-submit').click();
    await expect(page.locator('#field-infrastructure-error')).toContainText(
      'Le namespace de cette infrastructure est celui des runs de la plateforme',
    );
    await expect(page.getByTestId('identity-form-error')).toContainText('celui des runs de la plateforme');
    await shoot(page, 'k3-identite-refus-namespace-runs');
    // Sans /infrastructure/edit sur l'infrastructure : 403 traduit, sous le champ.
    await choose(page, 'infrastructure', 'cluster-lecture — namespace equipe-lecture (non fiable)');
    await page.getByTestId('identity-form-submit').click();
    await expect(page.locator('#field-infrastructure-error')).toContainText(
      'Il vous faut le droit de modifier cette infrastructure (/infrastructure/edit)',
    );
    await expect(page.getByText('You need')).toHaveCount(0);
    // Le cluster du client : 201, kvno DÉCLARÉ.
    await choose(page, 'infrastructure', 'cluster-client — namespace equipe-client (non fiable)');
    await shoot(page, 'k3-identite-creer-secret-cluster');
    await page.getByTestId('identity-form-submit').click();
    await expect(page.getByText('Identité svc-cluster créée')).toBeVisible();
    await page.waitForURL((url) => url.pathname.startsWith(`${LIST}/kid_`));
    const clusterSummary = page.getByTestId('identity-summary');
    await expect(clusterSummary).toContainText('svc-cluster-keytab / svc-cluster.keytab');
    await expect(clusterSummary).toContainText('cluster-client');
    await expect(page.getByTestId('identity-kvno-declared')).toHaveText('déclaré, non vérifié');
    await expect(page.getByText('Identité svc-cluster créée')).toHaveCount(0, { timeout: 10_000 });
    await shoot(page, 'k3-identite-secret-cluster-detail');

    // KDC géré : le principal attribué est montré avant l'envoi.
    await page.getByRole('link', { name: 'Identités Kerberos' }).first().click();
    await page.getByTestId('resource-list-primary-action').click();
    await page.getByTestId('identity-source-managed').click();
    await expect(page.getByTestId('identity-managed-principal')).toContainText(
      `run/${PROJECT}@ENERGIE-DEMO.GRAAL`,
    );
    await page.locator('#field-name').fill('run-projet');
    await shoot(page, 'k2-identite-creer-kdc-gere');
    await page.getByTestId('identity-form-submit').click();
    await expect(page.getByText('Identité run-projet créée')).toBeVisible();
    await expect(page.getByTestId('identity-summary')).toContainText(`run/${PROJECT}@ENERGIE-DEMO.GRAAL`);
    // Deux refus VOULUS du serveur : le namespace des runs (400) et le droit sur l'infrastructure (403).
    clean(watch, 2);
  });

  test('jetons de délégation : kvno absent, principal « déclaré, non vérifié », une connexion HDFS seulement', async ({
    page,
  }) => {
    await scenario(page, DEMO);
    const watch = watchConsole(page);
    await signIn(page, LIST);
    await page.getByTestId('resource-list-primary-action').click();
    await page.getByTestId('identity-source-cluster-secret').click();
    await page.locator('#field-name').fill('svc-jetons');
    await choose(page, 'realm', 'AD.ENERGIE.FR');
    await page.locator('#field-principal').fill('svc-graal@AD.ENERGIE.FR');
    await choose(page, 'infrastructure', 'cluster-client — namespace equipe-client (non fiable)');
    await expect(page.locator('#field-kvno')).toHaveCount(1);
    await choose(page, 'content', 'Jetons de délégation (HDFS seul)');
    // Des jetons n'ont pas de kvno : le champ disparaît.
    await expect(page.locator('#field-kvno')).toHaveCount(0);
    await page.locator('#field-secretName').fill('svc-graal-tokens');
    await page.locator('#field-secretKey').fill('tokens');
    await shoot(page, 'k3-identite-creer-jetons');
    await page.getByTestId('identity-form-submit').click();
    await expect(page.getByText('Identité svc-jetons créée')).toBeVisible();
    await page.waitForURL((url) => url.pathname.startsWith(`${LIST}/kid_`));
    const summary = page.getByTestId('identity-summary');
    await expect(summary).toContainText('Jetons de délégation (HDFS seul)');
    await expect(page.getByTestId('identity-principal-declared')).toHaveText('déclaré, non vérifié');
    await expect(page.getByTestId('identity-kvno-declared')).toHaveCount(0);
    await expect(page.getByText('Identité svc-jetons créée')).toHaveCount(0, { timeout: 10_000 });
    await shoot(page, 'k3-identite-jetons-detail');

    // Une connexion Hive ne peut pas désigner des jetons de délégation : refus avant l'envoi (le serveur dirait 400).
    const nav = page.getByRole('navigation', { name: NAV });
    await nav.getByRole('link', { name: 'Connexions de données', exact: true }).click();
    await page.getByTestId('resource-list-primary-action').click();
    await page.waitForURL((url) => url.pathname === `${CONNECTIONS}/new`);
    await choose(page, 'type', 'Métastore Hive');
    await page.locator('#field-name').fill('hive-jetons');
    await page.locator('#field-host').fill('hms.ad.energie.fr');
    await choose(
      page,
      'kerberosIdentity',
      'svc-jetons — svc-graal@AD.ENERGIE.FR (jetons de délégation, HDFS seul)',
    );
    await page.getByTestId('connection-form-submit').click();
    await expect(page.locator('#field-kerberosIdentity-error')).toContainText(
      'Cette identité porte des jetons de délégation Hadoop : elle ne sert qu’une connexion HDFS.',
    );
    await shoot(page, 'k3-connexion-jetons-hdfs-seul');
    // La même identité sur une connexion HDFS : créée.
    await choose(page, 'type', 'HDFS');
    await page.locator('#field-name').fill('hdfs-jetons');
    await page.locator('#field-host').fill('namenode.ad.energie.fr');
    await choose(
      page,
      'kerberosIdentity',
      'svc-jetons — svc-graal@AD.ENERGIE.FR (jetons de délégation, HDFS seul)',
    );
    await page.getByTestId('connection-form-submit').click();
    await expect(page.getByText('Connexion hdfs-jetons créée')).toBeVisible();
    clean(watch);
  });

  test('état nommé : 501 kerberos.identities (avant la PR 2)', async ({ page }) => {
    await scenario(page, { 'graal.mock.kerberos-k2': 'off' });
    const watch = watchConsole(page);
    await signIn(page, LIST);
    const state = page.getByTestId('identities-unavailable');
    await expect(state).toHaveAttribute('data-reason', 'identities');
    await expect(state).toContainText('Identités Kerberos non servies');
    await expect(state.getByRole('button', { name: 'Réessayer' })).toHaveCount(0);
    await shoot(page, 'k2-identites-501');
    clean(watch, 1);
  });

  test('403 : un membre sans droit sur le projet voit « accès refusé », jamais le texte du serveur', async ({
    page,
  }) => {
    await scenario(page, { 'graal.mock.kerberos-k2': 'identities-forbidden' });
    const watch = watchConsole(page);
    await signIn(page, LIST);
    await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
    await expect(page.getByText('You need')).toHaveCount(0);
    clean(watch, 1);
  });
});

test.describe('Kerberos : connexions et identités (ADR 0114, lot K2)', () => {
  test('nouvelle connexion HDFS : sélecteur « Identité Kerberos », ancien mode replié, lien de création', async ({
    page,
  }) => {
    await scenario(page, DEMO);
    const watch = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await choose(page, 'type', 'HDFS');
    await expect(page.locator('#field-kerberosPrincipal')).toHaveCount(0);
    await expect(page.getByTestId('kerberos-identity-create')).toHaveAttribute('href', `${LIST}/new`);
    await page.locator('#field-name').fill('hdfs-direction');
    await page.locator('#field-host').fill('namenode.ad.energie.fr');
    await choose(page, 'kerberosIdentity', 'svc-graal — svc-graal@AD.ENERGIE.FR');
    await page.locator('#field-kerberosServicePrincipal').fill('nn/_HOST@AD.ENERGIE.FR');
    // Une identité désignée : ni utilisateur, ni secret.
    await expect(page.locator('#field-username')).toHaveCount(0);
    await expect(page.locator('#field-secretMode')).toHaveCount(0);
    await shoot(page, 'k2-connexion-identite');
    await page.getByTestId('connection-form-submit').click();
    await expect(page.getByText('Connexion hdfs-direction créée')).toBeVisible();
    await expect(page.getByTestId('connection-kerberos-identity')).toContainText('svc-graal');
    clean(watch);
  });

  test('ancien mode : « Convertir » crée l’identité préremplie puis la connexion la désigne', async ({
    page,
  }) => {
    await scenario(page, DEMO);
    const watch = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_hive_ad`);
    const legacy = page.getByTestId('connection-kerberos-legacy');
    await expect(legacy).toContainText('Ancien mode');
    await expect(legacy).toContainText('svc-hive@AD.ENERGIE.FR');
    await page.getByTestId('connection-kerberos-convert').click();
    const dialog = page.getByTestId('connection-convert-dialog');
    await expect(dialog.getByTestId('connection-convert-plan')).toContainText(
      'Realm AD.ENERGIE.FR : déjà déclaré.',
    );
    await expect(dialog.locator('#field-name')).toHaveValue('hive-ad-kerberos');
    await shoot(page, 'k2-connexion-convertir', true);
    await dialog.getByTestId('connection-convert-form-submit').click();
    await expect(page.getByText('hive-ad désigne maintenant l’identité hive-ad-kerberos')).toBeVisible();
    await expect(page.getByTestId('connection-kerberos-identity')).toContainText('hive-ad-kerberos');
    await expect(page.getByTestId('connection-kerberos-legacy')).toHaveCount(0);
    clean(watch);
  });
});
