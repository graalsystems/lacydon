// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * `beam` job in Python (§3.22, graal-api 68f97163): the wizard offers the language; in Python, it
 * asks for a file OR a module, hides the jar, the class and the -D properties, and refuses before
 * sending what `JobManager.checkBeamLanguage` would refuse (malformed module, absolute path or "..").
 * The created job shows its language and its entry point in the Summary.
 *
 * Screenshots `beam-python-*.png` in `docs/design/routes/`; no console error. Everything goes through MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const PROJECT_HOME = `/${TENANT}/projects/${PROJECT}`;
const NEW_JOB = `${PROJECT_HOME}/jobs/new`;

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string, element?: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  const path = `${SHOTS}/${name}.png`;
  if (element) await page.getByTestId(element).screenshot({ path, animations: 'disabled' });
  else await page.screenshot({ path, animations: 'disabled', fullPage: true });
}

/** Login, then the target (with its query, opened afterwards: `returnTo` does not carry it over). */
async function signIn(page: Page, target: string) {
  const [path] = target.split('?', 1);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname.startsWith(path!));
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  await page.goto(target);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

function watchCreations(page: Page) {
  const posted: Record<string, unknown>[] = [];
  page.on('request', (request) => {
    if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith(`/projects/${PROJECT}/jobs`))
      posted.push(request.postDataJSON() as Record<string, unknown>);
  });
  return posted;
}

const step = (page: Page, id: string) =>
  expect(page.getByTestId('job-wizard')).toHaveAttribute('data-step', id);
const next = (page: Page) => page.getByTestId('job-wizard-next').click();

async function choose(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('beam in Python: language, module refused then corrected, FlinkRunner; the Summary states the language and entry point', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const posted = watchCreations(page);
  await signIn(page, `${NEW_JOB}?type=beam`);
  await expect(page.getByTestId('job-type-beam')).toHaveAttribute('aria-checked', 'true');
  await next(page);
  await page.locator('#field-name').fill('count-beam-python');
  await next(page);
  await step(page, 'options');
  await expect(page.getByTestId('job-options-beam')).toBeVisible();

  // Java by default: the jar, the class; neither file nor module. The DirectRunner has no Flink cluster.
  await expect(page.locator('#field-beamLanguage')).toContainText('Java');
  await expect(page.locator('#field-mainLibrary')).toBeVisible();
  await expect(page.locator('#field-mainClassName')).toBeVisible();
  await expect(page.locator('#field-beamFile')).toHaveCount(0);
  await expect(page.locator('#field-jobManagerInstanceType')).toHaveCount(0);

  // Python: the entry point, and nothing of Java anymore.
  await choose(page, 'beamLanguage', 'Python');
  await expect(page.locator('#field-mainLibrary')).toHaveCount(0);
  await expect(page.locator('#field-mainClassName')).toHaveCount(0);
  await expect(page.locator('#field-beamEntryPoint')).toContainText('Fichier');
  await expect(page.locator('#field-beamFile')).toBeVisible();
  await expect(page.locator('#field-beamModule')).toHaveCount(0);

  // An absolute path is refused before sending, with graal-api’s rule.
  await page.locator('#field-beamFile').fill('/workspace/count.py');
  await next(page);
  await step(page, 'options');
  await expect(page.locator('#field-beamFile-error')).toContainText('relatif à /workspace');
  await shoot(page, 'beam-python-file-refuse', 'job-wizard');

  // By module: a non-dotted name is refused, then corrected.
  await choose(page, 'beamEntryPoint', 'Module');
  await expect(page.locator('#field-beamFile')).toHaveCount(0);
  await page.locator('#field-beamModule').fill('pipelines.count; echo');
  await next(page);
  await step(page, 'options');
  await expect(page.locator('#field-beamModule-error')).toContainText('Module Python invalide');
  await page.locator('#field-beamModule').fill('pipelines.count');

  // FlinkRunner: the run’s cluster appears.
  await choose(page, 'runner', 'flink');
  await expect(page.locator('#field-jobManagerInstanceType')).toBeVisible();
  await page.locator('#field-numberTaskManagers').fill('2');
  await shoot(page, 'beam-python-options', 'job-wizard');
  await next(page);
  await step(page, 'schedule');
  await next(page);
  await step(page, 'advanced');
  await next(page);
  await step(page, 'review');
  const review = page.getByTestId('job-review');
  await expect(review).toContainText('Python');
  await expect(review).toContainText('pipelines.count');
  await expect(review).not.toContainText('Bibliothèque principale');
  await shoot(page, 'beam-python-recap', 'job-wizard');
  await page.getByTestId('job-wizard-finish').click();
  await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
  await expect(page.getByRole('heading', { name: 'count-beam-python' })).toBeVisible();

  expect(posted).toHaveLength(1);
  const options = posted[0]!['options'] as Record<string, unknown>;
  expect(options).toMatchObject({
    type: 'beam',
    language: 'python',
    module: 'pipelines.count',
    runner: 'flink',
    number_task_managers: 2,
  });
  for (const key of ['main_library', 'main_class_name', 'properties', 'file'])
    expect(options).not.toHaveProperty(key);

  // The Summary: the language and the entry point, not the Java fields.
  const summary = page.getByTestId('job-type-summary');
  await expect(summary.getByTestId('job-option-beamLanguage')).toContainText('Python');
  await expect(summary.getByTestId('job-option-beamEntryPoint')).toContainText('Module');
  await expect(summary.getByTestId('job-option-beamModule')).toContainText('pipelines.count');
  await expect(summary.getByTestId('job-option-mainLibrary')).toHaveCount(0);
  await shoot(page, 'beam-python-summary');
  expect(errors).toEqual([]);
});
