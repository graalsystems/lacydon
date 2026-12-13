// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke de la section « Flux sortants autorisés par les connexions » du pare-feu (2026-11-06) : une ligne par
 * connexion du locataire, ses destinations telles que la NetworkPolicy d'un run les ouvre, les jobs qui la citent
 * ou la lient, avec leurs liens (règle 21), et la phrase qui dit que ce ne sont pas des règles du pare-feu.
 * Lecture seule. Capture `parefeu-flux-*.png` dans `docs/design/routes/`. Mocks : `egress-handlers.ts`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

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

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('pare-feu : les flux sortants des connexions, en lecture seule, avec connexions, projets et jobs liés', async ({
  page,
}) => {
  const watch = watchConsole(page);
  await signIn(page, `/${TENANT}/firewall`);
  const section = page.getByTestId('egress-flows');
  await expect(
    section.getByRole('heading', { name: 'Flux sortants autorisés par les connexions' }),
  ).toBeVisible();
  await expect(section).toContainText('Ce ne sont pas des règles du pare-feu');
  // Lecture seule : aucune action primaire, aucun geste par ligne.
  await expect(section.getByTestId('resource-list-primary-action')).toHaveCount(0);

  // Six connexions de la graine (projet « Consommation »), les trois connexions gérées des magasins Qdrant, Neo4j
  // et Ecphoria (ADR 0120, ADR 0126) et les neuf d'`c360-rafraichissement` (« reseau-incidents »), plus l'en-tête.
  const list = page.getByTestId('egress-flows-list');
  await expect(list.getByRole('row')).toHaveCount(19);
  await expect(list.getByRole('row', { name: /memoire-corpus/u })).toContainText('ecphoria');
  await expect(page.getByTestId('egress-destinations-cnx_api_odre')).toContainText(
    'odre.opendatasoft.com:443',
  );
  await expect(page.getByTestId('egress-destinations-cnx_api_odre')).toContainText('nom exact, 443/TCP');
  await expect(page.getByTestId('egress-destinations-cnx_pg_referentiel')).toContainText(
    'graal-entrepots:5432',
  );
  await expect(page.getByTestId('egress-destinations-cnx_hdfs_lac')).toContainText(
    'namenode.lac.internal:8020',
  );

  // Les jobs qui lient la connexion, nommés et liés à leur page ; le rôle de la liaison.
  // Deux jobs de la graine : job_4b91 la lie, le job dlt la cite (badge « citée ») et la lie.
  const jobs = page.getByTestId('egress-jobs-cnx_api_odre');
  await expect(jobs.getByRole('link')).toHaveCount(2);
  await expect(jobs).toContainText('source');
  await expect(jobs).toContainText('citée');
  const jobLink = jobs.locator(`a[href^="/${TENANT}/projects/prj_conso/jobs/job_4b91"]`);
  await expect(jobLink).toHaveCount(1);
  const odre = list.getByRole('row', { name: /api-odre/u });
  await expect(odre.getByRole('link', { name: 'api-odre' })).toHaveAttribute(
    'href',
    `/${TENANT}/projects/prj_conso/connections/cnx_api_odre`,
  );
  await section.scrollIntoViewIfNeeded();
  await shoot(page, 'parefeu-flux');

  // La recherche porte aussi sur les destinations.
  await page.getByTestId('egress-flows-list-search').fill('opendatasoft');
  await expect(list.getByRole('row')).toHaveCount(2);

  // Le lien du job mène à sa page.
  await page.getByTestId('egress-flows-list-search').fill('');
  await jobLink.click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/projects/prj_conso/jobs/job_4b91`);
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toEqual([]);
});
