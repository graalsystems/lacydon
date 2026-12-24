// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/** Same conventions as `patterns.spec.ts`: MSW, no console error, one screenshot. */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';

function watchConsole(page: Page): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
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

// ADR 0105, lot H5: the Oozie import screen, on the MSW fakes (the translator is on the graal-api side).
test('Oozie import — /$tenant/projects/$projectId/workflows/import-oozie: dry run, report, no console error', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_conso/workflows`);
  await page.getByTestId('workflows-import-oozie').click();
  await page.waitForURL('**/workflows/import-oozie');
  await expect(page.getByTestId('oozie-import')).toBeVisible();

  // A job.properties line without a separator blocks sending, and is named.
  await page
    .getByTestId('oozie-workflow')
    .fill('<workflow-app name="sales-daily"><start to="a"/></workflow-app>');
  await page.getByTestId('oozie-properties').fill('nameNode=hdfs://nn:8020\nfaute');
  await expect(page.getByTestId('oozie-invalid')).toContainText('ligne 2');
  await expect(page.getByTestId('oozie-dry-run')).toBeDisabled();
  await page.getByTestId('oozie-properties').fill('nameNode=hdfs://nn:8020');

  await page.getByTestId('oozie-dry-run').click();
  await expect(page.getByTestId('oozie-report')).toContainText('Essai à blanc');
  await expect(page.getByTestId('oozie-report-jobs')).toContainText('sales-daily-agregat');
  await expect(page.getByTestId('oozie-report-untranslated')).toContainText('Pig');
  await expect(page.getByTestId('oozie-apply')).toBeDisabled();
  await shoot(page, 'h5-import-oozie-trial');

  expect(errors).toEqual([]);
});
