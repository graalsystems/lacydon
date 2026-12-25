// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';

/**
 * The top bar at every width, sidebar open and closed: one row, nothing overlaps, leaves the screen or
 * scrolls sideways; the folded steps are behind the "…" menu. The boxes are measured, on routes of
 * different depths. On a phone, the page title keeps the whole width and the tabs scroll.
 *
 * `GRAAL_SHOTS=<dir>` also writes screenshots (never to git): the bar alone and the whole page, to compare
 * before and after a change, and both themes on a few routes, to look at.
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
  { name: 'job-detail', path: `${PROJECT}/jobs/job_8f2c` },
  { name: 'field', path: `${TABLE}/tmoy` },
  { name: 'job-run', path: `${PROJECT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2` },
  { name: 'project-settings', path: `/${TENANT}/projects/prj_bac_a_sable/settings` },
  { name: 'preferences', path: `/${TENANT}/preferences` },
];

/** Other pages with a header, only photographed: the header is a shared pattern. */
const MORE_PAGES = [
  { name: 'catalog', path: `/${TENANT}/catalog` },
  { name: 'catalog-layer', path: `/${TENANT}/catalog/curated` },
  { name: 'connections', path: `${PROJECT}/connections` },
  { name: 'workflows', path: `${PROJECT}/workflows` },
  { name: 'glossary', path: `/${TENANT}/glossary` },
  { name: 'members', path: `/${TENANT}/members` },
  { name: 'runtimes', path: `/${TENANT}/runtimes` },
];

const WIDTHS = [390, 768, 1024, 1280];
const LOOKED_AT = ['project-home', 'table', 'long-name', 'job-run', 'project-settings'];

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel(/^(Organisation|Organization)$/u).fill(TENANT);
  await page.getByRole('button', { name: /^(Continuer|Continue)$/u }).click();
  // A path may carry a query (`?tab=`).
  await page.waitForURL((url) => url.pathname === path.split('?')[0]);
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

const hiddenSteps = (page: Page) =>
  bar(page).getByRole('button', { name: /Afficher les étapes masquées|Show the hidden steps/u });

/** Opens or closes the sidebar (not on a phone, where it is a sheet over the page). */
async function sidebar(page: Page, open: boolean) {
  const panel = page.locator('[data-slot="sidebar"][data-state]');
  if ((await panel.getAttribute('data-state')) !== (open ? 'expanded' : 'collapsed'))
    await bar(page).locator('[data-slot="sidebar-trigger"]').click();
  await expect(panel).toHaveAttribute('data-state', open ? 'expanded' : 'collapsed');
  await page.mouse.move(0, 843);
  await page.waitForTimeout(250);
}

test.beforeAll(() => {
  if (SHOTS) mkdirSync(SHOTS, { recursive: true });
});

for (const route of ROUTES) {
  test(`${route.name}: the bar holds at every width`, async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await signIn(page, route.path);
    await settle(page);
    const wrong: string[] = [];
    for (const width of WIDTHS) {
      await page.setViewportSize({ width, height: 844 });
      for (const open of width < 768 ? [true] : [true, false]) {
        if (width >= 768) await sidebar(page, open);
        else await page.waitForTimeout(250);
        const where = `${width}${open ? '' : ' closed'}`;
        wrong.push(...(await defects(page)).map((defect) => `${where}: ${defect}`));
        // Readable: whole, or cut no shorter than a few characters and whole in the "…" menu.
        const { shown, whole } = await lastStep(page).evaluate((element) => ({
          shown: element.clientWidth || element.getBoundingClientRect().width,
          whole: element.scrollWidth,
        }));
        if (shown < Math.min(whole, 64)) wrong.push(`${where}: last step ${shown}px of ${whole}`);
      }
    }
    expect(wrong).toEqual([]);
    for (const label of ['Changer d’organisation', 'Rechercher…', 'Agents', 'Notifications']) {
      await expect(bar(page).getByRole('button', { name: new RegExp(label, 'u') })).toBeVisible();
    }
  });

  test(`${route.name}: screenshots`, async ({ page }) => {
    test.skip(!SHOTS, 'screenshots only');
    await photograph(page, route);
    if (!LOOKED_AT.includes(route.name)) return;
    await page.evaluate(() => localStorage.setItem('graal.theme', JSON.stringify({ mode: 'light' })));
    await page.reload();
    for (const width of [390, 768, 1280]) {
      await page.setViewportSize({ width, height: 844 });
      await settle(page);
      await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
      await page.screenshot({ path: `${SHOTS}/${route.name}-${width}-light.png` });
    }
  });
}

for (const route of MORE_PAGES) {
  test(`${route.name}: screenshots`, async ({ page }) => {
    test.skip(!SHOTS, 'screenshots only');
    await photograph(page, route);
  });
}

async function photograph(page: Page, route: { name: string; path: string }) {
  await page.setViewportSize({ width: 1440, height: 844 });
  await signIn(page, route.path);
  for (const width of [390, 768, 1280, 1440]) {
    await page.setViewportSize({ width, height: 844 });
    await settle(page);
    await page.mouse.move(0, 843);
    await bar(page).screenshot({ path: `${SHOTS}/${route.name}-bar-${width}.png` });
    await page.screenshot({ path: `${SHOTS}/${route.name}-${width}.png` });
  }
}

test('the folded steps are a menu away, by keyboard', async ({ page }) => {
  await page.setViewportSize({ width: 768, height: 844 });
  await signIn(page, `${TABLE}/tmoy`);
  await hiddenSteps(page).focus();
  await page.keyboard.press('Enter');
  const menu = page.getByRole('menu');
  await expect(menu.getByRole('menuitem')).toHaveText([
    'Catalogue',
    'curated',
    'energie_demo',
    'conso_temperature',
  ]);
  await page.keyboard.press('Escape');
  await expect(menu).toBeHidden();
  await expect(hiddenSteps(page)).toBeFocused();
  await page.keyboard.press('Enter');
  await menu.getByRole('menuitem', { name: 'energie_demo' }).click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/catalog/curated/energie_demo`);
});

test('a cut last step is whole in the menu', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, `${TABLE}_by_region_and_month_backfill`);
  await hiddenSteps(page).click();
  const last = page.getByRole('menuitem').last();
  await expect(last).toHaveText('conso_temperature_by_region_and_month_backfill');
  await expect(last).toHaveAttribute('aria-disabled', 'true');
});

test('a run leads back to its job from the menu', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, `${PROJECT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`);
  await hiddenSteps(page).click();
  const items = page.getByRole('menuitem');
  await expect(items.nth(0)).toHaveAttribute('href', `${PROJECT}/jobs`);
  await expect(items.nth(1)).toHaveAttribute('href', `${PROJECT}/jobs/job_8f2c`);
});

test('on a narrow screen the page title has its whole width', async ({ page }) => {
  for (const [width, path] of [
    [390, PROJECT],
    [390, `${PROJECT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`],
    [768, PROJECT],
  ] as const) {
    await page.setViewportSize({ width, height: 844 });
    await signIn(page, path);
    // The page's own header comes first; a section of the project overview has another.
    const title = page.getByRole('heading', { level: 1 }).first();
    await expect(title).toBeVisible();
    await settle(page);
    const { cut, lines } = await title.evaluate((element) => ({
      cut: element.scrollWidth > element.clientWidth || element.scrollHeight > element.clientHeight + 1,
      lines: element.clientHeight / parseFloat(getComputedStyle(element).lineHeight),
    }));
    expect(cut).toBe(false);
    expect(lines).toBeLessThanOrEqual(2.1);
  }
});

/** Is the active tab inside its list, and does the list say what it hides. */
function tabs(page: Page) {
  return page
    .locator('main [data-slot="tabs-list"]')
    .first()
    .evaluate((list) => {
      const frame = list.getBoundingClientRect();
      const active = list.querySelector('[data-state="active"]')!.getBoundingClientRect();
      return {
        inView: active.left >= frame.left - 0.5 && active.right <= frame.right + 0.5,
        onScreen: frame.right <= window.innerWidth + 0.5,
        overflow: list.hasAttribute('data-overflow'),
        left: list.hasAttribute('data-more-left'),
        right: list.hasAttribute('data-more-right'),
      };
    });
}

test('tabs that do not fit scroll, show it, and keep the active one in view', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, `${PROJECT}/jobs/job_8f2c`);
  // Loaded on its last tab: signing in keeps the path alone.
  await page.goto(`${PROJECT}/jobs/job_8f2c?tab=permissions`);
  await expect(page.getByRole('tab', { selected: true })).toBeVisible();
  await expect.poll(() => tabs(page)).toMatchObject({ inView: true, onScreen: true, left: true });
  await page.getByRole('tab', { selected: true }).focus();
  // The keyboard walks the tabs as before, and the list follows. One tab at a time: the address holds
  // the active one.
  for (const name of ['Notifications', 'Coûts', 'Backfills', 'Runs', 'Définition']) {
    await page.keyboard.press('ArrowLeft');
    await expect(page.getByRole('tab', { name, selected: true })).toBeFocused();
    await expect.poll(() => tabs(page)).toMatchObject({ inView: true });
  }
  await expect.poll(() => tabs(page)).toMatchObject({ inView: true, right: true });
  if (SHOTS) await page.screenshot({ path: `${SHOTS}/tabs-390.png` });
  await page.setViewportSize({ width: 1280, height: 844 });
  await expect.poll(() => tabs(page)).toMatchObject({ overflow: false, left: false, right: false });
});

test('the icon buttons are named in English too', async ({ page }) => {
  await page.addInitScript(() => localStorage.setItem('graal.lang', 'en'));
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, `${PROJECT}/jobs/job_8f2c`);
  for (const label of [
    'Switch organization',
    'Switch project',
    'Show the hidden steps',
    'Search',
    'Agents',
    'Notifications',
    'User menu',
  ]) {
    await expect(bar(page).getByRole('button', { name: new RegExp(label, 'u') })).toBeVisible();
  }
  expect(await defects(page)).toEqual([]);
});

const RUN = `${PROJECT}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`;

test('the separators of the bar are centred in it', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 844 });
  await signIn(page, `${PROJECT}/jobs`);
  await settle(page);
  const offsets = await bar(page).evaluate((header) => {
    const middle = (element: Element) => {
      const box = element.getBoundingClientRect();
      return box.top + box.height / 2;
    };
    return [...header.querySelectorAll('[data-slot="separator"]')].map((separator) =>
      Math.abs(middle(separator) - middle(header)),
    );
  });
  expect(offsets).toHaveLength(2);
  for (const offset of offsets) expect(offset).toBeLessThanOrEqual(1);
});

test('the project home cards keep the names of jobs and workflows whole', async ({ page }) => {
  await page.setViewportSize({ width: 768, height: 844 });
  await signIn(page, PROJECT);
  for (const width of [390, 768, 1024, 1280]) {
    await page.setViewportSize({ width, height: 844 });
    await expect(page.getByTestId('project-contents-workflows-rows')).toBeVisible();
    await settle(page);
    const cut = await page
      .locator('[data-testid="project-contents-jobs-rows"], [data-testid="project-contents-workflows-rows"]')
      .locator('a')
      .evaluateAll((names) =>
        names.filter((name) => name.scrollWidth > name.clientWidth).map((name) => name.textContent),
      );
    expect(cut, `${width}px`).toEqual([]);
    if (SHOTS && width !== 1024) {
      await page.getByTestId('project-contents').scrollIntoViewIfNeeded();
      await page.screenshot({ path: `${SHOTS}/project-home-contents-${width}.png` });
    }
  }
  // Two cards side by side where the page holds them.
  const [jobs, workflows] = await Promise.all(
    ['jobs', 'workflows'].map((id) => page.getByTestId(`project-contents-${id}`).boundingBox()),
  );
  expect(workflows!.y).toBe(jobs!.y);
});

test('every control of a run log is within reach', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, RUN);
  for (const width of [390, 768, 1280]) {
    await page.setViewportSize({ width, height: 844 });
    const log = page.getByRole('log');
    await expect(log).toBeVisible();
    await settle(page);
    const { out, controls, sideways } = await log.evaluate((region) => {
      const panel = region.parentElement!.parentElement!;
      const frame = panel.getBoundingClientRect();
      const all = [...panel.firstElementChild!.querySelectorAll<HTMLElement>('button, input')];
      return {
        controls: all.length,
        out: all
          .filter((control) => {
            const box = control.getBoundingClientRect();
            return (
              box.left < frame.left - 0.5 ||
              box.right > Math.min(frame.right, window.innerWidth) + 0.5 ||
              box.width < 24 ||
              box.height < 24
            );
          })
          .map((control) => control.getAttribute('aria-label') ?? control.textContent),
        sideways: [...document.querySelectorAll('main')].some((main) => main.scrollWidth > main.clientWidth),
      };
    });
    // Search, previous, next, wrap, follow, download.
    expect(controls, `${width}px`).toBeGreaterThanOrEqual(6);
    expect(out, `${width}px`).toEqual([]);
    expect(sideways, `${width}px`).toBe(false);
    // Two rows at most: the third one would be taken from the log.
    const height = await log.evaluate(
      (region) => region.parentElement!.parentElement!.firstElementChild!.getBoundingClientRect().height,
    );
    expect(height, `${width}px`).toBeLessThanOrEqual(84);
    if (SHOTS) await page.screenshot({ path: `${SHOTS}/run-log-${width}.png` });
  }
});
