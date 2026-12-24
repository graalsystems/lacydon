// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * End-to-end billing on the platform DEPLOYED on k3d (lot L01, wave 2, ADR 0036 to 0038):
 * the chart's console and graal-api, the real Keycloak, the real PostgreSQL database. Nothing is simulated.
 *
 *   SEPA mandate signed in the console → monthly invoice issued → signed Factur-X PDF downloaded →
 *   payment by the mandate → platform pain.008 file → manual settlement → invoice paid →
 *   cancellation by a credit note ("to be refunded") → PDF of the credit note.
 *
 * Run (in the `stack-a` window, see `dev/smoke/facturation-k3d.sh`, which deploys then runs):
 *   GRAAL_K3D_HTTPS_PORT=<local port of the NGINX controller> GRAAL_K3D_PASSWORD=<PLATFORM_ADMIN_PASSWORD> \
 *   pnpm -C web/apps/console exec playwright test e2e/live/billing-k3d.spec.ts
 * Chromium resolves `*.graal.localhost:443` to this port (`--host-rules`): URLs stay those of the chart
 * (`https://app.graal.localhost`, `https://identity.graal.localhost`), OIDC redirects included.
 * The password comes from `dev/.env`; it is written neither to a tracked file nor to a capture.
 *
 * Replayable: the injected usage is added to the current month, and the monthly invoice ends up cancelled by a
 * credit note, which allows issuing a new one on the next pass (a cancelled invoice frees its month).
 */
const PORT = process.env['GRAAL_K3D_HTTPS_PORT'];
const PASSWORD = process.env['GRAAL_K3D_PASSWORD'];
const USER = process.env['GRAAL_K3D_USER'] ?? 'platform-admin';
const TENANT = process.env['GRAAL_K3D_TENANT'] ?? 'graal-admin';
const REALM = process.env['GRAAL_K3D_REALM'] ?? 'admin';
const ORIGIN = 'https://app.graal.localhost';
const KC = 'https://identity.graal.localhost';
const BILLING = `/${TENANT}/billing`;
const SHOTS = resolve(import.meta.dirname, '../../../../../docs/design/routes');
const OUT = resolve(import.meta.dirname, '../../test-results/billing-k3d');
/** Test product, priced €120 excl. tax per unit (GLOBAL price, created once). */
const PRODUCT = { product_type: 'SUPPORT', product_reference: 'l01-live' };

test.skip(!PORT || !PASSWORD, 'GRAAL_K3D_HTTPS_PORT / GRAAL_K3D_PASSWORD missing: billing on k3d skipped');
test.setTimeout(5 * 60_000);
test.use({
  ignoreHTTPSErrors: true,
  launchOptions: { args: [`--host-rules=MAP *.graal.localhost 127.0.0.1:${PORT ?? '0'}`] },
});

const month = new Date().toISOString().slice(0, 7);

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
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.href.startsWith(`${ORIGIN}${target}`), { timeout: 60_000 });
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

/** A call to the REAL API from the page, with the session token (setup and re-reads). */
async function api<T = unknown>(
  page: Page,
  method: string,
  path: string,
  resource: string,
  body?: unknown,
): Promise<{ status: number; body: T | undefined }> {
  return page.evaluate(
    async ({ method, path, resource, body, kc, realm, tenant }) => {
      const raw = window.sessionStorage.getItem(`oidc.user:${kc}/realms/${realm}:graal-ui`);
      const token = (JSON.parse(raw ?? '{}') as { access_token?: string }).access_token ?? '';
      const media = `application/vnd.graal.systems.v1.${resource}+json`;
      const response = await fetch(`/api/v1${path}`, {
        method,
        headers: {
          Authorization: `Bearer ${token}`,
          'X-Tenant': tenant,
          Accept: media,
          ...(body === undefined ? {} : { 'Content-Type': media }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
      const text = await response.text();
      return { status: response.status, body: text ? (JSON.parse(text) as T) : undefined };
    },
    { method, path, resource, body, kc: KC, realm: REALM, tenant: TENANT },
  );
}

type Invoice = {
  id?: string;
  kind?: string;
  status?: string;
  start_period?: string;
  total?: { amount?: string };
};

/** The priced product, one usage in the current month, and the monthly invoice freed (cancelled by a credit note). */
async function prepare(page: Page) {
  const prices = await api<{ content?: { product_type?: string; product_reference?: string }[] } | unknown[]>(
    page,
    'GET',
    '/prices?size=500',
    'price',
  );
  const list = Array.isArray(prices.body) ? prices.body : (prices.body?.content ?? []);
  const priced = (list as { product_type?: string; product_reference?: string }[]).some(
    (price) =>
      price.product_type?.toUpperCase() === PRODUCT.product_type &&
      price.product_reference === PRODUCT.product_reference,
  );
  if (!priced) {
    const created = await api(page, 'POST', '/prices', 'price', {
      ...PRODUCT,
      amount: { amount: '120.00', currency: 'EUR' },
    });
    expect(created.status, 'POST /prices').toBe(201);
  }
  const usage = await api(page, 'POST', '/usages', 'usage', { ...PRODUCT, quantity: 1 });
  expect(usage.status, 'POST /usages').toBe(201);
  const start = `${month}-01T00:00:00`;
  const invoices = await api<{ content?: Invoice[] }>(page, 'GET', '/invoices?size=200', 'invoice');
  for (const invoice of invoices.body?.content ?? []) {
    if (invoice.kind === 'credit_note' || invoice.status === 'CANCELLED') continue;
    if (!invoice.start_period?.startsWith(start)) continue;
    const credit = await api(page, 'POST', `/invoices/${invoice.id ?? ''}/credit-notes`, 'invoice');
    expect(credit.status, `annulation de ${invoice.id ?? ''} laissée par un passage précédent`).toBe(201);
  }
}

test.beforeAll(() => {
  mkdirSync(SHOTS, { recursive: true });
  mkdirSync(OUT, { recursive: true });
});

test('SEPA mandate → invoice → signed Factur-X PDF → pain.008 direct debit → settlement → credit note', async ({
  page,
}) => {
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/payment-methods`);
  await prepare(page);

  // 1. The SEPA mandate, signed in the console: mandate reference (RUM) generated by the server,
  // IBAN returned masked.
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL((url) => url.pathname === `${BILLING}/payment-methods/new`);
  const mandate = page.getByTestId('sepa-mandate');
  await expect(mandate).toContainText('FR12ZZZ123456');
  const reference = (await page.getByTestId('sepa-mandate-reference').textContent()) ?? '';
  expect(reference).toMatch(/^GRAAL-[A-Z0-9]{16}$/u);
  await page.locator('#field-holderName').fill('Graal Admin (k3d)');
  await page.locator('#field-iban').fill('FR76 3000 6000 0112 3456 7890 189');
  await page.locator('#field-accept').click();
  await shoot(page, 'l01-k3d-mandate');
  await page.getByTestId('sepa-form-submit').click();
  await page.waitForURL((url) => url.pathname === `${BILLING}/payment-methods`);
  const mandateRow = page
    .getByTestId('payment-methods-list')
    .getByRole('row', { name: new RegExp(reference, 'u') });
  await expect(mandateRow).toContainText('FR76 •••• •••• 0189');
  await expect(mandateRow).not.toContainText('3000 6000');

  // 2. The monthly invoice, issued by the platform administrator.
  await page
    .getByRole('navigation', { name: 'Navigation principale' })
    .getByRole('link', { name: 'Factures', exact: true })
    .click();
  await page.waitForURL((url) => url.pathname === `${BILLING}/invoices`);
  await page.getByTestId('invoice-generate').click();
  await page.getByTestId('invoice-generate-form').locator('#field-month').fill(month);
  await page.getByTestId('invoice-generate-form-submit').click();
  await page.waitForURL((url) => /\/billing\/invoices\/GS\d+$/u.test(url.pathname), { timeout: 60_000 });
  const invoiceId = page.url().split('/').pop() ?? '';
  await expect(page.getByTestId('invoice-summary')).toContainText('Impayée');
  const issued = await api<Invoice & { sub_total?: { amount?: string } }>(
    page,
    'GET',
    `/invoices/${invoiceId}`,
    'invoice',
  );
  const total = Number(issued.body?.total?.amount ?? 0);
  expect(total, 'la facture porte l’usage tarifé').toBeGreaterThan(0);
  expect(total).toBeCloseTo(Number(issued.body?.sub_total?.amount ?? 0) * 1.2, 2);
  await shoot(page, 'l01-k3d-invoice');

  // 3. The PDF: PDF/A-3 carrying the Factur-X XML, PAdES signed.
  const pdfDownload = page.waitForEvent('download');
  await page.getByTestId('invoice-download').click();
  const pdfFile = resolve(OUT, `${invoiceId}.pdf`);
  await (await pdfDownload).saveAs(pdfFile);
  const pdf = readFileSync(pdfFile).toString('latin1');
  expect(pdf.startsWith('%PDF-')).toBe(true);
  expect(pdf).toContain('factur-x.xml');
  expect(pdf).toContain('/ETSI.CAdES.detached');
  expect(pdf).toContain('pdfaid:part>3<');

  // 4. Pay by the mandate: pending transaction, in the name of the invoice.
  await page.getByTestId('invoice-pay').click();
  const dialog = page.getByTestId('invoice-pay-dialog');
  await dialog.locator('#field-paymentMethodId').click();
  await page
    .getByRole('option', { name: new RegExp(`Prélèvement SEPA.*0189`, 'u') })
    .first()
    .click();
  await page.getByTestId('invoice-pay-form-submit').click();
  await expect(page.getByTestId('invoice-pay-result')).toContainText('En attente');
  await page.keyboard.press('Escape');

  // 5. The platform pain.008 file: the transaction appears in it, then becomes "Committed".
  await page
    .getByRole('navigation', { name: 'Navigation principale' })
    .getByRole('link', { name: 'Transactions', exact: true })
    .click();
  await page.waitForURL((url) => url.pathname === `${BILLING}/transactions`);
  await page.getByTestId('sepa-file').click();
  await shoot(page, 'l01-k3d-sepa');
  const xmlDownload = page.waitForEvent('download');
  await page.getByTestId('sepa-file-confirm').click();
  const xmlFile = resolve(OUT, `pain008-${invoiceId}.xml`);
  await (await xmlDownload).saveAs(xmlFile);
  const xml = readFileSync(xmlFile, 'utf8');
  expect(xml).toContain('urn:iso:std:iso:20022:tech:xsd:pain.008.001.08');
  expect(xml).toContain(`<MndtId>${reference}</MndtId>`);
  expect(xml).toContain(`Facture ${invoiceId}`);
  expect(xml).toMatch(/<SeqTp>(FRST|RCUR)<\/SeqTp>/u);
  expect(xml).toContain('FR12ZZZ123456');
  const row = page
    .getByTestId('transactions-list')
    .getByRole('row', { name: new RegExp(invoiceId, 'u') })
    .first();
  await expect(row).toContainText('Engagée');

  // 6. Statement read: the platform marks the transaction as received; the invoice is paid.
  await row.getByRole('link').first().click();
  await page.waitForURL((url) => url.pathname.startsWith(`${BILLING}/transactions/`));
  await page.getByTestId('transaction-settle-succeeded').click();
  await page.getByTestId('transaction-settle-confirm').click();
  await expect(page.getByTestId('transaction-summary')).toContainText('Encaissée');
  await page.getByTestId('transaction-summary').getByRole('link', { name: invoiceId }).click();
  await page.waitForURL((url) => url.pathname === `${BILLING}/invoices/${invoiceId}`);
  await expect(page.getByTestId('invoice-summary')).toContainText('Payée');
  await shoot(page, 'l01-k3d-invoice-payee');

  // 7. Cancellation by a credit note of the same sequence: "to be refunded", its signed PDF.
  await page.getByTestId('invoice-cancel').click();
  await page.getByTestId('invoice-cancel-confirm').click();
  await page.waitForURL(
    (url) => /\/billing\/invoices\/GS\d+$/u.test(url.pathname) && !url.pathname.endsWith(`/${invoiceId}`),
  );
  const creditId = page.url().split('/').pop() ?? '';
  expect(Number(creditId.slice(2))).toBeGreaterThan(Number(invoiceId.slice(2)));
  await expect(page.getByTestId('invoice-summary')).toContainText('À rembourser');
  await expect(page.getByTestId('credit-note-credited')).toHaveText(invoiceId);
  const creditDownload = page.waitForEvent('download');
  await page.getByTestId('invoice-download').click();
  const creditFile = resolve(OUT, `${creditId}.pdf`);
  await (await creditDownload).saveAs(creditFile);
  const creditPdf = readFileSync(creditFile).toString('latin1');
  expect(creditPdf).toContain('factur-x.xml');
  expect(creditPdf).toContain('/ETSI.CAdES.detached');
  await shoot(page, 'l01-k3d-credit');
  const cancelled = await api<Invoice & { credit_note_id?: string }>(
    page,
    'GET',
    `/invoices/${invoiceId}`,
    'invoice',
  );
  expect(cancelled.body).toMatchObject({ status: 'CANCELLED', credit_note_id: creditId });

  expect(watch.errors).toEqual([]);
  expect(watch.resources).toEqual([]);
});
