// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **console L0** (revue du 27/09, §1 « Console », C11 côté front, C20) :
 * projet dans l'URL, tenant vide, bouton « Exécuter » avec son infrastructure, onglets du détail
 * de run, « Copier en tant que… », palette ⌘K.
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console**, et
 * laisse une capture `l0-*.png` dans `docs/design/routes/`. Tout passe par MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const PROJECT_HOME = `/${TENANT}/projects/${PROJECT}`;

function watchConsole(page: Page, allowResourceErrors = false): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (allowResourceErrors && message.text().startsWith('Failed to load resource')) return;
    errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** Connexion au tenant `tenant` ; `landing` = l'URL où l'on doit arriver (après redirection). */
async function signIn(
  page: Page,
  target: string,
  { tenant = TENANT, landing }: { tenant?: string; landing?: RegExp } = {},
) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  // Les routes de détail ajoutent l'onglet par défaut (`?tab=…`) : on compare le début de l'URL.
  await page.waitForURL(landing ?? ((url) => `${url.pathname}${url.search}`.startsWith(target)));
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

const sidebar = (page: Page) => page.getByRole('navigation', { name: 'Navigation principale' });

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('projet dans l’URL', () => {
  test('/$tenant/overview redirige vers le projet, nommé par le sélecteur', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/overview`, { landing: new RegExp(`${PROJECT_HOME}$`) });
    await expect(page.getByTestId('project-overview')).toBeVisible();
    await expect(page.getByTestId('project-switcher')).toContainText('conso-energie');
    await shoot(page, 'l0-projet-dans-url');
    expect(errors).toEqual([]);
  });

  test('le sélecteur change de projet en gardant la section, et le projet est retenu', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.getByTestId('project-switcher').click();
    await expect(page.getByRole('menu')).toBeVisible();
    await shoot(page, 'l0-selecteur-projet');
    await page.getByRole('menuitem', { name: 'meteo-references' }).click();
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo/jobs$`));
    await expect(page.getByTestId('project-switcher')).toContainText('meteo-references');

    // Le dernier projet ouvert est celui vers lequel les entrées hors projet renvoient.
    await page.goto(`/${TENANT}/overview`);
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo$`));
    expect(errors).toEqual([]);
  });

  test('vue d’ensemble, jobs et workflows sont des liens routés vers le projet courant', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, PROJECT_HOME);
    for (const [name, href] of [
      ['Vue d’ensemble', PROJECT_HOME],
      ['Jobs', `${PROJECT_HOME}/jobs`],
      ['Workflows', `${PROJECT_HOME}/workflows`],
    ] as const) {
      await expect(sidebar(page).getByRole('link', { name, exact: true })).toHaveAttribute('href', href);
    }
    await sidebar(page).getByRole('link', { name: 'Workflows', exact: true }).click();
    await page.waitForURL(`**${PROJECT_HOME}/workflows`);
    await expect(page.getByTestId('workflows-list')).toBeVisible();
    expect(errors).toEqual([]);
  });

  test('/$tenant/jobs et /$tenant/workflows redirigent vers le projet', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/jobs`, { landing: new RegExp(`${PROJECT_HOME}/jobs$`) });
    await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible();
    await page.goto(`/${TENANT}/workflows`);
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/workflows$`));
    expect(errors).toEqual([]);
  });

  test('l’ancienne adresse d’un run redirige vers celle du projet', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, PROJECT_HOME);
    await page.goto(`/${TENANT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`);
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`));
    await expect(page.getByRole('heading', { name: /Run #/ })).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test.describe('tenant vide', () => {
  test('un tenant sans projet montre un état vide, plus un squelette sans fin', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, '/collectivite-nord/overview', { tenant: 'collectivite-nord' });
    await expect(page.getByTestId('tenant-empty')).toBeVisible();
    await expect(page.getByTestId('resource-loading')).toHaveCount(0);
    await expect(page.getByText('Aucun projet dans cette organisation')).toBeVisible();
    await shoot(page, 'l0-tenant-vide');

    // Même état depuis les jobs, et l'action mène à la création d'un projet.
    await page.goto('/collectivite-nord/jobs');
    await expect(page.getByTestId('tenant-empty')).toBeVisible();
    await page.getByTestId('tenant-empty-new-project').click();
    await page.waitForURL('**/collectivite-nord/projects/new');
    expect(errors).toEqual([]);
  });
});

const RUN_URL = `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`;

test.describe('bouton « Exécuter » : l’infrastructure du tenant', () => {
  test('une seule infrastructure : le run part sans question, avec elle', async ({ page }) => {
    const errors = watchConsole(page);
    const posted: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && /\/jobs\/[^/]+\/runs$/u.test(new URL(request.url()).pathname))
        posted.push(request.postDataJSON());
    });
    await signIn(page, `${PROJECT_HOME}/jobs/job_1a7e`);
    await page.getByTestId('job-run-now').click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_1a7e/runs/run_.+`));
    await expect(page.getByTestId('run-launch-dialog')).toHaveCount(0);
    expect(posted).toEqual([{ infrastructure_id: 'inf_graal_run' }]);
    expect(errors).toEqual([]);
  });

  test('plusieurs infrastructures : un dialogue demande laquelle', async ({ page }) => {
    const errors = watchConsole(page);
    const posted: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && /\/jobs\/[^/]+\/runs$/u.test(new URL(request.url()).pathname))
        posted.push(request.postDataJSON());
    });
    await signIn(page, `/graal-admin/projects/${PROJECT}/jobs/job_1a7e`, { tenant: 'graal-admin' });
    await page.getByTestId('job-run-now').click();
    await expect(page.getByTestId('run-launch-dialog')).toBeVisible();
    await expect(page.getByRole('heading', { name: 'Choisir l’infrastructure d’exécution' })).toBeVisible();
    await page.locator('#field-infrastructureId').click();
    await page.getByRole('option', { name: /graal-run-gpu/u }).click();
    await shoot(page, 'l0-executer-choix-infrastructure');
    await page.getByTestId('run-launch-form-submit').click();
    await page.waitForURL(new RegExp(`/graal-admin/projects/${PROJECT}/jobs/job_1a7e/runs/run_.+`));
    expect(posted).toEqual([{ infrastructure_id: 'inf_graal_run_gpu' }]);
    expect(errors).toEqual([]);
  });
});

test.describe('détail de run : onglets branchés sur le contrat', () => {
  test('Logs, Événements, Métriques, Fichiers, Paramètres — chacun a un contenu', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, RUN_URL);
    await expect(page.getByRole('heading', { name: /Run #1284/u })).toBeVisible();
    await expect(page.getByRole('log', { name: 'Journal du run' })).toBeVisible();
    await shoot(page, 'l0-run-logs');

    await page.getByTestId('tab-events').click();
    await expect(page).toHaveURL(/tab=events/u);
    await expect(page.getByTestId('run-events').getByRole('row')).toHaveCount(3); // en-tête + 2
    await shoot(page, 'l0-run-evenements');

    await page.getByTestId('tab-metrics').click();
    await expect(page.getByTestId('run-metric')).toHaveCount(2); // cpu, mémoire depuis le lot L03 (#75)
    await shoot(page, 'l0-run-metriques');

    await page.getByTestId('tab-files').click();
    await expect(
      page.getByText('curated/conso_temperature/year=2024/part-00000-8f2c.snappy.parquet'),
    ).toBeVisible();
    await shoot(page, 'l0-run-fichiers');
    const download = page.waitForEvent('download');
    await page.getByRole('button', { name: /Télécharger curated\/conso_temperature\/year=2024/u }).click();
    expect((await download).suggestedFilename()).toBe('part-00000-8f2c.snappy.parquet');

    await page.getByTestId('tab-parameters').click();
    await expect(page.getByTestId('run-parameters')).toContainText('run_01J8Z6K4Q2');
    await shoot(page, 'l0-run-parametres');
    expect(errors).toEqual([]);
  });

  test('un onglet ouvert par l’URL s’affiche directement', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, RUN_URL);
    await page.goto(`${RUN_URL}?tab=files`);
    await expect(page.getByTestId('run-files')).toBeVisible();
    expect(errors).toEqual([]);
  });

  test('Annuler arrête le run ; Relancer crée un nouveau run', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, RUN_URL);
    await expect(page.getByTestId('run-detail')).toContainText('En cours');
    await page.getByTestId('run-cancel').click();
    await expect(page.getByTestId('run-detail')).toContainText('Annulé');
    await expect(page.getByTestId('run-cancel')).toBeDisabled();

    await page.getByTestId('run-rerun').click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_8f2c/runs/run_(?!01J8Z6K4Q2).+`));
    await expect(page.getByRole('heading', { name: /Run #/u })).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test.describe('« Copier en tant que… »', () => {
  test('curl et MCP seulement, justes : route /api/v1, tenant courant, job_id + run_id', async ({
    page,
    context,
  }) => {
    const errors = watchConsole(page);
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    await signIn(page, RUN_URL);
    await page.getByTestId('run-copy-as').click();
    const items = page.getByRole('menuitem');
    await expect(items).toHaveText(['Commande curl', 'Appel d’outil MCP']);
    await shoot(page, 'l0-run-copier');

    await items.filter({ hasText: 'Commande curl' }).click();
    const curl = await page.evaluate(() => navigator.clipboard.readText());
    const origin = new URL(page.url()).origin;
    expect(curl).toContain(`"${origin}/api/v1/jobs/job_8f2c/runs/run_01J8Z6K4Q2/logs"`);
    expect(curl).toContain(`-H "X-Tenant: ${TENANT}"`);
    expect(curl).not.toContain('api.graal.systems');

    await page.getByTestId('run-copy-as').click();
    await page.getByRole('menuitem', { name: 'Appel d’outil MCP' }).click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(
      'get_run_logs({"job_id":"job_8f2c","run_id":"run_01J8Z6K4Q2"})',
    );
    expect(errors).toEqual([]);
  });
});

test.describe('palette ⌘K', () => {
  test('chaque entrée mène à une vraie route ; les écrans absents n’y figurent pas', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, PROJECT_HOME);
    await page.keyboard.press('Control+k');
    const palette = page.getByRole('dialog');
    await expect(palette).toBeVisible();
    // Lot L5 : toutes les entrées de la navigation ont un écran — la palette les liste TOUTES.
    // 2026-11-04 : dans l'ordre de la barre latérale, celles du projet ouvert d'abord, puis l'organisation.
    await expect(palette.getByText('Projet · conso-energie', { exact: true })).toBeVisible();
    await expect(palette.getByTestId(/^palette-nav-/u)).toHaveText([
      // Le projet ouvert : sa vue d'ensemble, puis ce qu'il porte au contrat.
      'Vue d’ensemble',
      'Jobs',
      'Workflows',
      // Lot L06 : les déclencheurs du projet (orchestration).
      'Déclencheurs',
      // Lot L07 : connexions de données (sous le projet).
      'Connexions de données',
      // ADR 0114, lot K2 : les identités Kerberos du projet.
      'Identités Kerberos',
      // Lot L3 : expériences et endpoints (sous le projet).
      'Expériences',
      'Endpoints',
      // Lot L08 : IA et agents du projet.
      'Assistant documentaire',
      'Assistant de code',
      'Agents',
      'Clés de la passerelle',
      // L'organisation.
      'Tous les projets',
      'Activité',
      'Éditeur low-code',
      // Lot L4 : les librairies déposées pour les jobs.
      'Librairies',
      // Lot L2 : l'aire Données a ses écrans — ses trois entrées sont routées.
      'Buckets',
      'Catalogue',
      // Gouvernance du catalogue : le glossaire métier (cd6ae952).
      'Glossaire',
      // Lot L07 : le lignage (locataire).
      'Lignage',
      'Entrepôt SQL',
      // ADR 0120 : les magasins gérés non SQL.
      'Stockage',
      'Streams',
      // Lot L5 : espaces de travail, un type par entrée.
      'Jupyter',
      'VS Code',
      'RStudio',
      // Lot L02 : les sessions interactives (noyaux de notebook).
      'Sessions',
      // Lot L3 : le registre de modèles (locataire).
      'Modèles',
      // Lot L08 : passerelle et politiques, gardées par un droit du locataire, que Camille porte.
      'Passerelle LLM',
      'Politiques d’agents',
      // Lot L5 : exécution.
      'Infrastructures',
      'Types d’instance',
      'Moteurs de stockage',
      'Runtimes',
      'Appareils',
      'Bridges',
      // Lot L4 : membres de l'organisation, jetons et agents, secrets.
      'Membres',
      'Rôles et affectations',
      'Jetons et agents',
      'Secrets',
      'Coffre des secrets',
      // ADR 0114 (KG2e) : le KDC Kerberos géré du locataire.
      'Kerberos',
      'Pare-feu',
      // R2.4 : le journal d'audit des actions, puis les connexions (l'ancien « Audit »).
      'Journal d’audit',
      'Connexions',
      // F9.11 : la marque blanche du locataire.
      'Marque blanche',
      // F8.8 : le double facteur du locataire.
      'Double facteur',
      // Lot L5 : consommation et support.
      'Usage et coûts',
      'Quotas et capacité',
      'Support',
      // Lot L01 : la facturation ; ADR 0089 : les tarifs (tout membre) et l'abonnement au vCPU (self-hosted,
      // administrateur de la plateforme).
      'Tarifs',
      'Abonnement',
      'Factures',
      'Transactions',
      'Moyens de paiement',
    ]);
    // Lot L1 : « Créer un job » a désormais son écran (assistant jobs/new) — il est routé.
    await expect(palette.getByTestId('palette-new-job')).toHaveText('Créer un job');
    await shoot(page, 'l0-palette');

    await palette.getByTestId('palette-nav-workflows').click();
    await page.waitForURL(`**${PROJECT_HOME}/workflows`);
    await expect(page.getByRole('dialog')).toHaveCount(0);
    // Chaque route monte sa coquille : attendre l'écran avant le raccourci suivant.
    await expect(page.getByTestId('workflows-list')).toBeVisible();

    await page.keyboard.press('Control+k');
    await page
      .getByRole('dialog')
      .getByPlaceholder('Rechercher une ressource ou lancer une commande…')
      .fill('meteo');
    await page.getByRole('dialog').getByRole('option', { name: 'meteo-references' }).click();
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo/workflows$`));
    await expect(page.getByTestId('project-switcher')).toContainText('meteo-references');

    await page.keyboard.press('Control+k');
    await page.getByRole('dialog').getByTestId('palette-new-project').click();
    await page.waitForURL(`**/${TENANT}/projects/new`);
    expect(errors).toEqual([]);
  });
});

test.describe('liste des jobs du projet', () => {
  test('aucun geste inerte : « Voir les runs » et « Modifier » mènent au job, rien sans écran', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    // Lot L1 : « Nouveau job » est un LIEN vers l'assistant, plus un bouton inerte.
    await expect(page.getByRole('button', { name: 'Nouveau job' })).toHaveCount(0);
    await expect(page.getByRole('link', { name: 'Nouveau job' })).toHaveAttribute(
      'href',
      `${PROJECT_HOME}/jobs/new`,
    );
    await page.getByTestId('jobs-refresh').click();
    await page
      .getByRole('row', { name: /eco2mix-ingest/u })
      .getByRole('button', { name: 'Actions du job' })
      .click();
    await expect(page.getByRole('menuitem')).toHaveText([
      'Lancer maintenant',
      'Voir les runs',
      'Modifier',
      'Dupliquer', // lot L1 : l'assistant prérempli (`jobs/new?from=`)
    ]);
    await shoot(page, 'l0-jobs-actions');
    await page.getByRole('menuitem', { name: 'Voir les runs' }).click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_1a7e\\?tab=runs$`));
    await expect(page.getByTestId('job-runs')).toBeVisible();

    await page.goto(`${PROJECT_HOME}/jobs`);
    await page
      .getByRole('row', { name: /eco2mix-ingest/u })
      .getByRole('button', { name: 'Actions du job' })
      .click();
    await page.getByRole('menuitem', { name: 'Modifier' }).click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_1a7e\\?tab=definition$`));
    expect(errors).toEqual([]);
  });
});
