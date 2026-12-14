// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Logos des technologies repris de la console legacy (2026-11-01) : chaque liste qui montre un type de
 * charge l'affiche avec l'icône que le legacy lui donnait (`components/ui/tech-icon.tsx`), en clair et en
 * sombre. Definition of done : aucune erreur de console, aucune ressource en échec (aucun CDN : tout est
 * embarqué), une capture `logos-<écran>-<mode>.png` dans `docs/porting/captures/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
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
  // Aucune requête hors de l'origine de la console (la console legacy chargeait Iconify depuis le réseau).
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (!['http:', 'https:'].includes(url.protocol)) return;
    if (url.hostname !== '127.0.0.1' && url.hostname !== 'localhost')
      errors.push(`requête externe : ${url.href}`);
  });
  return { errors, resources };
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/logos-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, path: string, tenant: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

/** Écran, adresse, organisation, logos attendus (`data-tech`). */
const SCREENS: { name: string; path: string; tenant?: string; logos: string[] }[] = [
  { name: 'jobs', path: `${PROJECT}/jobs`, logos: ['cib:apache-spark', 'bx:bxl-python'] },
  {
    name: 'assistant-job',
    path: `${PROJECT}/jobs/new`,
    logos: ['cib:apache-spark', 'codicon:terminal-bash', 'simple-icons:dbt', 'file-icons:sas', 'cib:spring'],
  },
  { name: 'entrepots', path: `/${TENANT}/sql`, logos: ['simple-icons:trino', 'logos:postgresql'] },
  { name: 'streams', path: `/${TENANT}/streams`, logos: ['simple-icons:apachekafka'] },
  { name: 'espaces', path: `/${TENANT}/workspaces`, logos: ['cib:jupyter', 'vscode-icons:file-type-vscode'] },
  { name: 'endpoints', path: `${PROJECT}/endpoints`, logos: ['simple-icons:mlflow'] },
  {
    name: 'infrastructures',
    path: '/graal-admin/resources/infrastructures',
    tenant: 'graal-admin',
    logos: ['logos:aws'],
  },
  { name: 'buckets', path: `/${TENANT}/buckets`, logos: ['mdi:aws'] },
];

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const mode of ['light', 'dark'] as const) {
  test.describe(`mode ${mode}`, () => {
    test.beforeEach(async ({ page }) => {
      await page.addInitScript((value) => {
        localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: value }));
      }, mode);
    });

    for (const screen of SCREENS) {
      test(`${screen.name} : logos du legacy, sans erreur`, async ({ page }) => {
        const watch = watchConsole(page);
        await signIn(page, screen.path, screen.tenant ?? TENANT);
        await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
        for (const tech of screen.logos) {
          await expect(page.locator(`[data-slot="tech-logo"][data-tech="${tech}"]`).first()).toBeVisible();
        }
        // Logo à palette : pastille claire en sombre, aucun fond en clair.
        const palette = page.locator('svg[data-slot="tech-logo"][data-palette]').first();
        if ((await palette.count()) > 0) {
          const background = await palette.evaluate((node) => getComputedStyle(node).backgroundColor);
          // Transparent = canal alpha nul (sans écrire de couleur littérale, interdite par le lint).
          const transparent = background === 'transparent' || /,\s*0\)$/.test(background);
          expect(transparent).toBe(mode !== 'dark');
        }
        await shoot(page, `${screen.name}-${mode}`);
        expect(watch.errors).toEqual([]);
        expect(watch.resources).toEqual([]);
      });
    }

    test('le menu utilisateur mène aux licences tierces, servies par la console', async ({ page }) => {
      const watch = watchConsole(page);
      await signIn(page, `/${TENANT}/sql`, TENANT);
      await page.getByRole('button', { name: 'Menu utilisateur' }).click();
      const link = page.getByTestId('user-menu-third-party');
      await expect(link).toHaveAttribute('href', '/THIRD_PARTY_NOTICES.txt');
      const notices = await page.request.get('/THIRD_PARTY_NOTICES.txt');
      expect(notices.ok()).toBe(true);
      const text = await notices.text();
      for (const credit of ['Codicons', 'Arcticons', 'Apache License', 'Starburst Data'])
        expect(text).toContain(credit);
      expect(watch.errors).toEqual([]);
    });
  });
}
