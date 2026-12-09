// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des écrans portés en **vague 1** (`docs/porting/vague-1/`) :
 * vue d'ensemble d'un projet, détail d'un workflow, détail d'un run de workflow, éditeur bas-code.
 *
 * Definition of done du dépôt : la route se rend **sans une seule erreur de console**, et laisse
 * une capture dans `docs/design/routes/`. Tout passe par MSW (`GRAAL_MOCKS=1`) : `graal-api`
 * n'a jamais démarré.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const WORKFLOW = 'wf_conso_daily';

/**
 * `allowResourceErrors` : Chromium journalise « Failed to load resource … » pour TOUTE réponse
 * 4xx/5xx, y compris le 501 `feature_disabled` que l'onglet Coûts provoque exprès. Même
 * convention que `e2e/routes.spec.ts` et `e2e/patterns.spec.ts`.
 */
function watchConsole(page: Page, allowResourceErrors = false): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (allowResourceErrors && message.text().startsWith('Failed to load resource')) return;
    errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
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
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL(`**${target}`);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('/$tenant/projects/$projectId — vue d’ensemble : compteurs, activité, accès rapides', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/${PROJECT}`);

  await expect(page.getByTestId('project-overview')).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  await expect(page.getByTestId('project-overview')).toContainText('conso-energie');

  // Les quatre compteurs viennent de GET /projects/{id}/stats.
  await expect(page.getByText('Runs', { exact: true })).toBeVisible();
  await expect(page.getByText('En échec', { exact: true })).toBeVisible();

  // Activité récente : liste du pattern, avec au moins un run réussi.
  await expect(page.getByTestId('overview-runs')).toBeVisible();
  await expect(page.getByTestId('overview-runs').locator('[data-status="succeeded"]').first()).toBeVisible();
  await expect(page.getByTestId('overview-new-workflow')).toBeVisible();
  await shoot(page, 'vague1-projet-vue-ensemble');

  // Le brief demande de montrer un run en échec : le filtre du pattern (en mémoire) le sort.
  await page.getByRole('combobox', { name: 'Statut' }).click();
  await page.getByRole('option', { name: 'Échec', exact: true }).click();
  await expect(page.getByTestId('overview-runs').locator('[data-status="failed"]').first()).toBeVisible();
  await expect(page.getByTestId('overview-runs').locator('[data-status="succeeded"]')).toHaveCount(0);
  await shoot(page, 'vague1-projet-vue-ensemble-echecs');
  await page.getByRole('combobox', { name: 'Statut' }).click();
  await page.getByRole('option', { name: 'Tous : Statut' }).click();

  // La recherche du pattern filtre en mémoire (GET /projects/{id}/runs n'a ni `q` ni `sort`).
  await page.getByTestId('overview-runs-search').fill('zzz-inexistant');
  await expect(page.getByTestId('resource-state-no-results')).toBeVisible();
  await page.getByTestId('overview-runs-clear-filters').click();
  await expect(page.getByTestId('overview-runs-range')).toBeVisible();

  expect(errors).toEqual([]);
});

test('un projet sans run affiche l’état vide, pas un tableau blanc', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/projects/prj_bac_a_sable`);

  await expect(page.getByTestId('project-overview')).toBeVisible();
  // Depuis le 2026-11-06, chaque section du contenu du projet a aussi son état vide : on vise celui des runs.
  await expect(page.getByTestId('overview-runs').getByTestId('resource-state-empty')).toBeVisible();
  await shoot(page, 'vague1-projet-vue-ensemble-vide');

  expect(errors).toEqual([]);
});

test('un projet introuvable affiche « introuvable », pas une page blanche', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}`);
  await page.goto(`/${TENANT}/projects/prj_inexistant`);

  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
  expect(errors).toEqual([]);
});

test('.../workflows/$workflowId — 7 onglets, cron, Coûts, Can sur les rôles', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);

  // La liste (écran de référence n°3) mène désormais au détail.
  await page.getByRole('link', { name: 'conso-quotidien' }).click();
  // `validateSearch` pose `?tab=summary` : l'URL ne finit pas sur l'identifiant.
  await page.waitForURL(new RegExp(`/workflows/${WORKFLOW}(\\?|$)`));
  await expect(page.getByTestId('workflow-detail')).toBeVisible();

  // Planification cron : union discriminée du contrat, affichée sans cast.
  await expect(page.getByTestId('workflow-schedule')).toContainText('0 6 * * *');

  // Les 7 onglets du workflow (`WORKFLOW_TABS`) sont là.
  for (const tab of ['summary', 'runs', 'history', 'backfills', 'notifications', 'costs', 'permissions']) {
    await expect(page.getByTestId(`tab-${tab}`)).toBeVisible();
  }
  await expect(page.getByTestId('workflow-tasks')).toBeVisible();
  // Le résumé montre le graphe, coloré par le dernier run, et la planification en clair.
  await expect(page.getByTestId('workflow-summary-graph').locator('[data-testid^="step-node-"]')).toHaveCount(
    4,
  );
  await expect(page.getByTestId('workflow-schedule')).toContainText('Tous les jours à 06:00');
  await shoot(page, 'vague1-workflow-detail-resume');

  // Onglet Runs : un run réussi, un en échec, un en cours.
  await page.getByTestId('tab-runs').click();
  await expect(page.getByTestId('workflow-runs')).toBeVisible();
  await expect(page.getByTestId('workflow-runs').locator('[data-status="failed"]')).toHaveCount(1);
  await expect(page.getByTestId('workflow-runs').locator('[data-status="running"]')).toHaveCount(1);
  await shoot(page, 'vague1-workflow-detail-runs');

  // Onglet Coûts : `GET /costs?for=workflow&workflow=<id>` (2026-10-05 ; avant, `for=workflow:<id>`
  // que le backend refuse). Aucun usage de workflow dans la graine → état vide nommé, pas une erreur.
  await page.getByTestId('tab-costs').click();
  await expect(page.getByTestId('resource-state-empty')).toContainText('365');
  await shoot(page, 'vague1-workflow-detail-501');

  // Onglet Notifications : rien de configuré dans la graine → état vide, pas une erreur.
  await page.getByTestId('tab-notifications').click();
  await expect(page.getByTestId('resource-state-empty')).toBeVisible();

  // Onglet Permissions : /workflow/grant n'est pas accordé → bouton visible, désactivé.
  await page.getByTestId('tab-permissions').click();
  await expect(page.getByTestId('workflow-grant-roles')).toBeDisabled();
  await shoot(page, 'vague1-workflow-detail-can');

  // `/workflow/delete` non plus : l'entrée destructrice n'existe pas dans le DOM (`Can` hide).
  await expect(page.getByTestId('workflow-delete')).toHaveCount(0);

  expect(errors).toEqual([]);
});

test('le résumé d’un workflow édite en JSON Patch, et refuse un cron invalide', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}`);
  // Le formulaire est replié sous le graphe : « Modifier » l'ouvre.
  await page.getByTestId('workflow-definition-edit').click();
  await expect(page.getByTestId('workflow-definition-form')).toBeVisible();

  // Le legacy n'avait AUCUN validateur de cron : un cron faux partait en production.
  await page.locator('#field-cronExpression').fill('99 * * * *');
  await page.getByTestId('workflow-definition-form-submit').click();
  await expect(page.getByTestId('workflow-definition-form')).toBeVisible();

  const patches: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH') patches.push(request.postData() ?? '');
  });
  await page.locator('#field-cronExpression').fill('0 6 * * *');
  await page.locator('#field-description').fill('Édité par le smoke.');
  await page.getByTestId('workflow-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  expect(patches[0]).toContain('"op":"replace"');
  expect(patches[0]).toContain('/description');
  await shoot(page, 'vague1-workflow-detail-definition');

  expect(errors).toEqual([]);
});

test('un workflow « once » n’affiche pas d’expression cron', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/wf_conso_rattrapage`);

  await expect(page.getByTestId('workflow-schedule')).toHaveText('Manuel');
  await expect(page.locator('#field-cronExpression')).toHaveCount(0);
  await shoot(page, 'vague1-workflow-detail-once');

  expect(errors).toEqual([]);
});
test('lancer un workflow crée un run et mène à son détail', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}`);

  await page.getByTestId('workflow-run-now').click();
  await page.waitForURL(new RegExp(`/workflows/${WORKFLOW}/runs/wfr_.+`));

  expect(errors).toEqual([]);
});

test('.../workflows/$workflowId/runs/$runId — 2 onglets, étapes et événements', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_conso_42`);

  await expect(page.getByTestId('workflow-run-detail')).toBeVisible();
  // Deux onglets, pas quatre comme le run d'un job : ni logs bruts ni fichiers ici.
  await expect(page.getByTestId('tab-summary')).toBeVisible();
  await expect(page.getByTestId('tab-events')).toBeVisible();
  await expect(page.getByTestId('tab-runs')).toHaveCount(0);

  // Résumé : statut par étape, déduit des événements (le contrat n'en expose pas).
  await expect(page.getByTestId('workflow-run-steps')).toBeVisible();
  await expect(page.getByTestId('workflow-run-steps').locator('[data-status="succeeded"]')).toHaveCount(2);
  await shoot(page, 'vague1-workflow-run-resume');

  // `/run/cancel` n'est pas accordé (chaîne du legacy) : bouton visible, non cliquable.
  await expect(page.getByTestId('workflow-run-kill')).toBeDisabled();

  // Événements : plusieurs types, sur plusieurs étapes — ce que le brief demande en capture.
  await page.getByTestId('tab-events').click();
  await expect(page.getByTestId('workflow-run-events')).toBeVisible();
  await expect(page.getByTestId('workflow-run-events-range')).toContainText('12');
  await shoot(page, 'vague1-workflow-run-evenements');

  // Filtre par étape : en mémoire, comme partout (aucun filtre serveur au contrat).
  await page.getByRole('combobox', { name: 'Étape' }).click();
  await page.getByRole('option', { name: 'agregation', exact: true }).click();
  await expect(page.getByTestId('workflow-run-events-range')).toContainText('4');
  await shoot(page, 'vague1-workflow-run-evenements-etape');

  expect(errors).toEqual([]);
});

test('un run en échec montre l’étape qui a cassé ; un run en cours reste suivi', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);

  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_conso_41`);
  await expect(page.getByTestId('workflow-run-steps').locator('[data-status="failed"]')).toHaveCount(1);
  await shoot(page, 'vague1-workflow-run-echec');

  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_conso_43`);
  await expect(page.getByTestId('workflow-run-detail')).toContainText('en direct');
  await expect(page.getByTestId('workflow-run-steps').locator('[data-status="running"]')).toHaveCount(1);
  await shoot(page, 'vague1-workflow-run-en-cours');

  expect(errors).toEqual([]);
});

test('un run de workflow introuvable affiche « introuvable »', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/projects/${PROJECT}/workflows`);
  await page.goto(`/${TENANT}/projects/${PROJECT}/workflows/${WORKFLOW}/runs/wfr_inexistant`);

  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
  expect(errors).toEqual([]);
});

test('/$tenant/editor — liste des graphes, puis canevas xyflow SANS iframe', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/editor`);

  await expect(page.getByTestId('graphs-list')).toBeVisible();
  await expect(page.getByTestId('graphs-list-range')).toContainText('2');
  await shoot(page, 'vague1-editeur-graphes');

  await page.getByRole('link', { name: 'conso-regionale' }).click();
  await page.waitForURL(`**/${TENANT}/editor/gph_conso`);
  await expect(page.getByTestId('editor')).toBeVisible();

  // Le cœur du chantier : plus d'iframe, plus de MessageChannel, plus de postMessage "*".
  // Le canevas est monté DANS la console.
  await expect(page.locator('iframe')).toHaveCount(0);
  await expect(page.locator('.react-flow')).toBeVisible();
  await expect(page.locator('.react-flow__node')).toHaveCount(4);
  await expect(page.locator('.react-flow__edge')).toHaveCount(3);
  await expect(page.getByTestId('editor-valid')).toBeVisible();
  await shoot(page, 'vague1-editeur-canevas');

  // Panneau de propriétés : les paramètres d'un nœud sont des champs du pattern (`#field-<nom>`).
  await page.locator('.react-flow__node').first().click();
  await expect(page.getByTestId('editor-properties')).toBeVisible();
  await expect(page.locator('#field-path')).toHaveValue(/^s3:\/\//);
  await shoot(page, 'vague1-editeur-proprietes');

  expect(errors).toEqual([]);
});

test('l’éditeur ajoute un nœud, enregistre en JSON Patch sur metadata.flow', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/editor`);
  await page.goto(`/${TENANT}/editor/gph_conso`);
  await expect(page.getByTestId('editor')).toBeVisible();

  // Rien de modifié : le bouton n'est pas cliquable — aucune requête inutile.
  await expect(page.getByTestId('editor-save')).toBeDisabled();

  await page.getByTestId('editor-add-filter').click();
  await expect(page.locator('.react-flow__node')).toHaveCount(5);
  // Un nœud non relié : le pipeline n'est plus exportable, et l'écran le dit.
  await expect(page.getByTestId('editor-problem')).toBeVisible();
  await expect(page.getByTestId('editor-export')).toBeDisabled();
  await shoot(page, 'vague1-editeur-noeud-orphelin');

  const patches: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH') patches.push(request.postData() ?? '');
  });
  await page.getByTestId('editor-save').click();
  await expect.poll(() => patches.length).toBe(1);
  // Convention du legacy conservée : le graphe vit dans `metadata.flow`.
  expect(patches[0]).toContain('/metadata/flow');
  expect(patches[0]).toContain('"op":"replace"');

  expect(errors).toEqual([]);
});

test('l’export de code appelle POST /code?download avec le DAG low-code en multipart', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/editor`);
  await page.goto(`/${TENANT}/editor/gph_conso`);
  await expect(page.getByTestId('editor-valid')).toBeVisible();

  const posted: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'POST') posted.push(`${request.url()} ${request.postData() ?? ''}`);
  });

  const download = page.waitForEvent('download');
  await page.getByTestId('editor-export').click();
  await page.getByTestId('editor-export-pyspark').click();
  const file = await download;
  expect(file.suggestedFilename()).toContain('pyspark');

  // Le monolithe n'expose pas `/tasks/actions` (mesuré : 404) : l'export passe par le module
  // `code`, qui relaie le DAG au service low-code.
  const exports = posted.filter((entry) => entry.includes('/code?download'));
  expect(exports).toHaveLength(1);
  expect(exports[0]).toContain('source=etl');
  expect(exports[0]).toContain('destination=pyspark');
  expect(posted.filter((entry) => entry.includes('/tasks/actions'))).toHaveLength(0);
  await shoot(page, 'vague1-editeur-export');

  expect(errors).toEqual([]);
});

test('créer un graphe mène à un canevas vierge, sans erreur', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/editor`);

  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL(`**/${TENANT}/editor/new`);
  await page.locator('#field-name').fill('Graphe Invalide');
  await page.getByTestId('graph-form-submit').click();
  await expect(page.getByText('Lettres minuscules, chiffres et tirets uniquement.')).toBeVisible();

  await page.locator('#field-name').fill('nouveau-pipeline');
  await page.getByTestId('graph-form-submit').click();
  await page.waitForURL(new RegExp(`/${TENANT}/editor/gph_.+`));

  // Canevas vierge : pas d'état d'erreur, un message qui dit ce qui manque.
  await expect(page.getByTestId('editor')).toBeVisible();
  await expect(page.locator('.react-flow__node')).toHaveCount(0);
  await expect(page.getByTestId('editor-problem')).toBeVisible();
  await shoot(page, 'vague1-editeur-vierge');

  expect(errors).toEqual([]);
});

test('un graphe introuvable affiche « introuvable », pas un canevas cassé', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/editor`);
  await page.goto(`/${TENANT}/editor/gph_inexistant`);

  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();
  await expect(page.locator('.react-flow')).toHaveCount(0);
  expect(errors).toEqual([]);
});
