// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Vincent's feedback of 2026-11-06: "secrets are not attached to projects or to jobs". The list
 * of secrets shows the PROJECT (`graal.systems/project` label → name + link), the DESTINATION (labels
 * `lowcode-host`, `lowcode-api-host`) and "Used by" (jobs whose `secrets` contains the id, connections whose
 * `secret_id` targets it), with a filter by project; a secret's detail says the same.
 *
 * Reads counted: `GET /jobs` once, connections once per named project, never `?data`, and
 * no secret value displayed (rules of the Access area). `secrets-*.png` captures, light and dark.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
/** Every secret value in the seed is "dummy-value-…"; `enc:v1:` is the sealed form. */
const LEAK = /dummy-value|enc:v1:|\*{6,}/u;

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

function watchApi(page: Page) {
  const calls: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith('/api/v1/'))
      calls.push(`${request.method()} ${url.pathname.slice(7)}${url.search}`);
  });
  return calls;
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
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function setMode(page: Page, mode: 'dark' | 'light') {
  await page.evaluate((next) => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: next }));
  }, mode);
  await page.reload();
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const row = (page: Page, name: string) =>
  page
    .getByTestId('secrets-list')
    .getByRole('row')
    .filter({ has: page.getByText(name, { exact: true }) });

const noLeak = async (page: Page) => expect(await page.locator('body').innerText()).not.toMatch(LEAK);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const [mode, suffix] of [
  ['dark', 'dark'],
  ['light', 'clair'],
] as const) {
  test(`list: project, destination, “used by”, filter by project (${suffix})`, async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets`);
    await setMode(page, mode);
    const calls = watchApi(page);
    await page.reload();
    // 6 secrets: the OAuth client secret `API_ENTRA_SECRET` (ADR 0112) is added to the five from before.
    await expect(page.getByTestId('secrets-list-range')).toContainText('6');

    // A connection secret: its project (name + link), its destination, the connection that targets it.
    const pg = row(page, 'PG_CONSO_READER');
    await expect(pg.getByRole('link', { name: 'conso-energie', exact: true })).toHaveAttribute(
      'href',
      `/${TENANT}/projects/prj_conso`,
    );
    await expect(pg).toContainText('pg-conso.energie-demo.internal:5432');
    await expect(
      pg.getByTestId('secret-used-by').getByRole('link', { name: 'pg-conso', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso/connections/cnx_pg_conso`);
    // Attachment labels are no longer repeated in the raw tags.
    await expect(pg).not.toContainText('graal.systems/project=');

    // A secret without a project, handed over by a job (`Job.secrets`): the job, by name, leads to its page.
    const legacy = row(page, 'PG_CONSO_PASSWORD');
    await expect(legacy.getByTestId('secret-project')).toHaveText('—');
    await expect(
      legacy.getByTestId('secret-used-by').getByRole('link', { name: 'regional-temperatures', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso/jobs/job_4b91`);
    // A secret that nothing names says so.
    await expect(row(page, 'EXPORT_S3_SECRET_KEY').getByTestId('secret-used-by')).toHaveText(
      'Aucun job ni connexion',
    );
    await noLeak(page);
    await shoot(page, `secrets-list-${suffix}`);

    // Filter by project (in memory): the project, then "no project".
    await page.getByRole('combobox', { name: 'Projet' }).click();
    await page.getByRole('option', { name: 'conso-energie', exact: true }).click();
    await expect(page.getByTestId('secrets-list-range')).toContainText('3');
    await expect(row(page, 'PG_CONSO_PASSWORD')).toHaveCount(0);
    await shoot(page, `secrets-filter-project-${suffix}`);
    await page.getByRole('combobox', { name: 'Projet' }).click();
    await page.getByRole('option', { name: 'Sans projet', exact: true }).click();
    await expect(page.getByTestId('secrets-list-range')).toContainText('3');
    await expect(row(page, 'PG_CONSO_READER')).toHaveCount(0);

    // One read per kind: the tenant's jobs once, connections once per named project.
    // DISTINCT addresses: the load after `setMode` may finish during the `reload`, the same list is then
    // counted twice — it is one read per load, not one per row.
    const distinct = (pattern: RegExp) => [...new Set(calls.filter((call) => pattern.test(call)))];
    expect(distinct(/^GET \/jobs\?/u)).toEqual(['GET /jobs?page=0&size=200']);
    expect(distinct(/^GET \/projects\/[^/]+\/connections$/u)).toEqual([
      'GET /projects/prj_conso/connections',
    ]);
    // No value read, no read per secret.
    expect(calls.filter((call) => call.includes('?data') || /^GET \/secrets\/[^/?]+/u.test(call))).toEqual(
      [],
    );
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test(`detail: project, destination and “used by”, without value (${suffix})`, async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets/pg-conso-reader`);
    await setMode(page, mode);
    const calls = watchApi(page);
    await page.reload();
    const summary = page.getByTestId('secret-summary');
    await expect(summary).toBeVisible();
    await expect(
      page.getByTestId('secret-detail-project').getByRole('link', { name: 'conso-energie', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso`);
    await expect(page.getByTestId('secret-detail-destination')).toHaveText(
      'pg-conso.energie-demo.internal:5432',
    );
    await expect(
      page.getByTestId('secret-detail-used-by').getByRole('link', { name: 'pg-conso', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso/connections/cnx_pg_conso`);
    await expect(page.getByTestId('secret-sealed')).toBeVisible();
    await noLeak(page);
    expect(calls.filter((call) => call.includes('?data'))).toEqual([]);
    await shoot(page, `secrets-detail-${suffix}`);

    // The connection opens from the secret.
    await page
      .getByTestId('secret-detail-used-by')
      .getByRole('link', { name: 'pg-conso', exact: true })
      .click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/projects/prj_conso/connections/cnx_pg_conso`);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
}

test('detail of a secret without a project: “Sans project”, the job that hands it over', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signIn(page, `/${TENANT}/secrets/sec_pg_conso`);
  await expect(page.getByTestId('secret-detail-project')).toHaveText('Sans projet');
  await expect(page.getByTestId('secret-detail-destination')).toHaveText('—');
  await expect(
    page
      .getByTestId('secret-detail-used-by')
      .getByRole('link', { name: 'regional-temperatures', exact: true }),
  ).toBeVisible();
  await noLeak(page);
  await shoot(page, 'secrets-detail-without-project');
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});
