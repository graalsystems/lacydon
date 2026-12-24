// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Console fixes requested by Vincent on 2026-10-30 (prod `app.graal.systems`, image f3887d95):
 *
 *  9. a job’s name leads to the JOB, no longer to its last run; the "Last run" column leads to the run;
 * 10. one logo per technology (job types, warehouse engines, streams, workspaces, endpoints, connections);
 * 12. `/$tenant/streams` renders: `GET /streams` returns a PAGE, the contract says an array;
 * 13. the Agents panel goes ABOVE the page (sheet), without shifting it;
 * 14. instance types: memory, storage and GPU readable (the server returns bytes, "536870912B").
 *
 * Screenshots `corrections-*.png` in `docs/design/routes/`; no console error.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';

function watchConsole(page: Page) {
  const errors: string[] = [];
  const resources: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) resources.push(message.text());
    else errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors, resources };
}

function clean(watch: ReturnType<typeof watchConsole>) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toEqual([]);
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

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('9 + 10 — jobs: the name leads to the job, “Last run” to the run, one logo per technology', async ({
  page,
}) => {
  const watch = watchConsole(page);
  await signIn(page, `${PROJECT}/jobs`);
  const row = page.getByRole('row', { name: /conso-regionale-daily/u });
  const name = row.getByRole('link', { name: 'conso-regionale-daily' });
  await expect(name).toHaveAttribute('href', /\/jobs\/[^/]+$/u);
  await expect(row.getByTestId(/^last-run-link-/u)).toHaveAttribute('href', /\/jobs\/[^/]+\/runs\/[^/]+$/u);
  // Technology logos (monochrome, tokens): Spark and Python at least in the mock’s table.
  await expect(page.locator('[data-slot="tech-logo"][data-tech="cib:apache-spark"]').first()).toBeVisible();
  await expect(page.locator('[data-slot="tech-logo"][data-tech="bx:bxl-python"]').first()).toBeVisible();
  await shoot(page, 'corrections-jobs-logos');
  await name.click();
  await page.waitForURL((url) => /\/jobs\/[^/]+$/u.test(url.pathname));
  await expect(page.getByRole('heading', { name: 'conso-regionale-daily' })).toBeVisible();
  clean(watch);
});

test('10 — job wizard: logos in the type choice', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, `${PROJECT}/jobs/new`);
  await expect(
    page.getByTestId('job-type-spark').locator('[data-slot="tech-logo"][data-tech="cib:apache-spark"]'),
  ).toBeVisible();
  await expect(
    page
      .getByTestId('job-type-database-migration')
      .locator('[data-slot="tech-logo"][data-tech="eos-icons:database-migration"]'),
  ).toBeVisible();
  await shoot(page, 'corrections-assistant-job-logos');
  clean(watch);
});

test('10 — SQL warehouses and workspaces: engine logo', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, `/${TENANT}/sql`);
  await expect(page.locator('[data-slot="tech-logo"][data-tech="simple-icons:trino"]').first()).toBeVisible();
  await shoot(page, 'corrections-warehouses-logos');
  await page.goto(`/${TENANT}/workspaces`);
  await expect(page.getByTestId('workspaces-list')).toBeVisible();
  await expect(page.locator('[data-slot="tech-logo"][data-tech="cib:jupyter"]').first()).toBeVisible();
  await shoot(page, 'corrections-spaces-logos');
  clean(watch);
});

test('12 — /streams renders on the PAGE the backend returns (prod: broken screen, API returning 200)', async ({
  page,
}) => {
  const watch = watchConsole(page);
  const listed = page.waitForResponse((response) =>
    /\/api\/v1\/streams$/u.test(new URL(response.url()).pathname),
  );
  await signIn(page, `/${TENANT}/streams`);
  const body = (await (await listed).json()) as unknown;
  expect(Array.isArray(body)).toBe(false);
  const list = page.getByTestId('streams-list');
  await expect(list.getByRole('row')).not.toHaveCount(1);
  await expect(
    list.locator('[data-slot="tech-logo"][data-tech="simple-icons:apachekafka"]').first(),
  ).toBeVisible();
  await shoot(page, 'corrections-streams');
  clean(watch);
});

test('13 — the Agents panel goes over the project page, without shifting it', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, PROJECT);
  await expect(page.getByTestId('project-overview')).toBeVisible();
  const main = page.locator('main').first();
  const before = await main.boundingBox();
  await page
    .getByRole('button', { name: /Agents/u })
    .first()
    .click();
  const sheet = page.getByTestId('agents-sheet');
  await expect(sheet).toBeVisible();
  await expect(sheet).toHaveAttribute('role', 'dialog');
  // No shift: the content area keeps position and width (before: 400 px less).
  const after = await main.boundingBox();
  expect([after?.x, after?.width]).toEqual([before?.x, before?.width]);
  // Focus is trapped in the panel.
  await page.keyboard.press('Tab');
  expect(
    await page.evaluate(() => Boolean(document.activeElement?.closest('[data-testid="agents-sheet"]'))),
  ).toBe(true);
  await shoot(page, 'corrections-panel-agents');
  await page.keyboard.press('Escape');
  await expect(sheet).toHaveCount(0);
  clean(watch);
});

test('14 — instance types: memory, storage and GPU readable', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, `/${TENANT}/resources/instance-types`);
  const list = page.getByTestId('instance-types-list');
  const gpu = list.getByRole('row', { name: /Standard_GPU_N8_v1/u });
  await expect(gpu).toContainText(/64\sGo/u);
  await expect(gpu).toContainText(/200\sGo/u);
  await expect(gpu).toContainText(/1 GPU · 24\sGo/u);
  await expect(list).not.toContainText(/\d{6,}B/u);
  await shoot(page, 'corrections-types-instance');
  await list.getByRole('link', { name: 'Standard_GPU_N8_v1' }).click();
  await expect(page.getByTestId('instance-type-summary')).toContainText(/64\sGo/u);
  await expect(page.getByTestId('instance-type-summary')).not.toContainText(/\d{6,}B/u);
  await shoot(page, 'corrections-type-instance');
  clean(watch);
});
