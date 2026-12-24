// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';

/**
 * The top bar on a phone (390 px): the breadcrumb folds its first steps and truncates the last one,
 * search and agents become icons, and nothing overlaps, leaves the screen or scrolls sideways.
 * The boxes are measured, on routes of different depths.
 *
 * `GRAAL_SHOTS=<dir>` also writes screenshots at 390, 768 and 1280 px (never to git): the bar alone,
 * to compare the wide widths before and after a change, and the whole page, to look at.
 */
const SHOTS = process.env['GRAAL_SHOTS'];
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const TABLE = `/${TENANT}/catalog/curated/energie_demo/conso_temperature`;

const ROUTES = [
  { name: 'tenant-home', path: `/${TENANT}/overview` },
  { name: 'project-home', path: PROJECT },
  { name: 'jobs-list', path: `${PROJECT}/jobs` },
  { name: 'table', path: TABLE },
  // No such table: the path comes from the address, which is all this needs.
  { name: 'long-name', path: `${TABLE}_by_region_and_month_backfill`, cut: true },
  { name: 'field', path: `${TABLE}/tmoy` },
  { name: 'job-run', path: `${PROJECT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2` },
  { name: 'project-settings', path: `/${TENANT}/projects/prj_bac_a_sable/settings` },
  { name: 'preferences', path: `/${TENANT}/preferences` },
];

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel(/^(Organisation|Organization)$/u).fill(TENANT);
  await page.getByRole('button', { name: /^(Continuer|Continue)$/u }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(bar(page)).toBeVisible();
}

const bar = (page: Page) => page.locator('[data-slot="sidebar-inset"] header').first();

async function settle(page: Page) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForLoadState('networkidle');
  await page.waitForTimeout(300);
}

/** What is wrong with the bar as laid out; empty when nothing is. */
function defects(page: Page) {
  return bar(page).evaluate((header) => {
    const found: string[] = [];
    const selector =
      'button, [data-slot="breadcrumb-page"], [data-slot="breadcrumb-item"] > span, [data-slot="breadcrumb-separator"]';
    const items = [...header.querySelectorAll<HTMLElement>(selector)]
      // A step folded for screen readers only is a 1 px box.
      .filter((element) => {
        const folded = element.closest<HTMLElement>('li');
        const box = (folded ?? element).getBoundingClientRect();
        return element.getClientRects().length > 0 && box.width > 1;
      })
      .filter((element, _, all) => !all.some((other) => other !== element && other.contains(element)));
    const name = (element: HTMLElement) =>
      element.getAttribute('aria-label') ?? element.textContent?.trim() ?? element.tagName;
    const boxes = items.map((element) => ({ element, box: element.getBoundingClientRect() }));
    for (const [index, { element, box }] of boxes.entries()) {
      if (box.left < 0 || box.right > window.innerWidth + 0.5) found.push(`${name(element)}: off screen`);
      if (box.top < header.getBoundingClientRect().top || box.bottom > header.getBoundingClientRect().bottom)
        found.push(`${name(element)}: outside the bar`);
      if (element.tagName === 'BUTTON' && (box.width < 24 || box.height < 24))
        found.push(`${name(element)}: target ${box.width}x${box.height}`);
      if (element.tagName === 'BUTTON' && element.scrollWidth > element.clientWidth + 1)
        found.push(`${name(element)}: content spills out of the button`);
      for (const other of boxes.slice(index + 1)) {
        const x = Math.min(box.right, other.box.right) - Math.max(box.left, other.box.left);
        const y = Math.min(box.bottom, other.box.bottom) - Math.max(box.top, other.box.top);
        if (x > 0.5 && y > 0.5) found.push(`${name(element)} overlaps ${name(other.element)}`);
      }
    }
    if (header.scrollWidth > header.clientWidth) found.push('the bar scrolls sideways');
    if (document.documentElement.scrollWidth > window.innerWidth) found.push('the page scrolls sideways');
    return found;
  });
}

/** The last step of the path: the page, or the open project on its overview. */
function lastStep(page: Page) {
  return bar(page)
    .locator('[data-slot="breadcrumb-page"], [data-testid="project-switcher"] [data-slot="crumb-name"]')
    .last();
}

test.beforeAll(() => {
  if (SHOTS) mkdirSync(SHOTS, { recursive: true });
});

for (const route of ROUTES) {
  test(`${route.name}: the bar holds at 390 px`, async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await signIn(page, route.path);
    await settle(page);
    if (SHOTS) await page.screenshot({ path: `${SHOTS}/${route.name}-390.png` });

    expect(await defects(page)).toEqual([]);
    for (const label of [
      'Changer d’organisation',
      'Rechercher…',
      'Agents',
      'Notifications',
      'Menu utilisateur',
    ]) {
      await expect(bar(page).getByRole('button', { name: new RegExp(label, 'u') })).toBeVisible();
    }
    const last = lastStep(page);
    await expect(last).toBeVisible();
    // Readable: whole, or cut no shorter than a few characters.
    const { width, whole } = await last.evaluate((element) => ({
      width: element.clientWidth || element.getBoundingClientRect().width,
      whole: element.scrollWidth,
    }));
    expect(width).toBeGreaterThanOrEqual(Math.min(whole, 64));
    // Truncated: the whole text is one hover away.
    await last.hover();
    const { cut, title, text } = await last.evaluate((element) => ({
      cut: element.scrollWidth > element.clientWidth,
      title: element.getAttribute('title'),
      text: element.textContent,
    }));
    if ('cut' in route) expect(cut).toBe(true);
    if (cut) expect(title).toBe(text);
  });

  test(`${route.name}: wide screens`, async ({ page }) => {
    test.skip(!SHOTS, 'screenshots only');
    for (const width of [768, 1280]) {
      await page.setViewportSize({ width, height: 844 });
      if (width === 768) await signIn(page, route.path);
      await settle(page);
      await page.mouse.move(0, 843);
      await bar(page).screenshot({ path: `${SHOTS}/${route.name}-bar-${width}.png` });
      await page.screenshot({ path: `${SHOTS}/${route.name}-${width}.png` });
    }
  });
}

test('the icon buttons are named in English too', async ({ page }) => {
  await page.addInitScript(() => localStorage.setItem('graal.lang', 'en'));
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, `${PROJECT}/jobs`);
  for (const label of [
    'Switch organization',
    'Switch project',
    'Search',
    'Agents',
    'Notifications',
    'User menu',
  ]) {
    await expect(bar(page).getByRole('button', { name: new RegExp(label, 'u') })).toBeVisible();
  }
  expect(await defects(page)).toEqual([]);
});
