// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Job `beam` en Python (§3.22) par le formulaire de la console DÉPLOYÉE, contre la VRAIE API : l'assistant
 * envoie `language: python` + `module`, graal-api l'accepte (201), le job relu après rechargement montre son
 * langage et son point d'entrée au Résumé, et graal-api refuse lui-même (400) ce que l'assistant refuse avant
 * l'envoi. Pendant live de `e2e/beam-python.spec.ts` (MSW). Le job créé est supprimé à la fin, par l'API.
 *
 *   GRAAL_BEAM_ORIGIN=https://app.dev.graal.systems GRAAL_BEAM_TENANT=energie-demo GRAAL_BEAM_USER=claire \
 *   GRAAL_BEAM_PASSWORD=… LD_LIBRARY_PATH=~/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu \
 *     pnpm -C web/apps/console exec playwright test e2e/live/beam-python.spec.ts
 *
 * Captures `live-beam-python-*.png` dans `docs/porting/captures/`.
 */
const ORIGIN = process.env['GRAAL_BEAM_ORIGIN'];
const TENANT = process.env['GRAAL_BEAM_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_BEAM_USER'] ?? 'claire';
const PASSWORD = process.env['GRAAL_BEAM_PASSWORD'];
const SHOTS = resolve(import.meta.dirname, '../../../../../docs/porting/captures');

test.skip(!ORIGIN || !PASSWORD, 'GRAAL_BEAM_ORIGIN / GRAAL_BEAM_PASSWORD absents : smoke live beam sauté');
test.setTimeout(3 * 60_000);
test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error' && !message.text().startsWith('Failed to load resource'))
      errors.push(message.text());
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
  else await page.screenshot({ path, animations: 'disabled' });
}

/** Connexion réelle (Keycloak du locataire) ; rend l'adresse du projet où `/jobs` redirige. */
async function signIn(page: Page): Promise<string> {
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(`/${TENANT}/jobs`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => /^\/[^/]+\/projects\/[^/]+\/jobs/u.test(url.pathname), { timeout: 60_000 });
  return new URL(page.url()).pathname.replace(/\/jobs.*$/u, '');
}

/** Un appel à la vraie API depuis la page, avec le jeton de la session. */
async function api(page: Page, method: string, path: string, body?: unknown) {
  return page.evaluate(
    async ({ method, path, body, tenant }) => {
      const key = Object.keys(window.sessionStorage).find((k) => k.startsWith('oidc.user:'));
      const token = (
        JSON.parse(window.sessionStorage.getItem(key ?? '') ?? '{}') as { access_token?: string }
      ).access_token;
      const headers: Record<string, string> = {
        Authorization: `Bearer ${token ?? ''}`,
        'X-Tenant': tenant,
        Accept: 'application/*+json',
      };
      if (body !== undefined) headers['Content-Type'] = 'application/vnd.graal.systems.v1.job+json';
      const response = await fetch(`/api/v1${path}`, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
      });
      const text = await response.text();
      return { status: response.status, body: text };
    },
    { method, path, body, tenant: TENANT },
  );
}

const step = (page: Page, id: string) =>
  expect(page.getByTestId('job-wizard')).toHaveAttribute('data-step', id);
const next = (page: Page) => page.getByTestId('job-wizard-next').click();

async function choose(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

test('beam en Python par le formulaire : 201 de graal-api, Résumé relu, refus 400 du serveur', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const projectHome = await signIn(page);
  const projectId = projectHome.split('/').pop()!;
  const name = `smoke-beam-python-${Date.now()}`;
  let jobId: string | undefined;
  try {
    await page.goto(`${ORIGIN}${projectHome}/jobs/new?type=beam`);
    await expect(page.getByTestId('job-type-beam')).toHaveAttribute('aria-checked', 'true');
    await next(page);
    await page.locator('#field-name').fill(name);
    await next(page);
    await step(page, 'options');
    await choose(page, 'beamLanguage', 'Python');
    await expect(page.locator('#field-mainLibrary')).toHaveCount(0);
    await choose(page, 'beamEntryPoint', 'Module');
    await page.locator('#field-beamModule').fill('pipelines.comptage');
    await choose(page, 'runner', 'flink');
    await page.locator('#field-numberTaskManagers').fill('1');
    await shoot(page, 'live-beam-python-options', 'job-wizard');
    await next(page);
    await step(page, 'schedule');
    await next(page);
    await step(page, 'advanced');
    await next(page);
    await step(page, 'review');
    await expect(page.getByTestId('job-review')).toContainText('pipelines.comptage');

    const created = page.waitForResponse(
      (response) =>
        response.request().method() === 'POST' &&
        new URL(response.url()).pathname.endsWith(`/projects/${projectId}/jobs`),
    );
    await page.getByTestId('job-wizard-finish').click();
    const response = await created;
    expect(response.status()).toBe(201);
    const sent = response.request().postDataJSON() as { options: Record<string, unknown> };
    expect(sent.options).toMatchObject({
      type: 'beam',
      language: 'python',
      module: 'pipelines.comptage',
      runner: 'flink',
    });
    for (const key of ['main_library', 'main_class_name', 'file'])
      expect(sent.options).not.toHaveProperty(key);
    jobId = ((await response.json()) as { id: string }).id;

    // Relu par le serveur : la page rechargée ne vient plus d'aucun état local.
    await page.waitForURL((url) => url.pathname.endsWith(`/jobs/${jobId}`));
    await page.reload();
    await expect(page.getByRole('heading', { name })).toBeVisible({ timeout: 20_000 });
    const summary = page.getByTestId('job-type-summary');
    await expect(summary.getByTestId('job-option-beamLanguage')).toContainText('Python');
    await expect(summary.getByTestId('job-option-beamEntryPoint')).toContainText('Module');
    await expect(summary.getByTestId('job-option-beamModule')).toContainText('pipelines.comptage');
    await expect(summary.getByTestId('job-option-mainLibrary')).toHaveCount(0);
    await shoot(page, 'live-beam-python-resume');

    const stored = await api(page, 'GET', `/jobs/${jobId}`);
    expect(stored.status).toBe(200);
    expect((JSON.parse(stored.body) as { options: Record<string, unknown> }).options).toMatchObject({
      type: 'beam',
      language: 'python',
      module: 'pipelines.comptage',
    });

    // Ce que l'assistant refuse avant l'envoi, graal-api le refuse aussi (JobManager.checkBeamLanguage).
    for (const options of [
      { type: 'beam', language: 'python', module: 'pipelines.comptage; echo', runner: 'direct' },
      { type: 'beam', language: 'python', file: '/workspace/comptage.py', runner: 'direct' },
      { type: 'beam', language: 'python', file: 'a.py', module: 'a', runner: 'direct' },
    ]) {
      const refused = await api(page, 'POST', `/projects/${projectId}/jobs`, {
        name: `${name}-refus`,
        options,
      });
      expect(refused.status, JSON.stringify(options)).toBe(400);
    }
    expect(errors).toEqual([]);
  } finally {
    if (jobId) expect((await api(page, 'DELETE', `/jobs/${jobId}`)).status).toBeLessThan(300);
  }
});
