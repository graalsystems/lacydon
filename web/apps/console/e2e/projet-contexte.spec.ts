// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Contexte de projet dans la barre latérale (retour de Vincent du 2026-11-04 : « on a du mal à voir
 * qu'on est dans un projet »). Un bloc « Projet » en tête nomme le projet ouvert, le change, mène à
 * sa vue d'ensemble et coiffe les entrées du projet ; les entrées de l'organisation sont regroupées
 * sous son nom. Sans projet ouvert, le bloc le dit et propose d'en choisir un.
 *
 * Captures `projet-contexte-*.png` dans `docs/design/routes/`, clair et sombre. `GRAAL_CAPTURE_PHASE=avant`
 * ne joue que les captures (pour l'état d'avant la modification) ; par défaut, phase `apres` + contrôles.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT_HOME = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';
const PHASE = process.env['GRAAL_CAPTURE_PHASE'] === 'avant' ? 'avant' : 'apres';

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
 * Contraste WCAG mesuré dans le navigateur, sur les couleurs CALCULÉES (tokens résolus, `color-mix`
 * compris) : les fonds de l'élément et de ses ancêtres sont composés sur un canvas sRGB, puis la couleur
 * de premier plan par-dessus. `text` = `color` de l'élément sur ses propres fonds ; `border` = sa bordure
 * gauche sur les fonds de son PARENT ; `before` = le fond de son `::before` sur les fonds de l'élément.
 */
async function contrastOf(locator: Locator, kind: 'text' | 'border' | 'before' | 'fill'): Promise<number> {
  return locator.evaluate((element, mode) => {
    const canvas = document.createElement('canvas');
    canvas.width = 1;
    canvas.height = 1;
    const context = canvas.getContext('2d', { willReadFrequently: true });
    if (!context) throw new Error('canvas 2d indisponible');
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

/** Le bloc Projet ouvert, mesuré : textes à 4,5:1, traits et pastille à 3:1 (WCAG 1.4.3 et 1.4.11). */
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
  ['dark', 'sombre'],
  ['light', 'clair'],
] as const) {
  test(`captures ${PHASE} — dans un projet et au niveau de l’organisation (${suffix})`, async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await setMode(page, mode);
    await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible();
    if (PHASE === 'apres') {
      // Retour de Vincent du 2026-11-05 (contraste trop faible en prod) : le contraste est MESURÉ, pas supposé.
      await page.mouse.move(1439, 899);
      const ratios = await expectProjectBlockContrast(page);
      test.info().annotations.push({ type: `contraste-${suffix}`, description: JSON.stringify(ratios) });
    }
    await shoot(page, `projet-contexte-${PHASE}-projet-${suffix}`);

    await page.goto(`/${TENANT}/buckets`);
    await expect(sidebar(page)).toBeVisible();
    await expect(page.getByRole('heading', { name: 'Buckets' })).toBeVisible();
    await shoot(page, `projet-contexte-${PHASE}-organisation-${suffix}`);
    expect(errors).toEqual([]);
  });
}

test.describe('bloc Projet de la barre latérale', () => {
  test.skip(PHASE === 'avant', 'phase « avant » : captures seulement');

  test('dans un projet : le bloc nomme le projet et coiffe SES entrées ; l’organisation a les siennes', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    const block = page.getByTestId('sidebar-project');
    await expect(block).toHaveAttribute('data-project-open', 'true');
    await expect(page.getByTestId('sidebar-project-switcher')).toContainText('conso-energie');
    // Fil d'Ariane : une pastille d'accent devant le nom du projet ouvert ; barre d'accent le long des entrées.
    await expect(page.getByTestId('project-switcher')).toContainText('conso-energie');
    await expect(page.getByTestId('project-switcher-dot')).toBeVisible();
    await expect(page.getByTestId('sidebar-project-entries')).toBeVisible();

    // Les entrées du projet sont DANS le bloc, et pointent sur les URL du projet ouvert.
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
    // Le retrait de la barre d'accent ne tronque aucun libellé (240 px, Geist Mono).
    const truncated = await projectNav.getByRole('link').evaluateAll((links) =>
      links
        .map((link) => link.querySelector('span:last-child'))
        .filter((label) => label && label.scrollWidth > label.clientWidth)
        .map((label) => label?.textContent),
    );
    expect(truncated).toEqual([]);

    // Les entrées de l'organisation sont sous son nom, et n'y figure aucune entrée du projet.
    const orgNav = page.getByRole('group', { name: `Organisation ${TENANT}` });
    await expect(page.getByTestId('sidebar-organisation')).toContainText(TENANT);
    for (const name of ['Tous les projets', 'Buckets', 'Catalogue', 'Entrepôt SQL', 'Membres'])
      await expect(orgNav.getByRole('link', { name, exact: true })).toBeVisible();
    for (const name of ['Jobs', 'Workflows', 'Connexions de données'])
      await expect(orgNav.getByRole('link', { name, exact: true })).toHaveCount(0);
    expect(errors).toEqual([]);
  });

  test('le sélecteur du bloc change de projet en gardant la section, et mène à la liste', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/triggers`);
    await page.getByTestId('sidebar-project-switcher').click();
    await expect(page.getByRole('menu')).toBeVisible();
    await shoot(page, 'projet-contexte-apres-selecteur-sombre');
    await page.getByRole('menuitem', { name: 'meteo-references' }).click();
    // Déclencheurs était oublié par la coquille : changer de projet ramenait à la vue d'ensemble.
    await page.waitForURL(new RegExp(`/${TENANT}/projects/prj_meteo/triggers$`));
    await expect(page.getByTestId('sidebar-project-switcher')).toContainText('meteo-references');

    await page.getByTestId('sidebar-project-switcher').click();
    await page.getByRole('menuitem', { name: 'Tous les projets' }).click();
    await page.waitForURL(`**/${TENANT}/projects`);
    expect(errors).toEqual([]);
  });

  test('hors projet : le bloc le dit, ne liste pas les entrées du projet, propose d’en choisir ou d’en reprendre un', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/buckets`);
    const block = page.getByTestId('sidebar-project');
    await expect(block).toHaveAttribute('data-project-open', 'false');
    await expect(block).toContainText('Aucun projet ouvert');
    await expect(page.getByTestId('sidebar-project-switcher')).toContainText('Choisir un projet');
    // Aucune entrée du projet hors projet : elles rouvriraient un projet en silence.
    await expect(block.getByRole('link', { name: 'Jobs', exact: true })).toHaveCount(0);
    // Ni pastille dans le fil d'Ariane ni barre d'accent : rien n'évoque un projet ouvert.
    await expect(page.getByTestId('project-switcher-dot')).toHaveCount(0);
    await expect(page.getByTestId('sidebar-project-entries')).toHaveCount(0);
    // Aucun projet ouvert sur ce poste (contexte neuf) et plusieurs projets : rien à « reprendre ».
    await expect(page.getByTestId('sidebar-project-resume')).toHaveCount(0);

    await page.getByTestId('sidebar-project-switcher').click();
    await page.getByRole('menuitem', { name: 'conso-energie' }).click();
    // Depuis une entrée de l'organisation, choisir un projet ouvre sa vue d'ensemble.
    await page.waitForURL(new RegExp(`${PROJECT_HOME}$`));
    await expect(page.getByTestId('sidebar-project')).toHaveAttribute('data-project-open', 'true');

    // Retour à l'organisation : le bloc propose de reprendre le projet qu'on vient de quitter.
    await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Buckets' }).click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/buckets`);
    const resume = page.getByTestId('sidebar-project-resume');
    await expect(page.getByTestId('sidebar-project')).toContainText('Aucun projet ouvert. Reprendre :');
    await expect(resume).toHaveText('conso-energie');
    await expect(resume).toHaveAccessibleName('Reprendre conso-energie');
    await expect(resume).toHaveAttribute('href', PROJECT_HOME);
    await shoot(page, 'projet-contexte-apres-reprendre-sombre');
    await resume.click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}$`));
    expect(errors).toEqual([]);
  });

  test('replié (52 px), le bloc garde un repère : l’icône du projet, et un séparateur avant l’organisation', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.getByRole('button', { name: 'Réduire la barre latérale' }).first().click();
    await expect(page.locator('[data-slot="sidebar"]').first()).toHaveAttribute('data-state', 'collapsed');
    await page.waitForTimeout(400);
    expect((await sidebar(page).boundingBox())?.width).toBe(52);
    await expect(page.getByTestId('sidebar-project-switcher')).toBeVisible();
    await shoot(page, 'projet-contexte-apres-replie-sombre');
    expect(errors).toEqual([]);
  });

  test('palette ⌘K : les entrées du projet sous « Projet · <nom> », celles de l’organisation à part', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.keyboard.press('Control+k');
    const palette = page.getByRole('dialog');
    await expect(palette.getByText('Projet · conso-energie', { exact: true })).toBeVisible();
    await expect(palette.getByText(`Organisation · ${TENANT}`, { exact: true })).toBeVisible();
    await expect(palette.getByTestId('palette-nav-jobs')).toBeVisible();
    await expect(palette.getByTestId('palette-nav-buckets')).toBeVisible();
    await shoot(page, 'projet-contexte-apres-palette-sombre');
    expect(errors).toEqual([]);
  });
});
