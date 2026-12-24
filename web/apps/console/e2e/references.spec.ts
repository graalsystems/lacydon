// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * References between objects (Vincent's feedback of 2026-11-04, `features/references/`): every
 * displayed id becomes the object's NAME and a link to its page; a translated sentence
 * never interpolates an id; the breadcrumb names the object. Without a single console
 * error; `references-*.png` captures in `docs/design/routes/`. Everything goes through MSW.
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

test('job summary: the execution identity is named and leads to its page', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/jobs/job_8f2c?tab=summary`);

  // Breadcrumb: the job's name, not its id.
  const crumbs = page.getByRole('navigation', { name: 'Fil d’Ariane' });
  await expect(crumbs).toContainText('conso-regionale-daily');
  await expect(crumbs).not.toContainText('job_8f2c');

  const identity = page.locator('[data-reference="identity"]');
  await expect(identity).toHaveText('agent-mcp');
  await expect(identity).toHaveAttribute('href', `/${TENANT}/tokens/agents/idn_agent_mcp`);
  await shoot(page, 'references-job-identity');

  await identity.click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/tokens/agents/idn_agent_mcp`);
  await expect(crumbs).toContainText('agent-mcp');
  await expect(crumbs).not.toContainText('idn_agent_mcp');
  expect(errors).toEqual([]);
});

test('triggers: the subtitle names the project, sources and targets are named links', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/triggers`);
  const list = page.getByTestId('project-triggers');
  await expect(list).toContainText('after-ingestion');
  await expect(page.getByText(/Lancer un job ou un workflow de conso-energie quand/u)).toBeVisible();
  await expect(list).not.toContainText('prj_conso');
  // No target is a raw id: each one is named and linked.
  const targets = list.locator('[data-reference="job"], [data-reference="workflow"]');
  await expect(targets.first()).toBeVisible();
  for (const target of await targets.all()) {
    await expect(target).toHaveAttribute('href', new RegExp(`^${PROJECT}/(jobs|workflows)/`, 'u'));
    await expect(target).not.toHaveText(/^(job|wf|wkf)_/u);
  }
  await shoot(page, 'references-triggers');
  expect(errors).toEqual([]);
});

test('sessions: the project of each session is named, a single request for the whole list', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const projectReads: string[] = [];
  page.on('request', (request) => {
    if (/\/api\/v1\/projects(\/|$|\?)/u.test(new URL(request.url()).pathname))
      projectReads.push(request.url());
  });
  await signIn(page, `/${TENANT}/sessions`);
  const project = page.locator('[data-reference="project"]').first();
  await expect(project).toHaveText('conso-energie');
  await expect(project).toHaveAttribute('href', PROJECT);
  // The project list (already read by the shell) serves all rows: no `GET /projects/{id}`.
  expect(projectReads.filter((url) => /\/projects\/[^/?]+/u.test(new URL(url).pathname))).toEqual([]);
  await shoot(page, 'references-sessions');
  expect(errors).toEqual([]);
});
