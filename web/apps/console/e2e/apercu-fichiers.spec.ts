// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Aperçu d'un fichier (2026-10-30) : objets d'un bucket (`/$tenant/buckets/$bucketId`) et librairies
 * (`/$tenant/libraries`). Un aperçu par format — code (Python, SQL, YAML, XML), JSON indenté, CSV en
 * tableau, PDF, image, Parquet SNAPPY et ZSTD (schéma + premières lignes) —, et les trois refus :
 * type sans aperçu, fichier trop gros (refusé SANS téléchargement), gros texte lu partiellement. Depuis le
 * 2026-10-30, un Parquet de ~40 Mio s'ouvre PAR PLAGES (`Range`, deux 206, < 1 Mio tiré), et le repli d'un
 * backend sans `Range` (`sessionStorage['graal.mock.sans-range']`) le refuse « trop volumineux ».
 *
 * Sécurité vérifiée dans le vrai navigateur : un `.html` et un `.xml` porteurs de `<script>` /
 * `onerror` s'affichent en source et n'exécutent rien (`window.__graalPreviewXss` reste vide).
 *
 * Chromium COMPLET (`channel: 'chromium'`, nouveau mode headless) et non `chrome-headless-shell` : le
 * second n'a pas de lecteur PDF, l'aperçu PDF y serait vide. Les deux sont dans l'image Playwright.
 * Captures `apercu-*.png` dans `docs/design/routes/`. Zéro erreur de console.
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

/** Ferme le dialogue et attend que son voile ait disparu (sinon il intercepte le clic suivant). */
async function close(page: Page, dialog: Locator) {
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
}

const xss = (page: Page) =>
  page.evaluate(() => (window as { __graalPreviewXss?: unknown }).__graalPreviewXss ?? null);

test.describe('aperçu d’un fichier', () => {
  test('bucket : un aperçu par format, et les refus', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const requested: string[] = [];
    page.on('request', (request) => requested.push(request.url()));
    await signIn(page, `${BUCKET}?tab=files&path=rapports%2Fapercus%2F`);
    const files = page.getByTestId('bucket-files');
    const dialog = page.getByTestId('bucket-file-preview-dialog');
    const row = (name: string) => files.getByRole('row', { name: new RegExp(`${escape(name)}`, 'u') });
    const preview = async (name: string) => {
      await row(name).getByTestId('bucket-file-preview').click();
      await expect(dialog).toBeVisible();
      await expect(dialog.getByTestId('bucket-file-preview-dialog-loading')).toHaveCount(0);
    };

    // Code et texte : nœuds texte, sans coloration (aucun surligneur dans les dépendances).
    for (const [name, language, excerpt, shot] of [
      ['prepare_conso.py', 'Python', 'SparkSession.builder', 'apercu-bucket-python'],
      ['agregats.sql', 'SQL', 'GROUP BY 1, 2', undefined],
      ['pipeline.yaml', 'YAML', 'depends_on: [preparation]', undefined],
      ['export-rte.xml', 'XML', "<script>window.__graalPreviewXss = 'xml'</script>", 'apercu-bucket-xml'],
    ] as const) {
      await preview(name);
      await expect(dialog.getByTestId('bucket-file-preview-dialog-format')).toHaveText(language);
      await expect(dialog.getByTestId('bucket-file-preview-dialog-text')).toContainText(excerpt);
      if (shot) await shoot(page, shot);
      await close(page, dialog);
    }

    // Le NOM ouvre aussi l'aperçu. JSON indenté (le fichier est sur une seule ligne).
    await row('regions-stats.json').getByTestId('bucket-file-name').click();
    const json = dialog.getByTestId('bucket-file-preview-dialog-text');
    await expect(json).toContainText('"source": "rte-eco2mix"');
    expect((await json.textContent())?.split('\n').length).toBeGreaterThan(10);
    await shoot(page, 'apercu-bucket-json');
    await close(page, dialog);

    // CSV en tableau, séparateur deviné.
    await preview('regions.csv');
    await expect(dialog.getByText('Séparateur « ; »')).toBeVisible();
    const csv = dialog.getByTestId('bucket-file-preview-dialog-csv');
    await expect(csv.locator('thead th').nth(1)).toHaveText('Région');
    await expect(csv.locator('tbody tr')).toHaveCount(24);
    await shoot(page, 'apercu-bucket-csv');
    await close(page, dialog);

    // PDF : lecteur du navigateur dans un cadre sur une URL blob:.
    await preview('rapport-janvier.pdf');
    const frame = dialog.getByTestId('bucket-file-preview-dialog-pdf');
    await expect(frame).toBeVisible();
    expect(await frame.getAttribute('src')).toMatch(/^blob:/u);
    expect(await frame.getAttribute('sandbox')).toBeNull();
    await page.waitForTimeout(1500); // le lecteur PDF se charge dans le cadre
    await shoot(page, 'apercu-bucket-pdf');
    await close(page, dialog);

    // PDF annoncé à 48 Mo : refusé AVANT tout téléchargement.
    await preview('archive-2019-2025.pdf');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'tooLarge',
    );
    await expect(dialog).toContainText('trop volumineux');
    expect(requested.filter((url) => url.includes('archive-2019-2025'))).toEqual([]);
    await shoot(page, 'apercu-bucket-trop-gros');
    await close(page, dialog);

    // Parquet : schéma + 100 premières lignes, SNAPPY puis ZSTD.
    for (const name of ['echantillon.snappy.parquet', 'echantillon.zstd.parquet']) {
      await preview(name);
      const schema = dialog.getByTestId('bucket-file-preview-dialog-parquet-schema');
      await expect(schema).toContainText('consommation_mw');
      await expect(schema).toContainText('TIMESTAMP_MILLIS');
      await expect(
        dialog.getByTestId('bucket-file-preview-dialog-parquet-rows').locator('tbody tr'),
      ).toHaveCount(100);
      await expect(dialog).toContainText('240 lignes');
      if (name.includes('zstd')) await shoot(page, 'apercu-bucket-parquet');
      await close(page, dialog);
    }

    // Image : type lu dans les octets.
    await preview('courbe.png');
    const image = dialog.getByTestId('bucket-file-preview-dialog-image');
    await expect(image).toBeVisible();
    await expect.poll(() => image.evaluate((node) => (node as HTMLImageElement).naturalWidth)).toBe(96);
    await shoot(page, 'apercu-bucket-image');
    await close(page, dialog);

    // HTML piégé : la source s'affiche, rien ne s'exécute.
    await preview('rapport.html');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-text')).toContainText(
      `<img src="x" onerror="window.__graalPreviewXss = 'img'">`,
    );
    expect(await dialog.locator('script, img').count()).toBe(0);
    expect(await xss(page)).toBeNull();
    await shoot(page, 'apercu-bucket-html-source');
    await close(page, dialog);

    // Type sans aperçu : le dire, et proposer le téléchargement.
    await preview('synthese.xlsx');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'type',
    );
    const download = page.waitForEvent('download');
    await dialog.getByTestId('bucket-file-preview-dialog-download').click();
    expect((await download).suggestedFilename()).toBe('synthese.xlsx');
    await shoot(page, 'apercu-bucket-indisponible');
    await close(page, dialog);

    // Export eco2mix de 40 Mo annoncés (~0,9 Mio servis) : lecture partielle, signalée.
    await page.goto(`${BUCKET}?tab=files&path=raw%2Feco2mix-brut%2F`);
    await preview('eco2mix-regional-cons-def-2025.csv');
    await expect(dialog.getByTestId('bucket-file-preview-dialog-truncated')).toBeVisible();
    await expect(dialog.getByTestId('bucket-file-preview-dialog-csv').locator('tbody tr')).toHaveCount(100);
    await shoot(page, 'apercu-bucket-csv-tronque');
    await close(page, dialog);

    expect(await xss(page)).toBeNull();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('bucket : Parquet de ~40 Mio lu par plages, et repli d’un backend sans Range', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const reads: { range: string | undefined; status: number; length: number }[] = [];
    page.on('response', (response) => {
      if (!response.url().includes('mesures-2019-2025')) return;
      reads.push({
        range: response.request().headers()['range'],
        status: response.status(),
        length: Number(response.headers()['content-length'] ?? 0),
      });
    });
    await signIn(page, `${BUCKET}?tab=files&path=rapports%2Fapercus%2F`);
    const files = page.getByTestId('bucket-files');
    const dialog = page.getByTestId('bucket-file-preview-dialog');
    const row = files.getByRole('row', { name: /mesures-2019-2025\.zstd\.parquet/u });
    const preview = async () => {
      await row.getByTestId('bucket-file-preview').click();
      await expect(dialog).toBeVisible();
      await expect(dialog.getByTestId('bucket-file-preview-dialog-loading')).toHaveCount(0);
    };

    // Backend à plages : pied de page (`bytes=-524288`), puis les premiers groupes de lignes — deux 206.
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
    await shoot(page, 'apercu-bucket-parquet-plages');
    await close(page, dialog);

    // Backend d'avant (200, `Range` ignoré) : refusé « trop volumineux », la connexion coupée aussitôt.
    await page.evaluate(() => sessionStorage.setItem('graal.mock.sans-range', '1'));
    reads.length = 0;
    await preview();
    await expect(dialog.getByTestId('bucket-file-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'tooLarge',
    );
    expect(reads.map((read) => read.status)).toEqual([200]);
    await shoot(page, 'apercu-bucket-parquet-sans-range');
    await close(page, dialog);
    await page.evaluate(() => sessionStorage.removeItem('graal.mock.sans-range'));

    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('librairies : texte, code, JSON, PDF, Parquet, et une roue sans aperçu', async ({ page }) => {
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

    await preview('conso_outils-0.3.0-py3-none-any.whl');
    await expect(dialog.getByTestId('library-preview-dialog-unavailable')).toHaveAttribute(
      'data-reason',
      'type',
    );
    await shoot(page, 'apercu-librairie-indisponible');
    await close(page, dialog);

    // Dépôt de quatre fichiers, puis l'aperçu de chacun (le mock sert un contenu selon le nom).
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
    await shoot(page, 'apercu-librairie-python');
    await close(page, dialog);

    await preview('parametres.json');
    await expect(dialog.getByTestId('library-preview-dialog-text')).toContainText('"regions": [');
    await close(page, dialog);

    await preview('methodologie.pdf');
    await expect(dialog.getByTestId('library-preview-dialog-pdf')).toBeVisible();
    await page.waitForTimeout(1500);
    await shoot(page, 'apercu-librairie-pdf');
    await close(page, dialog);

    await preview('reference.parquet');
    await expect(dialog.getByTestId('library-preview-dialog-parquet-schema')).toContainText('region');
    await shoot(page, 'apercu-librairie-parquet');
    await close(page, dialog);

    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
