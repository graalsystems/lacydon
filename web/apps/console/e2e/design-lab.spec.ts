// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';
import { MODES, THEMES as CONSOLE_THEMES } from '../src/theme/themes';

/**
 * Screenshots of the design lab: each console theme (src/theme/themes.ts: only one, `graal-night`,
 * the "electric night" direction of the design system) × 2 modes × 6 views → docs/design/lab/<theme>-<mode>-<view>.png.
 * The site publishes three of them (apps/site/scripts/copy-screenshots.mjs). `bare=1` hides the lab toolbar:
 * the screenshot shows only the product. The whole state is in the URL → deterministic renders.
 */
// The list comes from the console: a theme added or removed changes the screenshots without touching this file.
const THEMES = CONSOLE_THEMES.map((theme) => theme.id);
const VIEWS = ['jobs', 'run', 'palette', 'agents', 'editor', 'login'] as const;

const LAB_DIR = resolve(import.meta.dirname, '../../../../docs/design/lab');

/** Stabilizes the rendering: no more animation, text cursor hidden, fonts loaded. */
async function settle(page: Page) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(250);
}

test.describe('design lab', () => {
  test.beforeAll(() => mkdirSync(LAB_DIR, { recursive: true }));

  for (const theme of THEMES) {
    for (const mode of MODES) {
      for (const view of VIEWS) {
        test(`${theme}-${mode}-${view}`, async ({ page }) => {
          const errors: string[] = [];
          page.on('console', (message) => {
            if (message.type() === 'error') errors.push(message.text());
          });
          page.on('pageerror', (error) => errors.push(error.message));

          await page.goto(`/design-lab?theme=${theme}&mode=${mode}&view=${view}&lang=fr&bare=1`);
          await expect(page.locator(`[data-lab-view="${view}"]`)).toBeVisible();
          await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
          await expect(page.locator('html')).toHaveAttribute('data-mode', mode);

          if (view === 'palette') await expect(page.getByRole('dialog')).toBeVisible();
          if (view === 'agents') await expect(page.getByRole('complementary').last()).toBeVisible();
          if (view === 'editor') await expect(page.locator('.react-flow__node')).toHaveCount(4);
          if (view === 'run') await expect(page.locator('.font-mono').first()).toBeVisible();

          await settle(page);
          const file = `${LAB_DIR}/${theme}-${mode}-${view}.png`;
          mkdirSync(dirname(file), { recursive: true });
          await page.screenshot({ path: file, animations: 'disabled' });

          expect(errors, `errors console sur ${theme}/${mode}/${view}`).toEqual([]);
        });
      }
    }
  }
});
