// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Retour de Vincent du 2026-11-04 (prod, tenant `operateur`, projet `client360`) :
 *  1. « on ne peut pas voir ou modifier l'image Docker des jobs » (job docker) ;
 *  3. « on ne voit pas quelle configuration a le job dbt », ni dans Résumé ni dans Définition.
 *
 * Les onglets Résumé (lecture) et Définition (édition, JSON Patch) d'un job montrent ses options
 * PROPRES au type, avec les champs du registre de l'assistant. Jobs du mock : `job_dock1` (docker,
 * `init_steps`, `credentials` scellé) et `job_dbt1` (dbt, projet dans l'image).
 *
 * Captures `options-job-*.png` dans `docs/design/routes/` ; aucune erreur de console.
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

/** Les corps des PATCH envoyés par la page, dans l'ordre. */
function watchPatches(page: Page) {
  const patches: { op: string; path: string; value?: unknown }[][] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH' && request.url().includes('/jobs/'))
      patches.push(JSON.parse(request.postData() ?? '[]') as { op: string; path: string }[]);
  });
  return patches;
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('1 — job docker : image, commande, environnement lus au Résumé ; l’image se modifie en Définition', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const patches = watchPatches(page);
  await signIn(page, `${PROJECT}/jobs/job_dock1`);
  await expect(page.getByRole('heading', { name: 'controle-politiques' })).toBeVisible();

  const summary = page.getByTestId('job-type-summary');
  await expect(summary).toContainText('Configuration Docker');
  await expect(summary.getByTestId('job-option-image')).toContainText(
    'harbor.exemple.fr/energie/politiques:2.3.1',
  );
  await expect(summary.getByTestId('job-option-command')).toContainText('python -m politiques.controle');
  await expect(summary.getByTestId('job-option-env')).toContainText('REGION=fr-ouest');
  await expect(summary.getByTestId('job-option-parameters')).toContainText('--date 2026-11-03 --dry-run');
  // `init_steps` n'a pas de champ : lu tel quel. `credentials` est scellé : jamais affiché.
  await expect(summary.getByTestId('job-option-raw-init_steps')).toContainText('alembic upgrade head');
  await expect(summary.getByTestId('job-option-raw-credentials')).toContainText('••••••••');
  await expect(summary).not.toContainText('enc:v1:');
  await shoot(page, 'options-job-docker-resume');

  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  await expect(form).toBeVisible();
  await expect(form.locator('#field-image')).toHaveValue('harbor.exemple.fr/energie/politiques:2.3.1');
  await expect(form.locator('#field-command')).toHaveValue('python -m politiques.controle');
  await expect(page.getByTestId('job-definition-unedited')).toContainText('init_steps');
  // Décision B du 2026-11-26 : un job continu n'a plus d'Ingress — le port n'est pas « exposé », il est servi
  // dans le cluster par le Service continuous-job-<id du job>.
  await expect(form.getByRole('textbox', { name: /^Port du conteneur/u })).toBeVisible();
  await expect(form).toContainText('Aucune URL publique');
  await expect(form).not.toContainText('Port exposé');

  // Une référence d'image invalide est refusée AVANT l'envoi.
  await form.locator('#field-image').fill('mauvaise image');
  await page.getByTestId('job-definition-form-submit').click();
  await expect(form.locator('#field-image')).toHaveAttribute('aria-invalid', 'true');
  expect(patches).toHaveLength(0);

  await form.locator('#field-image').fill('harbor.exemple.fr/energie/politiques:2.4.0');
  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  // Un seul remplacement : init_steps, credentials, env et le reste ne bougent pas.
  expect(patches[0]).toEqual([
    { op: 'replace', path: '/options/image', value: 'harbor.exemple.fr/energie/politiques:2.4.0' },
  ]);
  await expect(page.getByText('Job enregistré.')).toBeVisible();
  await shoot(page, 'options-job-docker-definition');

  await page.getByTestId('tab-summary').click();
  await expect(page.getByTestId('job-option-image')).toContainText('politiques:2.4.0');
  expect(errors).toEqual([]);
});

test('3 — job dbt : commande, cible, profil, image et dossier du projet, lus puis modifiés', async ({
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
  await shoot(page, 'options-job-dbt-resume');

  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  await expect(form.locator('#field-projectDir')).toHaveValue('/opt/dbt/energie');
  await expect(form.locator('#field-dockerImage')).toHaveValue('harbor.exemple.fr/energie/dbt-energie:1.8.4');
  await form.locator('#field-target').fill('recette');
  await form.locator('#field-command').fill('dbt build --select marts+');
  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  expect(patches[0]).toEqual([
    { op: 'replace', path: '/options/command', value: 'dbt build --select marts+' },
    { op: 'replace', path: '/options/target', value: 'recette' },
  ]);
  await expect(page.getByText('Job enregistré.')).toBeVisible();
  await shoot(page, 'options-job-dbt-definition');

  await page.getByTestId('tab-summary').click();
  await expect(page.getByTestId('job-option-target')).toContainText('recette');
  expect(errors).toEqual([]);
});
