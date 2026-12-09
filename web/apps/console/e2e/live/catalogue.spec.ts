// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import { ensureShots, LIVE, LIVE_TIMEOUT, ORIGIN, shoot, signInLive, TENANT, watchConsole } from './live';

/**
 * Fiche de table du catalogue sur la VRAIE API : une table Iceberg synchronisée par graal-api,
 * lue onglet par onglet (vue d'ensemble, schéma, aperçu par Trino, statistiques et historique lus
 * dans les métadonnées Iceberg, usages en 501), puis retrouvée par la recherche. Lecture seule :
 * aucune gouvernance n'est modifiée sur l'environnement visé.
 *
 * Verte sur dev le 2026-10-23, sous `claire` (`energie-demo`) :
 *
 *   GRAAL_LIVE_ORIGIN=https://app.dev.graal.systems GRAAL_KC_URL=https://identity.dev.graal.systems \
 *   GRAAL_LIVE_TENANT=energie-demo GRAAL_LIVE_REALM=<realm d'energie-demo> GRAAL_KC_USER=claire \
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/catalogue.spec.ts
 *
 * `GRAAL_LIVE_CATALOG_TABLE` choisit la table (`iceberg.t_<locataire>.<table>`, défaut
 * `bilan_jour_region_2024`, présente sur dev). Sautée sans `GRAAL_KC_PASSWORD`.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');
test.beforeAll(ensureShots);

const TABLE = process.env['GRAAL_LIVE_CATALOG_TABLE'] ?? 'bilan_jour_region_2024';
const NAMESPACE = `t_${TENANT.replace(/[^a-z0-9]/gu, '_')}`;
const PAGE = `/${TENANT}/catalog/iceberg/${NAMESPACE}/${TABLE}`;

test('fiche de table : vue d’ensemble, schéma, aperçu, statistiques, historique, usages', async ({
  page,
}) => {
  // L'aperçu passe par Trino, qui peut démarrer à froid.
  test.setTimeout(180_000);
  const { errors, resources } = watchConsole(page);
  await signInLive(page, PAGE);

  await expect(page.getByTestId('catalog-overview')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByTestId('catalog-qualified-name')).toContainText(`iceberg.${NAMESPACE}.${TABLE}`);
  await shoot(page, 'live-catalogue-vue-ensemble');

  await page.getByTestId('tab-schema').click();
  const fields = page.getByTestId('catalog-field-list');
  await expect(fields).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(fields.getByTestId('resource-state-empty')).toHaveCount(0);
  await shoot(page, 'live-catalogue-schema');

  await page.getByTestId('tab-preview').click();
  await expect(page.getByTestId('catalog-preview-meta')).toContainText('lignes', { timeout: 120_000 });
  await expect(page.getByTestId('catalog-preview')).toBeVisible();
  await shoot(page, 'live-catalogue-apercu');

  await page.getByTestId('tab-statistics').click();
  await expect(page.getByTestId('catalog-stat-records')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-catalogue-statistiques');

  await page.getByTestId('tab-history').click();
  await expect(page.getByTestId('catalog-snapshot').first()).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-catalogue-historique');

  await page.getByTestId('tab-usage').click();
  await expect(page.getByTestId('resource-state-unavailable')).toBeVisible({ timeout: LIVE_TIMEOUT });

  expect(errors, errors.join('\n')).toEqual([]);
  // Seul échec réseau attendu : le 501 des usages, que l'onglet affiche comme « bientôt ».
  expect(
    resources.filter((line) => !line.includes('status of 501')),
    resources.join('\n'),
  ).toEqual([]);
});

test('recherche : la table est trouvée par son nom, avec ses facettes', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/catalog`);
  await page.goto(`${ORIGIN}/${TENANT}/catalog?search=${encodeURIComponent(TABLE)}`);
  await expect(page.getByText(TABLE, { exact: true }).first()).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-catalogue-recherche');

  expect(errors, errors.join('\n')).toEqual([]);
  expect(resources, resources.join('\n')).toEqual([]);
});
