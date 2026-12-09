// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Le graphe d'un workflow à huit extractions parallèles et connexions PARTAGÉES, comme en prod (retour de Vincent
 * du 2026-11-08 : graphe « toujours illisible » après #680, sept longues arêtes pointillées vers la même base,
 * nœuds de connexion jetés au hasard dans l'éditeur). Mock : `c360-rafraichissement` du projet `reseau-incidents`
 * (`MOCK_C360_WORKFLOW_ID`, `db.ts`).
 *
 * Le graphe ne dessine plus que le flux de CONTRÔLE (`graph/graph-layout.ts`) ; les connexions sont des PASTILLES
 * sur les cartes (`graph/step-io.ts`) : survoler l'une met en évidence les étapes qui utilisent la même connexion,
 * le panneau « Données (n) » les liste. Captures `workflow-graphe-io-{resume,editeur,survol}-{clair,sombre}.png`
 * dans `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const WORKFLOW = `/${TENANT}/projects/prj_reseau/workflows/wf_c360_rafraichissement`;
const NAV = 'Navigation principale';
const EXTRACTS = ['boondmanager', 'pennylane', 'ga', 'entra', 'webflow', 'linkedin', 'iris', 'contrats'];

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function setMode(page: Page, mode: 'dark' | 'light') {
  await page.evaluate((next) => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: next }));
  }, mode);
  await page.reload();
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function freeze(page: Page) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(400);
}

/** Le cadre seul, une fois les pastilles arrivées et le recadrage fait. */
async function shoot(target: Locator, name: string) {
  await target.scrollIntoViewIfNeeded();
  await target.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** Les boîtes rendues des cartes, et les paires qui se recouvrent. */
async function collisions(root: Locator): Promise<string[]> {
  return root.evaluate((element) => {
    const boxes = [...element.querySelectorAll<HTMLElement>('.react-flow__node')].map((node) => ({
      id: node.dataset['id'] ?? '',
      box: node.getBoundingClientRect(),
    }));
    const found: string[] = [];
    boxes.forEach((a, index) =>
      boxes.slice(index + 1).forEach((b) => {
        if (
          a.box.left < b.box.right - 0.5 &&
          b.box.left < a.box.right - 0.5 &&
          a.box.top < b.box.bottom - 0.5 &&
          b.box.top < a.box.bottom - 0.5
        )
          found.push(`${a.id} × ${b.id}`);
      }),
    );
    return found;
  });
}

/** La taille À L'ÉCRAN du nom d'une étape : taille de police × zoom du canevas. */
async function nameSize(root: Locator): Promise<number> {
  return root.evaluate((element) => {
    const name = element.querySelector<HTMLElement>('[data-testid="step-name"]')!;
    const viewport = element.querySelector<HTMLElement>('.react-flow__viewport')!;
    const zoom = new DOMMatrixReadOnly(getComputedStyle(viewport).transform).a;
    return Number.parseFloat(getComputedStyle(name).fontSize) * zoom;
  });
}

const highlights = (root: Locator) =>
  root.evaluate((element) =>
    Object.fromEntries(
      [...element.querySelectorAll<HTMLElement>('[data-testid^="step-node-"]')].map((node) => [
        node.dataset['testid']!.replace('step-node-', ''),
        node.dataset['highlight'] ?? '',
      ]),
    ),
  );

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const [mode, suffix] of [
  ['light', 'clair'],
  ['dark', 'sombre'],
] as const) {
  test(`captures — résumé, survol d’une pastille, éditeur (${suffix})`, async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, WORKFLOW);
    await setMode(page, mode);
    const graph = page.getByTestId('workflow-summary-graph');
    await expect(graph.locator('.react-flow__node-step')).toHaveCount(11);
    await expect(graph.getByTestId('io-pill-destination-cnx_c360_base_dlt').first()).toBeVisible();
    await page.mouse.move(1439, 899);
    await freeze(page);
    await shoot(graph, `workflow-graphe-io-resume-${suffix}`);

    await graph
      .getByTestId('step-node-extract-boondmanager')
      .getByTestId('io-pill-source-cnx_c360_boond')
      .hover();
    await expect(graph.getByTestId('step-node-extract-contrats')).toHaveAttribute('data-highlight', 'on');
    await expect(page.getByTestId('io-pill-tooltip').first()).toBeVisible();
    await page.waitForTimeout(200);
    await shoot(graph, `workflow-graphe-io-survol-${suffix}`);
    await page.mouse.move(1439, 899);

    await page.getByTestId('workflow-edit-graph').click();
    await page.waitForURL((url) => url.pathname.endsWith('/wf_c360_rafraichissement/editor'));
    const canvas = page.getByTestId('workflow-editor-canvas');
    await expect(canvas.locator('.react-flow__node-step')).toHaveCount(11);
    await expect(canvas.getByTestId('io-pill-destination-cnx_c360_base_dlt').first()).toBeVisible();
    await freeze(page);
    await shoot(page.getByTestId('workflow-editor'), `workflow-graphe-io-editeur-${suffix}`);
    expect(errors).toEqual([]);
  });
}

test('résumé : le flux de contrôle seul, les données en pastilles, aucune carte sur une autre', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, WORKFLOW);
  const graph = page.getByTestId('workflow-summary-graph');
  await expect(graph.locator('.react-flow__node-step')).toHaveCount(11);
  // Ni nœud de connexion ni arête de données : 8 extractions → condition → transformation → politiques.
  await expect(graph.locator('.react-flow__node-connection')).toHaveCount(0);
  await expect(graph.locator('.graal-binding-edge')).toHaveCount(0);
  await expect(graph.locator('.react-flow__edge')).toHaveCount(10);

  // Chaque extraction : sa source en ↓, la base de dlt en ↑ ; noms courts, lien vers la connexion.
  for (const name of EXTRACTS) {
    const card = graph.getByTestId(`step-node-extract-${name}`);
    await expect(card.locator('[data-testid^="io-pill-source-"]')).toHaveCount(1);
    await expect(card.getByTestId('io-pill-destination-cnx_c360_base_dlt')).toHaveText('base-dlt');
  }
  const boond = graph
    .getByTestId('step-node-extract-boondmanager')
    .getByTestId('io-pill-source-cnx_c360_boond');
  await expect(boond).toHaveText('boondmanager');
  await expect(boond).toHaveAttribute('href', `/${TENANT}/projects/prj_reseau/connections/cnx_c360_boond`);
  await expect(
    graph.getByTestId('step-node-extract-pennylane').getByTestId('io-pill-source-cnx_c360_pennylane'),
  ).toHaveText('pennylane-france');
  await expect(
    graph.getByTestId('step-node-transform').getByTestId('io-pill-source-cnx_c360_base'),
  ).toHaveText('base');
  await expect(graph.getByTestId('step-node-sources-critiques').getByTestId('step-io')).toHaveCount(0);

  // Aucune carte sur une autre, une fois les tailles mesurées et la mise en page relancée.
  await expect.poll(() => collisions(graph)).toEqual([]);
  // Noms entiers et lisibles : ni coupés, ni sous 9 px à l'écran au zoom d'ajustement.
  const clipped = await graph.evaluate((root) =>
    [...root.querySelectorAll<HTMLElement>('[data-testid="step-name"]')]
      .filter((node) => node.scrollWidth > node.clientWidth + 1)
      .map((node) => node.textContent),
  );
  expect(clipped).toEqual([]);
  expect(await nameSize(graph)).toBeGreaterThanOrEqual(9);
  // Flux de gauche à droite.
  const box = async (name: string) => (await graph.getByTestId(`step-node-${name}`).boundingBox())!;
  expect((await box('extract-contrats')).x).toBeLessThan((await box('sources-critiques')).x);
  expect((await box('sources-critiques')).x).toBeLessThan((await box('transform')).x);
  expect((await box('transform')).x).toBeLessThan((await box('policies')).x);
  expect(errors).toEqual([]);
});

test('survol d’une pastille : les étapes de la même connexion ressortent, les autres s’estompent', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, WORKFLOW);
  const graph = page.getByTestId('workflow-summary-graph');
  await expect(graph.locator('.react-flow__node-step')).toHaveCount(11);
  expect(Object.values(await highlights(graph)).every((value) => value === '')).toBe(true);

  const boond = graph
    .getByTestId('step-node-extract-boondmanager')
    .getByTestId('io-pill-source-cnx_c360_boond');
  await boond.hover();
  await expect(graph.getByTestId('step-node-extract-boondmanager')).toHaveAttribute('data-highlight', 'on');
  const lit = await highlights(graph);
  expect(Object.keys(lit).filter((name) => lit[name] === 'on')).toEqual([
    'extract-boondmanager',
    'extract-contrats',
  ]);
  expect(lit['extract-ga']).toBe('dim');
  expect(lit['sources-critiques']).toBe('dim');
  // L'infobulle : nom complet, type, rôle, préfixe des variables.
  const tooltip = page.getByTestId('io-pill-tooltip').first();
  await expect(tooltip).toContainText('c360-ui-boondmanager-com');
  await expect(tooltip).toContainText('API REST');
  await expect(tooltip).toContainText('Source');
  await expect(tooltip).toContainText('BOOND_*');
  await page.mouse.move(1439, 899);
  await expect(graph.getByTestId('step-node-extract-boondmanager')).not.toHaveAttribute(
    'data-highlight',
    /./u,
  );

  // Au clavier aussi : la pastille focalisée met en évidence la base écrite par les huit extractions.
  await graph
    .getByTestId('step-node-extract-ga')
    .getByTestId('io-pill-destination-cnx_c360_base_dlt')
    .focus();
  const written = await highlights(graph);
  expect(Object.keys(written).filter((name) => written[name] === 'on')).toHaveLength(8);
  expect(written['transform']).toBe('dim');
  expect(errors).toEqual([]);
});

test('panneau « Données (n) » : replié, puis chaque connexion avec ses lecteurs et ses écrivains', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, WORKFLOW);
  const graph = page.getByTestId('workflow-summary-graph');
  const toggle = graph.getByTestId('workflow-graph-data-toggle');
  await expect(toggle).toHaveText(/Données \(9\)/u);
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  await toggle.click();
  await expect(toggle).toHaveAttribute('aria-expanded', 'true');
  const rows = graph.locator('[data-testid^="workflow-graph-data-cnx_"]');
  await expect(rows).toHaveCount(9);
  const base = graph.getByTestId('workflow-graph-data-cnx_c360_base_dlt');
  await expect(base.getByTestId('data-writes')).toHaveText('écrite par 8 étapes');
  await expect(base.getByTestId('data-reads')).toHaveText('lue par 0 étape');
  await expect(graph.getByTestId('workflow-graph-data-cnx_c360_boond').getByTestId('data-reads')).toHaveText(
    'lue par 2 étapes',
  );
  await expect(base.getByRole('link')).toHaveAttribute(
    'href',
    `/${TENANT}/projects/prj_reseau/connections/cnx_c360_base_dlt`,
  );
  // Cliquer = mettre en évidence (et le garder), cliquer à nouveau = relâcher.
  const pick = base.getByRole('button');
  await pick.click();
  await page.mouse.move(1439, 899);
  await expect(pick).toHaveAttribute('aria-pressed', 'true');
  const lit = await highlights(graph);
  expect(Object.keys(lit).filter((name) => lit[name] === 'on')).toHaveLength(8);
  expect(lit['transform']).toBe('dim');
  await pick.click();
  await page.mouse.move(1439, 899);
  await expect(pick).toHaveAttribute('aria-pressed', 'false');
  await expect(graph.getByTestId('step-node-transform')).not.toHaveAttribute('data-highlight', /./u);
  expect(errors).toEqual([]);
});

test('éditeur : positions chevauchantes refaites à l’ouverture, pastilles et panneau, définition intacte', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${WORKFLOW}/editor`);
  const canvas = page.getByTestId('workflow-editor-canvas');
  await expect(canvas.locator('.react-flow__node-step')).toHaveCount(11);
  await expect(canvas.locator('.react-flow__node-connection')).toHaveCount(0);
  await expect(canvas.locator('.react-flow__edge')).toHaveCount(10);
  // Les positions enregistrées (120 px par ligne) se chevauchaient avec les pastilles : mises en couches.
  await expect.poll(() => collisions(canvas)).toEqual([]);
  expect(await nameSize(canvas)).toBeGreaterThanOrEqual(8);
  // Recadré au zoom 0,6 en haut à gauche : la première extraction est à l'écran.
  const pill = canvas
    .getByTestId('step-node-extract-boondmanager')
    .getByTestId('io-pill-source-cnx_c360_boond');
  await expect(pill).toHaveAttribute('target', '_blank');
  await pill.hover();
  await expect(canvas.getByTestId('step-node-extract-contrats')).toHaveAttribute('data-highlight', 'on');
  await expect(canvas.getByTestId('step-node-extract-ga')).toHaveAttribute('data-highlight', 'dim');
  await page.mouse.move(5, 5);
  await expect(canvas.getByTestId('workflow-graph-data-toggle')).toHaveText(/\(9\)/u);
  // Un clic sur une pastille ne choisit pas l'étape : les réglages du workflow restent affichés.
  await expect(page.getByTestId('workflow-settings-panel')).toBeVisible();
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json').locator('textarea');
  await expect(json).toHaveValue(/"ref": "job_c360_extract-contrats"/u);
  await expect(json).not.toHaveValue(/cnx_|connection_bindings/u);
  expect(errors).toEqual([]);
});
