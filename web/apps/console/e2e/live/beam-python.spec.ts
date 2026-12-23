// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * `beam` job in Python (§3.22) through the form of the DEPLOYED console, against the REAL API: the wizard
 * sends `language: python` + `module`, graal-api accepts it (201), the job re-read after reload shows its
 * language and entry point in the Summary, and graal-api itself refuses (400) what the wizard refuses before
 * sending. Live counterpart of `e2e/beam-python.spec.ts` (MSW).
 * The created job is deleted at the end, through the API.
 *
 *   GRAAL_BEAM_ORIGIN=https://app.dev.graal.systems GRAAL_BEAM_TENANT=energie-demo GRAAL_BEAM_USER=claire \
 *   GRAAL_BEAM_PASSWORD=… LD_LIBRARY_PATH=~/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu \
 *     pnpm -C web/apps/console exec playwright test e2e/live/beam-python.spec.ts
 *
 * `live-beam-python-*.png` captures in `docs/porting/captures/`.
 */
const ORIGIN = process.env['GRAAL_BEAM_ORIGIN'];
const TENANT = process.env['GRAAL_BEAM_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_BEAM_USER'] ?? 'claire';
const PASSWORD = process.env['GRAAL_BEAM_PASSWORD'];
const SHOTS = resolve(import.meta.dirname, '../../../../../docs/porting/captures');

test.skip(
  !ORIGIN || !PASSWORD,
  'GRAAL_BEAM_ORIGIN / GRAAL_BEAM_PASSWORD not set: live beam smoke test skipped',
);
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

/** Real sign-in (the tenant's Keycloak); returns the address of the project `/jobs` redirects to. */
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

/** A call to the real API from the page, with the session token. */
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

test('beam in Python through the form: 201 from graal-api, Summary read back, 400 refusal from the server', async ({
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
    await page.locator('#field-beamModule').fill('pipelines.count');
    await choose(page, 'runner', 'flink');
    await page.locator('#field-numberTaskManagers').fill('1');
    await shoot(page, 'live-beam-python-options', 'job-wizard');
    await next(page);
    await step(page, 'schedule');
    await next(page);
    await step(page, 'advanced');
    await next(page);
    await step(page, 'review');
    await expect(page.getByTestId('job-review')).toContainText('pipelines.count');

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
      module: 'pipelines.count',
      runner: 'flink',
    });
    for (const key of ['main_library', 'main_class_name', 'file'])
      expect(sent.options).not.toHaveProperty(key);
    jobId = ((await response.json()) as { id: string }).id;

    // Re-read by the server: the reloaded page no longer comes from any local state.
    await page.waitForURL((url) => url.pathname.endsWith(`/jobs/${jobId}`));
    await page.reload();
    await expect(page.getByRole('heading', { name })).toBeVisible({ timeout: 20_000 });
    const summary = page.getByTestId('job-type-summary');
    await expect(summary.getByTestId('job-option-beamLanguage')).toContainText('Python');
    await expect(summary.getByTestId('job-option-beamEntryPoint')).toContainText('Module');
    await expect(summary.getByTestId('job-option-beamModule')).toContainText('pipelines.count');
    await expect(summary.getByTestId('job-option-mainLibrary')).toHaveCount(0);
    await shoot(page, 'live-beam-python-summary');

    const stored = await api(page, 'GET', `/jobs/${jobId}`);
    expect(stored.status).toBe(200);
    expect((JSON.parse(stored.body) as { options: Record<string, unknown> }).options).toMatchObject({
      type: 'beam',
      language: 'python',
      module: 'pipelines.count',
    });

    // What the wizard refuses before sending, graal-api refuses too (JobManager.checkBeamLanguage).
    for (const options of [
      { type: 'beam', language: 'python', module: 'pipelines.count; echo', runner: 'direct' },
      { type: 'beam', language: 'python', file: '/workspace/count.py', runner: 'direct' },
      { type: 'beam', language: 'python', file: 'a.py', module: 'a', runner: 'direct' },
    ]) {
      const refused = await api(page, 'POST', `/projects/${projectId}/jobs`, {
        name: `${name}-refusal`,
        options,
      });
      expect(refused.status, JSON.stringify(options)).toBe(400);
    }
    expect(errors).toEqual([]);
  } finally {
    if (jobId) expect((await api(page, 'DELETE', `/jobs/${jobId}`)).status).toBeLessThan(300);
  }
});
