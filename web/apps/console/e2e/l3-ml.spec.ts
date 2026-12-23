// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the **console L3 lot — ML** (27/09 review: §4 front-end side of C11, C14, C20, §1 "Console"):
 * experiments (list, creation, runs, parameters and metrics, run comparison) and model
 * registry (models, versions, stages).
 *
 * Repository definition of done: every route renders **without a single console error**, and leaves
 * an `l3-*.png` capture in `docs/design/routes/`. Everything goes through MSW: several operations
 * have no router in the backend (DM-08 review) — the screen follows the contract, the mock serves it.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const EXPERIMENTS = `${PROJECT}/experiments`;
const EXPERIMENT = `${EXPERIMENTS}/exp_previsions_conso`;
const MODEL = `/${TENANT}/models/mdl_conso_temperature`;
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

/**
 * Sign-in (mock mode local provider), then the target page. A target with a query is opened
 * AFTER signing in: the `returnTo` of `/callback` does not pass it properly (known pitfall).
 * `landing`: the path where we arrive when the target redirects.
 */
async function signIn(
  page: Page,
  target: string,
  { tenant = TENANT, landing }: { tenant?: string; landing?: string } = {},
) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === (landing ?? path));
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

/** A route that validates `?tab=` rewrites the URL with its query: we wait for the PATH. */
const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Experiments and Models are routed links — no more inert entry from the lot', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, PROJECT);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Expériences' })).toHaveAttribute('href', EXPERIMENTS);
    await expect(nav.getByRole('link', { name: 'Modèles' })).toHaveAttribute('href', `/${TENANT}/models`);
    await nav.getByRole('link', { name: 'Expériences' }).click();
    await atPath(page, EXPERIMENTS);
    await expect(page.getByTestId('experiments-list')).toBeVisible();
    await nav.getByRole('link', { name: 'Modèles' }).click();
    await atPath(page, `/${TENANT}/models`);
    await expect(page.getByTestId('models-list')).toBeVisible();
    // ⌘K palette: the same targets.
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-experiments')).toHaveText('Expériences');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-models')).toHaveText('Modèles');
    await page.getByRole('dialog').getByTestId('palette-nav-experiments').click();
    await page.waitForURL((url) => url.pathname.endsWith('/experiments'));
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('/$tenant/experiments outside a project redirects to the last opened project', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/experiments`, { landing: EXPERIMENTS });
    await expect(page.getByTestId('project-switcher')).toContainText('conso-energie');
    await expect(page.getByTestId('experiments-list')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('experiments', () => {
  test('project list, then detail: the runs of the demo experiment', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, EXPERIMENTS);
    await expect(page.getByTestId('experiments-list-range')).toContainText('2');
    await expect(page.locator('[data-row-id="exp_previsions_conso"]')).toContainText('domain=energie');
    await shoot(page, 'l3-experiments-list');

    await page.getByRole('link', { name: 'previsions-conso' }).click();
    await atPath(page, EXPERIMENT);
    const runs = page.getByTestId('experiment-runs');
    await expect(runs.getByRole('row')).toHaveCount(4);
    await expect(runs.getByRole('row', { name: /random-forest/u })).toContainText('En cours');
    await expect(runs.getByRole('row', { name: /gradient-boosting/u })).toContainText('Réussi');
    await shoot(page, 'l3-experiment-runs');

    await page.getByTestId('tab-summary').click();
    await expect(page).toHaveURL(/tab=summary/u);
    await expect(page.getByTestId('experiment-tracked-metrics')).toContainText('rmse');
    await expect(page.getByTestId('experiment-tracked-metrics')).toContainText('plus haut = meilleur');
    await shoot(page, 'l3-experiment-summary');

    // Permissions: `/experiment/grant` is not granted in the mock — `Can` grays out the gesture.
    await page.getByTestId('tab-permissions').click();
    await expect(page.getByTestId('experiment-grant-roles')).toBeDisabled();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('create an experiment: the name is required, creation opens the empty experiment', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().includes('/experiments'))
        posted.push(request.postDataJSON());
    });
    await signIn(page, EXPERIMENTS);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `${EXPERIMENTS}/new`);
    await page.getByTestId('experiment-form-submit').click();
    await expect(page.locator('#field-name')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-name').fill('previsions-conso-hourly');
    await page.locator('#field-description').fill('Same regression, hourly.');
    await shoot(page, 'l3-experiment-new');
    await page.getByTestId('experiment-form-submit').click();
    await page.waitForURL((url) => /\/experiments\/exp_\d+$/u.test(url.pathname));
    await expect(page.getByRole('heading', { name: 'previsions-conso-hourly' })).toBeVisible();
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun run');
    expect(posted).toEqual([{ name: 'previsions-conso-hourly', description: 'Same regression, hourly.' }]);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('definition edited as JSON Patch, then deletion of an experiment', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH') patches.push(request.postDataJSON());
    });
    await signIn(page, `${EXPERIMENT}?tab=definition`);
    await expect(page.getByTestId('experiment-definition-form')).toBeVisible();
    await page.locator('#field-description').fill('Three models compared: linear, boosting, forest.');
    await page.getByTestId('experiment-definition-form-submit').click();
    await expect(page.getByText('Modifications enregistrées.')).toBeVisible();
    expect(patches).toEqual([
      [{ op: 'replace', path: '/description', value: 'Trois modèles comparés : linéaire, boosting, forêt.' }],
    ]);

    await page.goto(`${EXPERIMENTS}/exp_detection_anomalies`);
    await page.getByTestId('experiment-delete').click();
    await expect(page.getByTestId('experiment-delete-dialog')).toContainText('detection-anomalies');
    await page.getByTestId('experiment-delete-dialog-confirm').click();
    await atPath(page, EXPERIMENTS);
    await expect(page.getByTestId('experiments-list')).not.toContainText('detection-anomalies');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('an unknown experiment: the “not found” state of the pattern', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENTS}/exp_unknown`);
    await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
    expect(errors).toEqual([]);
    // The only trace: the 404 of the requested experiment, expected.
    expect(resources.every((text) => text.includes('status of 404'))).toBe(true);
  });
});

test.describe('experiment run', () => {
  test('metrics plotted by key, step-accurate hover, all values in a list', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENT}/runs/run_gbr`);
    await expect(page.getByRole('heading', { name: 'gradient-boosting' })).toBeVisible();
    const charts = page.getByTestId('run-metric-charts');
    await expect(charts.getByTestId('metric-chart')).toHaveCount(3);
    await expect(charts.locator('[data-metric="rmse"]')).toContainText('358,2');
    // Hover: the crosshair snaps to a step and the tooltip gives the value.
    const plot = charts.locator('[data-metric="rmse"]').getByTestId('metric-chart-plot');
    const box = (await plot.boundingBox())!;
    await page.mouse.move(box.x + box.width * 0.5, box.y + box.height * 0.5);
    await expect(charts.getByTestId('metric-chart-tooltip')).toContainText('pas');
    await shoot(page, 'l3-run-metrics');
    await expect(page.getByTestId('run-metric-points-range')).toContainText('60');

    await page.getByTestId('tab-params').click();
    await expect(page.getByTestId('run-params')).toContainText('learning_rate');
    await expect(page.getByTestId('run-params')).toContainText('GradientBoostingRegressor');
    await shoot(page, 'l3-run-settings');

    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('run-summary')).toContainText(
      'mlflow_artifact:/prj_conso/exp_previsions_conso/run_gbr/',
    );
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('a run that does not iterate: bars, not a one-point curve', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENT}/runs/run_reglin`);
    await expect(page.getByTestId('run-metric-charts').getByTestId('metric-chart-bars')).toHaveCount(3);
    await expect(page.getByTestId('run-metric-charts').locator('[data-metric="rmse"]')).toContainText(
      '412,7',
    );
    await shoot(page, 'l3-run-bars');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('run comparison', () => {
  test('three runs side by side: the best one marked, the curves, the parameters that differ', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, EXPERIMENT);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `${EXPERIMENT}/compare`);
    const metrics = page.getByTestId('compare-metrics');
    await expect(metrics.getByRole('row', { name: /rmse/u })).toContainText('358,2');
    await expect(metrics.getByRole('row', { name: /rmse/u })).toContainText('412,7');
    // gradient-boosting is the best on the three metrics (demo seed).
    await expect(metrics.getByTestId('compare-best')).toHaveCount(3);
    for (const key of ['mae', 'r2', 'rmse'])
      await expect(
        metrics.getByRole('row', { name: new RegExp(key, 'u') }).locator('[data-best]'),
      ).toContainText('meilleur');
    await expect(page.getByTestId('compare-charts').getByTestId('metric-chart')).toHaveCount(3);
    await shoot(page, 'l3-comparison');

    const params = page.getByTestId('compare-params');
    await params.getByRole('combobox').click();
    await page.getByRole('option', { name: 'Différentes' }).click();
    await expect(params.getByRole('row', { name: /model/u })).toBeVisible();
    await expect(params.getByRole('row', { name: /fit_intercept/u })).toBeVisible();
    await shoot(page, 'l3-comparison-settings');

    // Remove random-forest: the other two keep their slot (their color).
    await page.getByTestId('compare-run-run_rf').click();
    await expect(page).toHaveURL(/runs=%2Crun_gbr%2Crun_reglin|runs=,run_gbr,run_reglin/u);
    await expect(metrics.getByTestId('compare-best')).toHaveCount(3);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  // DA-6: the series palette in dark and light, each curve doubled with a marker and a
  // line pattern. Capture of the curves block only (the rest of the page does not depend on the mode).
  for (const mode of ['dark', 'light'] as const) {
    test(`compared curves in ${mode} mode: hue, marker and line pattern per run`, async ({ page }) => {
      const { errors, resources } = watchConsole(page);
      await page.addInitScript((value) => {
        localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: value }));
      }, mode);
      await signIn(page, `${EXPERIMENT}/compare`);
      await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
      const charts = page.getByTestId('compare-charts');
      await expect(charts.getByTestId('metric-chart')).toHaveCount(3);
      const dashes = await charts
        .locator('[data-metric="mae"] [data-testid="metric-chart-line"]')
        .evaluateAll((lines) => lines.map((line) => line.getAttribute('data-dash')));
      expect(dashes.length).toBeGreaterThan(1);
      expect(new Set(dashes).size).toBe(dashes.length);
      await charts.scrollIntoViewIfNeeded();
      await page.addStyleTag({
        content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
      });
      await page.evaluate(() => document.fonts.ready);
      await charts.screenshot({
        path: `${SHOTS}/l3-comparaison-courbes-${mode === 'dark' ? 'dark' : 'clair'}.png`,
        animations: 'disabled',
      });
      expect(errors).toEqual([]);
      expect(resources).toEqual([]);
    });
  }

  test('from a run: “Comparer” opens the comparison with that run, then more are added', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENT}/runs/run_reglin`);
    await page.getByTestId('run-compare').click();
    await atPath(page, `${EXPERIMENT}/compare`);
    await expect(page).toHaveURL(/runs=run_reglin$/u);
    await expect(page.getByTestId('compare-metrics').getByTestId('compare-best')).toHaveCount(0);
    await page.getByTestId('compare-run-run_gbr').click();
    await expect(page).toHaveURL(/runs=run_reglin%2Crun_gbr|runs=run_reglin,run_gbr/u);
    await expect(page.getByTestId('compare-metrics').getByTestId('compare-best')).toHaveCount(3);
    // One point per run (linear) against a curve (boosting): these are curves.
    await expect(page.getByTestId('compare-charts').getByTestId('metric-chart-plot')).toHaveCount(3);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('model registry', () => {
  test('list, then detail: the versions, their stage and their source run', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/models`);
    await expect(page.getByTestId('models-list-range')).toContainText('2');
    await shoot(page, 'l3-models');
    await page.getByRole('link', { name: 'conso-temperature' }).click();
    await atPath(page, MODEL);
    await expect(page.getByTestId('model-production')).toHaveText('Version 2 en production');
    const versions = page.getByTestId('model-versions');
    await expect(versions.getByRole('row', { name: /v2/u })).toContainText('Production');
    await expect(versions.getByRole('row', { name: /v1/u })).toContainText('Archivée');
    // The source run is named (`gradient-boosting`), no longer shown by its id `run_gbr`.
    await expect(versions.getByRole('link', { name: 'gradient-boosting' })).toHaveAttribute(
      'href',
      `${EXPERIMENT}/runs/run_gbr`,
    );
    await shoot(page, 'l3-model-versions');
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('model-summary')).toContainText('v2');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('version: summary, downloadable artifact, promotion to production that archives the old one', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const patches: { url: string; body: unknown }[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH')
        patches.push({ url: new URL(request.url()).pathname, body: request.postDataJSON() });
    });
    await signIn(page, `${MODEL}/versions/mv_conso_1`);
    await expect(page.getByTestId('version-summary')).toContainText('run_reglin');
    await page.getByTestId('tab-artifact').click();
    await expect(page.getByTestId('version-artifact')).toContainText('model.pkl');
    await shoot(page, 'l3-version-artifact');
    const download = page.waitForEvent('download');
    await page.getByTestId('version-download').click();
    expect((await download).suggestedFilename()).toBe('model.pkl');

    await page.getByTestId('version-stage').click();
    const dialog = page.getByTestId('version-stage-dialog');
    await dialog.getByRole('combobox').click();
    await page.getByRole('option', { name: 'Production', exact: true }).click();
    await expect(dialog.getByText('Archiver les autres versions en production')).toBeVisible();
    await shoot(page, 'l3-version-step');
    await page.getByTestId('version-stage-form-submit').click();
    await expect(page.getByText('Version v1 : Production. 1 autre version archivée.')).toBeVisible();
    await expect(
      page.getByTestId('model-version-detail').locator('[data-stage="Production"]').first(),
    ).toBeVisible();
    expect(patches).toEqual([
      {
        url: '/api/v1/models/mdl_conso_temperature/versions/mv_conso_1',
        body: [{ op: 'replace', path: '/metadata/stage', value: 'Production' }],
      },
      {
        url: '/api/v1/models/mdl_conso_temperature/versions/mv_conso_2',
        body: [{ op: 'replace', path: '/metadata/stage', value: 'Archived' }],
      },
    ]);
    // Back to the model THROUGH THE APPLICATION: a `page.goto` would reload the page, hence the mock state.
    await page.getByRole('link', { name: 'conso-temperature' }).first().click();
    await atPath(page, MODEL);
    await expect(page.getByTestId('model-production')).toHaveText('Version 1 en production');
    await expect(page.getByTestId('model-versions').getByRole('row', { name: /v2/u })).toContainText(
      'Archivée',
    );
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('register a version from a run: next number and source prefilled, source run kept', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    const posted: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().includes('/versions'))
        posted.push(request.postDataJSON());
    });
    await signIn(page, `${EXPERIMENT}/runs/run_rf`);
    await page.getByTestId('run-register').click();
    await page.getByTestId('run-register-mdl_conso_temperature').click();
    await atPath(page, `${MODEL}/versions/new`);
    await expect(page.getByTestId('version-origin')).toContainText('random-forest');
    await expect(page.locator('#field-name')).toHaveValue('3');
    await expect(page.locator('#field-source')).toHaveValue(
      'mlflow_artifact:/prj_conso/exp_previsions_conso/run_rf/model/',
    );
    await page.locator('#field-description').fill('Forêt aléatoire, 300 arbres.');
    await shoot(page, 'l3-version-new');
    await page.getByTestId('version-form-submit').click();
    await page.waitForURL((url) => /\/versions\/mv_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('version-summary')).toContainText('run_rf');
    expect(posted).toEqual([
      {
        name: '3',
        description: 'Forêt aléatoire, 300 arbres.',
        // Contract fields since lot L02 (ADR 0042 §1); the `metadata.*` convention is still written.
        source: 'mlflow_artifact:/prj_conso/exp_previsions_conso/run_rf/model/',
        run_id: 'run_rf',
        metadata: {
          stage: 'None',
          source: 'mlflow_artifact:/prj_conso/exp_previsions_conso/run_rf/model/',
          run_id: 'run_rf',
          experiment_id: 'exp_previsions_conso',
          project_id: 'prj_conso',
        },
      },
    ]);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('create a model, then delete it', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/models/new`);
    // Lot L02 (ADR 0042 §1): a model belongs to a project, chosen at creation.
    await page.locator('#field-project_id').click();
    await page.getByRole('option', { name: 'conso-energie', exact: true }).click();
    await page.locator('#field-name').fill('winter-peak');
    await page.locator('#field-description').fill('Pointe de consommation des jours froids.');
    await shoot(page, 'l3-model-new');
    await page.getByTestId('model-form-submit').click();
    await page.waitForURL((url) => /\/models\/mdl_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('model-production')).toHaveText('Aucune version en production');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucune version');
    await page.getByTestId('model-delete').click();
    await page.getByTestId('model-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/models`);
    await expect(page.getByTestId('models-list')).not.toContainText('winter-peak');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('tenant without data', () => {
  test('models: the empty state; experiments: the empty state of the tenant without a project', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, '/northern-council/models', { tenant: 'northern-council' });
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun modèle');
    await shoot(page, 'l3-models-empty');
    await page.goto('/northern-council/experiments');
    await expect(page.getByTestId('tenant-empty')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
