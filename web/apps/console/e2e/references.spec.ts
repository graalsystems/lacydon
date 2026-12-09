// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Références entre objets (retour de Vincent du 2026-11-04, `features/references/`) : chaque
 * identifiant affiché devient le NOM de l'objet et un lien vers sa page ; une phrase traduite
 * n'interpole jamais un identifiant ; le fil d'Ariane nomme l'objet. Sans une seule erreur de
 * console ; captures `references-*.png` dans `docs/design/routes/`. Tout passe par MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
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

test('résumé d’un job : l’identité d’exécution est nommée et mène à sa page', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/jobs/job_8f2c?tab=summary`);

  // Fil d'Ariane : le nom du job, pas son identifiant.
  const crumbs = page.getByRole('navigation', { name: 'Fil d’Ariane' });
  await expect(crumbs).toContainText('conso-regionale-daily');
  await expect(crumbs).not.toContainText('job_8f2c');

  const identity = page.locator('[data-reference="identity"]');
  await expect(identity).toHaveText('agent-mcp');
  await expect(identity).toHaveAttribute('href', `/${TENANT}/tokens/agents/idn_agent_mcp`);
  await shoot(page, 'references-job-identite');

  await identity.click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/tokens/agents/idn_agent_mcp`);
  await expect(crumbs).toContainText('agent-mcp');
  await expect(crumbs).not.toContainText('idn_agent_mcp');
  expect(errors).toEqual([]);
});

test('déclencheurs : le sous-titre nomme le projet, sources et cibles sont des liens nommés', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/triggers`);
  const list = page.getByTestId('project-triggers');
  await expect(list).toContainText('apres-ingestion');
  await expect(page.getByText(/Lancer un job ou un workflow de conso-energie quand/u)).toBeVisible();
  await expect(list).not.toContainText('prj_conso');
  // Aucune cible n'est un identifiant brut : chacune est nommée et liée.
  const targets = list.locator('[data-reference="job"], [data-reference="workflow"]');
  await expect(targets.first()).toBeVisible();
  for (const target of await targets.all()) {
    await expect(target).toHaveAttribute('href', new RegExp(`^${PROJECT}/(jobs|workflows)/`, 'u'));
    await expect(target).not.toHaveText(/^(job|wf|wkf)_/u);
  }
  await shoot(page, 'references-declencheurs');
  expect(errors).toEqual([]);
});

test('sessions : le projet de chaque session est nommé, une seule requête pour toute la liste', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const projectReads: string[] = [];
  page.on('request', (request) => {
    if (/\/api\/v1\/projects(\/|$|\?)/u.test(new URL(request.url()).pathname))
      projectReads.push(request.url());
  });
  await signIn(page, `/${TENANT}/sessions`);
  const project = page.locator('[data-reference="project"]').first();
  await expect(project).toHaveText('conso-energie');
  await expect(project).toHaveAttribute('href', PROJECT);
  // La liste des projets (déjà lue par la coquille) sert toutes les lignes : aucun `GET /projects/{id}`.
  expect(projectReads.filter((url) => /\/projects\/[^/?]+/u.test(new URL(url).pathname))).toEqual([]);
  await shoot(page, 'references-sessions');
  expect(errors).toEqual([]);
});
