// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Les étapes d'un workflow (retour de Vincent du 2026-11-05), sur mocks :
 *   - résumé : une étape `job` mène à son job (graphe ET tableau « Étapes »), le job est nommé (règle 21) ;
 *     le tableau montre durée maximale, règle de démarrage, reprises, condition de succès, et le plafond
 *     `max_parallel_tasks` ; glisser sur un nœud déplace le graphe sans naviguer, un clic navigue ;
 *   - run : une étape mène au run du job qu'elle a lancé (dernière tentative), sinon à son job ;
 *   - éditeur : durée maximale, reprises, règle de démarrage, condition de succès d'une étape job, et le
 *     plafond du workflow sont éditables, et le résumé relit ce qui a été enregistré.
 * Chaque écran se rend sans erreur de console ; captures dans `docs/design/routes/workflows-etapes-*.png`.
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
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test('résumé : les étapes mènent à leur job, leurs options sont visibles', async ({ page }) => {
  const errors = watchConsole(page);
  const target = `${PROJECT}/workflows/wf_conso_complet`;
  await signIn(page, target);

  const table = page.getByTestId('workflow-tasks');
  await expect(table).toContainText('6 étapes à la fois');
  const extraire = table.locator('[data-row-id="extraire"]');
  await expect(extraire).toContainText('conso-regionale-daily');
  await expect(extraire).toContainText('5 min');
  await expect(extraire).toContainText('outputs.rows > 0');
  await expect(extraire).toContainText('Toutes réussies (défaut)');
  await expect(extraire.getByRole('link', { name: 'extraire' })).toHaveAttribute(
    'href',
    `${PROJECT}/jobs/job_8f2c`,
  );
  const publier = table.locator('[data-row-id="publier"]');
  await expect(publier).toContainText('eco2mix-ingest');
  await expect(publier).toContainText('1 h 30 min');
  await expect(table.locator('[data-row-id="resume-ia"]')).toContainText('Toutes terminées');
  // Une étape qui ne lance rien n'a pas de lien.
  await expect(table.locator('[data-row-id="validation"]').getByRole('link')).toHaveCount(0);

  const graph = page.getByTestId('workflow-summary-graph');
  const node = graph.getByTestId('step-node-extraire');
  await expect(node.getByTestId('step-target')).toContainText('conso-regionale-daily');
  await expect(graph.getByTestId('step-link-extraire')).toHaveAttribute('href', `${PROJECT}/jobs/job_8f2c`);
  await expect(graph.getByTestId('step-link-validation')).toHaveCount(0);
  await shoot(page, 'workflows-etapes-resume');

  // Glisser sur un nœud déplace le graphe et ne navigue pas.
  const box = await node.boundingBox();
  if (!box) throw new Error('nœud extraire sans boîte');
  const viewport = graph.locator('.react-flow__viewport');
  const before = await viewport.getAttribute('style');
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width / 2 + 60, box.y + box.height / 2 + 20, { steps: 8 });
  await page.mouse.move(box.x + box.width / 2 + 140, box.y + box.height / 2 + 40, { steps: 8 });
  await page.mouse.up();
  await expect(viewport).not.toHaveAttribute('style', before ?? '');
  await page.waitForTimeout(300);
  expect(new URL(page.url()).pathname).toBe(target);

  // Un clic sur le nœud mène au job.
  await node.click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/jobs/job_8f2c`);
  await expect(page.getByRole('heading', { name: 'conso-regionale-daily' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('run : une étape mène au run du job qu’elle a lancé, sinon à son job', async ({ page }) => {
  const errors = watchConsole(page);
  // `wfr_conso_42` porte ses tentatives : `ingest` a lancé deux runs, le second fait foi.
  await signIn(page, `${PROJECT}/workflows/wf_conso_daily/runs/wfr_conso_42`);
  const graph = page.getByTestId('workflow-run-graph');
  await expect(graph.getByTestId('step-link-ingest')).toHaveAttribute(
    'href',
    `${PROJECT}/jobs/job_1a7e/runs/wfr_conso_42-ingest-2`,
  );
  await expect(graph.getByTestId('step-node-ingest').getByTestId('step-target')).toContainText(
    'eco2mix-ingest',
  );
  const steps = page.getByTestId('workflow-run-steps');
  await expect(steps.locator('[data-row-id="agregation"]').getByRole('link').first()).toHaveAttribute(
    'href',
    `${PROJECT}/jobs/job_8f2c/runs/wfr_conso_42-agregation-1`,
  );
  // Le clic sur un nœud le choisit (tentatives, sorties) ; le panneau dit où il mène.
  await graph.getByTestId('step-node-ingest').click();
  const details = page.getByTestId('workflow-run-step-details');
  await expect(details.getByTestId('workflow-run-step-link')).toHaveAttribute(
    'href',
    `${PROJECT}/jobs/job_1a7e/runs/wfr_conso_42-ingest-2`,
  );
  await expect(details).toContainText('Ouvrir le run du job de l’étape ingest');
  await shoot(page, 'workflows-etapes-run');

  // Une étape pas encore démarrée mène à son job ; le lien ↗ du nœud y va.
  await page.goto(`${PROJECT}/workflows/wf_conso_complet/runs/wfr_complet_3`);
  const complete = page.getByTestId('workflow-run-graph');
  await expect(complete.getByTestId('step-node-publier')).toHaveAttribute('data-status', 'queued');
  await complete.getByTestId('step-link-publier').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/jobs/job_1a7e`);
  await expect(page.getByRole('heading', { name: 'eco2mix-ingest' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('éditeur : les options d’une étape et le plafond du workflow sont éditables', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet/editor`);
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  const settings = page.getByTestId('workflow-settings-panel');
  await expect(settings.locator('#field-maxParallelTasks')).toHaveValue('6');
  await settings.locator('#field-maxParallelTasks').fill('3');

  await page.getByTestId('step-node-extraire').click();
  const panel = page.getByTestId('workflow-step-panel');
  await expect(panel.locator('#field-success_condition')).toHaveValue('outputs.rows > 0');
  await expect(panel.locator('#field-timeout_seconds')).toHaveValue('300');
  await expect(panel.locator('#field-retries')).toHaveValue('1');
  await expect(panel.locator('#field-retry_delay_seconds')).toBeVisible();
  await expect(panel.locator('#field-trigger_rule')).toBeVisible();
  await panel.locator('#field-success_condition').fill('outputs.rows > 1000');
  await panel.locator('#field-timeout_seconds').fill('600');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await panel.locator('#field-success_condition').scrollIntoViewIfNeeded();
  await shoot(page, 'workflows-etapes-editeur');

  await page.getByTestId('workflow-editor-save').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/wf_conso_complet`);
  const table = page.getByTestId('workflow-tasks');
  await expect(table).toContainText('3 étapes à la fois');
  await expect(table.locator('[data-row-id="extraire"]')).toContainText('outputs.rows > 1000');
  await expect(table.locator('[data-row-id="extraire"]')).toContainText('10 min');
  expect(errors).toEqual([]);
});
