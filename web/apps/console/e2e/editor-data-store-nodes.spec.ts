// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke of the low-code editor with the boxes of MANAGED stores (ADR 0120 §4, 2026-11-14) — everything goes through MSW:
 * `readQdrant` then `writeQdrant` added from the palette, each linked to the managed connection `embeddings-docs`
 * of project `prj_meteo` (`l07-db.ts`, `DATASTORE_CONNECTIONS`).
 *
 * What is verified: the panel offers only the engine’s connections (not the Neo4j `graph-reseau`), labeled
 * by their engine; the choice sets in the node’s `connection` parameter the UUID of the connection, and nothing else
 * (neither host nor secret); no console error. Screenshot `deviceScaleFactor: 2`:
 * `docs/design/routes/editeur-noeuds-stores.png`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'graal-admin';
const PROJECT = 'prj_meteo';
const EDITOR = `/${TENANT}/editor/gph_conso`;
const QDRANT_CONNECTION = '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061';
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u;

test.use({ deviceScaleFactor: 2 });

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

/** The remembered project (`recallProject`) is set BEFORE loading: it is the one whose connections the editor offers. */
async function signIn(page: Page) {
  await page.addInitScript(
    ([tenant, project]) => {
      try {
        window.localStorage.setItem(`graal.project.${tenant}`, project);
      } catch {
        // Storage blocked: the editor falls back to the tenant’s first project.
      }
    },
    [TENANT, PROJECT] as const,
  );
  await page.goto(`/login?returnTo=${encodeURIComponent(EDITOR)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === EDITOR);
  await expect(page.getByTestId('editor-canvas')).toBeVisible();
}

/** Adds a box, chooses `embeddings-docs` in the connection selector, and returns the parameter set. */
async function addWithManagedConnection(page: Page, nodeType: 'readQdrant' | 'writeQdrant') {
  await page.getByTestId(`editor-add-${nodeType}`).click();
  const properties = page.getByTestId('editor-properties');
  const picker = properties.getByTestId('editor-connection');
  await expect(picker).toBeVisible();
  await expect(picker).toContainText('meteo-references');
  await picker.getByRole('combobox').click();
  // Only the Qdrant engine connection is offered, labeled by its engine; the Neo4j graph is not there.
  await expect(page.getByRole('option', { name: /graph-reseau/u })).toHaveCount(0);
  const option = page.getByRole('option', { name: /embeddings-docs/u });
  await expect(option).toHaveText('embeddings-docs (Qdrant)');
  await option.click();
  // The `connection` parameter of the box (text field, outside the selector) carries the UUID of the connection.
  const parameter = properties.locator('input#field-connection');
  await expect(parameter).toHaveValue(QDRANT_CONNECTION);
  expect(await parameter.inputValue()).toMatch(UUID);
  // A single `field-connection` in the panel: the label "Store connection" does designate this field.
  await expect(page.locator('[id="field-connection"]')).toHaveCount(1);
  await expect(properties.getByLabel('Connexion du magasin')).toHaveValue(QDRANT_CONNECTION);
  return properties;
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('editor: readQdrant then writeQdrant linked to the managed connection embeddings-docs (UUID)', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page);
  await expect(page.getByTestId('editor-palette-source').getByTestId('editor-add-readQdrant')).toBeVisible();
  await expect(page.getByTestId('editor-palette-sink').getByTestId('editor-add-writeQdrant')).toBeVisible();

  const read = await addWithManagedConnection(page, 'readQdrant');
  // The DAG keeps only the id: no host or secret copied into the box.
  await expect(read.locator('input#field-collection')).toHaveValue('');
  await expect(read).not.toContainText('ds-6c1e0b5f7a2d');

  const write = await addWithManagedConnection(page, 'writeQdrant');
  await write.locator('input#field-collection').fill('notices');
  await expect(write.locator('input#field-collection')).toHaveValue('notices');
  // Both boxes are on the canvas; the screenshot waits for the toasts to leave, page at the top.
  const nodes = page.getByTestId('editor-canvas').locator('.react-flow__node');
  await expect(nodes.filter({ hasText: 'Lire Qdrant' })).toHaveCount(1);
  await expect(nodes.filter({ hasText: 'Écrire Qdrant' })).toHaveCount(1);
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(0, { timeout: 10_000 });
  await page.evaluate(() => window.scrollTo(0, 0));
  await shoot(page, 'editor-nodes-stores');
  expect(errors).toEqual([]);
});
