// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of orchestration (2026-10-10, ADR 0046) on mocks (`orchestration-handlers.ts`):
 *   - step attempts of a workflow run (one retried step);
 *   - the "Backfills" tab of a scheduled workflow: list, progress, creation, cancellation;
 *   - a project's "Triggers" screen: list, creation of a webhook (secret shown ONCE,
 *     public URL, signed example), event log, activation.
 * Every route renders without console errors and leaves a capture in `docs/design/routes/`.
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

test('workflow run: the step attempts, including a retry', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_daily/runs/wfr_conso_42`);
  const attempts = page.getByTestId('workflow-run-attempts');
  await expect(attempts).toBeVisible();
  await expect(attempts).toContainText('ingest');
  await expect(attempts).toContainText('job run failed');
  // A false condition (2026-10-19): step "Skipped", without a run.
  await expect(attempts.locator('[data-status="skipped"]')).toHaveCount(1);
  await expect(attempts).toContainText('Ignoré');
  await shoot(page, 'orchestration-workflow-run-attempts');
  expect(errors).toEqual([]);
});

test('scheduled workflow: Backfills tab — progress, creation, cancellation', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_daily?tab=backfills`);
  const list = page.getByTestId('workflow-backfills');
  await expect(list).toBeVisible();
  await expect(page.getByTestId('backfill-progress-bf_conso_sept')).toContainText('2');
  await shoot(page, 'orchestration-workflow-backfills');
  await page.getByTestId('backfill-cancel-bf_conso_sept').click();
  await expect(page.getByTestId('backfill-cancel-bf_conso_sept')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('project triggers: list, webhook created (secret once), log, activation', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/triggers`);
  const list = page.getByTestId('project-triggers');
  await expect(list).toBeVisible();
  await expect(list).toContainText('after-ingestion');
  await expect(list).toContainText('ci-deploiement');
  await shoot(page, 'orchestration-triggers');

  // Event log of a trigger.
  await page.getByTestId('trigger-events-trg_after_ingestion').click();
  await expect(page.getByTestId('trigger-events-dialog')).toContainText('run:run_conso_118');
  await shoot(page, 'orchestration-trigger-journal');
  await page.keyboard.press('Escape');

  // Activate the disabled webhook.
  await page.getByTestId('trigger-toggle-trg_ci').click();
  await expect(page.getByTestId('trigger-toggle-trg_ci')).toContainText(/Désactiver|Disable/u);

  // Create a webhook: the secret and the public URL are shown, only once.
  await page.getByRole('button', { name: 'Nouveau déclencheur' }).first().click();
  const form = page.getByTestId('trigger-form');
  await form.locator('#field-name').fill('ci-new');
  await form.getByRole('combobox', { name: 'Événement' }).click();
  await page.getByRole('option', { name: 'Webhook signé' }).click();
  await form.getByRole('combobox', { name: 'Job lancé' }).click();
  await page.getByRole('option').first().click();
  await form.getByTestId('trigger-form-submit').click();
  const secret = page.getByTestId('trigger-secret-dialog');
  await expect(secret).toBeVisible();
  await expect(secret.getByTestId('trigger-secret')).toBeVisible();
  await expect(secret.getByTestId('trigger-webhook-url')).toContainText('/api/v1/triggers/');
  await shoot(page, 'orchestration-trigger-webhook-secret');
  await page.getByTestId('trigger-secret-done').click();
  await expect(list).toContainText('ci-new');
  expect(errors).toEqual([]);
});
