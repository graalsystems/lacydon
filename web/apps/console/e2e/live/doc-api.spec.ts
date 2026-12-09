// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';
import { ensureShots, shoot } from './live';

/**
 * La documentation interactive servie par le VRAI graal-api (décision D3 du 2026-10-27) : Swagger UI
 * embarqué, sans CDN. Ce smoke ne passe pas par la console (son client OIDC n'admet qu'une origine) :
 * il reproduit À L'IDENTIQUE ce que fait `features/api-docs/api-docs-page.tsx` — un cadre de même
 * origine vers `/api/v1/docs`, qui reçoit la session par `postMessage` à son signal « prête » — depuis
 * une page parente servie sur l'origine de graal-api.
 *
 * Ce qu'il prouve :
 *  - SOUVERAINETÉ : pendant le chargement de la page, du contrat et d'un « Try it out », le
 *    navigateur ne demande RIEN hors de l'origine de graal-api (police, script, validateur…) ;
 *  - la CSP de la page (`default-src 'none'`, pas d'`unsafe-eval`) ne casse pas Swagger UI : zéro
 *    erreur de console, cadre compris ;
 *  - le jeton passé par la console sert au « Try it out » (200 sur `GET /projects`) ;
 *  - sans session (lien direct, publication fermée), la page le dit et ne montre aucun contrat.
 *
 * Variables (jamais écrites dans un fichier) : `GRAAL_DOCS_API_ORIGIN` (ex. `http://localhost:8297`,
 * `dev/api-image.sh`), `GRAAL_DOCS_TOKEN` (jeton d'accès, ex. client `graal-seed` du realm `admin`),
 * `GRAAL_DOCS_TENANT` (défaut `graal-admin`). Sans elles, le smoke se saute.
 */
const ORIGIN = process.env['GRAAL_DOCS_API_ORIGIN'];
const TOKEN = process.env['GRAAL_DOCS_TOKEN'];
const TENANT = process.env['GRAAL_DOCS_TENANT'] ?? 'graal-admin';

test.skip(
  !ORIGIN || !TOKEN,
  'GRAAL_DOCS_API_ORIGIN / GRAAL_DOCS_TOKEN absents : smoke live de la documentation sauté',
);
test.beforeAll(ensureShots);

/** Toute requête du navigateur, page ET cadre ; et toute erreur de console. */
function watch(page: Page) {
  const requests: string[] = [];
  const errors: string[] = [];
  page.on('request', (request) => requests.push(request.url()));
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { requests, errors };
}

function outside(requests: string[]): string[] {
  return requests.filter((url) => !url.startsWith(`${ORIGIN}/`) && !url.startsWith('data:'));
}

test('embarquée avec la session : contrat affiché, Try it out en 200, rien hors de l’origine', async ({
  page,
}) => {
  test.setTimeout(120_000);
  const { requests, errors } = watch(page);
  // La page parente, sur l'origine de graal-api : le pendant exact de l'écran de la console.
  await page.route(`${ORIGIN}/__console-parent.html`, (route) =>
    route.fulfill({
      contentType: 'text/html',
      body: `<!doctype html><html lang="fr"><body style="margin:0">
<iframe id="docs" src="/api/v1/docs" title="Documentation" style="border:0;width:100vw;height:100vh"></iframe>
<script>
  const session = ${JSON.stringify({ type: 'graal.api-docs.session', token: TOKEN, tenant: TENANT, lang: 'fr' })};
  const frame = document.getElementById('docs');
  window.addEventListener('message', (event) => {
    if (event.source === frame.contentWindow && event.origin === location.origin
        && event.data && event.data.type === 'graal.api-docs.ready') {
      frame.contentWindow.postMessage(session, location.origin);
    }
  });
</script></body></html>`,
    }),
  );
  await page.goto(`${ORIGIN}/__console-parent.html`);
  const docs = page.frameLocator('#docs');
  await expect(docs.locator('.swagger-ui .info .title')).toBeVisible({ timeout: 60_000 });
  expect(await docs.locator('.swagger-ui .opblock-tag').count()).toBeGreaterThan(20);

  // Try it out sur GET /projects : le jeton de la « console » part, sur la même origine.
  await docs.locator('#operations-tag-project').click();
  const op = docs.locator('#operations-project-findProjects');
  await op.locator('.opblock-summary').click();
  await op.getByRole('button', { name: 'Try it out' }).click();
  // Capture AVANT l'exécution : après, Swagger UI affiche la commande curl, jeton d'accès compris — une
  // capture versionnée ne porte jamais un jeton, même expiré.
  await shoot(page, 'doc-api-live-try-it-out');
  const answered = page.waitForResponse(
    (r) => r.url() === `${ORIGIN}/api/v1/projects` && r.request().method() === 'GET',
  );
  await op.getByRole('button', { name: 'Execute' }).click();
  const response = await answered;
  expect(response.status()).toBe(200);
  expect(response.request().headers()['authorization']).toBe(`Bearer ${TOKEN}`);
  expect(response.request().headers()['x-tenant']).toBe(TENANT);
  // La première cellule est l'en-tête « Code » : la réponse est dans le corps du tableau.
  await expect(op.locator('.live-responses-table tbody .response-col_status').first()).toContainText('200');

  expect(outside(requests)).toEqual([]);
  expect(requests).toContain(`${ORIGIN}/api/v1/docs/assets/swagger-ui-bundle.js`);
  expect(requests).toContain(`${ORIGIN}/api/v1/docs/openapi.json`);
  expect(errors).toEqual([]);
});

test('lien direct sans session : la page le dit, aucun contrat, rien hors de l’origine', async ({ page }) => {
  const { requests, errors } = watch(page);
  const contract = page.waitForResponse((r) => r.url() === `${ORIGIN}/api/v1/docs/openapi.json`);
  await page.goto(`${ORIGIN}/api/v1/docs`);
  expect((await contract).status()).toBe(401);
  await expect(page.locator('#graal-docs-status')).toContainText('réservée aux utilisateurs connectés');
  await expect(page.locator('.swagger-ui .opblock-tag')).toHaveCount(0);
  await shoot(page, 'doc-api-live-sans-session');
  expect(outside(requests)).toEqual([]);
  // Le seul échec de chargement : le 401 du contrat (Chromium journalise toute réponse 4xx).
  expect(errors.filter((e) => !/status of 401/u.test(e))).toEqual([]);
});
