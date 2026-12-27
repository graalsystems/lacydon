// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the **console L1 lot — job editor and creation** (27/09 review: §4 front-end side of C11,
 * C20, §1 "Console"): `jobs/new` wizard for the 26 types of the registry, "Create a job"
 * from the canvas, "New job" and "Duplicate" routed, ⌘K palette.
 *
 * Repository definition of done: every route renders **without a single console error**, and
 * leaves an `l1-*.png` capture in `docs/design/routes/`. Everything goes through MSW.
 *
 * The only exception, explicit and counted: an unproven type receives the expected 501 `feature_disabled`
 * on creation. Chromium then logs the resource ("Failed to load resource … 501"): this
 * is not an application error, and the test checks that it is the ONLY one.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const PROJECT_HOME = `/${TENANT}/projects/${PROJECT}`;
const NEW_JOB = `${PROJECT_HOME}/jobs/new`;

/** The 27 types of registry §0, and those proven on k3d (the only ones the mock API creates). */
const TYPES = [
  'python',
  'bash',
  'spark',
  'lowcode',
  'docker',
  'dbt',
  'dask',
  'ray',
  'flink',
  'tensorflow',
  'pytorch',
  'mxnet',
  'xgboost',
  'knime',
  'database-migration',
  'hive',
  'apachesqoop',
  'apachehadoop',
  'apachemapreduce',
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'airflow',
  'sql',
  'sas',
] as const;

/**
 * The wheel shows the 35 types of `JOB_TYPES`: the 27 above, `notebook`, the five of ADR 0105 (#572), `dlt`
 * (ADR 0110) and `dbmate` (ADR 0118, unproven: "coming soon").
 */
const WHEEL = [
  ...TYPES,
  'notebook',
  'hadoop-assess',
  'hdfs-copy',
  'iceberg-migration',
  'compare',
  'kafka-mirror',
  'dlt',
  'dbmate',
];
const PROVEN = new Set<string>([
  'python',
  'bash',
  'tensorflow',
  'pytorch',
  'mxnet',
  'xgboost',
  'knime',
  'airflow',
  'sql',
  // 2026-10-23 (#262): real runs complete on dev (sas, apachemapreduce) and on k3d (apachesqoop).
  'sas',
  'apachemapreduce',
  'apachesqoop',
  // 2026-11-04: types proven in cluster but left "coming soon" (registry §0, dev/smoke/exemples-banc.sh).
  'spark',
  'lowcode',
  'docker',
  'dbt',
  'dask',
  'ray',
  'flink',
  'database-migration',
  'hive',
  'apachehadoop',
  // 2026-11-04, evening: in-cluster runs through the API (dev/smoke/exemples-k3s.sh) — no more "coming soon" types.
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'notebook',
  // 2026-11-05: test bench of the platform types of ADR 0105 (dev/smoke/types-plateforme-banc.sh).
  'hadoop-assess',
  'hdfs-copy',
  'iceberg-migration',
  'compare',
  'kafka-mirror',
  // 2026-11-09: real run on dev (ef417a78, dev/smoke/balayage_cve_dev.py --types dlt).
  'dlt',
]);

/** What a user types in the required fields of the Options step (`#field-<name>`). */
const REQUIRED: Record<string, string> = {
  module: 'ingest',
  lines: 'echo ok',
  mainLibrary: 'libs/app.jar',
  image: 'harbor.example.com/project/processing:1.0.0',
  command: 'dbt build',
  moduleName: 'pipeline.main',
  workflow: 'conso',
  archive: 'libs/conso.knwf',
  datawarehouseId: 'dwh_conso',
  repositoryUrl: 'https://git.example.com/data/migrations.git',
  dagId: 'conso_daily',
  statement: 'SELECT region, count(*) FROM conso GROUP BY region',
};
/**
 * Type-specific inputs, when the shared value does not satisfy its rules: a Sqoop job without a
 * project connection carries --connect on its command line (ADR 0071, otherwise refused before sending).
 */
const REQUIRED_BY_TYPE: Partial<Record<(typeof TYPES)[number], Record<string, string>>> = {
  apachesqoop: { command: 'import --connect jdbc:postgresql://pg-conso:5432/conso --table conso' },
};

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

async function shoot(page: Page, name: string, element?: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  const path = `${SHOTS}/${name}.png`;
  if (element) await page.getByTestId(element).screenshot({ path, animations: 'disabled' });
  else await page.screenshot({ path, animations: 'disabled' });
}

/**
 * Sign-in, then the target page. A target with a query (`?type=…`) is opened AFTER signing in:
 * the `returnTo` of `/callback` does not pass it properly to the router (observed here, outside this
 * lot, see the report) — we do not test the wizard through that defect.
 */
async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname.startsWith(path!));
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  }
}

/** Bodies of the `POST /projects/{id}/jobs` sent by the page. */
function watchCreations(page: Page) {
  const posted: Record<string, unknown>[] = [];
  page.on('request', (request) => {
    if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith(`/projects/${PROJECT}/jobs`))
      posted.push(request.postDataJSON() as Record<string, unknown>);
  });
  return posted;
}

const step = (page: Page, id: string) =>
  expect(page.getByTestId('job-wizard')).toHaveAttribute('data-step', id);
const next = (page: Page) => page.getByTestId('job-wizard-next').click();

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('assistant jobs/new', () => {
  test(`the wheel of the ${WHEEL.length} types, “bientôt” on the ${WHEEL.length - PROVEN.size} unproven ones`, async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    await signIn(page, NEW_JOB);
    await expect(page.getByTestId('job-type-picker')).toBeVisible();
    for (const type of WHEEL) await expect(page.getByTestId(`job-type-${type}`)).toBeVisible();
    await expect(page.locator('[data-testid$="-soon"]')).toHaveCount(WHEEL.length - PROVEN.size);
    await expect(page.getByTestId('job-type-python-soon')).toHaveCount(0);
    await expect(page.getByTestId('job-type-bash-soon')).toHaveCount(0);
    await expect(page.getByTestId('job-type-python')).toHaveAttribute('aria-checked', 'true');
    await shoot(page, 'l1-job-new-types');
    expect(errors).toEqual([]);
  });

  test('python, end to end: 201, then the detail of the created job', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, NEW_JOB);
    await next(page);
    await step(page, 'basics');
    // An invalid name does not get past the step.
    await page.locator('#field-name').fill('Mon Job');
    await next(page);
    await step(page, 'basics');
    await page.locator('#field-name').fill('trial-python');
    await next(page);
    await step(page, 'options');
    await next(page);
    await step(page, 'options'); // module required
    await page.locator('#field-module').fill('ingest');
    await next(page);
    await step(page, 'schedule');
    await page.locator('#field-scheduleType').click();
    await page.getByRole('option', { name: 'Planifié (cron)' }).click();
    await page.locator('#field-cronExpression').fill('0 6 * * *');
    await next(page);
    await step(page, 'advanced');
    await next(page);
    await step(page, 'review');
    await expect(page.getByTestId('job-review')).toContainText('ingest');
    await expect(page.getByTestId('job-review')).toContainText('0 6 * * *');
    await shoot(page, 'l1-job-new-recap');
    await page.getByTestId('job-wizard-finish').click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
    await expect(page.getByRole('heading', { name: 'trial-python' })).toBeVisible();
    await shoot(page, 'l1-job-created');

    expect(posted).toHaveLength(1);
    expect(posted[0]).toMatchObject({
      name: 'trial-python',
      project_id: PROJECT,
      options: { type: 'python', module: 'ingest', instance_type: 'Standard_Development_D2_v1' },
      // A single usable infrastructure: implicit, as for "Run".
      schedule: {
        type: 'cron',
        cron_expression: '0 6 * * *',
        timezone: 'Europe/Paris',
        infrastructure_id: 'inf_graal_run',
      },
    });
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  for (const type of TYPES) {
    test(`type “${type}”: its options, then ${PROVEN.has(type) ? '201' : '501 shown as “indisponible”'}`, async ({
      page,
    }) => {
      const { errors, resources } = watchConsole(page);
      const posted = watchCreations(page);
      await signIn(page, type === 'lowcode' ? `${NEW_JOB}?graph=gph_conso` : `${NEW_JOB}?type=${type}`);
      await expect(page.getByTestId(`job-type-${type}`)).toHaveAttribute('aria-checked', 'true');
      await next(page);
      await page.locator('#field-name').fill(`trial-${type}`.slice(0, 63));
      await next(page);
      await step(page, 'options');
      await expect(page.getByTestId(`job-options-${type}`)).toBeVisible();
      await expect(page.getByTestId('job-wizard-soon')).toHaveCount(PROVEN.has(type) ? 0 : 1);
      for (const [name, value] of Object.entries({ ...REQUIRED, ...REQUIRED_BY_TYPE[type] })) {
        const field = page.locator(`#field-${name}`);
        if ((await field.count()) > 0) await field.fill(value);
      }
      if (type === 'lowcode')
        await expect(page.getByTestId('job-wizard-dag')).toHaveAttribute('data-state', 'ready');
      await shoot(page, `l1-job-options-${type}`, 'job-wizard');
      await next(page);
      await step(page, 'schedule');
      await next(page);
      await step(page, 'advanced');
      await next(page);
      await step(page, 'review');
      await page.getByTestId('job-wizard-finish').click();

      if (PROVEN.has(type)) {
        await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
        expect(resources).toEqual([]);
      } else {
        const failure = page.getByTestId('job-wizard-error');
        await expect(failure).toHaveAttribute('data-kind', 'unavailable');
        await expect(failure).toContainText(`« ${type} »`);
        if (type === 'beam') await shoot(page, 'l1-job-new-501'); // no longer reached: the 27 types of TYPES are proven (2026-11-04)
        // The only console trace: the resource of the expected 501, nothing else.
        expect(resources.every((text) => text.includes('status of 501'))).toBe(true);
      }
      expect(posted).toHaveLength(1);
      expect((posted[0]!['options'] as { type: string }).type).toBe(type);
      expect(errors).toEqual([]);
    });
  }
});

test.describe('jobs/new wizard — dlt pipeline pulled from git (ADR 0110)', () => {
  test('repository, working directory, module: the job is submitted (201), without a “bientôt” badge', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, `${NEW_JOB}?type=dlt`);
    await expect(page.getByTestId('job-type-dlt')).toHaveAttribute('aria-checked', 'true');
    await next(page);
    await page.locator('#field-name').fill('entra-users');
    await next(page);
    await step(page, 'options');
    await expect(page.getByTestId('job-options-dlt')).toBeVisible();
    await expect(page.getByTestId('job-wizard-soon')).toHaveCount(0);
    await page.locator('#field-repositoryUrl').fill('https://git.example.com/data/client360.git');
    await page.locator('#field-dltProjectDir').fill('extract');
    await page.locator('#field-dltPythonPath').fill('extract/src');
    // Neither module nor file: the step cannot be passed.
    await next(page);
    await step(page, 'options');
    await page.locator('#field-dltModule').fill('pipelines.entra');
    await shoot(page, 'l1-job-options-dlt', 'job-wizard');
    await next(page);
    await step(page, 'schedule');
    await next(page);
    await step(page, 'advanced');
    await next(page);
    await step(page, 'review');
    await page.getByTestId('job-wizard-finish').click();

    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
    expect(resources).toEqual([]);
    expect(posted).toHaveLength(1);
    expect(posted[0]!['options']).toMatchObject({
      type: 'dlt',
      repository: { type: 'git', url: 'https://git.example.com/data/client360.git', revision: 'main' },
      project_dir: 'extract',
      python_path: 'extract/src',
      module: 'pipelines.entra',
    });
    expect(errors).toEqual([]);
  });
});

test.describe('jobs/new wizard — Sqoop on a project connection (ADR 0071)', () => {
  test('the connection provides --connect, --username and the password: the line does not carry them', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, `${NEW_JOB}?type=apachesqoop`);
    await next(page);
    await page.locator('#field-name').fill('import-conso');
    await next(page);
    await step(page, 'options');
    // Default "none": the old syntax, without the connection banner.
    await expect(page.locator('#field-connectionId')).toContainText('Aucune');
    await expect(page.getByTestId('job-wizard-sqoop-connection')).toHaveCount(0);
    await expect(page.locator('#field-command')).toHaveAttribute(
      'placeholder',
      'import --table conso --target-dir s3a://<bucket>/sqoop/conso',
    );
    // Only the project's RELATIONAL connections: "none", pg-conso and referentiel-pg (the connection graal
    // created for its managed database, ADR 0108), not sftp, s3, http nor hdfs.
    await page.locator('#field-connectionId').click();
    await expect(page.getByRole('option')).toHaveCount(3);
    await expect(page.getByRole('option', { name: /referentiel-pg/u })).toBeVisible();
    await page.getByRole('option', { name: /pg-conso/u }).click();
    await expect(page.getByTestId('job-wizard-sqoop-connection')).toContainText('« pg-conso »');
    // --connect on the line and a password secret: refused before sending.
    await page.locator('#field-command').fill('import --connect jdbc:postgresql://pg/conso --table conso');
    await page.locator('#field-passwordEnv').fill('PG_PASSWORD');
    await next(page);
    await step(page, 'options');
    await expect(page.getByTestId('job-wizard')).toContainText('retirez --connect et --username de la ligne');
    await expect(page.getByTestId('job-wizard')).toContainText('laissez ce champ vide');
    await page.locator('#field-command').fill('import --table conso --hive-import --hive-table demo.conso');
    await page.locator('#field-passwordEnv').fill('');
    await shoot(page, 'l1-job-options-apachesqoop-connection', 'job-wizard');
    await next(page);
    await step(page, 'schedule');
    await next(page);
    await step(page, 'advanced');
    await next(page);
    await step(page, 'review');
    await expect(page.getByTestId('job-review')).toContainText('pg-conso');
    await page.getByTestId('job-wizard-finish').click();
    // Proven type (registry §0, #262): the job is created, its record opens.
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
    expect(posted).toHaveLength(1);
    const options = posted[0]!['options'] as Record<string, unknown>;
    expect(options).toMatchObject({
      type: 'apachesqoop',
      connection_id: 'cnx_pg_conso',
      command: 'import --table conso --hive-import --hive-table demo.conso',
    });
    expect(options).not.toHaveProperty('password_env');
    expect(resources).toEqual([]);
    expect(errors).toEqual([]);
  });
});

test.describe('low-code editor → job', () => {
  test('“Créer un job” opens the prefilled wizard, and the job carries the graph’s DAG', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    await expect(page.getByTestId('editor-valid')).toBeVisible();
    await shoot(page, 'l1-editor-create-job');
    await page.getByTestId('editor-create-job').click();
    await page.waitForURL(`**${NEW_JOB}?type=lowcode&graph=gph_conso`);
    await expect(page.getByTestId('job-wizard-prefill')).toContainText('conso-regionale');
    await expect(page.getByTestId('job-type-lowcode')).toHaveAttribute('aria-checked', 'true');
    await next(page);
    await expect(page.locator('#field-name')).toHaveValue('conso-regionale');
    await next(page);
    await step(page, 'options');
    await expect(page.getByTestId('job-wizard-dag')).toHaveAttribute('data-state', 'ready');
    await expect(page.getByTestId('job-wizard-dag')).toContainText('4 tâches');
    await expect(page.getByTestId('job-wizard-dag').getByRole('link')).toHaveAttribute(
      'href',
      `/${TENANT}/editor/gph_conso`,
    );
    await shoot(page, 'l1-job-new-lowcode-from-editor');
    // Polars and DuckDB can be launched since 2026-10-27 (`polars-duckdb` runtime image).
    await page.locator('#field-mode').click();
    await expect(page.getByRole('option')).toHaveText([
      'pyspark',
      'pandas',
      'polars',
      'duckdb',
      'java',
      'flink',
      'beam',
    ]);
    await shoot(page, 'l1-job-lowcode-modes');
    await page.getByRole('option', { name: 'duckdb' }).click();
    await expect(page.locator('#field-mode')).toHaveText('duckdb');
    for (let index = 0; index < 3; index += 1) await next(page);
    await page.getByTestId('job-wizard-finish').click();
    // Low-code proven since 2026-11-04: the job is created (201) and the wizard leads to its page.
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));

    // `definition` is the DAG (object), aligned with the engine: `aggregation`, typed reads.
    const options = posted[0]!['options'] as {
      mode: string;
      definition: { tasks: { type: string; params: object }[] };
    };
    expect(options.mode).toBe('duckdb');
    expect(options.definition.tasks.map((task) => task.type)).toEqual([
      'read',
      'filter',
      'aggregation',
      'write',
    ]);
    expect(options.definition.tasks[0]!.params).toHaveProperty('structure');
    expect(resources).toEqual([]);
    expect(errors).toEqual([]);
  });

  test('the palette carries the 17 preparation blocks, each with its form', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    const palette = page.getByTestId('editor-palette');
    // 25 blocks in lot L1, 37 since lot L07 (SQL, SFTP, HDFS, REST API, SAS, JSON,
    // Iceberg, CDC connectors and "Quality checks"), 41 since the "functions" lot (2026-10-27),
    // 49 with the 8 managed store blocks (ADR 0117, lot 4).
    await expect(palette.getByRole('button')).toHaveCount(49);
    for (const id of ['sort', 'union', 'compute', 'pivot', 'unpivot', 'window', 'explode', 'datePart'])
      await expect(page.getByTestId(`editor-add-${id}`)).toBeVisible();
    await page.getByTestId('editor-add-pivot').click();
    const properties = page.getByTestId('editor-properties');
    await expect(properties).toContainText('Pivoter');
    await expect(properties).toContainText('Valeurs devenues colonnes');
    await expect(properties.getByRole('combobox')).toHaveText('Somme');
    await page.getByTestId('editor-add-window').click();
    await expect(properties).toContainText('Ordre dans la fenêtre');
    // `column` only appears for a function that reads a column (running total, lag, rolling).
    await expect(properties).not.toContainText('Colonne lue');
    await properties.getByRole('combobox').click();
    await page.getByRole('option', { name: 'Somme cumulée' }).click();
    await expect(properties).toContainText('Colonne lue');
    await shoot(page, 'l1-editor-blocks-preparation');
    expect(errors).toEqual([]);
  });

  test('“Créer un job” is blocked until the graph is saved', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    await expect(page.getByTestId('editor-create-job')).toBeEnabled();
    await page.getByTestId('editor-add-filter').click();
    await expect(page.getByTestId('editor-create-job-blocked')).toBeVisible();
    await expect(page.getByTestId('editor-create-job')).toBeDisabled();
    expect(errors).toEqual([]);
  });

  test('a graph whose DAG does not pass: the job is refused before sending, node named', async ({ page }) => {
    const { errors } = watchConsole(page);
    const posted = watchCreations(page);
    // `gph_meteo` reads a SQL table through its old `path` field only: since lot L07, the SQL read
    // requires host, database, table, user and secret — refused before sending (`missingParam`).
    await signIn(page, `${NEW_JOB}?graph=gph_meteo`);
    await next(page);
    await next(page);
    await step(page, 'options');
    await expect(page.getByTestId('job-wizard-dag')).toHaveAttribute('data-state', 'invalid');
    await next(page);
    await step(page, 'options');
    await expect(page.locator('#field-definition-error')).toContainText('read');
    await shoot(page, 'l1-job-new-dag-invalid');
    expect(posted).toEqual([]);
    expect(errors).toEqual([]);
  });
});

test.describe('actions routed to the wizard', () => {
  test('job list: “New job” and “Dupliquer” lead to the wizard', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await expect(page.getByTestId('jobs-new')).toHaveAttribute('href', NEW_JOB);
    await page.getByRole('button', { name: 'Actions du job' }).first().click();
    await page.getByRole('menuitem', { name: 'Dupliquer' }).click();
    await page.waitForURL(new RegExp(`${NEW_JOB}\\?from=job_`));
    await expect(page.getByTestId('job-wizard-prefill')).toContainText('Copie du job');
    await next(page);
    await expect(page.locator('#field-name')).toHaveValue('');
    await shoot(page, 'l1-job-duplicate');
    expect(errors).toEqual([]);
  });

  test('⌘K palette: “Créer un job” in a project', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.keyboard.press('Control+k');
    await page.getByTestId('palette-new-job').click();
    await page.waitForURL(`**${NEW_JOB}`);
    await expect(page.getByTestId('job-type-picker')).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test.describe('workflow wizard: “Tâches” step', () => {
  test('a job then a check that depends on it (act 4), created and read back in the detail', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted: Record<string, unknown>[] = [];
    page.on('request', (request) => {
      if (
        request.method() === 'POST' &&
        new URL(request.url()).pathname.endsWith(`/projects/${PROJECT}/workflows`)
      )
        posted.push(request.postDataJSON() as Record<string, unknown>);
    });
    await signIn(page, `${PROJECT_HOME}/workflows/new`);
    await page.locator('#field-name').fill('conso-checked');
    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');

    await page.locator('#field-task1Name').fill('ingestion');
    await page.locator('#field-task1Ref').click();
    await page.getByRole('option').first().click();
    await page.getByTestId('workflow-task-add').click();
    await page.locator('#field-task2Name').fill('verification');
    await page.locator('#field-task2Kind').click();
    await page.getByRole('option', { name: 'Script de vérification' }).click();
    await page.locator('#field-task2Script').fill('test -n "$(ls /workspace)"');
    // The second step depends on the first by default (chaining).
    await expect(page.locator('#field-task2After')).toContainText('ingestion');
    await shoot(page, 'l1-workflow-tasks');

    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'schedule');
    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-review')).toContainText('verification');
    await page.getByTestId('workflow-wizard-finish').click();
    await page.waitForURL(`**${PROJECT_HOME}/workflows`);

    expect(posted).toHaveLength(1);
    expect(posted[0]!['tasks']).toEqual([
      { type: 'job', name: 'ingestion', ref: expect.stringMatching(/^job_/u) },
      { type: 'script', name: 'verification', script: 'test -n "$(ls /workspace)"', depends: ['ingestion'] },
    ]);

    await page.getByRole('link', { name: 'conso-checked' }).click();
    await expect(page.getByTestId('workflow-tasks').getByRole('row')).toHaveCount(3); // header + 2
    await shoot(page, 'l1-workflow-created-steps');
    expect(resources).toEqual([]);
    expect(errors).toEqual([]);
  });

  test('one step of each kind: job, script, condition, wait, sub-workflow, error (2026-10-19)', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted: Record<string, unknown>[] = [];
    page.on('request', (request) => {
      if (
        request.method() === 'POST' &&
        new URL(request.url()).pathname.endsWith(`/projects/${PROJECT}/workflows`)
      )
        posted.push(request.postDataJSON() as Record<string, unknown>);
    });
    await signIn(page, `${PROJECT_HOME}/workflows/new`);
    await page.locator('#field-name').fill('all-types');
    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');

    const kind = async (row: number, label: string) => {
      await page.locator(`#field-task${row}Kind`).click();
      await page.getByRole('option', { name: label, exact: true }).click();
    };
    await page.locator('#field-task1Name').fill('ingestion');
    await page.locator('#field-task1Ref').click();
    await page.getByRole('option').first().click();

    await page.getByTestId('workflow-task-add').click();
    await page.locator('#field-task2Name').fill('verification');
    await kind(2, 'Script de vérification');
    await page.locator('#field-task2Script').fill('echo ok');

    await page.getByTestId('workflow-task-add').click();
    await page.locator('#field-task3Name').fill('si-volume');
    await kind(3, 'Condition (branchement)');
    // The help names the upstream steps the expression can refer to.
    await expect(page.getByTestId('workflow-task-3')).toContainText('ingestion, verification');
    await page.locator('#field-task3Expression').fill('steps.ingestion.results.rows > 0');

    await page.getByTestId('workflow-task-add').click();
    await page.locator('#field-task4Name').fill('pause');
    await kind(4, 'Attendre');
    await page.locator('#field-task4Duration').fill('300');

    await page.getByTestId('workflow-task-add').click();
    await page.locator('#field-task5Name').fill('consolidation');
    await kind(5, 'Lancer un sous-workflow');
    await page.locator('#field-task5Workflow').click();
    await page.getByRole('option').first().click();

    await page.getByTestId('workflow-task-add').click();
    await page.locator('#field-task6Name').fill('stop');
    await kind(6, 'Faire échouer le workflow');
    await page.locator('#field-task6Message').fill('volume nul');
    // An error is not retried: no retries field.
    await expect(page.locator('#field-task6Retries')).toHaveCount(0);
    await shoot(page, 'workflow-tasks-all-types');

    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'schedule');
    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-review')).toContainText('volume nul');
    await page.getByTestId('workflow-wizard-finish').click();
    await page.waitForURL(`**${PROJECT_HOME}/workflows`);

    expect(posted).toHaveLength(1);
    expect(posted[0]!['tasks']).toEqual([
      { type: 'job', name: 'ingestion', ref: expect.stringMatching(/^job_/u) },
      { type: 'script', name: 'verification', script: 'echo ok', depends: ['ingestion'] },
      {
        type: 'condition',
        name: 'si-volume',
        expression: 'steps.ingestion.results.rows > 0',
        depends: ['verification'],
      },
      { type: 'time', name: 'pause', duration_seconds: 300, depends: ['si-volume'] },
      { type: 'workflow', name: 'consolidation', ref: expect.stringMatching(/^wf_/u), depends: ['pause'] },
      { type: 'error', name: 'stop', message: 'volume nul', depends: ['consolidation'] },
    ]);

    await page.getByRole('link', { name: 'all-types' }).click();
    await expect(page.getByTestId('workflow-tasks').getByRole('row')).toHaveCount(7); // header + 6
    // The detail names the contract types (ADR 0102: `workflowEditor.types`), plus the wizard's gestures.
    await expect(page.getByTestId('workflow-tasks')).toContainText('Condition');
    await expect(page.getByTestId('workflow-tasks')).toContainText('Sous-workflow');
    expect(resources).toEqual([]);
    expect(errors).toEqual([]);
  });

  test('a workflow without a step cannot be created', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/workflows/new`);
    await page.locator('#field-name').fill('conso-empty');
    await page.getByTestId('workflow-wizard-next').click();
    await page.getByTestId('workflow-task-remove-1').click();
    await page.getByTestId('workflow-wizard-next').click();
    await expect(page.getByTestId('workflow-wizard')).toHaveAttribute('data-step', 'tasks');
    await expect(page.getByTestId('workflow-wizard-tasks').getByRole('alert')).toContainText(
      'au moins une étape',
    );
    expect(errors).toEqual([]);
  });
});
