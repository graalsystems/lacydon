// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Vincent's feedback of 2026-11-04 (prod, tenant `operator`, project `client360`):
 *  1. "we cannot see or modify the Docker image of jobs" (docker job);
 *  3. "we cannot see which configuration the dbt job has", neither in Summary nor in Definition.
 *
 * The Summary (read) and Definition (editing, JSON Patch) tabs of a job show its type-SPECIFIC
 * options, with the fields of the wizard registry. Mock jobs: `job_dock1` (docker,
 * `init_steps`, sealed `credentials`) and `job_dbt1` (dbt, project in the image).
 *
 * `options-job-*.png` captures in `docs/design/routes/`; no console error.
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

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

/** The bodies of the PATCHes sent by the page, in order. */
function watchPatches(page: Page) {
  const patches: { op: string; path: string; value?: unknown }[][] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH' && request.url().includes('/jobs/'))
      patches.push(JSON.parse(request.postData() ?? '[]') as { op: string; path: string }[]);
  });
  return patches;
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('1 — docker job: image, command, environment read in the Summary; the image is edited in Definition', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const patches = watchPatches(page);
  await signIn(page, `${PROJECT}/jobs/job_dock1`);
  await expect(page.getByRole('heading', { name: 'controle-policies' })).toBeVisible();

  const summary = page.getByTestId('job-type-summary');
  await expect(summary).toContainText('Configuration Docker');
  await expect(summary.getByTestId('job-option-image')).toContainText(
    'harbor.example.com/energie/policies:2.3.1',
  );
  await expect(summary.getByTestId('job-option-command')).toContainText('python -m policies.control');
  await expect(summary.getByTestId('job-option-env')).toContainText('REGION=fr-ouest');
  await expect(summary.getByTestId('job-option-parameters')).toContainText('--date 2026-11-03 --dry-run');
  // `init_steps` has no field: read as is. `credentials` is sealed: never displayed.
  await expect(summary.getByTestId('job-option-raw-init_steps')).toContainText('alembic upgrade head');
  await expect(summary.getByTestId('job-option-raw-credentials')).toContainText('••••••••');
  await expect(summary).not.toContainText('enc:v1:');
  await shoot(page, 'options-job-docker-summary');

  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  await expect(form).toBeVisible();
  await expect(form.locator('#field-image')).toHaveValue('harbor.example.com/energie/policies:2.3.1');
  await expect(form.locator('#field-command')).toHaveValue('python -m policies.control');
  await expect(page.getByTestId('job-definition-unedited')).toContainText('init_steps');
  // Decision B of 2026-11-26: a continuous job no longer has an Ingress — the port is not "exposed", it is served
  // inside the cluster by the Service continuous-job-<id du job>.
  await expect(form.getByRole('textbox', { name: /^Port du conteneur/u })).toBeVisible();
  await expect(form).toContainText('Aucune URL publique');
  await expect(form).not.toContainText('Port exposé');

  // An invalid image reference is refused BEFORE sending.
  await form.locator('#field-image').fill('bad image');
  await page.getByTestId('job-definition-form-submit').click();
  await expect(form.locator('#field-image')).toHaveAttribute('aria-invalid', 'true');
  expect(patches).toHaveLength(0);

  await form.locator('#field-image').fill('harbor.example.com/energie/policies:2.4.0');
  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  // A single replacement: init_steps, credentials, env and the rest do not move.
  expect(patches[0]).toEqual([
    { op: 'replace', path: '/options/image', value: 'harbor.example.com/energie/policies:2.4.0' },
  ]);
  await expect(page.getByText('Job enregistré.')).toBeVisible();
  await shoot(page, 'options-job-docker-definition');

  await page.getByTestId('tab-summary').click();
  await expect(page.getByTestId('job-option-image')).toContainText('policies:2.4.0');
  expect(errors).toEqual([]);
});

test('3 — dbt job: command, target, profile, image and project folder, read then modified', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const patches = watchPatches(page);
  await signIn(page, `${PROJECT}/jobs/job_dbt1`);
  await expect(page.getByRole('heading', { name: 'transformation-dbt' })).toBeVisible();

  const summary = page.getByTestId('job-type-summary');
  await expect(summary).toContainText('Configuration dbt');
  await expect(summary.getByTestId('job-option-command')).toContainText('dbt build --select marts');
  await expect(summary.getByTestId('job-option-target')).toContainText('prod');
  await expect(summary.getByTestId('job-option-profile')).toContainText('/opt/dbt/profiles');
  await expect(summary.getByTestId('job-option-dockerImage')).toContainText('dbt-energie:1.8.4');
  await expect(summary.getByTestId('job-option-projectDir')).toContainText('/opt/dbt/energie');
  await expect(summary.getByTestId('job-option-env')).toContainText('DBT_THREADS=4');
  await shoot(page, 'options-job-dbt-summary');

  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  await expect(form.locator('#field-projectDir')).toHaveValue('/opt/dbt/energie');
  await expect(form.locator('#field-dockerImage')).toHaveValue(
    'harbor.example.com/energie/dbt-energie:1.8.4',
  );
  await form.locator('#field-target').fill('revenue');
  await form.locator('#field-command').fill('dbt build --select marts+');
  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  expect(patches[0]).toEqual([
    { op: 'replace', path: '/options/command', value: 'dbt build --select marts+' },
    { op: 'replace', path: '/options/target', value: 'revenue' },
  ]);
  await expect(page.getByText('Job enregistré.')).toBeVisible();
  await shoot(page, 'options-job-dbt-definition');

  await page.getByTestId('tab-summary').click();
  await expect(page.getByTestId('job-option-target')).toContainText('revenue');
  expect(errors).toEqual([]);
});
