// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Preview of a file (2026-10-30): objects of a bucket (`/$tenant/buckets/$bucketId`) and libraries
 * (`/$tenant/libraries`). One preview per format — code (Python, SQL, YAML, XML), indented JSON, CSV as a
 * table, PDF, image, Parquet SNAPPY and ZSTD (schema + first rows) —, and the three refusals:
 * type without preview, file too big (refused WITHOUT download), large text read partially. Since
 * 2026-10-30, a Parquet of ~40 MiB opens BY RANGES (`Range`, two 206s, < 1 MiB pulled), and the fallback of a
 * backend without `Range` (`sessionStorage['graal.mock.without-range']`) refuses it as "too large".
 *
 * Security verified in the real browser: an `.html` and an `.xml` carrying `<script>` /
 * `onerror` are displayed as source and execute nothing (`window.__graalPreviewXss` stays empty).
 *
 * FULL Chromium (`channel: 'chromium'`, new headless mode) and not `chrome-headless-shell`: the
 * latter has no PDF reader, the PDF preview would be empty there. Both are in the Playwright image.
 * Screenshots `preview-*.png` in `docs/design/routes/`. Zero console errors.
 */
test.use({ channel: 'chromium' });

const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const BUCKET = `/${TENANT}/buckets/bkt_energie_demo`;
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
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

const escape = (name: string) => name.replace(/[.*+?^${}()|[\]\\]/gu, '\\$&');

/** Closes the dialog and waits for its overlay to disappear (otherwise it intercepts the next click). */
async function close(page: Page, dialog: Locator) {
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
}

const xss = (page: Page) =>
  page.evaluate(() => (window as { __graalPreviewXss?: unknown }).__graalPreviewXss ?? null);

test.describe('file preview', () => {
  test('bucket: one preview per format, and the refusals', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const requested: string[] = [];
    page.on('request', (request) => requested.push(request.url()));
    await signIn(page, `${BUCKET}?tab=files&path=reports%2Fpreviews%2F`);
    const files = page.getByTestId('bucket-files');
    const dialog = page.getByTestId('bucket-file-preview-dialog');
    const row = (name: string) => files.getByRole('row', { name: new RegExp(`${escape(name)}`, 'u') });
    const preview = async (name: string) => {
      await row(name).getByTestId('bucket-file-preview').click();
      await expect(dialog).toBeVisible();
      await expect(dialog.getByTestId('bucket-file-preview-dialog-loading')).toHaveCount(0);
    };

    // Code and text: text nodes, without highlighting (no highlighter among the dependencies).
    for (const [name, language, excerpt, shot] of [
      ['prepare_conso.py', 'Python', 'SparkSession.builder', 'preview-bucket-python'],
      ['agregats.sql', 'SQL', 'GROUP BY 1, 2', undefined],
      ['pipeline.yaml', 'YAML', 'depends_on: [preparation]', undefined],
      ['export-rte.xml', 'XML', "<script>window.__graalPreviewXss = 'xml'</script>", 'preview-bucket-xml'],
    ] as const) {
      await preview(name);
      await expect(dialog.getByTestId('bucket-file-preview-dialog-format')).toHaveText(language);
      await expect(dialog.getByTestId('bucket-file-preview-dialog-text')).toContainText(excerpt);
      if (shot) await shoot(page, shot);
      await close(page, dialog);
    }

    // The NAME also opens the preview. Indented JSON (the file is on a single line).
    await row('regions-stats.json').getByTestId('bucket-file-name').click();
    const json = dialog.getByTestId('bucket-file-preview-dialog-text');
    await expect(json).toContainText('"source": "rte-eco2mix"');
    expect((await json.textContent())?.split('\n').length).toBeGreaterThan(10);
    await shoot(page, 'preview-bucket-json');
    await close(page, dialog);

    // CSV as a table, guessed separator.
    await preview('regions.csv');
    await expect(dialog.getByText('Séparateur « ; »')).toBeVisible();
    const csv = dialog.getByTestId('bucket-file-preview-dialog-csv');
    await expect(csv.locator('thead th').nth(1)).toHaveText('Région');
    await expect(csv.locator('tbody tr')).toHaveCount(24);
    await shoot(page, 'preview-bucket-csv');
    await close(page, dialog);

    // PDF: browser reader in a frame on a blob: URL.
    await preview('report-january.pdf');
    const frame = dialog.getByTestId('bucket-file-preview-dialog-pdf');
    await expect(frame).toBeVisible();
    expect(await frame.getAttribute('src')).toMatch(/^blob:/u);
    expect(await frame.getAttribute('sandbox')).toBeNull();
    await page.waitForTimeout(1500); // the PDF reader loads in the frame
    await shoot(page, 'preview-bucket-pdf');
    await close(page, dialog);

    // PDF announced at 48 MB: refused BEFORE any download.
    await preview('archive-2019-2025.pdf');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'tooLarge',
    );
    await expect(dialog).toContainText('trop volumineux');
    expect(requested.filter((url) => url.includes('archive-2019-2025'))).toEqual([]);
    await shoot(page, 'preview-bucket-too-large');
    await close(page, dialog);

    // Parquet: schema + first 100 rows, SNAPPY then ZSTD.
    for (const name of ['sample.snappy.parquet', 'sample.zstd.parquet']) {
      await preview(name);
      const schema = dialog.getByTestId('bucket-file-preview-dialog-parquet-schema');
      await expect(schema).toContainText('consommation_mw');
      await expect(schema).toContainText('TIMESTAMP_MILLIS');
      await expect(
        dialog.getByTestId('bucket-file-preview-dialog-parquet-rows').locator('tbody tr'),
      ).toHaveCount(100);
      await expect(dialog).toContainText('240 lignes');
      if (name.includes('zstd')) await shoot(page, 'preview-bucket-parquet');
      await close(page, dialog);
    }

    // Image: type read from the bytes.
    await preview('curve.png');
    const image = dialog.getByTestId('bucket-file-preview-dialog-image');
    await expect(image).toBeVisible();
    await expect.poll(() => image.evaluate((node) => (node as HTMLImageElement).naturalWidth)).toBe(96);
    await shoot(page, 'preview-bucket-image');
    await close(page, dialog);

    // Booby-trapped HTML: the source is displayed, nothing executes.
    await preview('report.html');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-text')).toContainText(
      `<img src="x" onerror="window.__graalPreviewXss = 'img'">`,
    );
    expect(await dialog.locator('script, img').count()).toBe(0);
    expect(await xss(page)).toBeNull();
    await shoot(page, 'preview-bucket-html-source');
    await close(page, dialog);

    // Type without preview: say so, and offer the download.
    await preview('summary.xlsx');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'type',
    );
    const download = page.waitForEvent('download');
    await dialog.getByTestId('bucket-file-preview-dialog-download').click();
    expect((await download).suggestedFilename()).toBe('summary.xlsx');
    await shoot(page, 'preview-bucket-unavailable');
    await close(page, dialog);

    // eco2mix export announced as 40 MB (~0.9 MiB served): partial read, reported.
    await page.goto(`${BUCKET}?tab=files&path=raw%2Feco2mix-brut%2F`);
    await preview('eco2mix-regional-cons-def-2025.csv');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-truncated')).toBeVisible();
    await expect(dialog.getByTestId('bucket-file-preview-dialog-csv').locator('tbody tr')).toHaveCount(100);
    await shoot(page, 'preview-bucket-csv-truncated');
    await close(page, dialog);

    expect(await xss(page)).toBeNull();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('bucket: ~40 MiB Parquet read by ranges, and fallback for a backend without Range', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const reads: { range: string | undefined; status: number; length: number }[] = [];
    page.on('response', (response) => {
      if (!response.url().includes('measurements-2019-2025')) return;
      reads.push({
        range: response.request().headers()['range'],
        status: response.status(),
        length: Number(response.headers()['content-length'] ?? 0),
      });
    });
    await signIn(page, `${BUCKET}?tab=files&path=reports%2Fpreviews%2F`);
    const files = page.getByTestId('bucket-files');
    const dialog = page.getByTestId('bucket-file-preview-dialog');
    const row = files.getByRole('row', { name: /measurements-2019-2025\.zstd\.parquet/u });
    const preview = async () => {
      await row.getByTestId('bucket-file-preview').click();
      await expect(dialog).toBeVisible();
      await expect(dialog.getByTestId('bucket-file-preview-dialog-loading')).toHaveCount(0);
    };

    // Backend with ranges: footer (`bytes=-524288`), then the first row groups — two 206s.
    await preview();
    await expect(dialog.getByTestId('bucket-file-preview-dialog-parquet-schema')).toContainText(
      'consommation_mw',
    );
    await expect(
      dialog.getByTestId('bucket-file-preview-dialog-parquet-rows').locator('tbody tr'),
    ).toHaveCount(100);
    await expect(dialog.getByTestId('bucket-file-preview-dialog-parquet-transfer')).toContainText(
      /Lu par plages : .+ sur 40.+\(2 requêtes\)/u,
    );
    expect(reads.map((read) => read.status)).toEqual([206, 206]);
    expect(reads[0]?.range).toBe('bytes=-524288');
    expect(reads.reduce((total, read) => total + read.length, 0)).toBeLessThan(1024 * 1024);
    await shoot(page, 'preview-bucket-parquet-ranges');
    await close(page, dialog);

    // Former backend (200, `Range` ignored): refused as "too large", the connection cut immediately.
    await page.evaluate(() => sessionStorage.setItem('graal.mock.without-range', '1'));
    reads.length = 0;
    await preview();
    await expect(dialog.getByTestId('bucket-file-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'tooLarge',
    );
    expect(reads.map((read) => read.status)).toEqual([200]);
    await shoot(page, 'preview-bucket-parquet-without-range');
    await close(page, dialog);
    await page.evaluate(() => sessionStorage.removeItem('graal.mock.without-range'));

    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('libraries: text, code, JSON, PDF, Parquet, and a wheel without preview', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/libraries`);
    const list = page.getByTestId('libraries-list');
    const dialog = page.getByTestId('library-preview-dialog');
    const preview = async (name: string) => {
      await list
        .getByRole('row', { name: new RegExp(escape(name), 'u') })
        .getByTestId('library-preview')
        .click();
      await expect(dialog).toBeVisible();
      await expect(dialog.getByTestId('library-preview-dialog-loading')).toHaveCount(0);
    };

    await preview('requirements.txt');
    await expect(dialog.getByTestId('library-preview-dialog-format')).toHaveText('Texte');
    await expect(dialog.getByTestId('library-preview-dialog-text')).toContainText('pyspark==3.5.3');
    await close(page, dialog);

    await preview('conso_tools-0.3.0-py3-none-any.whl');
    await expect(dialog.getByTestId('library-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'type',
    );
    await shoot(page, 'preview-library-unavailable');
    await close(page, dialog);

    // Upload of four files, then the preview of each (the mock serves content according to the name).
    const chooser = page.waitForEvent('filechooser');
    await page.getByTestId('library-upload').click();
    await (
      await chooser
    ).setFiles([
      { name: 'conso_utils.py', mimeType: 'text/x-python', buffer: Buffer.from('#') },
      { name: 'parametres.json', mimeType: 'application/json', buffer: Buffer.from('{}') },
      { name: 'methodologie.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-') },
      { name: 'reference.parquet', mimeType: 'application/octet-stream', buffer: Buffer.from('PAR1') },
    ]);
    await expect(page.getByText('4 fichiers déposés.')).toBeVisible();

    await preview('conso_utils.py');
    await expect(dialog.getByTestId('library-preview-dialog-format')).toHaveText('Python');
    await expect(dialog.getByTestId('library-preview-dialog-text')).toContainText('SparkSession');
    await shoot(page, 'preview-library-python');
    await close(page, dialog);

    await preview('parametres.json');
    await expect(dialog.getByTestId('library-preview-dialog-text')).toContainText('"regions": [');
    await close(page, dialog);

    await preview('methodologie.pdf');
    await expect(dialog.getByTestId('library-preview-dialog-pdf')).toBeVisible();
    await page.waitForTimeout(1500);
    await shoot(page, 'preview-library-pdf');
    await close(page, dialog);

    await preview('reference.parquet');
    await expect(dialog.getByTestId('library-preview-dialog-parquet-schema')).toContainText('region');
    await shoot(page, 'preview-library-parquet');
    await close(page, dialog);

    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
