// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * Smokes des workflows complets (ADR 0102, 2026-11-03) sur mocks :
 *   - l'éditeur de graphe : créer un workflow (palette, panneau par type, liens fan-out / fan-in,
 *     validation du serveur, onglet JSON) puis modifier le workflow « conso-complet » ;
 *   - « Lancer » avec le formulaire généré depuis les `inputs` ;
 *   - la page d'un run : graphe coloré par statut, éléments d'un éventail, sorties, approbation.
 * Chaque écran se rend sans erreur de console et laisse une capture dans `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

/** Relie deux nœuds du canevas par leurs poignées (sortie → entrée). */
async function link(page: Page, from: string, to: string) {
  const source = page.getByTestId(`step-node-${from}`).locator('.react-flow__handle.source');
  const target = page.getByTestId(`step-node-${to}`).locator('.react-flow__handle.target');
  const start = (await source.boundingBox())!;
  const end = (await target.boundingBox())!;
  await page.mouse.move(start.x + start.width / 2, start.y + start.height / 2);
  await page.mouse.down();
  await page.mouse.move(end.x + end.width / 2, end.y + end.height / 2, { steps: 12 });
  await page.mouse.up();
}

/** Recadre le canevas : après une mise en page, tous les nœuds sont à l'écran. */
async function fit(page: Page) {
  await page.locator('.react-flow__controls-fitview').click();
  await page.waitForTimeout(150);
}

async function choose(panel: Locator, page: Page, label: string, option: string | RegExp) {
  await panel.getByRole('combobox', { name: label }).click();
  await page.getByRole('option', { name: option }).first().click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('éditeur de graphe : créer un workflow à fan-out / fan-in, validé par le serveur', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows`);
  // « Nouveau workflow » ouvre l'éditeur.
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/editor`);
  const editor = page.getByTestId('workflow-editor');
  await expect(editor).toBeVisible();
  await expect(page.getByTestId('workflow-editor-invalid')).toBeVisible();

  // Réglages du workflow (panneau affiché quand aucune étape n'est choisie).
  const settings = page.getByTestId('workflow-settings-panel');
  await settings.locator('#field-wfName').fill('conso-graphe');
  await settings.getByTestId('workflow-input-add').click();
  await settings.locator('[id="field-input.0.name"]').fill('mois');

  // Un appel HTTP…
  await page.getByTestId('workflow-palette-http').click();
  const panel = page.getByTestId('workflow-step-panel');
  await expect(panel).toContainText('Appel HTTP');
  await panel.locator('#field-url').fill('https://odre.opendatasoft.com/api/regions');
  // … puis un job en éventail sur sa réponse…
  await page.getByTestId('workflow-palette-job').click();
  await choose(panel, page, 'Job', /eco2mix-ingest/u);
  // … puis un agent IA et une approbation, tous deux après le job (fan-out), et un job final (fan-in).
  await page.getByTestId('workflow-palette-agent').click();
  await panel.locator('#field-prompt').fill('Résume la consommation extraite.');
  await page.getByTestId('workflow-palette-approval').click();
  await page.getByTestId('workflow-palette-job').click();
  await choose(panel, page, 'Job', /conso-regionale-daily/u);

  await page.getByTestId('workflow-editor-layout').click();
  await fit(page);
  const edges = page.locator('.react-flow__edge');
  await link(page, 'http-1', 'job-1');
  await expect(edges).toHaveCount(1);
  await link(page, 'job-1', 'agent-1');
  await expect(edges).toHaveCount(2);
  await link(page, 'job-1', 'approval-1');
  await expect(edges).toHaveCount(3);
  await link(page, 'agent-1', 'job-2');
  await expect(edges).toHaveCount(4);
  await link(page, 'approval-1', 'job-2');
  await expect(edges).toHaveCount(5);
  await page.getByTestId('workflow-editor-layout').click();

  // L'éventail de l'étape job-1 cite la sortie de l'étape amont (insertion de référence).
  await page.getByTestId('step-node-job-1').click();
  await expect(panel.locator('#field-name')).toHaveValue('job-1');
  await panel.locator('#field-for_each').fill('{{ steps["http-1"].outputs.body.regions }}');
  await panel.locator('#field-max_parallel').fill('2');
  await expect(panel).toContainText('http-1');

  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await expect(page.locator('.react-flow__edge')).toHaveCount(5);
  await page.getByTestId('step-node-agent-1').click();
  await expect(panel.getByTestId('workflow-step-references')).toContainText('steps["job-1"].outputs');
  await shoot(page, 'workflows-graphe-creation');

  // Onglet JSON : la définition envoyée, liens compris ; retour au graphe.
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json');
  await expect(json.locator('textarea')).toHaveValue(/"depends": \[\s+"agent-1",\s+"approval-1"\s+\]/u);
  await json.getByTestId('workflow-editor-json-apply').click();
  await expect(page.getByTestId('workflow-editor-canvas')).toBeVisible();

  await page.getByTestId('workflow-editor-save').click();
  await page.waitForURL((url) => /\/workflows\/wf_[a-z0-9]+$/u.test(url.pathname));
  await expect(page.getByTestId('workflow-detail')).toContainText('conso-graphe');
  expect(errors).toEqual([]);
});

test('éditeur de graphe : modifier un workflow existant, problème signalé puis corrigé', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet`);
  await page.getByTestId('workflow-edit-graph').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complet/editor'));
  await expect(page.locator('.react-flow__node')).toHaveCount(7);
  await expect(page.locator('.react-flow__edge')).toHaveCount(7);
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });

  // Un gabarit qui cite une étape qui n'est pas en amont : signalé sur le nœud et dans la liste.
  await page.getByTestId('step-node-resume-ia').click();
  const panel = page.getByTestId('workflow-step-panel');
  await panel.locator('#field-prompt').fill('Résume {{ steps.publier.outputs }}');
  await expect(page.getByTestId('workflow-editor-problems')).toContainText('n’est pas une étape en amont');
  await expect(page.getByTestId('step-node-resume-ia')).toContainText('1');
  await shoot(page, 'workflows-graphe-edition-probleme');

  await panel.locator('#field-prompt').fill('Résume ');
  await panel.getByRole('button', { name: '{{ steps.extraire.outputs }}' }).click();
  await expect(panel.locator('#field-prompt')).toHaveValue('Résume {{ steps.extraire.outputs }}');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await page.getByTestId('workflow-editor-save').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complet'));
  expect(errors).toEqual([]);
});

test('lancer avec paramètres : formulaire généré depuis les inputs déclarés', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet`);
  await page.getByTestId('workflow-run-now').click();
  const dialog = page.getByTestId('workflow-launch-dialog');
  await expect(dialog).toBeVisible();
  await expect(dialog).toContainText('mois');
  await expect(dialog).toContainText('seuil_lignes');
  await dialog.getByTestId('workflow-launch-form-submit').click();
  await expect(dialog.locator('[id="field-param:mois-error"]')).toBeVisible();
  await dialog.locator('[id="field-param:mois"]').fill('2026-10-01');
  await dialog.locator('[id="field-param:seuil_lignes"]').fill('dix');
  await dialog.getByTestId('workflow-launch-form-submit').click();
  await expect(dialog.locator('[id="field-param:seuil_lignes-error"]')).toBeVisible();
  await dialog.locator('[id="field-param:seuil_lignes"]').fill('500');
  await shoot(page, 'workflows-lancer-parametres');
  await dialog.getByTestId('workflow-launch-form-submit').click();
  await page.waitForURL((url) => /\/workflows\/wf_conso_complet\/runs\/wfr_/u.test(url.pathname));
  expect(errors).toEqual([]);
});

test('run : graphe par statut, éventail, sorties, approbation décidée', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet/runs/wfr_complet_3`);
  const graph = page.getByTestId('workflow-run-graph');
  await expect(graph).toBeVisible();
  await expect(graph.getByTestId('step-node-lister-regions')).toHaveAttribute('data-status', 'succeeded');
  await expect(graph.getByTestId('step-node-extraire')).toHaveAttribute('data-status', 'succeeded');
  await expect(graph.getByTestId('step-node-attendre-meteo')).toHaveAttribute('data-status', 'running');
  await expect(graph.getByTestId('step-node-validation')).toHaveAttribute('data-status', 'running');
  await expect(graph.getByTestId('step-node-publier')).toHaveAttribute('data-status', 'queued');
  await expect(graph.getByTestId('step-node-extraire')).toContainText('3 éléments');

  // L'approbation en attente est choisie d'office : sa progression est affichée.
  const details = page.getByTestId('workflow-run-step-details');
  await expect(details).toContainText('waiting for approval');

  // L'éventail : trois éléments, dont un repris ; sorties de l'étape dépliées.
  await graph.getByTestId('step-node-extraire').click();
  await expect(details.getByTestId('workflow-run-items').locator(':scope > details')).toHaveCount(3);
  await expect(details.getByTestId('workflow-run-outputs').first()).toContainText('Bretagne');
  await details.getByTestId('workflow-run-items').locator(':scope > details > summary').nth(1).click();
  await expect(details).toContainText('OOMKilled');
  await shoot(page, 'workflows-run-graphe');

  // Approuver, avec un commentaire : le run reprend, l'étape suivante démarre.
  await page.getByTestId('workflow-approve-validation').click();
  const decision = page.getByTestId('workflow-decision-dialog');
  await decision.locator('#field-comment').fill('Chiffres conformes au bilan RTE.');
  await shoot(page, 'workflows-run-approbation');
  await decision.getByTestId('workflow-decision-form-submit').click();
  await expect(page.getByTestId('workflow-run-approvals')).toHaveCount(0);
  await expect(graph.getByTestId('step-node-validation')).toHaveAttribute('data-status', 'succeeded');
  await expect(graph.getByTestId('step-node-publier')).toHaveAttribute('data-status', 'pending');
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('historique : révisions, graphe et JSON d’une révision, restauration confirmée', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet`);
  await page.getByRole('tab', { name: 'Historique' }).click();
  const revisions = page.getByTestId('workflow-revisions');
  await expect(revisions.locator('tbody tr')).toHaveCount(3);
  await expect(revisions.locator('tbody tr').first()).toContainText('#3');
  await expect(revisions.getByTestId('workflow-revision-current')).toHaveCount(1);

  // La première révision : trois étapes, en graphe puis en JSON.
  await page.getByTestId('workflow-revision-view-1').click();
  const revision = page.getByTestId('workflow-revision');
  await expect(revision).toContainText('Révision 1');
  await expect(revision.getByTestId('workflow-revision-graph').locator('.react-flow__node')).toHaveCount(3);
  await expect(revision.getByTestId('workflow-revision-diff')).toContainText('modifications à restaurer');
  await revision.scrollIntoViewIfNeeded();
  await shoot(page, 'workflows-historique-revision');
  await revision.getByTestId('workflow-revision-tab-json').click();
  await expect(revision.getByTestId('workflow-revision-json')).toContainText('"lister-regions"');

  // Restaurer : confirmation, puis une 4ᵉ révision qui porte les trois étapes.
  await revision.getByTestId('workflow-revision-restore').click();
  const confirm = page.getByTestId('workflow-revision-confirm');
  await expect(confirm).toContainText('Restaurer la révision 1');
  await shoot(page, 'workflows-historique-restaurer');
  await confirm.getByTestId('workflow-revision-confirm-confirm').click();
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await expect(revisions.locator('tbody tr')).toHaveCount(4);
  await expect(revisions.locator('tbody tr').first()).toContainText('#4');
  await expect(revisions.locator('tbody tr').first()).toContainText('3 étapes');
  await expect(page.getByTestId('workflow-revision')).toHaveCount(0);
  // La plus ancienne est désormais identique à la définition courante : rien à restaurer.
  await page.getByTestId('workflow-revision-view-1').click();
  await expect(page.getByTestId('workflow-revision-diff')).toContainText('Identique');
  await expect(page.getByTestId('workflow-revision-restore')).toBeDisabled();
  expect(errors).toEqual([]);
});

test('réglages dans l’éditeur : planification, notification signée, SLA, modèle, quatre yeux', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet`);
  await page.getByTestId('workflow-edit-graph').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complet/editor'));
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  const settings = page.getByTestId('workflow-settings-panel');

  // Planification : cron, son infrastructure ; un cron invalide est signalé.
  await choose(settings, page, 'Déclenchement', 'Planifié (cron)');
  await settings.locator('#field-cronExpression').fill('0 25 * * *');
  await expect(page.getByTestId('workflow-editor-invalid')).toBeVisible();
  await settings.locator('#field-cronExpression').fill('0 6 * * 1-5');
  // La seule infrastructure utilisable du locataire est choisie d'office (décision du 2026-11-05).
  const infrastructure = settings.getByRole('combobox', { name: 'Infrastructure des runs planifiés' });
  await expect(infrastructure).toContainText('graal-run');
  await choose(settings, page, 'Échéances manquées', 'Les ignorer');

  // Une notification webhook à l'échec, et le SLA.
  await settings.getByTestId('workflow-notification-add').click();
  const dialog = page.getByTestId('workflow-notification-dialog');
  await dialog.locator('#field-url').fill('https://hooks.energie.example/graal');
  await dialog.getByTestId('workflow-notification-form-submit').click();
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await expect(settings.getByTestId('workflow-notification')).toHaveCount(1);
  await settings.locator('#field-slaMaxAge').fill('93600');
  await settings.locator('#field-slaSlowFactor').fill('3');
  await settings.locator('#field-slaTimeoutFraction').fill('1.5');
  await expect(page.getByTestId('workflow-editor-problems')).toContainText('plus de 0, au plus 1');
  await settings.locator('#field-slaTimeoutFraction').fill('0.9');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await settings.getByTestId('workflow-settings-schedule').scrollIntoViewIfNeeded();
  await shoot(page, 'workflows-graphe-reglages');

  // L'agent IA prend un modèle de la passerelle ; l'approbation exige quatre yeux.
  await page.getByTestId('step-node-resume-ia').click();
  const panel = page.getByTestId('workflow-step-panel');
  await choose(panel, page, 'Modèle', 'mistral-small · chat');
  await page.getByTestId('step-node-validation').click();
  await panel.locator('#field-forbid_self_approval').click();
  await expect(panel.locator('#field-forbid_self_approval')).toHaveAttribute('aria-checked', 'true');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  await shoot(page, 'workflows-graphe-quatre-yeux');
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json').locator('textarea');
  await expect(json).toHaveValue(/"model": "mistral-small"/u);
  await expect(json).toHaveValue(/"forbid_self_approval": true/u);
  await expect(json).toHaveValue(/"cron_expression": "0 6 \* \* 1-5"/u);
  await page.getByTestId('workflow-editor-tab-graph').click();

  // Enregistrer : le secret du webhook nouveau est montré une fois, puis le détail.
  await page.getByTestId('workflow-editor-save').click();
  const secret = page.getByTestId('alert-secret-dialog');
  await expect(secret.getByTestId('alert-secret-value')).toHaveText(/^[0-9a-f]{64}$/u);
  await secret.getByTestId('alert-secret-done').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_complet'));
  await expect(page.getByTestId('workflow-schedule')).toContainText('0 6 * * 1-5');
  await page.getByRole('tab', { name: 'Historique' }).click();
  await expect(page.getByTestId('workflow-revisions').locator('tbody tr')).toHaveCount(4);

  // Quatre yeux : le lanceur du run ne peut pas approuver l'étape.
  await page.getByRole('tab', { name: 'Runs' }).click();
  await page.getByTestId('workflow-runs').getByText('#3', { exact: true }).click();
  await page.waitForURL((url) => url.pathname.endsWith('/runs/wfr_complet_3'));
  await page.getByTestId('workflow-approve-validation').click();
  await page.getByTestId('workflow-decision-dialog').getByTestId('workflow-decision-form-submit').click();
  await expect(page.getByText('Décision refusée')).toBeVisible();
  await expect(page.getByTestId('workflow-run-approvals')).toBeVisible();
  // La console journalise le 403 de la décision refusée (« Failed to load resource ») : seul écart permis.
  expect(errors.filter((error) => !/status of 403/u.test(error))).toEqual([]);
});

test('cron sans infrastructure, plusieurs utilisables : rien d’office, le message mène au champ', async ({
  page,
}) => {
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.infrastructures', 'several'));
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_complet/editor`);
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  const settings = page.getByTestId('workflow-settings-panel');
  await choose(settings, page, 'Déclenchement', 'Planifié (cron)');
  await settings.locator('#field-cronExpression').fill('0 6 * * 1-5');
  await expect(page.getByTestId('workflow-editor-problems')).toContainText('lance ses runs seul');
  await page.getByTestId('workflow-editor-problem-setting').first().click();
  await expect(settings.locator('#field-infrastructureId')).toBeFocused();
  await choose(settings, page, 'Infrastructure des runs planifiés', 'graal-run-2');
  await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
  expect(errors).toEqual([]);
});

test('« Nouveau workflow » : l’éditeur depuis la vue d’ensemble, choix du projet hors projet', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/workflows/editor`);
  const picker = page.getByTestId('workflow-project-picker');
  await expect(picker).toBeVisible();
  await shoot(page, 'workflows-nouveau-choix-projet');
  await picker.getByTestId('workflow-project-prj_conso').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/editor`);
  await expect(page.getByTestId('workflow-editor')).toBeVisible();

  await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Vue d’ensemble' }).click();
  await page.waitForURL((url) => url.pathname === PROJECT);
  await expect(page.getByTestId('overview-workflow-wizard')).toBeVisible();
  await page.getByTestId('overview-new-workflow').click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/workflows/editor`);
  await expect(page.getByTestId('workflow-editor')).toBeVisible();
  expect(errors).toEqual([]);
});

test.describe('mode clair', () => {
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => {
      localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: 'light' }));
    });
  });

  test('éditeur et run en mode clair', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${PROJECT}/workflows/wf_conso_complet/editor`);
    await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
    await expect(page.getByTestId('workflow-editor-valid')).toBeVisible({ timeout: 10_000 });
    await page.getByTestId('step-node-validation').click();
    await shoot(page, 'workflows-graphe-edition-clair');

    await page.goto(`${PROJECT}/workflows/wf_conso_complet/runs/wfr_complet_3`);
    const graph = page.getByTestId('workflow-run-graph');
    await expect(graph.getByTestId('step-node-validation')).toHaveAttribute('data-status', 'running');
    await expect(page.locator('html')).toHaveAttribute('data-mode', 'light');
    await shoot(page, 'workflows-run-graphe-clair');
    expect(errors).toEqual([]);
  });
});
