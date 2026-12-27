// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the screens ported in **wave 1** (`docs/porting/wave-1/`):
 * a project's overview, workflow detail, workflow run detail, low-code editor.
 *
 * Repository definition of done: the route renders **without a single console error**, and leaves
 * a capture in `docs/design/routes/`. Everything goes through MSW (`GRAAL_MOCKS=1`): `graal-api`
 * never started.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const WORKFLOW = 'wf_conso_daily';

/**
 * `allowResourceErrors`: Chromium logs "Failed to load resource …" for EVERY
 * 4xx/5xx response, including the 501 `feature_disabled` that the Costs tab provokes on purpose. Same
 * convention as `e2e/routes.spec.ts` and `e2e/patterns.spec.ts`.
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

test('/$tenant/projects/$projectId — overview: counters, activity, quick access', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/${PROJECT}`);

  await expect(page.getByTestId('project-overview')).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  await expect(page.getByTestId('project-overview')).toContainText('conso-energie');

  // The four counters come from GET /projects/{id}/stats.
  await expect(page.getByText('Runs', { exact: true })).toBeVisible();
  await expect(page.getByText('En échec', { exact: true })).toBeVisible();

  // Recent activity: the pattern's list, with at least one successful run.
  await expect(page.getByTestId('overview-runs')).toBeVisible();
  await expect(page.getByTestId('overview-runs').locator('[data-status="succeeded"]').first()).toBeVisible();
  await expect(page.getByTestId('overview-new-workflow')).toBeVisible();
  await shoot(page, 'wave1-project-overview');

  // The brief asks to show a failed run: the pattern's (in-memory) filter brings it out.
  await page.getByRole('combobox', { name: 'Statut' }).click();
  await page.getByRole('option', { name: 'Échec', exact: true }).click();
  await expect(page.getByTestId('overview-runs').locator('[data-status="failed"]').first()).toBeVisible();
  await expect(page.getByTestId('overview-runs').locator('[data-status="succeeded"]')).toHaveCount(0);
  await shoot(page, 'wave1-project-overview-failures');
  await page.getByRole('combobox', { name: 'Statut' }).click();
  await page.getByRole('option', { name: 'Tous : Statut' }).click();

  // The pattern's search filters in memory (GET /projects/{id}/runs has neither `q` nor `sort`).
  await page.getByTestId('overview-runs-search').fill('zzz-missing');
  await expect(page.getByTestId('resource-state-no-results')).toBeVisible();
  await page.getByTestId('overview-runs-clear-filters').click();
  await expect(page.getByTestId('overview-runs-range')).toBeVisible();

  expect(errors).toEqual([]);
});

test('a project without a run shows the empty state, not a blank table', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_bac_a_sable`);

  await expect(page.getByTestId('project-overview')).toBeVisible();
  // Since 2026-11-06, each section of the project content also has its empty state: we target the runs one.
  await expect(page.getByTestId('overview-runs').getByTestId('resource-state-empty')).toBeVisible();
  await shoot(page, 'wave1-project-overview-empty');

  expect(errors).toEqual([]);
});

test('a project that cannot be found shows “notfound”, not a blank page', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}`);
  await page.goto(`/${TENANT}/projects/prj_missing`);

  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
  expect(errors).toEqual([]);
});

test('.../workflows/$workflowId — 7 tabs, cron, Costs, Can on roles', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);

  // The list (reference screen no. 3) now leads to the detail.
  await page.getByRole('link', { name: 'conso-daily' }).click();
  // `validateSearch` sets `?tab=summary`: the URL does not end with the id.
  await page.waitForURL(new RegExp(`/workflows/${WORKFLOW}(\\?|$)`));
  await expect(page.getByTestId('workflow-detail')).toBeVisible();

  // Cron schedule: discriminated union of the contract, displayed without a cast.
  await expect(page.getByTestId('workflow-schedule')).toContainText('0 6 * * *');

  // The 7 workflow tabs (`WORKFLOW_TABS`) are there.
  for (const tab of ['summary', 'runs', 'history', 'backfills', 'notifications', 'costs', 'permissions']) {
    await expect(page.getByTestId(`tab-${tab}`)).toBeVisible();
  }
  await expect(page.getByTestId('workflow-tasks')).toBeVisible();
  // The summary shows the graph, colored by the last run, and the schedule in plain words.
  await expect(page.getByTestId('workflow-summary-graph').locator('[data-testid^="step-node-"]')).toHaveCount(
    4,
  );
  await expect(page.getByTestId('workflow-schedule')).toContainText('Tous les jours à 06:00');
  await shoot(page, 'wave1-workflow-detail-summary');

  // Runs tab: one successful run, one failed, one running.
  await page.getByTestId('tab-runs').click();
  await expect(page.getByTestId('workflow-runs')).toBeVisible();
  await expect(page.getByTestId('workflow-runs').locator('[data-status="failed"]')).toHaveCount(1);
  await expect(page.getByTestId('workflow-runs').locator('[data-status="running"]')).toHaveCount(1);
  await shoot(page, 'wave1-workflow-detail-runs');

  // Costs tab: `GET /costs?for=workflow&workflow=<id>` (2026-10-05; before, `for=workflow:<id>`,
  // which the backend refuses). No workflow usage in the seed → explicit empty state, not an error.
  await page.getByTestId('tab-costs').click();
  await expect(page.getByTestId('resource-state-empty')).toContainText('365');
  await shoot(page, 'wave1-workflow-detail-501');

  // Notifications tab: nothing configured in the seed → empty state, not an error.
  await page.getByTestId('tab-notifications').click();
  await expect(page.getByTestId('resource-state-empty')).toBeVisible();

  // Permissions tab: /workflow/grant is not granted → button visible, disabled.
  await page.getByTestId('tab-permissions').click();
  await expect(page.getByTestId('workflow-grant-roles')).toBeDisabled();
  await shoot(page, 'wave1-workflow-detail-can');

  // Neither is `/workflow/delete`: the destructive entry does not exist in the DOM (`Can` hide).
  await expect(page.getByTestId('workflow-delete')).toHaveCount(0);

  expect(errors).toEqual([]);
});

test('the summary of a workflow edits as JSON Patch, and refuses an invalid cron', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}`);
  // The form is folded under the graph: "Edit" opens it.
  await page.getByTestId('workflow-definition-edit').click();
  await expect(page.getByTestId('workflow-definition-form')).toBeVisible();

  // The legacy had NO cron validator: a wrong cron went to production.
  await page.locator('#field-cronExpression').fill('99 * * * *');
  await page.getByTestId('workflow-definition-form-submit').click();
  await expect(page.getByTestId('workflow-definition-form')).toBeVisible();

  const patches: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH') patches.push(request.postData() ?? '');
  });
  await page.locator('#field-cronExpression').fill('0 6 * * *');
  await page.locator('#field-description').fill('Édité par le smoke.');
  await page.getByTestId('workflow-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  expect(patches[0]).toContain('"op":"replace"');
  expect(patches[0]).toContain('/description');
  await shoot(page, 'wave1-workflow-detail-definition');

  expect(errors).toEqual([]);
});

test('a “once” workflow shows no cron expression', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/wf_conso_catchup`);

  await expect(page.getByTestId('workflow-schedule')).toHaveText('Manuel');
  await expect(page.locator('#field-cronExpression')).toHaveCount(0);
  await shoot(page, 'wave1-workflow-detail-once');

  expect(errors).toEqual([]);
});
test('starting a workflow creates a run and leads to its detail', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}`);

  await page.getByTestId('workflow-run-now').click();
  await page.waitForURL(new RegExp(`/workflows/${WORKFLOW}/runs/wfr_.+`));

  expect(errors).toEqual([]);
});

test('.../workflows/$workflowId/runs/$runId — 2 tabs, steps and events', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_conso_42`);

  await expect(page.getByTestId('workflow-run-detail')).toBeVisible();
  // Two tabs, not four as for a job run: neither raw logs nor files here.
  await expect(page.getByTestId('tab-summary')).toBeVisible();
  await expect(page.getByTestId('tab-events')).toBeVisible();
  await expect(page.getByTestId('tab-runs')).toHaveCount(0);

  // Summary: status per step, deduced from the events (the contract does not expose any).
  await expect(page.getByTestId('workflow-run-steps')).toBeVisible();
  await expect(page.getByTestId('workflow-run-steps').locator('[data-status="succeeded"]')).toHaveCount(2);
  await shoot(page, 'wave1-workflow-run-summary');

  // `/run/cancel` is not granted (legacy chain): button visible, not clickable.
  await expect(page.getByTestId('workflow-run-kill')).toBeDisabled();

  // Events: several types, on several steps — what the brief asks for as a capture.
  await page.getByTestId('tab-events').click();
  await expect(page.getByTestId('workflow-run-events')).toBeVisible();
  await expect(page.getByTestId('workflow-run-events-range')).toContainText('12');
  await shoot(page, 'wave1-workflow-run-events');

  // Filter by step: in memory, as everywhere (no server filter in the contract).
  await page.getByRole('combobox', { name: 'Étape' }).click();
  await page.getByRole('option', { name: 'agregation', exact: true }).click();
  await expect(page.getByTestId('workflow-run-events-range')).toContainText('4');
  await shoot(page, 'wave1-workflow-run-events-step');

  expect(errors).toEqual([]);
});

test('a failed run shows the step that broke; a running run is still followed', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);

  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_conso_41`);
  await expect(page.getByTestId('workflow-run-steps').locator('[data-status="failed"]')).toHaveCount(1);
  await shoot(page, 'wave1-workflow-run-failure');

  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_conso_43`);
  await expect(page.getByTestId('workflow-run-detail')).toContainText('en direct');
  await expect(page.getByTestId('workflow-run-steps').locator('[data-status="running"]')).toHaveCount(1);
  await shoot(page, 'wave1-workflow-run-running');

  expect(errors).toEqual([]);
});

test('a workflow run that cannot be found shows “notfound”', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_missing`);

  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
  expect(errors).toEqual([]);
});

test('/$tenant/editor — list of graphs, then xyflow canvas WITHOUT iframe', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/editor`);

  await expect(page.getByTestId('graphs-list')).toBeVisible();
  await expect(page.getByTestId('graphs-list-range')).toContainText('2');
  await shoot(page, 'wave1-editor-graphs');

  await page.getByRole('link', { name: 'conso-regionale' }).click();
  await page.waitForURL(`**/${TENANT}/editor/gph_conso`);
  await expect(page.getByTestId('editor')).toBeVisible();

  // The heart of the workstream: no more iframe, no more MessageChannel, no more postMessage "*".
  // The canvas is mounted INSIDE the console.
  await expect(page.locator('iframe')).toHaveCount(0);
  await expect(page.locator('.react-flow')).toBeVisible();
  await expect(page.locator('.react-flow__node')).toHaveCount(4);
  await expect(page.locator('.react-flow__edge')).toHaveCount(3);
  await expect(page.getByTestId('editor-valid')).toBeVisible();
  await shoot(page, 'wave1-editor-canvas');

  // Properties panel: a node's parameters are pattern fields (`#field-<name>`).
  await page.locator('.react-flow__node').first().click();
  await expect(page.getByTestId('editor-properties')).toBeVisible();
  await expect(page.locator('#field-path')).toHaveValue(/^s3:\/\//);
  await shoot(page, 'wave1-editor-properties');

  expect(errors).toEqual([]);
});

test('the editor adds a node, saves as JSON Patch on metadata.flow', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/editor`);
  await page.goto(`/${TENANT}/editor/gph_conso`);
  await expect(page.getByTestId('editor')).toBeVisible();

  // Nothing changed: the button is not clickable — no useless request.
  await expect(page.getByTestId('editor-save')).toBeDisabled();

  await page.getByTestId('editor-add-filter').click();
  await expect(page.locator('.react-flow__node')).toHaveCount(5);
  // An unconnected node: the pipeline can no longer be exported, and the screen says so.
  await expect(page.getByTestId('editor-problem')).toBeVisible();
  await expect(page.getByTestId('editor-export')).toBeDisabled();
  await shoot(page, 'wave1-editor-node-orphan');

  const patches: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH') patches.push(request.postData() ?? '');
  });
  await page.getByTestId('editor-save').click();
  await expect.poll(() => patches.length).toBe(1);
  // Legacy convention kept: the graph lives in `metadata.flow`.
  expect(patches[0]).toContain('/metadata/flow');
  expect(patches[0]).toContain('"op":"replace"');

  expect(errors).toEqual([]);
});

test('code export calls POST /code?download with the low-code DAG as multipart', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/editor`);
  await page.goto(`/${TENANT}/editor/gph_conso`);
  await expect(page.getByTestId('editor-valid')).toBeVisible();

  const posted: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'POST') posted.push(`${request.url()} ${request.postData() ?? ''}`);
  });

  const download = page.waitForEvent('download');
  await page.getByTestId('editor-export').click();
  await page.getByTestId('editor-export-pyspark').click();
  const file = await download;
  expect(file.suggestedFilename()).toContain('pyspark');

  // The monolith does not expose `/tasks/actions` (measured: 404): the export goes through the `code`
  // module, which relays the DAG to the low-code service.
  const exports = posted.filter((entry) => entry.includes('/code?download'));
  expect(exports).toHaveLength(1);
  expect(exports[0]).toContain('source=etl');
  expect(exports[0]).toContain('destination=pyspark');
  expect(posted.filter((entry) => entry.includes('/tasks/actions'))).toHaveLength(0);
  await shoot(page, 'wave1-editor-export');

  expect(errors).toEqual([]);
});

test('creating a graph leads to a blank canvas, without errors', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/editor`);

  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL(`**/${TENANT}/editor/new`);
  await page.locator('#field-name').fill('Invalid Graph');
  await page.getByTestId('graph-form-submit').click();
  await expect(page.getByText('Lettres minuscules, chiffres et tirets uniquement.')).toBeVisible();

  await page.locator('#field-name').fill('new-pipeline');
  await page.getByTestId('graph-form-submit').click();
  await page.waitForURL(new RegExp(`/${TENANT}/editor/gph_.+`));

  // Blank canvas: no error state, a message that says what is missing.
  await expect(page.getByTestId('editor')).toBeVisible();
  await expect(page.locator('.react-flow__node')).toHaveCount(0);
  await expect(page.getByTestId('editor-problem')).toBeVisible();
  await shoot(page, 'wave1-editor-blank');

  expect(errors).toEqual([]);
});

test('a graph that cannot be found shows “notfound”, not a broken canvas', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/editor`);
  await page.goto(`/${TENANT}/editor/gph_missing`);

  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
  await expect(page.locator('.react-flow')).toHaveCount(0);
  expect(errors).toEqual([]);
});
