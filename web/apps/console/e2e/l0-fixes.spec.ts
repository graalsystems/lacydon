// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the **console L0** lot (27/09 review, §1 "Console", front-end side of C11, C20):
 * project in the URL, empty tenant, "Run" button with its infrastructure, run detail tabs,
 * "Copy as…", ⌘K palette.
 *
 * Repository definition of done: every route renders **without a single console error**, and
 * leaves an `l0-*.png` capture in `docs/design/routes/`. Everything goes through MSW.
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

/** Signs in to the tenant `tenant`; `landing` = the URL we should reach (after redirect). */
async function signIn(
  page: Page,
  target: string,
  { tenant = TENANT, landing }: { tenant?: string; landing?: RegExp } = {},
) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  // Detail routes add the default tab (`?tab=…`): we compare the start of the URL.
  await page.waitForURL(landing ?? ((url) => `${url.pathname}${url.search}`.startsWith(target)));
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

const sidebar = (page: Page) => page.getByRole('navigation', { name: 'Navigation principale' });

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('project in the URL', () => {
  test('/$tenant/overview redirects to the project, named by the selector', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/overview`, { landing: new RegExp(`${PROJECT_HOME}$`) });
    await expect(page.getByTestId('project-overview')).toBeVisible();
    await expect(page.getByTestId('project-switcher')).toContainText('conso-energie');
    await shoot(page, 'l0-project-in-url');
    expect(errors).toEqual([]);
  });

  test('the selector changes project while keeping the section, and the project is remembered', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.getByTestId('project-switcher').click();
    await expect(page.getByRole('menu')).toBeVisible();
    await shoot(page, 'l0-selector-project');
    await page.getByRole('menuitem', { name: 'meteo-references' }).click();
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo/jobs$`));
    await expect(page.getByTestId('project-switcher')).toContainText('meteo-references');

    // The last open project is the one that entries outside a project link back to.
    await page.goto(`/${TENANT}/overview`);
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo$`));
    expect(errors).toEqual([]);
  });

  test('overview, jobs and workflows are links routed to the current project', async ({ page }) => {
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

  test('/$tenant/jobs and /$tenant/workflows redirect to the project', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/jobs`, { landing: new RegExp(`${PROJECT_HOME}/jobs$`) });
    await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible();
    await page.goto(`/${TENANT}/workflows`);
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/workflows$`));
    expect(errors).toEqual([]);
  });

  test('the old address of a run redirects to the project one', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, PROJECT_HOME);
    await page.goto(`/${TENANT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`);
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`));
    await expect(page.getByRole('heading', { name: /Run #/ })).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test.describe('empty tenant', () => {
  test('a tenant without a project shows an empty state, no more endless skeleton', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, '/northern-council/overview', { tenant: 'northern-council' });
    await expect(page.getByTestId('tenant-empty')).toBeVisible();
    await expect(page.getByTestId('resource-loading')).toHaveCount(0);
    await expect(page.getByText('Aucun projet dans cette organisation')).toBeVisible();
    await shoot(page, 'l0-tenant-empty');

    // Same state from the jobs, and the action leads to creating a project.
    await page.goto('/northern-council/jobs');
    await expect(page.getByTestId('tenant-empty')).toBeVisible();
    await page.getByTestId('tenant-empty-new-project').click();
    await page.waitForURL('**/northern-council/projects/new');
    expect(errors).toEqual([]);
  });
});

const RUN_URL = `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`;

test.describe('“Exécuter” button: the tenant’s infrastructure', () => {
  test('a single infrastructure: the run starts without asking, with it', async ({ page }) => {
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

  test('several infrastructures: a dialog asks which one', async ({ page }) => {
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
    await shoot(page, 'l0-execute-choice-infrastructure');
    await page.getByTestId('run-launch-form-submit').click();
    await page.waitForURL(new RegExp(`/graal-admin/projects/${PROJECT}/jobs/job_1a7e/runs/run_.+`));
    expect(posted).toEqual([{ infrastructure_id: 'inf_graal_run_gpu' }]);
    expect(errors).toEqual([]);
  });
});

test.describe('run detail: tabs wired to the contract', () => {
  test('Logs, Events, Metrics, Files, Parameters — each has content', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, RUN_URL);
    await expect(page.getByRole('heading', { name: /Run #1284/u })).toBeVisible();
    await expect(page.getByRole('log', { name: 'Journal du run' })).toBeVisible();
    await shoot(page, 'l0-run-logs');

    await page.getByTestId('tab-events').click();
    await expect(page).toHaveURL(/tab=events/u);
    await expect(page.getByTestId('run-events').getByRole('row')).toHaveCount(3); // header + 2
    await shoot(page, 'l0-run-events');

    await page.getByTestId('tab-metrics').click();
    await expect(page.getByTestId('run-metric')).toHaveCount(2); // cpu, memory since lot L03 (#75)
    await shoot(page, 'l0-run-metrics');

    await page.getByTestId('tab-files').click();
    await expect(
      page.getByText('curated/conso_temperature/year=2024/part-00000-8f2c.snappy.parquet'),
    ).toBeVisible();
    await shoot(page, 'l0-run-files');
    const download = page.waitForEvent('download');
    await page.getByRole('button', { name: /Télécharger curated\/conso_temperature\/year=2024/u }).click();
    expect((await download).suggestedFilename()).toBe('part-00000-8f2c.snappy.parquet');

    await page.getByTestId('tab-parameters').click();
    await expect(page.getByTestId('run-parameters')).toContainText('run_01J8Z6K4Q2');
    await shoot(page, 'l0-run-settings');
    expect(errors).toEqual([]);
  });

  test('a tab opened through the URL is displayed directly', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, RUN_URL);
    await page.goto(`${RUN_URL}?tab=files`);
    await expect(page.getByTestId('run-files')).toBeVisible();
    expect(errors).toEqual([]);
  });

  test('a cancel that could not stop the program says why, and the run is still running', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.run-not-stopped', '1'));
    const errors = watchConsole(page, true); // the 502 itself, which the browser writes in the console
    await signIn(page, RUN_URL);
    await expect(page.getByTestId('run-detail')).toContainText('En cours');
    await page.getByTestId('run-cancel').click();
    await expect(page.getByText('L’annulation du run a échoué.')).toBeVisible();
    await expect(page.getByText(/was not stopped \(http_403\).*may still be running/u)).toBeVisible();
    await expect(page.getByTestId('run-detail')).toContainText('En cours');
    await expect(page.getByTestId('run-cancel')).toBeEnabled();
    expect(errors).toEqual([]);
  });

  test('Cancel stops the run; Rerun creates a new run', async ({ page }) => {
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

test.describe('“Copier en tant que…”', () => {
  test('curl and MCP only, and correct: /api/v1 route, current tenant, job_id + run_id', async ({
    page,
    context,
  }) => {
    const errors = watchConsole(page);
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    await signIn(page, RUN_URL);
    await page.getByTestId('run-copy-as').click();
    const items = page.getByRole('menuitem');
    await expect(items).toHaveText(['Commande curl', 'Appel d’outil MCP']);
    await shoot(page, 'l0-run-copy');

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
  test('each entry leads to a real route; absent screens do not appear there', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, PROJECT_HOME);
    await page.keyboard.press('Control+k');
    const palette = page.getByRole('dialog');
    await expect(palette).toBeVisible();
    // Lot L5: every navigation entry has a screen — the palette lists them ALL.
    // 2026-11-04: in sidebar order, those of the open project first, then the organization.
    await expect(palette.getByText('Projet · conso-energie', { exact: true })).toBeVisible();
    await expect(palette.getByTestId(/^palette-nav-/u)).toHaveText([
      // The open project: its overview, then what it carries in the contract.
      'Vue d’ensemble',
      'Jobs',
      'Workflows',
      // Lot L06: the project's triggers (orchestration).
      'Déclencheurs',
      // Lot L07: data connections (under the project).
      'Connexions de données',
      // ADR 0114, lot K2: the project's Kerberos identities.
      'Identités Kerberos',
      // Lot L3: experiments and endpoints (under the project).
      'Expériences',
      'Endpoints',
      // Lot L08: the project's AI and agents.
      'Assistant documentaire',
      'Assistant de code',
      'Agents',
      'Clés de la passerelle',
      // The organization.
      'Tous les projets',
      'Activité',
      'Éditeur low-code',
      // Lot L4: libraries uploaded for jobs.
      'Librairies',
      // Lot L2: the Data area has its screens — its three entries are routed.
      'Buckets',
      'Catalogue',
      // Catalog governance: the business glossary (cd6ae952).
      'Glossaire',
      // Lot L07: lineage (tenant).
      'Lignage',
      'Entrepôt SQL',
      // ADR 0120: non-SQL managed stores.
      'Stockage',
      'Streams',
      // Lot L5: workspaces, one type per entry.
      'Jupyter',
      'VS Code',
      'RStudio',
      // Lot L02: interactive sessions (notebook kernels).
      'Sessions',
      // Lot L3: the model registry (tenant).
      'Modèles',
      // Lot L08: gateway and policies, guarded by a tenant permission, which Camille holds.
      'Passerelle LLM',
      'Politiques d’agents',
      // Lot L5: execution.
      'Infrastructures',
      'Types d’instance',
      'Moteurs de stockage',
      'Runtimes',
      'Appareils',
      'Bridges',
      // Lot L4: organization members, tokens and agents, secrets.
      'Membres',
      'Rôles et affectations',
      'Jetons et agents',
      'Secrets',
      'Coffre des secrets',
      // ADR 0114 (KG2e): the tenant's managed Kerberos KDC.
      'Kerberos',
      'Pare-feu',
      // R2.4: the action audit log, then the sign-ins (the former "Audit").
      'Journal d’audit',
      'Connexions',
      // F9.11: the tenant's white labeling.
      'Marque blanche',
      // F8.8: the tenant's two-factor authentication.
      'Double facteur',
      // Lot L5: consumption and support.
      'Usage et coûts',
      'Quotas et capacité',
      'Support',
      // Lot L01: billing; ADR 0089: prices (any member) and the per-vCPU subscription (self-hosted,
      // platform administrator).
      'Tarifs',
      'Abonnement',
      'Factures',
      'Transactions',
      'Moyens de paiement',
    ]);
    // Lot L1: "Create a job" now has its screen (jobs/new wizard) — it is routed.
    await expect(palette.getByTestId('palette-new-job')).toHaveText('Créer un job');
    await shoot(page, 'l0-palette');

    await palette.getByTestId('palette-nav-workflows').click();
    await page.waitForURL(`**${PROJECT_HOME}/workflows`);
    await expect(page.getByRole('dialog')).toHaveCount(0);
    // Each route mounts its shell: wait for the screen before the next shortcut.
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

test.describe('list of the project’s jobs', () => {
  test('no inert action: “Voir les runs” and “Modifier” lead to the job, nothing without a screen', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    // Lot L1: "New job" is a LINK to the wizard, no longer an inert button.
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
      'Dupliquer', // lot L1: the prefilled wizard (`jobs/new?from=`)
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
