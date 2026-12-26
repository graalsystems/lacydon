// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';

const PATH = '/energie-demo/projects/prj_conso/jobs';

test('a reader of the project sees "New job" disabled, with its reason', async ({ page }) => {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.project-reader', '1'));
  await page.goto(`/login?returnTo=${encodeURIComponent(PATH)}`);
  await page.getByLabel('Organisation').fill('energie-demo');
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === PATH);

  const create = page.getByTestId('jobs-new');
  await expect(create).toHaveAttribute('aria-disabled', 'true');
  await page.locator('[data-permission-denied="/project/edit"]').hover();
  await expect(page.getByRole('tooltip')).toContainText('n’avez pas');
  expect(errors).toEqual([]);
});
