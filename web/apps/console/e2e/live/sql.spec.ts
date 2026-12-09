// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import { ensureShots, KC, ORIGIN, serveLiveEnv, shoot, watchConsole } from './live';

/**
 * Acte 5, pour de vrai (ADR 0020 §5) : `claire` interroge l'entrepôt `entrepot-energie` du locataire
 * `energie-demo`, un schéma du Trino de la PLATEFORME, et lit une table Iceberg chargée depuis les
 * Parquet de `dev/data` (`dev/seed/entrepot.py`). Aucune donnée simulée : vraie console, vraie API
 * (`POST /datawarehouses/{id}/queries`), vrai Trino sur k3d, vrai catalogue Iceberg JDBC.
 *
 * Identité : un UTILISATEUR du locataire, pas `platform-admin` — c'est le RBAC de l'entrepôt
 * (`/datawarehouse/read`) qui est mesuré. Variables (lues depuis `dev/.env`, jamais écrites ici) :
 * `GRAAL_SQL_PASSWORD` (= `GRAAL_DEMO_PASSWORD`), facultatives `GRAAL_SQL_TENANT` (energie-demo) et
 * `GRAAL_SQL_USER` (claire). Sans mot de passe, le test se saute.
 */
const TENANT = process.env['GRAAL_SQL_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_SQL_USER'] ?? 'claire';
const PASSWORD = process.env['GRAAL_SQL_PASSWORD'];
const WAREHOUSE = process.env['GRAAL_SQL_WAREHOUSE'] ?? 'entrepot-energie';
/** Le schéma d'un autre locataire (`t_<locataire>`), qu'il existe ou non : le refus précède la lecture. */
const OTHER_SCHEMA = process.env['GRAAL_SQL_OTHER_SCHEMA'] ?? 't_graal_admin';

test.skip(!PASSWORD, 'GRAAL_SQL_PASSWORD absent : smoke live SQL sauté');
test.beforeAll(ensureShots);

test('SQL live : une requête sur la table Iceberg du locataire renvoie des lignes', async ({ page }) => {
  test.setTimeout(120_000);
  const { errors, resources } = watchConsole(page);
  await serveLiveEnv(page);
  // `defaultTenant` du env.js live vise graal-admin : le formulaire de connexion reçoit le locataire.
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(`/${TENANT}/sql`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page).toHaveURL(new RegExp(`^${KC.replace(/[.*+?^${}()|[\]\\]/gu, '\\$&')}/`, 'u'), {
    timeout: 30_000,
  });
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/sql`, { timeout: 30_000 });

  await page.getByTestId('warehouses-list').getByText(WAREHOUSE, { exact: true }).click();
  await page.getByTestId('warehouse-query').click();
  await page.waitForURL((url) => url.pathname.endsWith('/query'));

  // Une écriture ne part pas (filtre de la console, avant le serveur).
  await page.locator('#field-sql').fill('DROP TABLE temperature_quotidienne');
  await page.getByTestId('sql-query-form-submit').click();
  await expect(page.locator('#field-sql')).toHaveAttribute('aria-invalid', 'true');

  await page
    .locator('#field-sql')
    .fill(
      'SELECT region, count(*) AS jours, round(avg(tmoy), 2) AS tmoy\nFROM temperature_quotidienne\nGROUP BY region\nORDER BY region',
    );
  await page.locator('#field-limit').fill('5');
  await page.getByTestId('sql-query-form-submit').click();
  await expect(page.getByTestId('sql-result')).toContainText('Bretagne', { timeout: 30_000 });
  await expect(page.getByTestId('sql-result-meta')).toContainText('5 lignes');
  // 13 régions métropolitaines : la page de 5 est coupée, et l'écran le dit.
  await expect(page.getByTestId('sql-result-meta')).toContainText('Résultat coupé à 5 lignes.');
  await shoot(page, 'live-sql-requete');

  // ISOLATION : une table d'un AUTRE locataire, nommée en entier, est refusée par le serveur
  // (DATAWAREHOUSE_QUERY_FORBIDDEN, ADR 0029) — l'écran l'affiche, et aucune ligne ne sort.
  const refusal = page.waitForResponse(
    (r) => r.url().endsWith('/queries') && r.request().method() === 'POST',
  );
  await page.locator('#field-sql').fill(`SELECT * FROM iceberg.${OTHER_SCHEMA}.temperature_quotidienne`);
  await page.getByTestId('sql-query-form-submit').click();
  const refused = await refusal;
  expect(refused.status()).toBeGreaterThanOrEqual(400);
  expect(refused.status()).toBeLessThan(500);
  expect(JSON.stringify(await refused.json())).toContain('DATAWAREHOUSE_QUERY_FORBIDDEN');
  await expect(page.getByTestId('sql-query-form-error')).toBeVisible();
  await shoot(page, 'live-sql-refus-autre-locataire');

  expect(errors).toEqual([]);
  // Le seul échec de chargement admis : le refus ci-dessus (Chromium journalise toute réponse 4xx).
  expect(resources.filter((r) => !/status of 4\d\d/u.test(r))).toEqual([]);
  expect(resources.length).toBeLessThanOrEqual(1);
});
