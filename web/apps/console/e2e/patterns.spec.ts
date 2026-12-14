// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des trois écrans de référence des patterns (J3). Definition of done du dépôt :
 * la route se rend **sans une seule erreur de console**, et laisse une capture.
 *
 * Tout passe par MSW (`GRAAL_MOCKS=1` dans public/env.js) : `graal-api` n'a jamais démarré.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';

/**
 * `allowResourceErrors` : Chromium journalise « Failed to load resource … » pour TOUTE réponse
 * 4xx/5xx, y compris le 501 `feature_disabled` que ce test provoque exprès. Ce n'est pas une
 * erreur de l'application — même convention que `e2e/routes.spec.ts`.
 */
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

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL(`**${target}`);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('ResourceListPage — /$tenant/projects : tri, recherche, pagination mémoire', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects`);

  await expect(page.getByRole('heading', { name: 'Projets' })).toBeVisible();
  await expect(page.getByTestId('projects-list')).toBeVisible();
  await expect(page.getByRole('row')).not.toHaveCount(0);
  await expect(page.getByTestId('projects-list-range')).toContainText('4');
  await shoot(page, 'patterns-projets-liste');

  // Recherche : filtre en mémoire (GET /projects ne prend ni `q` ni `sort`).
  await page.getByTestId('projects-list-search').fill('meteo');
  await expect(page.getByRole('row')).toHaveCount(2);
  await page.getByTestId('projects-list-search').fill('inexistant');
  await expect(page.getByTestId('resource-state-no-results')).toBeVisible();
  await shoot(page, 'patterns-projets-aucun-resultat');
  await page.getByTestId('projects-list-clear-filters').click();
  await expect(page.getByRole('row')).not.toHaveCount(1);

  expect(errors).toEqual([]);
});

test('ResourceForm — /$tenant/projects/new : zod, puis création et redirection', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects`);
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL(`**/${TENANT}/projects/new`);
  await expect(page.getByRole('heading', { name: 'Nouveau projet' })).toBeVisible();

  // Les champs des patterns portent un id stable `#field-<nom>` : locator indépendant de la langue.
  await page.locator('#field-name').fill('Projet Invalide');
  await page.getByTestId('project-form-submit').click();
  await expect(page.getByText('Lettres minuscules, chiffres et tirets uniquement.')).toBeVisible();
  await shoot(page, 'patterns-projet-formulaire');

  await page.locator('#field-name').fill('nouveau-projet');
  await page.getByTestId('project-form-submit').click();
  // Après création, on atterrit sur l'URL canonique du projet — depuis le portage de
  // `vague-1/projet-vue-ensemble.md`, c'est sa vue d'ensemble, et non plus une redirection.
  await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_[a-z_]+$`));
  await expect(page.getByTestId('project-overview')).toBeVisible();
  // Un projet neuf : chaque section de son contenu dit son état vide (#652) ; on lit celle des jobs.
  await expect(page.getByTestId('project-contents-jobs').getByTestId('resource-state-empty')).toBeVisible();
  await shoot(page, 'patterns-projet-vue-ensemble-vide');

  expect(errors).toEqual([]);
});

test('ResourceDetailPage — détail d’un job : 6 onglets, coûts, JSON Patch, Can', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/prj_conso/jobs`);

  // Job de la graine MSW (`features/design-lab/fixtures.ts`), projet `prj_conso`.
  await page.goto(`/${TENANT}/projects/prj_conso/jobs/job_8f2c`);
  await expect(page.getByTestId('job-detail')).toBeVisible();
  await expect(page.getByTestId('tab-summary')).toBeVisible();
  await expect(page.getByTestId('tab-permissions')).toBeVisible();
  await shoot(page, 'patterns-job-detail-resume');

  // Onglet Coûts : `GET /costs?for=job&job=<id>` (2026-10-05 ; avant `for=job:<id>`, refusé par le
  // backend) — le coût du job sur 365 jours.
  await page.getByTestId('tab-costs').click();
  await expect(page.getByTestId('job-costs')).toContainText('€');
  await shoot(page, 'patterns-job-detail-couts');

  // Onglet Runs : liste imbriquée, paginée en mémoire.
  await page.getByTestId('tab-runs').click();
  await expect(page.getByTestId('job-runs')).toBeVisible();

  // Onglet Permissions : /job/grant n'est pas accordé → bouton visible, désactivé.
  await page.getByTestId('tab-permissions').click();
  await expect(page.getByTestId('job-grant-roles')).toBeDisabled();
  await shoot(page, 'patterns-job-detail-can');

  // Onglet Définition : édition en JSON Patch.
  await page.getByTestId('tab-definition').click();
  await expect(page.getByTestId('job-definition-form')).toBeVisible();
  const patches: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH') patches.push(request.postData() ?? '');
  });
  await page.locator('#field-description').fill('Édité par le smoke.');
  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  expect(patches[0]).toContain('"op":"replace"');
  expect(patches[0]).toContain('/description');
  await shoot(page, 'patterns-job-detail-definition');

  expect(errors).toEqual([]);
});

test('Wizard — /$tenant/projects/$projectId/workflows/new : cron validé, retour sans perte', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_conso/workflows`);

  await expect(page.getByRole('heading', { name: 'Workflows' })).toBeVisible();
  // 4 depuis l'ADR 0102 (workflow « conso-complet » de la graine).
  await expect(page.getByTestId('workflows-list-range')).toContainText('4');
  await shoot(page, 'patterns-workflows-liste');

  // « Nouveau workflow » ouvre l'éditeur de graphe (ADR 0102) ; l'assistant reste un bouton secondaire.
  await page.getByTestId('workflows-open-wizard').click();
  await page.waitForURL(`**/workflows/new`);
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'basics');

  // Étape 1 vide : on ne passe pas.
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'basics');

  await page.locator('#field-name').fill('conso-nouveau');
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');

  // Étape « Tâches » (lot L1) : une étape sans nom ni job ne passe pas ; un job du projet, oui.
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');
  await page.locator('#field-task1Name').fill('ingestion');
  await page.locator('#field-task1Ref').click();
  await page.getByRole('option').first().click();
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'schedule');

  // Cron invalide : l'étape 2 ne se franchit pas (le legacy laissait passer n'importe quoi).
  await page.locator('#field-cronExpression').fill('99 * * * *');
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'schedule');
  await shoot(page, 'patterns-workflow-assistant-cron-invalide');

  await page.getByRole('button', { name: 'Tous les jours à 6 h' }).click();
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'review');
  await expect(page.getByTestId('workflow-review')).toContainText('0 6 * * *');
  await shoot(page, 'patterns-workflow-assistant-recapitulatif');

  // Retour arrière : rien n'est perdu.
  await page.getByTestId('workflow-wizard-previous').click();
  await page.getByTestId('workflow-wizard-previous').click();
  await expect(page.locator('#field-task1Name')).toHaveValue('ingestion');
  await page.getByTestId('workflow-wizard-previous').click();
  await expect(page.locator('#field-name')).toHaveValue('conso-nouveau');

  await page.getByTestId('workflow-wizard-next').click();
  await page.getByTestId('workflow-wizard-next').click();
  await page.getByTestId('workflow-wizard-next').click();
  await page.getByTestId('workflow-wizard-finish').click();
  await page.waitForURL(`**/${TENANT}/projects/prj_conso/workflows`);
  await expect(page.getByRole('cell', { name: 'conso-nouveau' })).toBeVisible();

  expect(errors).toEqual([]);
});

test('les patterns tiennent dans les deux modes du thème graal-night', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects`);

  for (const mode of ['dark', 'light'] as const) {
    await page.evaluate((next) => {
      localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: next }));
    }, mode);
    // « Fonction indisponible » (l'onglet Coûts d'un entrepôt, sans dimension de coût au backend)
    // doit rester neutre et lisible dans les deux modes.
    await page.goto(`/${TENANT}/sql/dwh_trino_conso?tab=costs`);
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'graal-night');
    await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
    await expect(page.getByTestId('resource-state-unavailable')).toBeVisible();
    await shoot(page, `patterns-indisponible-${mode}`);
  }

  expect(errors).toEqual([]);
});
