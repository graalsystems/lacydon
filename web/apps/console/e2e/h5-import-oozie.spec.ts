// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/** Mêmes conventions que `patterns.spec.ts` : MSW, aucune erreur de console, une capture. */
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

// ADR 0105, lot H5 : l'écran d'import Oozie, sur les faux de MSW (le traducteur est côté graal-api).
test('Import Oozie — /$tenant/projects/$projectId/workflows/import-oozie : essai à blanc, rapport, aucune erreur console', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_conso/workflows`);
  await page.getByTestId('workflows-import-oozie').click();
  await page.waitForURL('**/workflows/import-oozie');
  await expect(page.getByTestId('oozie-import')).toBeVisible();

  // Une ligne de job.properties sans séparateur bloque l'envoi, nommée.
  await page
    .getByTestId('oozie-workflow')
    .fill('<workflow-app name="ventes-quotidien"><start to="a"/></workflow-app>');
  await page.getByTestId('oozie-properties').fill('nameNode=hdfs://nn:8020\nfaute');
  await expect(page.getByTestId('oozie-invalid')).toContainText('ligne 2');
  await expect(page.getByTestId('oozie-dry-run')).toBeDisabled();
  await page.getByTestId('oozie-properties').fill('nameNode=hdfs://nn:8020');

  await page.getByTestId('oozie-dry-run').click();
  await expect(page.getByTestId('oozie-report')).toContainText('Essai à blanc');
  await expect(page.getByTestId('oozie-report-jobs')).toContainText('ventes-quotidien-agregat');
  await expect(page.getByTestId('oozie-report-untranslated')).toContainText('Pig');
  await expect(page.getByTestId('oozie-apply')).toBeDisabled();
  await shoot(page, 'h5-import-oozie-essai');

  expect(errors).toEqual([]);
});
