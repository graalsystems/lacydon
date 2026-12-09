// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Job `beam` en Python (§3.22, graal-api 68f97163) : l'assistant propose le langage ; en Python, il
 * demande un fichier OU un module, masque le jar, la classe et les propriétés -D, et refuse avant
 * l'envoi ce que `JobManager.checkBeamLanguage` refuserait (module mal formé, chemin absolu ou « .. »).
 * Le job créé montre son langage et son point d'entrée au Résumé.
 *
 * Captures `beam-python-*.png` dans `docs/design/routes/` ; aucune erreur de console. Tout passe par MSW.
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

/** Connexion, puis la cible (avec sa query, ouverte après : `returnTo` ne la transmet pas). */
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

test('beam en Python : langage, module refusé puis corrigé, FlinkRunner ; le Résumé dit le langage et le point d’entrée', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const posted = watchCreations(page);
  await signIn(page, `${NEW_JOB}?type=beam`);
  await expect(page.getByTestId('job-type-beam')).toHaveAttribute('aria-checked', 'true');
  await next(page);
  await page.locator('#field-name').fill('comptage-beam-python');
  await next(page);
  await step(page, 'options');
  await expect(page.getByTestId('job-options-beam')).toBeVisible();

  // Java par défaut : le jar, la classe ; ni fichier ni module. Le DirectRunner n'a pas de cluster Flink.
  await expect(page.locator('#field-beamLanguage')).toContainText('Java');
  await expect(page.locator('#field-mainLibrary')).toBeVisible();
  await expect(page.locator('#field-mainClassName')).toBeVisible();
  await expect(page.locator('#field-beamFile')).toHaveCount(0);
  await expect(page.locator('#field-jobManagerInstanceType')).toHaveCount(0);

  // Python : le point d'entrée, et plus rien de Java.
  await choose(page, 'beamLanguage', 'Python');
  await expect(page.locator('#field-mainLibrary')).toHaveCount(0);
  await expect(page.locator('#field-mainClassName')).toHaveCount(0);
  await expect(page.locator('#field-beamEntryPoint')).toContainText('Fichier');
  await expect(page.locator('#field-beamFile')).toBeVisible();
  await expect(page.locator('#field-beamModule')).toHaveCount(0);

  // Un chemin absolu est refusé avant l'envoi, avec la règle de graal-api.
  await page.locator('#field-beamFile').fill('/workspace/comptage.py');
  await next(page);
  await step(page, 'options');
  await expect(page.locator('#field-beamFile-error')).toContainText('relatif à /workspace');
  await shoot(page, 'beam-python-fichier-refuse', 'job-wizard');

  // Par module : un nom non pointé est refusé, puis corrigé.
  await choose(page, 'beamEntryPoint', 'Module');
  await expect(page.locator('#field-beamFile')).toHaveCount(0);
  await page.locator('#field-beamModule').fill('pipelines.comptage; echo');
  await next(page);
  await step(page, 'options');
  await expect(page.locator('#field-beamModule-error')).toContainText('Module Python invalide');
  await page.locator('#field-beamModule').fill('pipelines.comptage');

  // FlinkRunner : le cluster du run apparaît.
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
  await expect(review).toContainText('pipelines.comptage');
  await expect(review).not.toContainText('Bibliothèque principale');
  await shoot(page, 'beam-python-recapitulatif', 'job-wizard');
  await page.getByTestId('job-wizard-finish').click();
  await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
  await expect(page.getByRole('heading', { name: 'comptage-beam-python' })).toBeVisible();

  expect(posted).toHaveLength(1);
  const options = posted[0]!['options'] as Record<string, unknown>;
  expect(options).toMatchObject({
    type: 'beam',
    language: 'python',
    module: 'pipelines.comptage',
    runner: 'flink',
    number_task_managers: 2,
  });
  for (const key of ['main_library', 'main_class_name', 'properties', 'file'])
    expect(options).not.toHaveProperty(key);

  // Le Résumé : le langage et le point d'entrée, pas les champs Java.
  const summary = page.getByTestId('job-type-summary');
  await expect(summary.getByTestId('job-option-beamLanguage')).toContainText('Python');
  await expect(summary.getByTestId('job-option-beamEntryPoint')).toContainText('Module');
  await expect(summary.getByTestId('job-option-beamModule')).toContainText('pipelines.comptage');
  await expect(summary.getByTestId('job-option-mainLibrary')).toHaveCount(0);
  await shoot(page, 'beam-python-resume');
  expect(errors).toEqual([]);
});
