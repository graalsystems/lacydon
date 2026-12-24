// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * The graph of a workflow with eight parallel extractions and SHARED connections, as in prod (Vincent's feedback
 * of 2026-11-08: graph "still unreadable" after #680, seven long dashed edges to the same database,
 * connection nodes thrown at random in the editor). Mock: `c360-refresh` of project `reseau-incidents`
 * (`MOCK_C360_WORKFLOW_ID`, `db.ts`).
 *
 * The graph now only draws the CONTROL flow (`graph/graph-layout.ts`); connections are CHIPS
 * on the cards (`graph/step-io.ts`): hovering one highlights the steps that use the same connection,
 * the "Données (n)" panel lists them. Captures `workflow-graph-io-{resume,editor,hover}-{light,dark}.png`
 * in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const WORKFLOW = `/${TENANT}/projects/prj_reseau/workflows/wf_c360_rafraichissement`;
const NAV = 'Navigation principale';
const EXTRACTS = ['boondmanager', 'pennylane', 'ga', 'entra', 'webflow', 'linkedin', 'iris', 'contracts'];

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

/** The frame alone, once the chips have arrived and the refit is done. */
async function shoot(target: Locator, name: string) {
  await target.scrollIntoViewIfNeeded();
  await target.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** The rendered boxes of the cards, and the overlapping pairs. */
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

/** The ON-SCREEN size of a step name: font size × canvas zoom. */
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
  ['light', 'light'],
  ['dark', 'dark'],
] as const) {
  test(`captures — summary, hovering a pill, editor (${suffix})`, async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, WORKFLOW);
    await setMode(page, mode);
    const graph = page.getByTestId('workflow-summary-graph');
    await expect(graph.locator('.react-flow__node-step')).toHaveCount(11);
    await expect(graph.getByTestId('io-pill-destination-cnx_c360_base_dlt').first()).toBeVisible();
    await page.mouse.move(1439, 899);
    await freeze(page);
    await shoot(graph, `workflow-graph-io-summary-${suffix}`);

    await graph
      .getByTestId('step-node-extract-boondmanager')
      .getByTestId('io-pill-source-cnx_c360_boond')
      .hover();
    await expect(graph.getByTestId('step-node-extract-contracts')).toHaveAttribute('data-highlight', 'on');
    await expect(page.getByTestId('io-pill-tooltip').first()).toBeVisible();
    await page.waitForTimeout(200);
    await shoot(graph, `workflow-graph-io-hover-${suffix}`);
    await page.mouse.move(1439, 899);

    await page.getByTestId('workflow-edit-graph').click();
    await page.waitForURL((url) => url.pathname.endsWith('/wf_c360_rafraichissement/editor'));
    const canvas = page.getByTestId('workflow-editor-canvas');
    await expect(canvas.locator('.react-flow__node-step')).toHaveCount(11);
    await expect(canvas.getByTestId('io-pill-destination-cnx_c360_base_dlt').first()).toBeVisible();
    await freeze(page);
    await shoot(page.getByTestId('workflow-editor'), `workflow-graph-io-editor-${suffix}`);
    expect(errors).toEqual([]);
  });
}

test('summary: control flow alone, data as pills, no card on top of another', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, WORKFLOW);
  const graph = page.getByTestId('workflow-summary-graph');
  await expect(graph.locator('.react-flow__node-step')).toHaveCount(11);
  // Neither connection node nor data edge: 8 extractions → condition → transformation → policies.
  await expect(graph.locator('.react-flow__node-connection')).toHaveCount(0);
  await expect(graph.locator('.graal-binding-edge')).toHaveCount(0);
  await expect(graph.locator('.react-flow__edge')).toHaveCount(10);

  // Each extraction: its source as ↓, the dlt database as ↑; short names, link to the connection.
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
  await expect(graph.getByTestId('step-node-critical-sources').getByTestId('step-io')).toHaveCount(0);

  // No card on top of another, once the sizes are measured and the layout run again.
  await expect.poll(() => collisions(graph)).toEqual([]);
  // Names whole and readable: neither cut, nor under 9 px on screen at the fit zoom.
  const clipped = await graph.evaluate((root) =>
    [...root.querySelectorAll<HTMLElement>('[data-testid="step-name"]')]
      .filter((node) => node.scrollWidth > node.clientWidth + 1)
      .map((node) => node.textContent),
  );
  expect(clipped).toEqual([]);
  expect(await nameSize(graph)).toBeGreaterThanOrEqual(9);
  // Left-to-right flow.
  const box = async (name: string) => (await graph.getByTestId(`step-node-${name}`).boundingBox())!;
  expect((await box('extract-contracts')).x).toBeLessThan((await box('critical-sources')).x);
  expect((await box('critical-sources')).x).toBeLessThan((await box('transform')).x);
  expect((await box('transform')).x).toBeLessThan((await box('policies')).x);
  expect(errors).toEqual([]);
});

test('hovering a pill: the steps of the same connection stand out, the others fade', async ({ page }) => {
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
    'extract-contracts',
  ]);
  expect(lit['extract-ga']).toBe('dim');
  expect(lit['critical-sources']).toBe('dim');
  // The tooltip: full name, type, role, variable prefix.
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

  // By keyboard too: the focused chip highlights the database written by the eight extractions.
  await graph
    .getByTestId('step-node-extract-ga')
    .getByTestId('io-pill-destination-cnx_c360_base_dlt')
    .focus();
  const written = await highlights(graph);
  expect(Object.keys(written).filter((name) => written[name] === 'on')).toHaveLength(8);
  expect(written['transform']).toBe('dim');
  expect(errors).toEqual([]);
});

test('“Données (n)” panel: collapsed, then each connection with its readers and writers', async ({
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
  // Click = highlight (and keep it), click again = release.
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

test('editor: overlapping positions redone on opening, pills and panel, definition intact', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${WORKFLOW}/editor`);
  const canvas = page.getByTestId('workflow-editor-canvas');
  await expect(canvas.locator('.react-flow__node-step')).toHaveCount(11);
  await expect(canvas.locator('.react-flow__node-connection')).toHaveCount(0);
  await expect(canvas.locator('.react-flow__edge')).toHaveCount(10);
  // The saved positions (120 px per row) overlapped with the chips: laid out in layers.
  await expect.poll(() => collisions(canvas)).toEqual([]);
  expect(await nameSize(canvas)).toBeGreaterThanOrEqual(8);
  // Refit at zoom 0.6 top left: the first extraction is on screen.
  const pill = canvas
    .getByTestId('step-node-extract-boondmanager')
    .getByTestId('io-pill-source-cnx_c360_boond');
  await expect(pill).toHaveAttribute('target', '_blank');
  await pill.hover();
  await expect(canvas.getByTestId('step-node-extract-contracts')).toHaveAttribute('data-highlight', 'on');
  await expect(canvas.getByTestId('step-node-extract-ga')).toHaveAttribute('data-highlight', 'dim');
  await page.mouse.move(5, 5);
  await expect(canvas.getByTestId('workflow-graph-data-toggle')).toHaveText(/\(9\)/u);
  // A click on a chip does not select the step: the workflow settings stay displayed.
  await expect(page.getByTestId('workflow-settings-panel')).toBeVisible();
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json').locator('textarea');
  await expect(json).toHaveValue(/"ref": "job_c360_extract-contracts"/u);
  await expect(json).not.toHaveValue(/cnx_|connection_bindings/u);
  expect(errors).toEqual([]);
});
