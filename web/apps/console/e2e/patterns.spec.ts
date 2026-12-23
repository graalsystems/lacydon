// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the three pattern reference screens (J3). Repository definition of done:
 * the route renders **without a single console error**, and leaves a capture.
 *
 * Everything goes through MSW (`GRAAL_MOCKS=1` in public/env.js): `graal-api` never started.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';

/**
 * `allowResourceErrors`: Chromium logs "Failed to load resource …" for EVERY
 * 4xx/5xx response, including the 501 `feature_disabled` this test provokes on purpose. It is not an
 * application error — same convention as `e2e/routes.spec.ts`.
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

test('ResourceListPage — /$tenant/projects: sort, search, in-memory pagination', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects`);

  await expect(page.getByRole('heading', { name: 'Projets' })).toBeVisible();
  await expect(page.getByTestId('projects-list')).toBeVisible();
  await expect(page.getByRole('row')).not.toHaveCount(0);
  await expect(page.getByTestId('projects-list-range')).toContainText('4');
  await shoot(page, 'patterns-projects-list');

  // Search: in-memory filter (GET /projects takes neither `q` nor `sort`).
  await page.getByTestId('projects-list-search').fill('meteo');
  await expect(page.getByRole('row')).toHaveCount(2);
  await page.getByTestId('projects-list-search').fill('missing');
  await expect(page.getByTestId('resource-state-no-results')).toBeVisible();
  await shoot(page, 'patterns-projects-none-result');
  await page.getByTestId('projects-list-clear-filters').click();
  await expect(page.getByRole('row')).not.toHaveCount(1);

  expect(errors).toEqual([]);
});

test('ResourceForm — /$tenant/projects/new: zod, then creation and redirect', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects`);
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL(`**/${TENANT}/projects/new`);
  await expect(page.getByRole('heading', { name: 'Nouveau projet' })).toBeVisible();

  // Pattern fields carry a stable id `#field-<nom>`: a language-independent locator.
  await page.locator('#field-name').fill('Project Invalide');
  await page.getByTestId('project-form-submit').click();
  await expect(page.getByText('Lettres minuscules, chiffres et tirets uniquement.')).toBeVisible();
  await shoot(page, 'patterns-project-form');

  await page.locator('#field-name').fill('new-project');
  await page.getByTestId('project-form-submit').click();
  // After creation, we land on the canonical URL of the project — since the port of
  // `vague-1/project-overview.md`, it is its overview, and no longer a redirect.
  await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_[a-z_]+$`));
  await expect(page.getByTestId('project-overview')).toBeVisible();
  // A new project: each section of its content states its empty state (#652); we read the jobs one.
  await expect(page.getByTestId('project-contents-jobs').getByTestId('resource-state-empty')).toBeVisible();
  await shoot(page, 'patterns-project-overview-empty');

  expect(errors).toEqual([]);
});

test('ResourceDetailPage — job detail: 6 tabs, costs, JSON Patch, Can', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/prj_conso/jobs`);

  // Job from the MSW seed (`features/design-lab/fixtures.ts`), project `prj_conso`.
  await page.goto(`/${TENANT}/projects/prj_conso/jobs/job_8f2c`);
  await expect(page.getByTestId('job-detail')).toBeVisible();
  await expect(page.getByTestId('tab-summary')).toBeVisible();
  await expect(page.getByTestId('tab-permissions')).toBeVisible();
  await shoot(page, 'patterns-job-detail-summary');

  // Costs tab: `GET /costs?for=job&job=<id>` (2026-10-05; before `for=job:<id>`, refused by the
  // backend) — the job's cost over 365 days.
  await page.getByTestId('tab-costs').click();
  await expect(page.getByTestId('job-costs')).toContainText('€');
  await shoot(page, 'patterns-job-detail-costs');

  // Runs tab: nested list, paginated in memory.
  await page.getByTestId('tab-runs').click();
  await expect(page.getByTestId('job-runs')).toBeVisible();

  // Permissions tab: /job/grant is not granted → button visible, disabled.
  await page.getByTestId('tab-permissions').click();
  await expect(page.getByTestId('job-grant-roles')).toBeDisabled();
  await shoot(page, 'patterns-job-detail-can');

  // Definition tab: editing with JSON Patch.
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

test('Wizard — /$tenant/projects/$projectId/workflows/new: cron validated, going back without loss', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_conso/workflows`);

  await expect(page.getByRole('heading', { name: 'Workflows' })).toBeVisible();
  // 4 since ADR 0102 (seed workflow "conso-complete").
  await expect(page.getByTestId('workflows-list-range')).toContainText('4');
  await shoot(page, 'patterns-workflows-list');

  // "New workflow" opens the graph editor (ADR 0102); the wizard remains a secondary button.
  await page.getByTestId('workflows-open-wizard').click();
  await page.waitForURL(`**/workflows/new`);
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'basics');

  // Step 1 empty: we cannot pass.
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'basics');

  await page.locator('#field-name').fill('conso-new');
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');

  // "Tasks" step (lot L1): a step with no name or job does not pass; a job of the project does.
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');
  await page.locator('#field-task1Name').fill('ingestion');
  await page.locator('#field-task1Ref').click();
  await page.getByRole('option').first().click();
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'schedule');

  // Invalid cron: step 2 cannot be passed (the legacy let anything through).
  await page.locator('#field-cronExpression').fill('99 * * * *');
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'schedule');
  await shoot(page, 'patterns-workflow-assistant-cron-invalid');

  await page.getByRole('button', { name: 'Tous les jours à 6 h' }).click();
  await page.getByTestId('workflow-wizard-next').click();
  await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'review');
  await expect(page.getByTestId('workflow-review')).toContainText('0 6 * * *');
  await shoot(page, 'patterns-workflow-assistant-recap');

  // Going back: nothing is lost.
  await page.getByTestId('workflow-wizard-previous').click();
  await page.getByTestId('workflow-wizard-previous').click();
  await expect(page.locator('#field-task1Name')).toHaveValue('ingestion');
  await page.getByTestId('workflow-wizard-previous').click();
  await expect(page.locator('#field-name')).toHaveValue('conso-new');

  await page.getByTestId('workflow-wizard-next').click();
  await page.getByTestId('workflow-wizard-next').click();
  await page.getByTestId('workflow-wizard-next').click();
  await page.getByTestId('workflow-wizard-finish').click();
  await page.waitForURL(`**/${TENANT}/projects/prj_conso/workflows`);
  await expect(page.getByRole('cell', { name: 'conso-new' })).toBeVisible();

  expect(errors).toEqual([]);
});

test('the patterns hold in both modes of the graal-night theme', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects`);

  for (const mode of ['dark', 'light'] as const) {
    await page.evaluate((next) => {
      localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: next }));
    }, mode);
    // "Feature unavailable" (the Costs tab of a warehouse, without a cost dimension in the backend)
    // must remain neutral and readable in both modes.
    await page.goto(`/${TENANT}/sql/dwh_trino_conso?tab=costs`);
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'graal-night');
    await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
    await expect(page.getByTestId('resource-state-unavailable')).toBeVisible();
    await shoot(page, `patterns-unavailable-${mode}`);
  }

  expect(errors).toEqual([]);
});
