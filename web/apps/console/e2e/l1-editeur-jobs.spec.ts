// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **console L1 — éditeur et création de jobs** (revue du 27/09 : §4 C11 côté front,
 * C20, §1 « Console ») : assistant `jobs/new` pour les 26 types du registre, « Créer un job »
 * depuis le canevas, « Nouveau job » et « Dupliquer » routés, palette ⌘K.
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console**, et
 * laisse une capture `l1-*.png` dans `docs/design/routes/`. Tout passe par MSW.
 *
 * Seule exception, nommée et comptée : un type non prouvé reçoit le 501 `feature_disabled` attendu
 * à sa création. Chromium journalise alors la ressource (« Failed to load resource … 501 ») : ce
 * n'est pas une erreur de l'application, et le test vérifie qu'il n'y a QUE celle-là.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const PROJECT_HOME = `/${TENANT}/projects/${PROJECT}`;
const NEW_JOB = `${PROJECT_HOME}/jobs/new`;

/** Les 27 types du registre §0, et ceux prouvés sur k3d (les seuls que l'API du mock crée). */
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
 * La roue montre les 35 types de `JOB_TYPES` : les 27 ci-dessus, `notebook`, les cinq de l'ADR 0105 (#572), `dlt`
 * (ADR 0110) et `dbmate` (ADR 0118, non prouvé : « bientôt »).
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
  // 2026-10-23 (#262) : runs réels complete sur dev (sas, apachemapreduce) et sur k3d (apachesqoop).
  'sas',
  'apachemapreduce',
  'apachesqoop',
  // 2026-11-04 : types prouvés en cluster restés « bientôt » (registre §0, dev/smoke/exemples-banc.sh).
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
  // 2026-11-04, soir : runs en cluster par l'API (dev/smoke/exemples-k3s.sh) — plus aucun type « bientôt ».
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'notebook',
  // 2026-11-05 : banc des types de plateforme de l'ADR 0105 (dev/smoke/types-plateforme-banc.sh).
  'hadoop-assess',
  'hdfs-copy',
  'iceberg-migration',
  'compare',
  'kafka-mirror',
  // 2026-11-09 : run réel sur dev (ef417a78, dev/smoke/balayage_cve_dev.py --types dlt).
  'dlt',
]);

/** Ce qu'un utilisateur saisit dans les champs requis de l'étape Options (`#field-<nom>`). */
const REQUIRED: Record<string, string> = {
  module: 'ingest',
  lines: 'echo ok',
  mainLibrary: 'libs/app.jar',
  image: 'harbor.exemple.fr/projet/traitement:1.0.0',
  command: 'dbt build',
  moduleName: 'pipeline.main',
  workflow: 'conso',
  archive: 'libs/conso.knwf',
  datawarehouseId: 'dwh_conso',
  repositoryUrl: 'https://git.exemple.fr/data/migrations.git',
  dagId: 'conso_quotidienne',
  statement: 'SELECT region, count(*) FROM conso GROUP BY region',
};
/**
 * Saisies propres à un type, quand la valeur partagée ne tient pas ses règles : un job Sqoop sans
 * connexion du projet porte --connect sur sa ligne (ADR 0071, refusé avant l'envoi sinon).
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
 * Connexion, puis la page visée. Une cible avec query (`?type=…`) est ouverte APRÈS la connexion :
 * le `returnTo` de `/callback` ne la transmet pas proprement au routeur (constaté ici, hors de ce
 * lot, voir le rapport) — on ne teste pas l'assistant à travers ce défaut-là.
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

/** Corps des `POST /projects/{id}/jobs` émis par la page. */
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
  test(`la roue des ${WHEEL.length} types, « bientôt » sur les ${WHEEL.length - PROVEN.size} non prouvés`, async ({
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
    await shoot(page, 'l1-job-nouveau-types');
    expect(errors).toEqual([]);
  });

  test('python, de bout en bout : 201, puis le détail du job créé', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, NEW_JOB);
    await next(page);
    await step(page, 'basics');
    // Un nom invalide ne franchit pas l'étape.
    await page.locator('#field-name').fill('Mon Job');
    await next(page);
    await step(page, 'basics');
    await page.locator('#field-name').fill('essai-python');
    await next(page);
    await step(page, 'options');
    await next(page);
    await step(page, 'options'); // module requis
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
    await shoot(page, 'l1-job-nouveau-recapitulatif');
    await page.getByTestId('job-wizard-finish').click();
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));
    await expect(page.getByRole('heading', { name: 'essai-python' })).toBeVisible();
    await shoot(page, 'l1-job-cree');

    expect(posted).toHaveLength(1);
    expect(posted[0]).toMatchObject({
      name: 'essai-python',
      project_id: PROJECT,
      options: { type: 'python', module: 'ingest', instance_type: 'Standard_Development_D2_v1' },
      // Une seule infrastructure utilisable : implicite, comme pour « Exécuter ».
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
    test(`type « ${type} » : ses options, puis ${PROVEN.has(type) ? '201' : '501 affiché « indisponible »'}`, async ({
      page,
    }) => {
      const { errors, resources } = watchConsole(page);
      const posted = watchCreations(page);
      await signIn(page, type === 'lowcode' ? `${NEW_JOB}?graph=gph_conso` : `${NEW_JOB}?type=${type}`);
      await expect(page.getByTestId(`job-type-${type}`)).toHaveAttribute('aria-checked', 'true');
      await next(page);
      await page.locator('#field-name').fill(`essai-${type}`.slice(0, 63));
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
        if (type === 'beam') await shoot(page, 'l1-job-nouveau-501'); // plus atteint : les 27 types de TYPES sont prouvés (2026-11-04)
        // La seule trace console : la ressource du 501 attendu, rien d'autre.
        expect(resources.every((text) => text.includes('status of 501'))).toBe(true);
      }
      expect(posted).toHaveLength(1);
      expect((posted[0]!['options'] as { type: string }).type).toBe(type);
      expect(errors).toEqual([]);
    });
  }
});

test.describe('assistant jobs/new — pipeline dlt tiré de git (ADR 0110)', () => {
  test('dépôt, répertoire de travail, module : le job part (201), sans badge « bientôt »', async ({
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
    await page.locator('#field-repositoryUrl').fill('https://git.exemple.fr/data/client360.git');
    await page.locator('#field-dltProjectDir').fill('extract');
    await page.locator('#field-dltPythonPath').fill('extract/src');
    // Ni module ni fichier : l'étape ne se franchit pas.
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
      repository: { type: 'git', url: 'https://git.exemple.fr/data/client360.git', revision: 'main' },
      project_dir: 'extract',
      python_path: 'extract/src',
      module: 'pipelines.entra',
    });
    expect(errors).toEqual([]);
  });
});

test.describe('assistant jobs/new — Sqoop sur une connexion du projet (ADR 0071)', () => {
  test('la connexion fournit --connect, --username et le mot de passe : la ligne ne les porte pas', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, `${NEW_JOB}?type=apachesqoop`);
    await next(page);
    await page.locator('#field-name').fill('import-conso');
    await next(page);
    await step(page, 'options');
    // Par défaut « aucune » : l'ancienne syntaxe, sans le bandeau de la connexion.
    await expect(page.locator('#field-connectionId')).toContainText('Aucune');
    await expect(page.getByTestId('job-wizard-sqoop-connection')).toHaveCount(0);
    await expect(page.locator('#field-command')).toHaveAttribute(
      'placeholder',
      'import --table conso --target-dir s3a://<bucket>/sqoop/conso',
    );
    // Les connexions RELATIONNELLES du projet seulement : « aucune », pg-conso et referentiel-pg (la connexion que graal
    // a créée pour sa base gérée, ADR 0108), pas sftp, s3, http ni hdfs.
    await page.locator('#field-connectionId').click();
    await expect(page.getByRole('option')).toHaveCount(3);
    await expect(page.getByRole('option', { name: /referentiel-pg/u })).toBeVisible();
    await page.getByRole('option', { name: /pg-conso/u }).click();
    await expect(page.getByTestId('job-wizard-sqoop-connection')).toContainText('« pg-conso »');
    // --connect sur la ligne et un secret de mot de passe : refusés avant l'envoi.
    await page.locator('#field-command').fill('import --connect jdbc:postgresql://pg/conso --table conso');
    await page.locator('#field-passwordEnv').fill('PG_PASSWORD');
    await next(page);
    await step(page, 'options');
    await expect(page.getByTestId('job-wizard')).toContainText('retirez --connect et --username de la ligne');
    await expect(page.getByTestId('job-wizard')).toContainText('laissez ce champ vide');
    await page.locator('#field-command').fill('import --table conso --hive-import --hive-table demo.conso');
    await page.locator('#field-passwordEnv').fill('');
    await shoot(page, 'l1-job-options-apachesqoop-connexion', 'job-wizard');
    await next(page);
    await step(page, 'schedule');
    await next(page);
    await step(page, 'advanced');
    await next(page);
    await step(page, 'review');
    await expect(page.getByTestId('job-review')).toContainText('pg-conso');
    await page.getByTestId('job-wizard-finish').click();
    // Type prouvé (registre §0, #262) : le job est créé, la fiche s'ouvre.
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

test.describe('éditeur low-code → job', () => {
  test('« Créer un job » ouvre l’assistant prérempli, et le job porte le DAG du graphe', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const posted = watchCreations(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    await expect(page.getByTestId('editor-valid')).toBeVisible();
    await shoot(page, 'l1-editeur-creer-job');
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
    await shoot(page, 'l1-job-nouveau-lowcode-depuis-editeur');
    // Polars et DuckDB se lancent depuis le 2026-10-27 (image de runtime `polars-duckdb`).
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
    // Low-code prouvé depuis le 2026-11-04 : le job est créé (201) et l'assistant mène à sa page.
    await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/job_[a-z0-9]+`));

    // `definition` est le DAG (objet), aligné sur le moteur : `aggregation`, lectures typées.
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

  test('la palette porte les 17 boîtes de préparation, chacune avec son formulaire', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    const palette = page.getByTestId('editor-palette');
    // 25 boîtes au lot L1, 37 depuis le lot L07 (connecteurs SQL, SFTP, HDFS, API REST, SAS, JSON,
    // Iceberg, CDC et « Contrôles qualité »), 41 depuis le lot « fonctions » (2026-10-27), 49 avec les 8 boîtes des magasins gérés (ADR 0117, lot 4).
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
    // `column` n'apparaît que pour une fonction qui lit une colonne (cumul, décalage, glissante).
    await expect(properties).not.toContainText('Colonne lue');
    await properties.getByRole('combobox').click();
    await page.getByRole('option', { name: 'Somme cumulée' }).click();
    await expect(properties).toContainText('Colonne lue');
    await shoot(page, 'l1-editeur-boites-preparation');
    expect(errors).toEqual([]);
  });

  test('« Créer un job » est bloqué tant que le graphe n’est pas enregistré', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    await expect(page.getByTestId('editor-create-job')).toBeEnabled();
    await page.getByTestId('editor-add-filter').click();
    await expect(page.getByTestId('editor-create-job-blocked')).toBeVisible();
    await expect(page.getByTestId('editor-create-job')).toBeDisabled();
    expect(errors).toEqual([]);
  });

  test('un graphe dont le DAG ne passe pas : le job est refusé avant l’envoi, nœud nommé', async ({
    page,
  }) => {
    const { errors } = watchConsole(page);
    const posted = watchCreations(page);
    // `gph_meteo` lit une table SQL par son seul ancien champ `path` : depuis le lot L07, la lecture SQL
    // exige hôte, base, table, utilisateur et secret — refusée avant l'envoi (`missingParam`).
    await signIn(page, `${NEW_JOB}?graph=gph_meteo`);
    await next(page);
    await next(page);
    await step(page, 'options');
    await expect(page.getByTestId('job-wizard-dag')).toHaveAttribute('data-state', 'invalid');
    await next(page);
    await step(page, 'options');
    await expect(page.locator('#field-definition-error')).toContainText('lire');
    await shoot(page, 'l1-job-nouveau-dag-invalide');
    expect(posted).toEqual([]);
    expect(errors).toEqual([]);
  });
});

test.describe('gestes routés vers l’assistant', () => {
  test('liste des jobs : « Nouveau job » et « Dupliquer » mènent à l’assistant', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await expect(page.getByTestId('jobs-new')).toHaveAttribute('href', NEW_JOB);
    await page.getByRole('button', { name: 'Actions du job' }).first().click();
    await page.getByRole('menuitem', { name: 'Dupliquer' }).click();
    await page.waitForURL(new RegExp(`${NEW_JOB}\\?from=job_`));
    await expect(page.getByTestId('job-wizard-prefill')).toContainText('Copie du job');
    await next(page);
    await expect(page.locator('#field-name')).toHaveValue('');
    await shoot(page, 'l1-job-dupliquer');
    expect(errors).toEqual([]);
  });

  test('palette ⌘K : « Créer un job » dans un projet', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/jobs`);
    await page.keyboard.press('Control+k');
    await page.getByTestId('palette-new-job').click();
    await page.waitForURL(`**${NEW_JOB}`);
    await expect(page.getByTestId('job-type-picker')).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test.describe('assistant de workflow : étape « Tâches »', () => {
  test('un job puis une vérification qui en dépend (acte 4), créés et relus dans le détail', async ({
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
    await page.locator('#field-name').fill('conso-verifie');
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
    // La seconde étape dépend de la première par défaut (enchaînement).
    await expect(page.locator('#field-task2After')).toContainText('ingestion');
    await shoot(page, 'l1-workflow-taches');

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

    await page.getByRole('link', { name: 'conso-verifie' }).click();
    await expect(page.getByTestId('workflow-tasks').getByRole('row')).toHaveCount(3); // en-tête + 2
    await shoot(page, 'l1-workflow-cree-etapes');
    expect(resources).toEqual([]);
    expect(errors).toEqual([]);
  });

  test('une étape de chaque nature : job, script, condition, attente, sous-workflow, erreur (2026-10-19)', async ({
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
    await page.locator('#field-name').fill('tous-types');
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
    // L'aide nomme les étapes en amont que l'expression peut citer.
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
    await page.locator('#field-task6Name').fill('arret');
    await kind(6, 'Faire échouer le workflow');
    await page.locator('#field-task6Message').fill('volume nul');
    // Une erreur ne se reprend pas : pas de champ de reprises.
    await expect(page.locator('#field-task6Retries')).toHaveCount(0);
    await shoot(page, 'workflow-taches-tous-types');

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
      { type: 'error', name: 'arret', message: 'volume nul', depends: ['consolidation'] },
    ]);

    await page.getByRole('link', { name: 'tous-types' }).click();
    await expect(page.getByTestId('workflow-tasks').getByRole('row')).toHaveCount(7); // en-tête + 6
    // Le détail nomme les types du contrat (ADR 0102 : `workflowEditor.types`), plus les gestes de l'assistant.
    await expect(page.getByTestId('workflow-tasks')).toContainText('Condition');
    await expect(page.getByTestId('workflow-tasks')).toContainText('Sous-workflow');
    expect(resources).toEqual([]);
    expect(errors).toEqual([]);
  });

  test('un workflow sans étape ne se crée pas', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page, `${PROJECT_HOME}/workflows/new`);
    await page.locator('#field-name').fill('conso-vide');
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
