// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Captures avant/après d'une passe de style (2026-09-30 : direction « console d'orchestration »,
 * sobre et dense). OPT-IN : ce fichier n'écrit rien tant que `GRAAL_STYLE_CAPTURES` n'est pas posé,
 * pour que la suite normale ne salisse pas l'arbre git.
 *
 *   GRAAL_STYLE_CAPTURES=avant|apres GRAAL_E2E_PORT=5188 pnpm exec playwright test e2e/style-captures.spec.ts
 *
 * Destination : docs/porting/captures/<passe>/<phase>/<écran>-<mode>.png, où <passe> vaut
 * `GRAAL_STYLE_PASS` (défaut `style-temporal` ; `style-nuit-electrique` pour la passe du 2026-10-02).
 * Chaque écran est aussi un smoke : aucune erreur de console tolérée.
 */
const PHASE = process.env['GRAAL_STYLE_CAPTURES'];
const PASS = process.env['GRAAL_STYLE_PASS'] ?? 'style-temporal';
const SHOTS = resolve(import.meta.dirname, `../../../../docs/porting/captures/${PASS}/${PHASE}`);
const TENANT = 'energie-demo';
const PROJECT_HOME = `/${TENANT}/projects/prj_conso`;

type Screen = {
  name: string;
  path: string;
  ready: (page: Page) => Promise<void>;
  modes: ('dark' | 'light')[];
};

const heading = (name: string | RegExp) => async (page: Page) => {
  await expect(page.getByRole('heading', { name, level: 1 }).first()).toBeVisible();
};

const SCREENS: Screen[] = [
  { name: 'overview', path: PROJECT_HOME, ready: heading('Vue d’ensemble'), modes: ['dark', 'light'] },
  { name: 'jobs', path: `${PROJECT_HOME}/jobs`, ready: heading('Jobs'), modes: ['dark', 'light'] },
  { name: 'job-detail', path: `${PROJECT_HOME}/jobs/job_8f2c`, ready: heading(/.+/), modes: ['dark'] },
  {
    name: 'run-detail',
    path: `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`,
    ready: heading(/Run #/),
    modes: ['dark', 'light'],
  },
  {
    name: 'run-events',
    path: `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2?tab=events`,
    ready: heading(/Run #/),
    modes: ['dark'],
  },
  {
    name: 'run-parameters',
    path: `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2?tab=parameters`,
    ready: heading(/Run #/),
    modes: ['dark'],
  },
  {
    name: 'workflow-run-events',
    path: `${PROJECT_HOME}/workflows/wf_conso_daily/runs/wfr_conso_42?tab=events`,
    ready: heading(/.+/),
    modes: ['dark'],
  },
  { name: 'workflows', path: `${PROJECT_HOME}/workflows`, ready: heading(/.+/), modes: ['dark'] },
  {
    name: 'workflow-run',
    path: `${PROJECT_HOME}/workflows/wf_conso_daily/runs/wfr_conso_42`,
    ready: heading(/.+/),
    modes: ['dark'],
  },
  { name: 'projects', path: `/${TENANT}/projects`, ready: heading(/.+/), modes: ['dark', 'light'] },
  { name: 'catalog', path: `/${TENANT}/catalog`, ready: heading(/.+/), modes: ['dark'] },
  {
    name: 'catalog-table',
    path: `/${TENANT}/catalog/curated/energie_demo/conso_temperature`,
    ready: heading(/.+/),
    modes: ['dark'],
  },
  { name: 'gouvernance-roles', path: `/${TENANT}/roles`, ready: heading(/.+/), modes: ['dark'] },
  { name: 'gouvernance-audit', path: `/${TENANT}/audit`, ready: heading(/.+/), modes: ['dark'] },
  {
    name: 'gouvernance-journal-audit',
    path: `/${TENANT}/audit-trail`,
    ready: heading(/.+/),
    modes: ['dark', 'light'],
  },
  { name: 'admin-members', path: `/${TENANT}/members`, ready: heading(/.+/), modes: ['dark'] },
  { name: 'admin-quotas', path: `/${TENANT}/resources/quotas`, ready: heading(/.+/), modes: ['dark'] },
  { name: 'admin-usage', path: `/${TENANT}/usage`, ready: heading(/.+/), modes: ['dark'] },
];

function watchConsole(page: Page): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function settle(page: Page) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(300);
}

async function signIn(page: Page) {
  await page.goto(`/login?returnTo=${encodeURIComponent(PROJECT_HOME)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL(`**${PROJECT_HOME}`);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

async function setMode(page: Page, mode: 'dark' | 'light') {
  await page.evaluate((next) => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: next }));
  }, mode);
}

test.skip(!PHASE, 'captures de style : poser GRAAL_STYLE_CAPTURES=avant|apres');
test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('login', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/login');
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
  await settle(page);
  await page.screenshot({ path: `${SHOTS}/login-dark.png` });
  expect(errors).toEqual([]);
});

for (const screen of SCREENS) {
  test(screen.name, async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page);
    for (const mode of screen.modes) {
      await setMode(page, mode);
      await page.goto(screen.path);
      await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
      await screen.ready(page);
      await settle(page);
      await page.screenshot({ path: `${SHOTS}/${screen.name}-${mode}.png` });
    }
    expect(errors).toEqual([]);
  });
}
