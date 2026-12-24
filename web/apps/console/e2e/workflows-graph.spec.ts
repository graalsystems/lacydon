// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Smoke tests of complete workflows (ADR 0102, 2026-11-03) on mocks:
 *   - the graph editor: create a workflow (palette, per-type panel, fan-out / fan-in links,
 *     server validation, JSON tab) then modify the "conso-complete" workflow;
 *   - "Run" with the form generated from the `inputs`;
 *   - a run page: graph colored by status, items of a fan-out, outputs, approval.
 * Each screen renders without console errors and leaves a capture in `docs/design/routes/`.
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

/** Connects two canvas nodes by their handles (output → input). */
async function link(page: Page, from: string, to: string) {
  const source = page.getByTestId(`step-node-${from}`).locator('.react-flow__handle.source');
  const target = page.getByTestId(`step-node-${to}`).locator('.react-flow__handle.target');
  const start = (await source.boundingBox())!;
  const end = (await target.boundingBox())!;
  await page.mouse.move(start.x + start.width / 2, start.y + start.height / 2);
  await page.mouse.down();
  await page.mouse.move(end.x + end.width / 2, end.y + end.height / 2, { steps: 12 });
  await page.mouse.up();
}

/** Refits the canvas: after a layout, all nodes are on screen. */
async function fit(page: Page) {
  await page.locator('.react-flow__controls-fitview').click();
  await page.waitForTimeout(150);
}

async function choose(panel: Locator, page: Page, label: string, option: string | RegExp) {
  await panel.getByRole('combobox', { name: label }).click();
  await page.getByRole('option', { name: option }).first().click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('graph editor: create a fan-out / fan-in workflow, validated by the server', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows`);
  // "New workflow" opens the editor.
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/editor`);
  const editor = page.getByTestId('workflow-editor');
  await expect(editor).toBeVisible();
  await expect(page.getByTestId('workflow-editor-invalid')).toBeVisible();

  // Workflow settings (panel displayed when no step is selected).
  const settings = page.getByTestId('workflow-settings-panel');
  await settings.locator('#field-wfName').fill('conso-graph');
  await settings.getByTestId('workflow-input-add').click();
  await settings.locator('[id="field-input.0.name"]').fill('mois');

  // An HTTP call…
  await page.getByTestId('workflow-palette-http').click();
  const panel = page.getByTestId('workflow-step-panel');
  await expect(panel).toContainText('Appel HTTP');
  await panel.locator('#field-url').fill('https://odre.opendatasoft.com/api/regions');
  // … then a fan-out job over its response…
  await page.getByTestId('workflow-palette-job').click();
  await choose(panel, page, 'Job', /eco2mix-ingest/u);
  // … then an AI agent and an approval, both after the job (fan-out), and a final job (fan-in).
  await page.getByTestId('workflow-palette-agent').click();
  await panel.locator('#field-prompt').fill('Summarize the extracted consumption.');
  await page.getByTestId('workflow-palette-approval').click();
  await page.getByTestId('workflow-palette-job').click();
  await choose(panel, page, 'Job', /conso-regionale-daily/u);

  await page.getByTestId('workflow-editor-layout').click();
  await fit(page);
  const edges = page.locator('.react-flow__edge');
  await link(page, 'http-1', 'job-1');
  await expect(edges).toHaveCount(1);
  await link(page, 'job-1', 'agent-1');
  await expect(edges).toHaveCount(2);
  await link(page, 'job-1', 'approval-1');
  await expect(edges).toHaveCount(3);
  await link(page, 'agent-1', 'job-2');
  await expect(edges).toHaveCount(4);
  await link(page, 'approval-1', 'job-2');
  await expect(edges).toHaveCount(5);
  await page.getByTestId('workflow-editor-layout').click();

  // The fan-out of step job-1 cites the output of the upstream step (reference insertion).
  await page.getByTestId('step-node-job-1').click();
  await expect(panel.locator('#field-name')).toHaveValue('job-1');
  await panel.locator('#field-for_each').fill('{{ steps["http-1"].outputs.body.regions }}');
  await panel.locator('#field-max_parallel').fill('2');
  await expect(panel).toContainText('http-1');

  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await expect(page.locator('.react-flow__edge')).toHaveCount(5);
  await page.getByTestId('step-node-agent-1').click();
  await expect(panel.getByTestId('workflow-step-references')).toContainText('steps["job-1"].outputs');
  await shoot(page, 'workflows-graph-creation');

  // JSON tab: the definition sent, links included; back to the graph.
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json');
  await expect(json.locator('textarea')).toHaveValue(/"depends": \[\s+"agent-1",\s+"approval-1"\s+\]/u);
  await json.getByTestId('workflow-editor-json-apply').click();
  await expect(page.getByTestId('workflow-editor-canvas')).toBeVisible();

  await page.getByTestId('workflow-editor-save').click();
  await page.waitForURL((url) => /\/workflows\/wf_[a-z0-9]+$/u.test(url.pathname));
  await expect(page.getByTestId('workflow-detail')).toContainText('conso-graph');
  expect(errors).toEqual([]);
});

test('graph editor: edit an existing workflow, problem reported then fixed', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete`);
  await page.getByTestId('workflow-edit-graph').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complete/editor'));
  await expect(page.locator('.react-flow__node')).toHaveCount(7);
  await expect(page.locator('.react-flow__edge')).toHaveCount(7);
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });

  // A template that cites a step that is not upstream: flagged on the node and in the list.
  await page.getByTestId('step-node-ai-summary').click();
  const panel = page.getByTestId('workflow-step-panel');
  await panel.locator('#field-prompt').fill('Summarize {{ steps.publish.outputs }}');
  await expect(page.getByTestId('workflow-editor-problems')).toContainText('n’est pas une étape en amont');
  await expect(page.getByTestId('step-node-ai-summary')).toContainText('1');
  await shoot(page, 'workflows-graph-edition-problem');

  await panel.locator('#field-prompt').fill('Summarize ');
  await panel.getByRole('button', { name: '{{ steps.extract.outputs }}' }).click();
  await expect(panel.locator('#field-prompt')).toHaveValue('Summarize {{ steps.extract.outputs }}');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await page.getByTestId('workflow-editor-save').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complete'));
  expect(errors).toEqual([]);
});

test('start with parameters: form generated from the declared inputs', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete`);
  await page.getByTestId('workflow-run-now').click();
  const dialog = page.getByTestId('workflow-launch-dialog');
  await expect(dialog).toBeVisible();
  await expect(dialog).toContainText('mois');
  await expect(dialog).toContainText('threshold_lines');
  await dialog.getByTestId('workflow-launch-form-submit').click();
  await expect(dialog.locator('[id="field-param:mois-error"]')).toBeVisible();
  await dialog.locator('[id="field-param:mois"]').fill('2026-10-01');
  await dialog.locator('[id="field-param:threshold_lines"]').fill('dix');
  await dialog.getByTestId('workflow-launch-form-submit').click();
  await expect(dialog.locator('[id="field-param:threshold_lines-error"]')).toBeVisible();
  await dialog.locator('[id="field-param:threshold_lines"]').fill('500');
  await shoot(page, 'workflows-launch-settings');
  await dialog.getByTestId('workflow-launch-form-submit').click();
  await page.waitForURL((url) => /\/workflows\/wf_conso_complete\/runs\/wfr_/u.test(url.pathname));
  expect(errors).toEqual([]);
});

test('run: graph by status, fan-out, outputs, approval decided', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete/runs/wfr_complete_3`);
  const graph = page.getByTestId('workflow-run-graph');
  await expect(graph).toBeVisible();
  await expect(graph.getByTestId('step-node-list-regions')).toHaveAttribute('data-status', 'succeeded');
  await expect(graph.getByTestId('step-node-extract')).toHaveAttribute('data-status', 'succeeded');
  await expect(graph.getByTestId('step-node-wait-meteo')).toHaveAttribute('data-status', 'running');
  await expect(graph.getByTestId('step-node-validation')).toHaveAttribute('data-status', 'running');
  await expect(graph.getByTestId('step-node-publish')).toHaveAttribute('data-status', 'queued');
  await expect(graph.getByTestId('step-node-extract')).toContainText('3 éléments');

  // The pending approval is selected by default: its progress is displayed.
  const details = page.getByTestId('workflow-run-step-details');
  await expect(details).toContainText('waiting for approval');

  // The fan-out: three items, one of which retried; step outputs expanded.
  await graph.getByTestId('step-node-extract').click();
  await expect(details.getByTestId('workflow-run-items').locator(':scope > details')).toHaveCount(3);
  await expect(details.getByTestId('workflow-run-outputs').first()).toContainText('Bretagne');
  await details.getByTestId('workflow-run-items').locator(':scope > details > summary').nth(1).click();
  await expect(details).toContainText('OOMKilled');
  await shoot(page, 'workflows-run-graph');

  // Approve, with a comment: the run resumes, the next step starts.
  await page.getByTestId('workflow-approve-validation').click();
  const decision = page.getByTestId('workflow-decision-dialog');
  await decision.locator('#field-comment').fill('Figures match the RTE report.');
  await shoot(page, 'workflows-run-approval');
  await decision.getByTestId('workflow-decision-form-submit').click();
  await expect(page.getByTestId('workflow-run-approvals')).toHaveCount(0);
  await expect(graph.getByTestId('step-node-validation')).toHaveAttribute('data-status', 'succeeded');
  await expect(graph.getByTestId('step-node-publish')).toHaveAttribute('data-status', 'pending');
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('history: revisions, graph and JSON of a revision, confirmed restore', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete`);
  await page.getByRole('tab', { name: 'Historique' }).click();
  const revisions = page.getByTestId('workflow-revisions');
  await expect(revisions.locator('tbody tr')).toHaveCount(3);
  await expect(revisions.locator('tbody tr').first()).toContainText('#3');
  await expect(revisions.getByTestId('workflow-revision-current')).toHaveCount(1);

  // The first revision: three steps, as a graph then as JSON.
  await page.getByTestId('workflow-revision-view-1').click();
  const revision = page.getByTestId('workflow-revision');
  await expect(revision).toContainText('Révision 1');
  await expect(revision.getByTestId('workflow-revision-graph').locator('.react-flow__node')).toHaveCount(3);
  await expect(revision.getByTestId('workflow-revision-diff')).toContainText('modifications à restaurer');
  await revision.scrollIntoViewIfNeeded();
  await shoot(page, 'workflows-history-revision');
  await revision.getByTestId('workflow-revision-tab-json').click();
  await expect(revision.getByTestId('workflow-revision-json')).toContainText('"list-regions"');

  // Restore: confirmation, then a 4th revision that carries the three steps.
  await revision.getByTestId('workflow-revision-restore').click();
  const confirm = page.getByTestId('workflow-revision-confirm');
  await expect(confirm).toContainText('Restaurer la révision 1');
  await shoot(page, 'workflows-history-restore');
  await confirm.getByTestId('workflow-revision-confirm-confirm').click();
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await expect(revisions.locator('tbody tr')).toHaveCount(4);
  await expect(revisions.locator('tbody tr').first()).toContainText('#4');
  await expect(revisions.locator('tbody tr').first()).toContainText('3 étapes');
  await expect(page.getByTestId('workflow-revision')).toHaveCount(0);
  // The oldest one is now identical to the current definition: nothing to restore.
  await page.getByTestId('workflow-revision-view-1').click();
  await expect(page.getByTestId('workflow-revision-diff')).toContainText('Identique');
  await expect(page.getByTestId('workflow-revision-restore')).toBeDisabled();
  expect(errors).toEqual([]);
});

test('settings in the editor: schedule, signed notification, SLA, template, four eyes', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete`);
  await page.getByTestId('workflow-edit-graph').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complete/editor'));
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  const settings = page.getByTestId('workflow-settings-panel');

  // Schedule: cron, its infrastructure; an invalid cron is flagged.
  await choose(settings, page, 'Déclenchement', 'Planifié (cron)');
  await settings.locator('#field-cronExpression').fill('0 25 * * *');
  await expect(page.getByTestId('workflow-editor-invalid')).toBeVisible();
  await settings.locator('#field-cronExpression').fill('0 6 * * 1-5');
  // The tenant's only usable infrastructure is selected by default (decision of 2026-11-05).
  const infrastructure = settings.getByRole('combobox', { name: 'Infrastructure des runs planifiés' });
  await expect(infrastructure).toContainText('graal-run');
  await choose(settings, page, 'Échéances manquées', 'Les ignorer');

  // A webhook notification on failure, and the SLA.
  await settings.getByTestId('workflow-notification-add').click();
  const dialog = page.getByTestId('workflow-notification-dialog');
  await dialog.locator('#field-url').fill('https://hooks.energie.example/graal');
  await dialog.getByTestId('workflow-notification-form-submit').click();
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await expect(settings.getByTestId('workflow-notification')).toHaveCount(1);
  await settings.locator('#field-slaMaxAge').fill('93600');
  await settings.locator('#field-slaSlowFactor').fill('3');
  await settings.locator('#field-slaTimeoutFraction').fill('1.5');
  await expect(page.getByTestId('workflow-editor-problems')).toContainText('plus de 0, au plus 1');
  await settings.locator('#field-slaTimeoutFraction').fill('0.9');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await settings.getByTestId('workflow-settings-schedule').scrollIntoViewIfNeeded();
  await shoot(page, 'workflows-graph-settings');

  // The AI agent takes a gateway model; the approval requires four eyes.
  await page.getByTestId('step-node-ai-summary').click();
  const panel = page.getByTestId('workflow-step-panel');
  await choose(panel, page, 'Modèle', 'mistral-small · chat');
  await page.getByTestId('step-node-validation').click();
  await panel.locator('#field-forbid_self_approval').click();
  await expect(panel.locator('#field-forbid_self_approval')).toHaveAttribute('aria-checked', 'true');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await shoot(page, 'workflows-graph-four-eyes');
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json').locator('textarea');
  await expect(json).toHaveValue(/"model": "mistral-small"/u);
  await expect(json).toHaveValue(/"forbid_self_approval": true/u);
  await expect(json).toHaveValue(/"cron_expression": "0 6 \* \* 1-5"/u);
  await page.getByTestId('workflow-editor-tab-graph').click();

  // Save: the secret of the new webhook is shown once, then the detail.
  await page.getByTestId('workflow-editor-save').click();
  const secret = page.getByTestId('alert-secret-dialog');
  await expect(secret.getByTestId('alert-secret-value')).toHaveText(/^[0-9a-f]{64}$/u);
  await secret.getByTestId('alert-secret-done').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complete'));
  await expect(page.getByTestId('workflow-schedule')).toContainText('0 6 * * 1-5');
  await page.getByRole('tab', { name: 'Historique' }).click();
  await expect(page.getByTestId('workflow-revisions').locator('tbody tr')).toHaveCount(4);

  // Four eyes: whoever launched the run cannot approve the step.
  await page.getByRole('tab', { name: 'Runs' }).click();
  await page.getByTestId('workflow-runs').getByText('#3', { exact: true }).click();
  await page.waitForURL((url) => url.pathname.endsWith('/runs/wfr_complete_3'));
  await page.getByTestId('workflow-approve-validation').click();
  await page.getByTestId('workflow-decision-dialog').getByTestId('workflow-decision-form-submit').click();
  await expect(page.getByText('Décision refusée')).toBeVisible();
  await expect(page.getByTestId('workflow-run-approvals')).toBeVisible();
  // The console logs the 403 of the refused decision ("Failed to load resource"): the only allowed deviation.
  expect(errors.filter((error) => !/status of 403/u.test(error))).toEqual([]);
});

test('cron without infrastructure, several usable: nothing chosen automatically, the message leads to the field', async ({
  page,
}) => {
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.infrastructures', 'several'));
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complete/editor`);
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  const settings = page.getByTestId('workflow-settings-panel');
  await choose(settings, page, 'Déclenchement', 'Planifié (cron)');
  await settings.locator('#field-cronExpression').fill('0 6 * * 1-5');
  await expect(page.getByTestId('workflow-editor-problems')).toContainText('lance ses runs seul');
  await page.getByTestId('workflow-editor-problem-setting').first().click();
  await expect(settings.locator('#field-infrastructureId')).toBeFocused();
  await choose(settings, page, 'Infrastructure des runs planifiés', 'graal-run-2');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  expect(errors).toEqual([]);
});

test('“New workflow”: the editor from the overview, project choice outside a project', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/workflows/editor`);
  const picker = page.getByTestId('workflow-project-picker');
  await expect(picker).toBeVisible();
  await shoot(page, 'workflows-new-choice-project');
  await picker.getByTestId('workflow-project-prj_conso').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/editor`);
  await expect(page.getByTestId('workflow-editor')).toBeVisible();

  await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Vue d’ensemble' }).click();
  await page.waitForURL((url) => url.pathname === PROJECT);
  await expect(page.getByTestId('overview-workflow-wizard')).toBeVisible();
  await page.getByTestId('overview-new-workflow').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/editor`);
  await expect(page.getByTestId('workflow-editor')).toBeVisible();
  expect(errors).toEqual([]);
});

test.describe('mode clair', () => {
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => {
      localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: 'light' }));
    });
  });

  test('editor and run in light mode', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT}/workflows/wf_conso_complete/editor`);
    await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
    await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
    await page.getByTestId('step-node-validation').click();
    await shoot(page, 'workflows-graph-edition-light');

    await page.goto(`${PROJECT}/workflows/wf_conso_complete/runs/wfr_complete_3`);
    const graph = page.getByTestId('workflow-run-graph');
    await expect(graph.getByTestId('step-node-validation')).toHaveAttribute('data-status', 'running');
    await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
    await shoot(page, 'workflows-run-graph-light');
    expect(errors).toEqual([]);
  });
});
