// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **console L3 — ML** (revue du 27/09 : §4 C11 côté front, C14, C20, §1 « Console ») :
 * expériences (liste, création, runs, paramètres et métriques, comparaison de runs) et registre de
 * modèles (modèles, versions, étapes).
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console**, et laisse
 * une capture `l3-*.png` dans `docs/design/routes/`. Tout passe par MSW : plusieurs opérations
 * n'ont pas de routeur au backend (revue DM-08) — l'écran suit le contrat, le mock le sert.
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
 * Connexion (fournisseur local du mode mock), puis la page visée. Une cible avec query est ouverte
 * APRÈS la connexion : le `returnTo` de `/callback` ne la transmet pas proprement (piège connu).
 * `landing` : le chemin où l'on arrive quand la cible redirige.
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

/** Une route qui valide `?tab=` réécrit l'URL avec sa query : on attend le CHEMIN. */
const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Expériences et Modèles sont des liens routés — plus aucune entrée inerte du lot', async ({
    page,
  }) => {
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
    // Palette ⌘K : les mêmes cibles.
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-experiments')).toHaveText('Expériences');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-models')).toHaveText('Modèles');
    await page.getByRole('dialog').getByTestId('palette-nav-experiments').click();
    await page.waitForURL((url) => url.pathname.endsWith('/experiments'));
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('/$tenant/experiments hors projet redirige vers le dernier projet ouvert', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/experiments`, { landing: EXPERIMENTS });
    await expect(page.getByTestId('project-switcher')).toContainText('conso-energie');
    await expect(page.getByTestId('experiments-list')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('expériences', () => {
  test('liste du projet, puis détail : les runs de l’expérience de la démo', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, EXPERIMENTS);
    await expect(page.getByTestId('experiments-list-range')).toContainText('2');
    await expect(page.locator('[data-row-id="exp_previsions_conso"]')).toContainText('domaine=energie');
    await shoot(page, 'l3-experiences-liste');

    await page.getByRole('link', { name: 'previsions-conso' }).click();
    await atPath(page, EXPERIMENT);
    const runs = page.getByTestId('experiment-runs');
    await expect(runs.getByRole('row')).toHaveCount(4);
    await expect(runs.getByRole('row', { name: /random-forest/u })).toContainText('En cours');
    await expect(runs.getByRole('row', { name: /gradient-boosting/u })).toContainText('Réussi');
    await shoot(page, 'l3-experience-runs');

    await page.getByTestId('tab-summary').click();
    await expect(page).toHaveURL(/tab=summary/u);
    await expect(page.getByTestId('experiment-tracked-metrics')).toContainText('rmse');
    await expect(page.getByTestId('experiment-tracked-metrics')).toContainText('plus haut = meilleur');
    await shoot(page, 'l3-experience-resume');

    // Permissions : `/experiment/grant` n'est pas accordé dans le mock — `Can` grise le geste.
    await page.getByTestId('tab-permissions').click();
    await expect(page.getByTestId('experiment-grant-roles')).toBeDisabled();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('créer une expérience : le nom est exigé, la création ouvre l’expérience vide', async ({ page }) => {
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
    await page.locator('#field-name').fill('previsions-conso-horaire');
    await page.locator('#field-description').fill('Même régression, au pas horaire.');
    await shoot(page, 'l3-experience-nouvelle');
    await page.getByTestId('experiment-form-submit').click();
    await page.waitForURL((url) => /\/experiments\/exp_\d+$/u.test(url.pathname));
    await expect(page.getByRole('heading', { name: 'previsions-conso-horaire' })).toBeVisible();
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun run');
    expect(posted).toEqual([
      { name: 'previsions-conso-horaire', description: 'Même régression, au pas horaire.' },
    ]);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('définition éditée en JSON Patch, puis suppression d’une expérience', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    const patches: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH') patches.push(request.postDataJSON());
    });
    await signIn(page, `${EXPERIMENT}?tab=definition`);
    await expect(page.getByTestId('experiment-definition-form')).toBeVisible();
    await page.locator('#field-description').fill('Trois modèles comparés : linéaire, boosting, forêt.');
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

  test('une expérience inconnue : l’état « introuvable » du pattern', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENTS}/exp_inconnue`);
    await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
    expect(errors).toEqual([]);
    // La seule trace : le 404 de l'expérience demandée, attendu.
    expect(resources.every((text) => text.includes('status of 404'))).toBe(true);
  });
});

test.describe('run d’expérience', () => {
  test('métriques tracées par clé, survol au pas près, toutes les valeurs en liste', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENT}/runs/run_gbr`);
    await expect(page.getByRole('heading', { name: 'gradient-boosting' })).toBeVisible();
    const charts = page.getByTestId('run-metric-charts');
    await expect(charts.getByTestId('metric-chart')).toHaveCount(3);
    await expect(charts.locator('[data-metric="rmse"]')).toContainText('358,2');
    // Survol : le réticule se cale sur un pas et l'infobulle donne la valeur.
    const plot = charts.locator('[data-metric="rmse"]').getByTestId('metric-chart-plot');
    const box = (await plot.boundingBox())!;
    await page.mouse.move(box.x + box.width * 0.5, box.y + box.height * 0.5);
    await expect(charts.getByTestId('metric-chart-tooltip')).toContainText('pas');
    await shoot(page, 'l3-run-metriques');
    await expect(page.getByTestId('run-metric-points-range')).toContainText('60');

    await page.getByTestId('tab-params').click();
    await expect(page.getByTestId('run-params')).toContainText('learning_rate');
    await expect(page.getByTestId('run-params')).toContainText('GradientBoostingRegressor');
    await shoot(page, 'l3-run-parametres');

    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('run-summary')).toContainText(
      'mlflow_artifact:/prj_conso/exp_previsions_conso/run_gbr/',
    );
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('un run qui n’itère pas : des barres, pas une courbe d’un point', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENT}/runs/run_reglin`);
    await expect(page.getByTestId('run-metric-charts').getByTestId('metric-chart-bars')).toHaveCount(3);
    await expect(page.getByTestId('run-metric-charts').locator('[data-metric="rmse"]')).toContainText(
      '412,7',
    );
    await shoot(page, 'l3-run-barres');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('comparaison de runs', () => {
  test('trois runs côte à côte : le meilleur marqué, les courbes, les paramètres qui diffèrent', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, EXPERIMENT);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `${EXPERIMENT}/compare`);
    const metrics = page.getByTestId('compare-metrics');
    await expect(metrics.getByRole('row', { name: /rmse/u })).toContainText('358,2');
    await expect(metrics.getByRole('row', { name: /rmse/u })).toContainText('412,7');
    // gradient-boosting est le meilleur sur les trois métriques (graine de la démo).
    await expect(metrics.getByTestId('compare-best')).toHaveCount(3);
    for (const key of ['mae', 'r2', 'rmse'])
      await expect(
        metrics.getByRole('row', { name: new RegExp(key, 'u') }).locator('[data-best]'),
      ).toContainText('meilleur');
    await expect(page.getByTestId('compare-charts').getByTestId('metric-chart')).toHaveCount(3);
    await shoot(page, 'l3-comparaison');

    const params = page.getByTestId('compare-params');
    await params.getByRole('combobox').click();
    await page.getByRole('option', { name: 'Différentes' }).click();
    await expect(params.getByRole('row', { name: /modele/u })).toBeVisible();
    await expect(params.getByRole('row', { name: /fit_intercept/u })).toBeVisible();
    await shoot(page, 'l3-comparaison-parametres');

    // Retirer random-forest : les deux autres gardent leur emplacement (leur couleur).
    await page.getByTestId('compare-run-run_rf').click();
    await expect(page).toHaveURL(/runs=%2Crun_gbr%2Crun_reglin|runs=,run_gbr,run_reglin/u);
    await expect(metrics.getByTestId('compare-best')).toHaveCount(3);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  // DA-6 : la palette des séries en sombre et en clair, chaque courbe doublée d'un repère et d'un
  // motif de trait. Capture du seul bloc des courbes (le reste de la page ne dépend pas du mode).
  for (const mode of ['dark', 'light'] as const) {
    test(`courbes comparées en mode ${mode} : teinte, repère et motif de trait par run`, async ({ page }) => {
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
        path: `${SHOTS}/l3-comparaison-courbes-${mode === 'dark' ? 'sombre' : 'clair'}.png`,
        animations: 'disabled',
      });
      expect(errors).toEqual([]);
      expect(resources).toEqual([]);
    });
  }

  test('depuis un run : « Comparer » ouvre la comparaison avec ce run, puis on en ajoute', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `${EXPERIMENT}/runs/run_reglin`);
    await page.getByTestId('run-compare').click();
    await atPath(page, `${EXPERIMENT}/compare`);
    await expect(page).toHaveURL(/runs=run_reglin$/u);
    await expect(page.getByTestId('compare-metrics').getByTestId('compare-best')).toHaveCount(0);
    await page.getByTestId('compare-run-run_gbr').click();
    await expect(page).toHaveURL(/runs=run_reglin%2Crun_gbr|runs=run_reglin,run_gbr/u);
    await expect(page.getByTestId('compare-metrics').getByTestId('compare-best')).toHaveCount(3);
    // Un point par run (linéaire) contre une courbe (boosting) : ce sont des courbes.
    await expect(page.getByTestId('compare-charts').getByTestId('metric-chart-plot')).toHaveCount(3);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('registre de modèles', () => {
  test('liste, puis détail : les versions, leur étape et leur run d’origine', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/models`);
    await expect(page.getByTestId('models-list-range')).toContainText('2');
    await shoot(page, 'l3-modeles');
    await page.getByRole('link', { name: 'conso-temperature' }).click();
    await atPath(page, MODEL);
    await expect(page.getByTestId('model-production')).toHaveText('Version 2 en production');
    const versions = page.getByTestId('model-versions');
    await expect(versions.getByRole('row', { name: /v2/u })).toContainText('Production');
    await expect(versions.getByRole('row', { name: /v1/u })).toContainText('Archivée');
    // Le run d'origine est nommé (`gradient-boosting`), plus affiché par son identifiant `run_gbr`.
    await expect(versions.getByRole('link', { name: 'gradient-boosting' })).toHaveAttribute(
      'href',
      `${EXPERIMENT}/runs/run_gbr`,
    );
    await shoot(page, 'l3-modele-versions');
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('model-summary')).toContainText('v2');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('version : résumé, artefact téléchargeable, passage en production qui archive l’ancienne', async ({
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
    await shoot(page, 'l3-version-artefact');
    const download = page.waitForEvent('download');
    await page.getByTestId('version-download').click();
    expect((await download).suggestedFilename()).toBe('model.pkl');

    await page.getByTestId('version-stage').click();
    const dialog = page.getByTestId('version-stage-dialog');
    await dialog.getByRole('combobox').click();
    await page.getByRole('option', { name: 'Production', exact: true }).click();
    await expect(dialog.getByText('Archiver les autres versions en production')).toBeVisible();
    await shoot(page, 'l3-version-etape');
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
    // Retour au modèle PAR L'APPLICATION : un `page.goto` rechargerait la page, donc l'état du mock.
    await page.getByRole('link', { name: 'conso-temperature' }).first().click();
    await atPath(page, MODEL);
    await expect(page.getByTestId('model-production')).toHaveText('Version 1 en production');
    await expect(page.getByTestId('model-versions').getByRole('row', { name: /v2/u })).toContainText(
      'Archivée',
    );
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('enregistrer une version depuis un run : numéro suivant et source préremplis, run d’origine gardé', async ({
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
    await shoot(page, 'l3-version-nouvelle');
    await page.getByTestId('version-form-submit').click();
    await page.waitForURL((url) => /\/versions\/mv_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('version-summary')).toContainText('run_rf');
    expect(posted).toEqual([
      {
        name: '3',
        description: 'Forêt aléatoire, 300 arbres.',
        // Champs du contrat depuis le lot L02 (ADR 0042 §1) ; la convention `metadata.*` reste écrite.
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

  test('créer un modèle, puis le supprimer', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/models/new`);
    // Lot L02 (ADR 0042 §1) : un modèle appartient à un projet, choisi à la création.
    await page.locator('#field-project_id').click();
    await page.getByRole('option', { name: 'conso-energie', exact: true }).click();
    await page.locator('#field-name').fill('pointe-hiver');
    await page.locator('#field-description').fill('Pointe de consommation des jours froids.');
    await shoot(page, 'l3-modele-nouveau');
    await page.getByTestId('model-form-submit').click();
    await page.waitForURL((url) => /\/models\/mdl_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('model-production')).toHaveText('Aucune version en production');
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucune version');
    await page.getByTestId('model-delete').click();
    await page.getByTestId('model-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/models`);
    await expect(page.getByTestId('models-list')).not.toContainText('pointe-hiver');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('tenant sans données', () => {
  test('modèles : l’état vide ; expériences : l’état vide du tenant sans projet', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, '/collectivite-nord/models', { tenant: 'collectivite-nord' });
    await expect(page.getByTestId('resource-state-empty')).toContainText('Aucun modèle');
    await shoot(page, 'l3-modeles-vide');
    await page.goto('/collectivite-nord/experiments');
    await expect(page.getByTestId('tenant-empty')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
