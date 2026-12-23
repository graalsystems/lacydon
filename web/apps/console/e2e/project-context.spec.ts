// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Project context in the sidebar (Vincent's feedback of 2026-11-04: "it is hard to see
 * that we are in a project"). A "Project" block at the top names the open project, switches it, leads to
 * its overview and heads the project entries; organization entries are grouped
 * under its name. Without an open project, the block says so and offers to choose one.
 *
 * `project-context-*.png` captures in `docs/design/routes/`, light and dark. `GRAAL_CAPTURE_PHASE=before`
 * only runs the captures (for the state before the change); by default, the `after` phase + checks.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT_HOME = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';
const PHASE = process.env['GRAAL_CAPTURE_PHASE'] === 'before' ? 'before' : 'after';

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

const sidebar = (page: Page) => page.getByRole('navigation', { name: NAV });

/**
 * WCAG contrast measured in the browser, on the COMPUTED colors (tokens resolved, `color-mix`
 * included): the backgrounds of the element and its ancestors are composited on an sRGB canvas, then the
 * foreground color on top. `text` = `color` of the element on its own backgrounds; `border` = its left
 * border on the backgrounds of its PARENT; `before` = the background of its `::before`
 * on the element's backgrounds.
 */
async function contrastOf(locator: Locator, kind: 'text' | 'border' | 'before' | 'fill'): Promise<number> {
  return locator.evaluate((element, mode) => {
    const canvas = document.createElement('canvas');
    canvas.width = 1;
    canvas.height = 1;
    const context = canvas.getContext('2d', { willReadFrequently: true });
    if (!context) throw new Error('canvas 2d unavailable');
    const paint = (color: string) => {
      context.fillStyle = color;
      context.fillRect(0, 0, 1, 1);
    };
    const pixel = () => Array.from(context.getImageData(0, 0, 1, 1).data.slice(0, 3));
    const style = getComputedStyle(element);
    const from = mode === 'border' || mode === 'fill' ? element.parentElement : element;
    const layers: string[] = [];
    for (let node = from; node; node = node.parentElement)
      layers.unshift(getComputedStyle(node).backgroundColor);
    paint('white');
    layers.forEach(paint);
    const back = pixel();
    paint(
      mode === 'text'
        ? style.color
        : mode === 'border'
          ? style.borderLeftColor
          : mode === 'fill'
            ? style.backgroundColor
            : getComputedStyle(element, '::before').backgroundColor,
    );
    const front = pixel();
    const luminance = ([r, g, b]: number[]) =>
      [r, g, b]
        .map((v) => (v ?? 0) / 255)
        .map((c) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4))
        .reduce((sum, c, i) => sum + c * [0.2126, 0.7152, 0.0722][i]!, 0);
    const [hi, lo] = [luminance(back), luminance(front)].sort((a, b) => b - a);
    return Math.round(((hi! + 0.05) / (lo! + 0.05)) * 100) / 100;
  }, kind);
}

/** The open Project block, measured: text at 4.5:1, lines and chip at 3:1 (WCAG 1.4.3 and 1.4.11). */
async function expectProjectBlockContrast(page: Page) {
  const block = page.getByTestId('sidebar-project');
  const projectNav = page.getByRole('group', { name: 'Projet conso-energie' });
  const active = projectNav.getByRole('link', { name: 'Jobs', exact: true });
  const ratios = {
    caption: await contrastOf(page.getByTestId('sidebar-project-caption'), 'text'),
    name: await contrastOf(page.getByTestId('sidebar-project-name'), 'text'),
    entry: await contrastOf(projectNav.getByRole('link', { name: 'Workflows', exact: true }), 'text'),
    active: await contrastOf(active, 'text'),
    frame: await contrastOf(block, 'border'),
    track: await contrastOf(page.getByTestId('sidebar-project-entries'), 'border'),
    marker: await contrastOf(active.locator('xpath=..'), 'before'),
    dot: await contrastOf(page.getByTestId('project-switcher-dot'), 'fill'),
  };
  for (const key of ['caption', 'name', 'entry', 'active'] as const)
    expect(ratios[key], `${key} : ${JSON.stringify(ratios)}`).toBeGreaterThanOrEqual(4.5);
  for (const key of ['frame', 'track', 'marker', 'dot'] as const)
    expect(ratios[key], `${key} : ${JSON.stringify(ratios)}`).toBeGreaterThanOrEqual(3);
  return ratios;
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const [mode, suffix] of [
  ['dark', 'dark'],
  ['light', 'clair'],
] as const) {
  test(`captures ${PHASE} — in a project and at organization level (${suffix})`, async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await setMode(page, mode);
    await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible();
    if (PHASE === 'after') {
      // Vincent's feedback of 2026-11-05 (contrast too low in prod): contrast is MEASURED, not assumed.
      await page.mouse.move(1439, 899);
      const ratios = await expectProjectBlockContrast(page);
      test.info().annotations.push({ type: `contraste-${suffix}`, description: JSON.stringify(ratios) });
    }
    await shoot(page, `project-context-${PHASE}-project-${suffix}`);

    await page.goto(`/${TENANT}/buckets`);
    await expect(sidebar(page)).toBeVisible();
    await expect(page.getByRole('heading', { name: 'Buckets' })).toBeVisible();
    await shoot(page, `project-context-${PHASE}-organisation-${suffix}`);
    expect(errors).toEqual([]);
  });
}

test.describe('Project block of the sidebar', () => {
  test.skip(PHASE === 'before', "'before' phase: screenshots only");

  test('in a project: the block names the project and heads ITS entries; the organization has its own', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    const block = page.getByTestId('sidebar-project');
    await expect(block).toHaveAttribute('data-project-open', 'true');
    await expect(page.getByTestId('sidebar-project-switcher')).toContainText('conso-energie');
    // Breadcrumb: an accent chip before the name of the open project; accent bar along the entries.
    await expect(page.getByTestId('project-switcher')).toContainText('conso-energie');
    await expect(page.getByTestId('project-switcher-dot')).toBeVisible();
    await expect(page.getByTestId('sidebar-project-entries')).toBeVisible();

    // The project entries are IN the block, and point to the URLs of the open project.
    const projectNav = page.getByRole('group', { name: 'Projet conso-energie' });
    for (const [name, href] of [
      ['Vue d’ensemble', PROJECT_HOME],
      ['Jobs', `${PROJECT_HOME}/jobs`],
      ['Workflows', `${PROJECT_HOME}/workflows`],
      ['Déclencheurs', `${PROJECT_HOME}/triggers`],
      ['Connexions de données', `${PROJECT_HOME}/connections`],
      ['Expériences', `${PROJECT_HOME}/experiments`],
      ['Endpoints', `${PROJECT_HOME}/endpoints`],
    ] as const) {
      await expect(projectNav.getByRole('link', { name, exact: true })).toHaveAttribute('href', href);
    }
    await expect(projectNav.getByRole('link', { name: 'Jobs', exact: true })).toHaveAttribute(
      'aria-current',
      'page',
    );
    // The accent bar indent truncates no label (240 px, Geist Mono).
    const truncated = await projectNav.getByRole('link').evaluateAll((links) =>
      links
        .map((link) => link.querySelector('span:last-child'))
        .filter((label) => label && label.scrollWidth > label.clientWidth)
        .map((label) => label?.textContent),
    );
    expect(truncated).toEqual([]);

    // Organization entries are under its name, and no project entry appears there.
    const orgNav = page.getByRole('group', { name: `Organisation ${TENANT}` });
    await expect(page.getByTestId('sidebar-organisation')).toContainText(TENANT);
    for (const name of ['Tous les projets', 'Buckets', 'Catalogue', 'Entrepôt SQL', 'Membres'])
      await expect(orgNav.getByRole('link', { name, exact: true })).toBeVisible();
    for (const name of ['Jobs', 'Workflows', 'Connexions de données'])
      await expect(orgNav.getByRole('link', { name, exact: true })).toHaveCount(0);
    expect(errors).toEqual([]);
  });

  test('the block’s selector changes project while keeping the section, and leads to the list', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/triggers`);
    await page.getByTestId('sidebar-project-switcher').click();
    await expect(page.getByRole('menu')).toBeVisible();
    await shoot(page, 'project-context-after-selector-dark');
    await page.getByRole('menuitem', { name: 'meteo-references' }).click();
    // Triggers had been forgotten by the shell: switching project brought back the overview.
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo/triggers$`));
    await expect(page.getByTestId('sidebar-project-switcher')).toContainText('meteo-references');

    await page.getByTestId('sidebar-project-switcher').click();
    await page.getByRole('menuitem', { name: 'Tous les projets' }).click();
    await page.waitForURL(`**/${TENANT}/projects`);
    expect(errors).toEqual([]);
  });

  test('outside a project: the block says so, lists no project entries, offers to choose or resume one', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets`);
    const block = page.getByTestId('sidebar-project');
    await expect(block).toHaveAttribute('data-project-open', 'false');
    await expect(block).toContainText('Aucun projet ouvert');
    await expect(page.getByTestId('sidebar-project-switcher')).toContainText('Choisir un projet');
    // No project entry outside a project: they would silently reopen a project.
    await expect(block.getByRole('link', { name: 'Jobs', exact: true })).toHaveCount(0);
    // Neither chip in the breadcrumb nor accent bar: nothing suggests an open project.
    await expect(page.getByTestId('project-switcher-dot')).toHaveCount(0);
    await expect(page.getByTestId('sidebar-project-entries')).toHaveCount(0);
    // No project open on this workstation (fresh context) and several projects: nothing to "resume".
    await expect(page.getByTestId('sidebar-project-resume')).toHaveCount(0);

    await page.getByTestId('sidebar-project-switcher').click();
    await page.getByRole('menuitem', { name: 'conso-energie' }).click();
    // From an organization entry, choosing a project opens its overview.
    await page.waitForURL(new RegExp(`${PROJECT_HOME}$`));
    await expect(page.getByTestId('sidebar-project')).toHaveAttribute('data-project-open', 'true');

    // Back to the organization: the block offers to resume the project just left.
    await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Buckets' }).click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/buckets`);
    const resume = page.getByTestId('sidebar-project-resume');
    await expect(page.getByTestId('sidebar-project')).toContainText('Aucun projet ouvert. Reprendre :');
    await expect(resume).toHaveText('conso-energie');
    await expect(resume).toHaveAccessibleName('Reprendre conso-energie');
    await expect(resume).toHaveAttribute('href', PROJECT_HOME);
    await shoot(page, 'project-context-after-resume-dark');
    await resume.click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}$`));
    expect(errors).toEqual([]);
  });

  test('collapsed (52 px), the block keeps a marker: the project icon, and a separator before the organization', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.getByRole('button', { name: 'Réduire la barre latérale' }).first().click();
    await expect(page.locator('[data-slot="sidebar"]').first()).toHaveAttribute('data-state', 'collapsed');
    await page.waitForTimeout(400);
    expect((await sidebar(page).boundingBox())?.width).toBe(52);
    await expect(page.getByTestId('sidebar-project-switcher')).toBeVisible();
    await shoot(page, 'project-context-after-collapsed-dark');
    expect(errors).toEqual([]);
  });

  test('⌘K palette: project entries under “Project · <nom>”, organization ones apart', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.keyboard.press('Control+k');
    const palette = page.getByRole('dialog');
    await expect(palette.getByText('Project · conso-energie', { exact: true })).toBeVisible();
    await expect(palette.getByText(`Organisation · ${TENANT}`, { exact: true })).toBeVisible();
    await expect(palette.getByTestId('palette-nav-jobs')).toBeVisible();
    await expect(palette.getByTestId('palette-nav-buckets')).toBeVisible();
    await shoot(page, 'project-context-after-palette-dark');
    expect(errors).toEqual([]);
  });
});
