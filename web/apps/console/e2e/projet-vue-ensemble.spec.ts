// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Retours de Vincent du 2026-11-06 sur la prod :
 *   1. la vue d'ensemble d'un projet était « très vide » → une section par sorte de charge configurée
 *      (jobs, workflows, déclencheurs, connexions, entrepôts, flux, espaces de travail, endpoints), nom +
 *      lien + statut, compteur et « Voir tout » ; une requête de liste par sorte ; 501 = « fonction
 *      indisponible » dans SA section ;
 *   2. la couleur d'un projet → palette de pastilles, aperçu du bloc « Projet » de la barre latérale en
 *      sombre et en clair, contraste MESURÉ (≥ 3:1, WCAG 1.4.11), enregistrement en JSON Patch.
 *
 * Captures `projet-vue-ensemble-*.png` et `projet-couleur-*.png` dans `docs/design/routes/`, clair et sombre.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT_HOME = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';
const SECTIONS = [
  'jobs',
  'workflows',
  'triggers',
  'connections',
  'warehouses',
  'streams',
  'workspaces',
  'endpoints',
] as const;
const COLORS = [
  'primary',
  'info',
  'teal',
  'success',
  'lime',
  'amber',
  'warning',
  'danger',
  'pink',
  'neutral',
];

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

/** Les requêtes d'API de la page, chemin + query : « une requête de liste par sorte » se COMPTE. */
function watchApi(page: Page) {
  const calls: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith('/api/v1/'))
      calls.push(`${request.method()} ${url.pathname.slice(7)}${url.search}`);
  });
  return calls;
}

async function shoot(page: Page, name: string, target?: Locator) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  if (target) await target.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
  else await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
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

/**
 * Contraste WCAG d'un aplat (pastille) sur les fonds composés de ses ancêtres, mesuré dans le navigateur sur
 * les couleurs CALCULÉES (tokens résolus, `color-mix` compris) — même méthode que `projet-contexte.spec.ts`.
 */
async function fillContrast(locator: Locator): Promise<number> {
  return locator.evaluate((element) => {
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
    const layers: string[] = [];
    for (let node = element.parentElement; node; node = node.parentElement)
      layers.unshift(getComputedStyle(node).backgroundColor);
    paint('white');
    layers.forEach(paint);
    const back = pixel();
    paint(getComputedStyle(element).backgroundColor);
    const front = pixel();
    const luminance = ([r, g, b]: number[]) =>
      [r, g, b]
        .map((v) => (v ?? 0) / 255)
        .map((c) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4))
        .reduce((sum, c, i) => sum + c * [0.2126, 0.7152, 0.0722][i]!, 0);
    const [hi, lo] = [luminance(back), luminance(front)].sort((a, b) => b - a);
    return Math.round(((hi! + 0.05) / (lo! + 0.05)) * 100) / 100;
  });
}

const section = (page: Page, id: (typeof SECTIONS)[number]) => page.getByTestId(`project-contents-${id}`);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const [mode, suffix] of [
  ['dark', 'sombre'],
  ['light', 'clair'],
] as const) {
  test(`vue d’ensemble : une section par sorte, nom + lien + statut, une requête par sorte (${suffix})`, async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, PROJECT_HOME);
    await setMode(page, mode);
    const calls = watchApi(page);
    await page.reload();
    await expect(page.getByTestId('project-contents')).toBeVisible();
    for (const id of SECTIONS) await expect(section(page, id)).toBeVisible();

    // Chaque section a son compteur et ses lignes : des NOMS, avec un lien vers la page de l'objet.
    const expected: Record<string, [string, RegExp]> = {
      connections: ['pg-conso', /\/projects\/prj_conso\/connections\/cnx_pg_conso$/u],
      warehouses: ['referentiel-pg', /\/sql\/dwh_pg_geree$/u],
      streams: ['mesures-postes-sources', /\/streams\/str_mesures_postes$/u],
      workspaces: ['jupyter-conso', /\/workspaces\/wks-jupyter-conso$/u],
      endpoints: ['prevision-conso', /\/projects\/prj_conso\/endpoints\/ept_prevision_conso$/u],
      jobs: ['temperatures-regionales', /\/projects\/prj_conso\/jobs\/job_4b91$/u],
    };
    for (const [id, [name, href]] of Object.entries(expected)) {
      const link = section(page, id as (typeof SECTIONS)[number]).getByRole('link', { name, exact: true });
      await expect(link).toBeVisible();
      await expect(link).toHaveAttribute('href', href);
    }
    for (const id of SECTIONS) {
      await expect(page.getByTestId(`project-contents-${id}-count`)).toHaveText(/^\d+\+?$/u);
    }
    // Les jobs : par type, avec leur icône ; leur dernier run.
    await expect(
      page.getByTestId('project-contents-jobs-summary').locator('[data-job-type]').first(),
    ).toBeVisible();
    await expect(section(page, 'jobs').locator('[data-status]').first()).toBeVisible();
    // Un workflow : sa planification (ou « Manuel »), sa dernière modification.
    await expect(section(page, 'workflows').getByRole('listitem').first()).toBeVisible();
    // Les entrepôts et les flux non rattachés n'y sont pas.
    await expect(section(page, 'warehouses')).not.toContainText('trino-bac-a-sable');
    await expect(section(page, 'streams')).not.toContainText('alertes-reseau');
    await expect(section(page, 'workspaces')).not.toContainText('vscode-pipelines');

    // « Voir tout » mène à la liste de la sorte.
    await expect(page.getByTestId('project-contents-connections-all')).toHaveAttribute(
      'href',
      `${PROJECT_HOME}/connections`,
    );
    await expect(page.getByTestId('project-contents-streams-all')).toHaveAttribute(
      'href',
      `/${TENANT}/streams`,
    );

    // Une requête de liste par sorte (une seule ADRESSE : la liste des espaces de travail se relit d'elle-même
    // tant qu'un espace démarre), jamais une par ligne (pas de GET /jobs/{id}, /workflows/{id}/runs…).
    const lists = (pattern: RegExp) => [...new Set(calls.filter((call) => pattern.test(call)))];
    for (const pattern of [
      /^GET \/projects\/prj_conso\/jobs(\?|$)/u,
      /^GET \/projects\/prj_conso\/workflows(\?|$)/u,
      /^GET \/projects\/prj_conso\/connections$/u,
      /^GET \/datawarehouses\?/u,
      /^GET \/workspaces\?/u,
      /^GET \/projects\/prj_conso\/endpoints\?/u,
      /^GET \/projects\/prj_conso\/triggers$/u,
    ])
      expect(lists(pattern), String(pattern)).toHaveLength(1);
    expect(lists(/^GET \/jobs\/[^/?]+(\?|$)/u)).toEqual([]);
    expect(lists(/^GET \/workflows\/[^/]+\/runs/u)).toEqual([]);
    expect(lists(/^GET \/(connections|datawarehouses|streams|workspaces)\/[^/?]+$/u)).toEqual([]);

    // L'existant reste : compteurs de runs et activité récente.
    await expect(page.getByTestId('overview-runs')).toBeVisible();
    await shoot(page, `projet-vue-ensemble-${suffix}`);
    await page.getByTestId('project-contents').scrollIntoViewIfNeeded();
    await shoot(page, `projet-vue-ensemble-contenu-${suffix}`, page.getByTestId('project-contents'));

    // Le lien d'une ligne ouvre l'objet.
    await section(page, 'connections').getByRole('link', { name: 'pg-conso', exact: true }).click();
    await page.waitForURL((url) => url.pathname === `${PROJECT_HOME}/connections/cnx_pg_conso`);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
}

test('un projet vide : chaque section dit « aucun », pas un cadre blanc', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_bac_a_sable`);
  await expect(page.getByTestId('project-contents')).toBeVisible();
  for (const id of ['jobs', 'workflows', 'connections', 'endpoints', 'workspaces'] as const) {
    await expect(section(page, id).getByTestId('resource-state-empty')).toBeVisible();
    await expect(page.getByTestId(`project-contents-${id}-count`)).toHaveText('0');
  }
  await shoot(page, 'projet-vue-ensemble-vide');
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('une sorte coupée (501 feature_disabled) : « fonction indisponible » dans SA section, le reste s’affiche', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signIn(page, PROJECT_HOME);
  // Le service worker MSW répond avant `page.route` : la coupure passe par le mock (`mocks/fail-500.ts`).
  await page.evaluate(() => sessionStorage.setItem('graal.mock.fail-501', '/projects/prj_conso/endpoints'));
  await page.reload();
  await expect(section(page, 'endpoints').getByTestId('resource-state-unavailable')).toBeVisible();
  await expect(section(page, 'endpoints').locator('[role="alert"]')).toHaveCount(0);
  await expect(page.getByTestId('project-contents-endpoints-count')).toHaveCount(0);
  await expect(
    section(page, 'connections').getByRole('link', { name: 'pg-conso', exact: true }),
  ).toBeVisible();
  await shoot(page, 'projet-vue-ensemble-indisponible', page.getByTestId('project-contents'));
  expect(errors).toEqual([]);
  // Le seul échec de chargement est le 501 voulu.
  expect(resources.every((line) => line.includes('501'))).toBe(true);
});

for (const [mode, suffix] of [
  ['dark', 'sombre'],
  ['light', 'clair'],
] as const) {
  test(`couleur du projet : palette, aperçu de la barre latérale, contraste mesuré, JSON Patch (${suffix})`, async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/settings`);
    await setMode(page, mode);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH' && request.url().endsWith('/api/v1/projects/prj_conso'))
        patches.push(request.postDataJSON());
    });
    const palette = page.getByTestId('project-color-palette');
    await expect(palette).toBeVisible();
    for (const color of COLORS) await expect(page.getByTestId(`project-color-${color}`)).toBeVisible();
    await expect(page.getByTestId('project-color-primary')).toHaveAttribute('data-state', 'on');
    await expect(page.getByTestId('project-color-save')).toBeDisabled();

    // Le contraste de CHAQUE pastille, dans chaque aperçu affiché (sombre : seulement en mode sombre).
    const previews = mode === 'dark' ? ['dark', 'light'] : ['light'];
    if (mode === 'light')
      await expect(page.getByTestId('project-color-preview-dark-unavailable')).toBeVisible();
    const ratios: Record<string, number> = {};
    for (const color of COLORS) {
      await page.getByTestId(`project-color-${color}`).click();
      for (const preview of previews) {
        const dot = page.getByTestId(`project-color-preview-${preview}-dot`);
        await expect(dot).toHaveAttribute('data-project-color', color);
        ratios[`${preview}:${color}`] = await fillContrast(dot);
      }
    }
    test.info().annotations.push({ type: `contraste-${suffix}`, description: JSON.stringify(ratios) });
    for (const [key, ratio] of Object.entries(ratios))
      expect(ratio, `${key} : ${JSON.stringify(ratios)}`).toBeGreaterThanOrEqual(3);

    // Choisir « Sarcelle », enregistrer : un seul `replace /badge`, puis la barre latérale suit.
    await page.getByTestId('project-color-teal').click();
    await expect(page.getByTestId('project-color-save')).toBeEnabled();
    await page.getByTestId('project-color-save').scrollIntoViewIfNeeded();
    await shoot(page, `projet-couleur-${suffix}`);
    await page.getByTestId('project-color-save').click();
    await expect(page.getByText('Couleur du projet enregistrée.')).toBeVisible();
    expect(patches).toEqual([[{ op: 'replace', path: '/badge', value: 'teal' }]]);
    const sidebarDot = page.getByTestId('sidebar-project-color');
    await expect(sidebarDot).toHaveAttribute('data-project-color', 'teal');
    expect(await fillContrast(sidebarDot)).toBeGreaterThanOrEqual(3);
    await expect(page.getByTestId('project-color-save')).toBeDisabled();
    await shoot(page, `projet-couleur-enregistree-${suffix}`);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
}
