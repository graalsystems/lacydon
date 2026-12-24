// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * The steps of a workflow (Vincent's feedback of 2026-11-05), on mocks:
 *   - summary: a `job` step leads to its job (graph AND "Steps" table), the job is named (rule 21);
 *     the table shows maximum duration, start rule, retries, success condition, and the
 *     `max_parallel_tasks` cap; dragging on a node moves the graph without navigating, a click navigates;
 *   - run: a step leads to the run of the job it launched (last attempt), otherwise to its job;
 *   - editor: maximum duration, retries, start rule, success condition of a job step, and the
 *     workflow cap are editable, and the summary reads back what was saved.
 * Each screen renders without console errors; captures in `docs/design/routes/workflows-steps-*.png`.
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

test('summary: steps lead to their job, their options are visible', async ({ page }) => {
  const errors = watchConsole(page);
  const target = `${PROJECT}/workflows/wf_conso_complete`;
  await signIn(page, target);

  const table = page.getByTestId('workflow-tasks');
  await expect(table).toContainText('6 étapes à la fois');
  const extract = table.locator('[data-row-id="extract"]');
  await expect(extract).toContainText('conso-regionale-daily');
  await expect(extract).toContainText('5 min');
  await expect(extract).toContainText('outputs.rows > 0');
  await expect(extract).toContainText('Toutes réussies (défaut)');
  await expect(extract.getByRole('link', { name: 'extract' })).toHaveAttribute(
    'href',
    `${PROJECT}/jobs/job_8f2c`,
  );
  const publish = table.locator('[data-row-id="publish"]');
  await expect(publish).toContainText('eco2mix-ingest');
  await expect(publish).toContainText('1 h 30 min');
  await expect(table.locator('[data-row-id="ai-summary"]')).toContainText('Toutes terminées');
  // A step that launches nothing has no link.
  await expect(table.locator('[data-row-id="validation"]').getByRole('link')).toHaveCount(0);

  const graph = page.getByTestId('workflow-summary-graph');
  const node = graph.getByTestId('step-node-extract');
  await expect(node.getByTestId('step-target')).toContainText('conso-regionale-daily');
  await expect(graph.getByTestId('step-link-extract')).toHaveAttribute('href', `${PROJECT}/jobs/job_8f2c`);
  await expect(graph.getByTestId('step-link-validation')).toHaveCount(0);
  await shoot(page, 'workflows-steps-summary');

  // Dragging on a node moves the graph and does not navigate.
  const box = await node.boundingBox();
  if (!box) throw new Error('node extract has no box');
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

  // A click on the node leads to the job.
  await node.click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/jobs/job_8f2c`);
  await expect(page.getByRole('heading', { name: 'conso-regionale-daily' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('run: a step leads to the run of the job it started, otherwise to its job', async ({ page }) => {
  const errors = watchConsole(page);
  // `wfr_conso_42` carries its attempts: `ingest` launched two runs, the second is authoritative.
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
  // Clicking a node selects it (attempts, outputs); the panel says where it leads.
  await graph.getByTestId('step-node-ingest').click();
  const details = page.getByTestId('workflow-run-step-details');
  await expect(details.getByTestId('workflow-run-step-link')).toHaveAttribute(
    'href',
    `${PROJECT}/jobs/job_1a7e/runs/wfr_conso_42-ingest-2`,
  );
  await expect(details).toContainText('Ouvrir le run du job de l’étape ingest');
  await shoot(page, 'workflows-steps-run');

  // A step not yet started leads to its job; the node's ↗ link goes there.
  await page.goto(`${PROJECT}/workflows/wf_conso_complete/runs/wfr_complete_3`);
  const complete = page.getByTestId('workflow-run-graph');
  await expect(complete.getByTestId('step-node-publish')).toHaveAttribute('data-status', 'queued');
  await complete.getByTestId('step-link-publish').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/jobs/job_1a7e`);
  await expect(page.getByRole('heading', { name: 'eco2mix-ingest' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('editor: the options of a step and the workflow cap are editable', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete/editor`);
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  const settings = page.getByTestId('workflow-settings-panel');
  await expect(settings.locator('#field-maxParallelTasks')).toHaveValue('6');
  await settings.locator('#field-maxParallelTasks').fill('3');

  await page.getByTestId('step-node-extract').click();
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
  await shoot(page, 'workflows-steps-editor');

  await page.getByTestId('workflow-editor-save').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/wf_conso_complete`);
  const table = page.getByTestId('workflow-tasks');
  await expect(table).toContainText('3 étapes à la fois');
  await expect(table.locator('[data-row-id="extract"]')).toContainText('outputs.rows > 1000');
  await expect(table.locator('[data-row-id="extract"]')).toContainText('10 min');
  expect(errors).toEqual([]);
});
