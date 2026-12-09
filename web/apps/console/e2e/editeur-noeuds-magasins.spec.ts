// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke de l'éditeur low-code avec les boîtes de magasins GÉRÉS (ADR 0120 §4, 2026-11-14) — tout passe par MSW :
 * `readQdrant` puis `writeQdrant` ajoutés depuis la palette, chacun relié à la connexion gérée `embeddings-docs`
 * du projet `prj_meteo` (`l07-db.ts`, `DATASTORE_CONNECTIONS`).
 *
 * Ce qui est vérifié : le panneau propose les seules connexions du moteur (pas le Neo4j `graphe-reseau`), libellées
 * par leur moteur ; le choix pose dans le paramètre `connection` du nœud l'UUID de la connexion, et rien d'autre
 * (ni hôte, ni secret) ; aucune erreur de console. Capture `deviceScaleFactor: 2` :
 * `docs/design/routes/editeur-noeuds-magasins.png`.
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

/** Le projet retenu (`recallProject`) est posé AVANT le chargement : c'est lui dont l'éditeur propose les connexions. */
async function signIn(page: Page) {
  await page.addInitScript(
    ([tenant, project]) => {
      try {
        window.localStorage.setItem(`graal.project.${tenant}`, project);
      } catch {
        // Stockage bloqué : l'éditeur retombe sur le premier projet du locataire.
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

/** Ajoute une boîte, choisit `embeddings-docs` dans le sélecteur de connexion, et rend le paramètre posé. */
async function addWithManagedConnection(page: Page, nodeType: 'readQdrant' | 'writeQdrant') {
  await page.getByTestId(`editor-add-${nodeType}`).click();
  const properties = page.getByTestId('editor-properties');
  const picker = properties.getByTestId('editor-connection');
  await expect(picker).toBeVisible();
  await expect(picker).toContainText('meteo-references');
  await picker.getByRole('combobox').click();
  // Seule la connexion du moteur Qdrant est proposée, libellée par son moteur ; le graphe Neo4j n'y est pas.
  await expect(page.getByRole('option', { name: /graphe-reseau/u })).toHaveCount(0);
  const option = page.getByRole('option', { name: /embeddings-docs/u });
  await expect(option).toHaveText('embeddings-docs (Qdrant)');
  await option.click();
  // Le paramètre `connection` de la boîte (champ texte, hors du sélecteur) porte l'UUID de la connexion.
  const parameter = properties.locator('input#field-connection');
  await expect(parameter).toHaveValue(QDRANT_CONNECTION);
  expect(await parameter.inputValue()).toMatch(UUID);
  // Un seul `field-connection` dans le panneau : le libellé « Connexion du magasin » désigne bien ce champ.
  await expect(page.locator('[id="field-connection"]')).toHaveCount(1);
  await expect(properties.getByLabel('Connexion du magasin')).toHaveValue(QDRANT_CONNECTION);
  return properties;
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('éditeur : readQdrant puis writeQdrant reliés à la connexion gérée embeddings-docs (UUID)', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page);
  await expect(page.getByTestId('editor-palette-source').getByTestId('editor-add-readQdrant')).toBeVisible();
  await expect(page.getByTestId('editor-palette-sink').getByTestId('editor-add-writeQdrant')).toBeVisible();

  const read = await addWithManagedConnection(page, 'readQdrant');
  // Le DAG ne garde que l'id : aucun hôte ni secret recopié dans la boîte.
  await expect(read.locator('input#field-collection')).toHaveValue('');
  await expect(read).not.toContainText('ds-6c1e0b5f7a2d');

  const write = await addWithManagedConnection(page, 'writeQdrant');
  await write.locator('input#field-collection').fill('notices');
  await expect(write.locator('input#field-collection')).toHaveValue('notices');
  // Les deux boîtes sont sur le canvas ; la capture attend le départ des toasts, page en haut.
  const nodes = page.getByTestId('editor-canvas').locator('.react-flow__node');
  await expect(nodes.filter({ hasText: 'Lire Qdrant' })).toHaveCount(1);
  await expect(nodes.filter({ hasText: 'Écrire Qdrant' })).toHaveCount(1);
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(0, { timeout: 10_000 });
  await page.evaluate(() => window.scrollTo(0, 0));
  await shoot(page, 'editeur-noeuds-magasins');
  expect(errors).toEqual([]);
});
