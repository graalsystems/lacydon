// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';
import { ensureShots, shoot } from './live';

/**
 * The interactive documentation served by the REAL graal-api (decision D3 of 2026-10-27): embedded Swagger UI,
 * without CDN. This smoke test does not go through the console (its OIDC client only accepts one origin):
 * it reproduces EXACTLY what `features/api-docs/api-docs-page.tsx` does — a same-origin frame
 * to `/api/v1/docs`, which receives the session through `postMessage` on its "ready" signal — from
 * a parent page served on the graal-api origin.
 *
 * What it proves:
 *  - SOVEREIGNTY: during the loading of the page, of the contract and of a "Try it out", the
 *    browser requests NOTHING outside the graal-api origin (font, script, validator…);
 *  - the page's CSP (`default-src 'none'`, no `unsafe-eval`) does not break Swagger UI: zero
 *    console error, frame included;
 *  - the token passed by the console is used by "Try it out" (200 on `GET /projects`);
 *  - without a session (direct link, publication closed), the page says so and shows no contract.
 *
 * Variables (never written to a file): `GRAAL_DOCS_API_ORIGIN` (e.g. `http://localhost:8297`,
 * `dev/api-image.sh`), `GRAAL_DOCS_TOKEN` (access token, e.g. `graal-seed` client of the `admin` realm),
 * `GRAAL_DOCS_TENANT` (default `graal-admin`). Without them, the smoke test skips itself.
 */
const ORIGIN = process.env['GRAAL_DOCS_API_ORIGIN'];
const TOKEN = process.env['GRAAL_DOCS_TOKEN'];
const TENANT = process.env['GRAAL_DOCS_TENANT'] ?? 'graal-admin';

test.skip(
  !ORIGIN || !TOKEN,
  'GRAAL_DOCS_API_ORIGIN / GRAAL_DOCS_TOKEN missing: live documentation smoke skipped',
);
test.beforeAll(ensureShots);

/** Every browser request, page AND frame; and every console error. */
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

test('embedded with the session: contract displayed, Try it out returns 200, nothing outside the origin', async ({
  page,
}) => {
  test.setTimeout(120_000);
  const { requests, errors } = watch(page);
  // The parent page, on the graal-api origin: the exact counterpart of the console screen.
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

  // Try it out on GET /projects: the "console" token is sent, on the same origin.
  await docs.locator('#operations-tag-project').click();
  const op = docs.locator('#operations-project-findProjects');
  await op.locator('.opblock-summary').click();
  await op.getByRole('button', { name: 'Try it out' }).click();
  // Capture BEFORE execution: afterwards, Swagger UI shows the curl command, access token included — a
  // versioned capture never carries a token, even an expired one.
  await shoot(page, 'doc-api-live-try-it-out');
  const answered = page.waitForResponse(
    (r) => r.url() === `${ORIGIN}/api/v1/projects` && r.request().method() === 'GET',
  );
  await op.getByRole('button', { name: 'Execute' }).click();
  const response = await answered;
  expect(response.status()).toBe(200);
  expect(response.request().headers()['authorization']).toBe(`Bearer ${TOKEN}`);
  expect(response.request().headers()['x-tenant']).toBe(TENANT);
  // The first cell is the "Code" header: the response is in the table body.
  await expect(op.locator('.live-responses-table tbody .response-col_status').first()).toContainText('200');

  expect(outside(requests)).toEqual([]);
  expect(requests).toContain(`${ORIGIN}/api/v1/docs/assets/swagger-ui-bundle.js`);
  expect(requests).toContain(`${ORIGIN}/api/v1/docs/openapi.json`);
  expect(errors).toEqual([]);
});

test('direct link without a session: the page says so, no contract, nothing outside the origin', async ({
  page,
}) => {
  const { requests, errors } = watch(page);
  const contract = page.waitForResponse((r) => r.url() === `${ORIGIN}/api/v1/docs/openapi.json`);
  await page.goto(`${ORIGIN}/api/v1/docs`);
  expect((await contract).status()).toBe(401);
  await expect(page.locator('#graal-docs-status')).toContainText('réservée aux utilisateurs connectés');
  await expect(page.locator('.swagger-ui .opblock-tag')).toHaveCount(0);
  await shoot(page, 'doc-api-live-without-session');
  expect(outside(requests)).toEqual([]);
  // The only load failure: the 401 of the contract (Chromium logs every 4xx response).
  expect(errors.filter((e) => !/status of 401/u.test(e))).toEqual([]);
});
