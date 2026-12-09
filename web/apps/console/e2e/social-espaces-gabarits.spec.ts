// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des trois volets servis par graal-api le 2026-10-06 et branchés dans la console :
 *   - volet social (#52) : fil d'activité d'un projet (réactions, commentaires, curseur), « Suivre »
 *     un projet, un job, un workflow ; volet coupé (501) dit « indisponible », sans rouge ;
 *   - espaces de travail (#55) : projet de rattachement à la création et en définition,
 *     « Démarrer » / « Arrêter » avec retour d'état ;
 *   - galerie de gabarits (#54) : « Partir d'un gabarit », versions et paramètres, rendu ouvert
 *     dans l'éditeur, « Vérifier » ; un membre sans `/lowcode/execute` ne rend ni ne vérifie.
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console** et laisse
 * une capture dans `docs/design/routes/`. Tout passe par MSW (`social-handlers.ts`,
 * `workloads-handlers.ts`, `lowcode-handlers.ts`). L'état du mock vit dans la page : après un geste
 * qui le modifie, on revient par l'application, jamais par `page.goto`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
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
  await page.mouse.move(1439, 899);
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

const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

/** Aucune erreur de console ; les ressources en échec attendues seulement (un 403 ou 501 voulu). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('volet social', () => {
  test('activité du projet : fil, réactions, commentaires (auteur seul), page suivante', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/activity`);
    const feed = page.getByTestId('project-feed');
    await expect(feed).toBeVisible();
    await expect(page.getByTestId('project-activity-summary')).toContainText('Contributions');
    // La phrase : l'auteur, le verbe traduit, la cible en lien vers son écran, le run.
    const first = page.getByTestId('activity-act-0001');
    await expect(first).toContainText('Camille Martin');
    await expect(first).toContainText('a lancé le job');
    await expect(first.getByRole('link', { name: 'conso-regionale-daily', exact: true })).toHaveAttribute(
      'href',
      `${PROJECT}/jobs/job_8f2c`,
    );
    // Réactions : deux « Bravo » déjà posés ; j'en pose un, puis je le retire.
    const celebrate = page.getByTestId('activity-act-0001-react-celebrate');
    await expect(celebrate).toHaveAttribute('aria-pressed', 'false');
    await expect(celebrate).toContainText('2');
    await celebrate.click();
    await expect(celebrate).toHaveAttribute('aria-pressed', 'true');
    await expect(celebrate).toContainText('3');
    // Une réaction par utilisateur : en choisir une autre REMPLACE la mienne.
    await page.getByTestId('activity-act-0001-react-like').click();
    await expect(page.getByTestId('activity-act-0001-react-like')).toHaveAttribute('aria-pressed', 'true');
    await expect(celebrate).toHaveAttribute('aria-pressed', 'false');
    await expect(celebrate).toContainText('2');
    // Commentaires : celui de Yanis n'a ni « modifier » ni « supprimer » ; le mien, si.
    await page.getByTestId('activity-act-0001-comments-toggle').click();
    await expect(page.getByTestId('comment-cmt-0001')).toContainText('cinq minutes');
    await expect(page.getByTestId('comment-cmt-0001-edit')).toHaveCount(0);
    await expect(page.getByTestId('comment-cmt-0002-edit')).toBeVisible();
    await page.getByTestId('comment-cmt-0002-edit').click();
    await page
      .getByTestId('comment-cmt-0002-form')
      .locator('#field-commentEdit')
      .fill('Merci : le partitionnement par région, surtout.');
    await page.getByTestId('comment-cmt-0002-form-submit').click();
    await expect(page.getByTestId('comment-cmt-0002')).toContainText('surtout');
    await expect(page.getByTestId('comment-cmt-0002')).toContainText('(modifié)');
    // Un nouveau commentaire, et le formulaire repart vide.
    const form = page.getByTestId('activity-act-0001-comment-form');
    await form.locator('#field-comment').fill('Je relance ce soir avec les données de septembre.');
    await page.getByTestId('activity-act-0001-comment-form-submit').click();
    await expect(page.getByTestId('activity-act-0001-comments')).toContainText('données de septembre');
    await expect(form.locator('#field-comment')).toHaveValue('');
    await shoot(page, 'social-activite-projet');
    // Curseur `X-Cursor` : la page suivante s'ajoute au fil.
    const before = await feed.locator('li[data-verb]').count();
    await page.getByTestId('project-feed-more').click();
    await expect(page.getByTestId('activity-act-9999')).toBeVisible();
    expect(await feed.locator('li[data-verb]').count()).toBeGreaterThan(before);
    await expect(page.getByTestId('project-feed-more')).toHaveCount(0);
    clean(watch);
  });

  test('suivre : le projet depuis la vue d’ensemble, un job, un workflow', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    // Camille suit son projet (le créateur suit, comme au backend) : « Suivi », deux abonnés.
    const project = page.getByTestId('project-follow');
    await expect(project).toHaveAttribute('data-following', 'true');
    await expect(page.getByTestId('project-followers-count')).toHaveText('2');
    await project.click();
    await expect(project).toHaveAttribute('data-following', 'false');
    await expect(page.getByTestId('project-followers-count')).toHaveText('1');
    await expect(page.getByText(/Vous ne suivez plus/u)).toBeVisible();
    await project.click();
    await expect(project).toHaveAttribute('data-following', 'true');
    // « Activité » mène au fil, où l'abonnement s'est inscrit.
    await page.getByTestId('overview-activity').click();
    await atPath(page, `${PROJECT}/activity`);
    await expect(
      page.getByTestId('project-feed').locator('li[data-verb="projectfollow"]').first(),
    ).toContainText('suit le projet');

    await page.goto(`${PROJECT}/jobs/job_8f2c`);
    const job = page.getByTestId('job-follow');
    await expect(job).toHaveAttribute('data-following', 'false');
    await job.click();
    await expect(job).toHaveAttribute('data-following', 'true');
    await expect(page.getByTestId('job-followers-count')).toHaveText('2');
    await shoot(page, 'social-suivre-job');

    await page.goto(`${PROJECT}/workflows/wf_conso_daily`);
    const workflow = page.getByTestId('workflow-follow');
    await expect(workflow).toHaveAttribute('data-following', 'false');
    await workflow.click();
    await expect(workflow).toHaveAttribute('data-following', 'true');
    clean(watch);
  });

  test('profil : « Mon fil » (mes gestes et ce que je suis) et « Abonnements », depuis le menu utilisateur', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    await page.getByRole('button', { name: 'Menu utilisateur' }).click();
    await page.getByTestId('user-menu-profile').click();
    await atPath(page, `/${TENANT}/me`);
    const feed = page.getByTestId('profile-feed');
    // Mes gestes (Camille a lancé le job) ET l'activité du projet que je suis (Yanis a modifié le job).
    await expect(feed.getByTestId('activity-act-0001')).toBeVisible();
    await expect(feed.getByTestId('activity-act-0002')).toContainText('Yanis Benali');
    await shoot(page, 'profil-fil');
    await page.getByTestId('tab-following').click();
    const list = page.getByTestId('following-list');
    await expect(list).toContainText('conso-energie');
    await expect(list.getByRole('link', { name: 'conso-energie' })).toHaveAttribute('href', PROJECT);
    await shoot(page, 'profil-abonnements');
    // Ne plus suivre : la liste se vide (état vide du pattern), le toast le dit.
    await page.getByTestId('following-unfollow-prj_conso').click();
    await expect(page.getByText('Abonnement retiré.')).toBeVisible();
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    // « Abonnements » du menu ouvre directement l'onglet.
    await page.getByRole('button', { name: 'Menu utilisateur' }).click();
    await page.getByTestId('user-menu-following').click();
    await expect(page).toHaveURL(/\/me\?tab=following$/u);
    clean(watch);
  });

  test('volet coupé (501) : « fonction indisponible », sans rouge, bouton inerte qui dit pourquoi', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.social-off', '1'));
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/activity`);
    await expect(page.getByTestId('resource-state-unavailable')).toBeVisible();
    await expect(page.getByTestId('resource-state-unavailable')).toContainText('pas activé');
    await expect(page.getByTestId('resource-state-error')).toHaveCount(0);
    await expect(page.getByTestId('project-follow')).toBeDisabled();
    await expect(page.getByTestId('project-follow-unavailable')).toBeVisible();
    await shoot(page, 'social-indisponible');
    // Les 501 voulus apparaissent comme ressources en échec du navigateur, rien d'autre.
    clean(watch, [/status of 501/u]);
  });
});

test.describe('espaces de travail', () => {
  test('arrêter puis démarrer : retour d’état ; projet de rattachement affiché', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/workspaces/wks-jupyter-conso`);
    await expect(page.getByTestId('workspace-project')).toContainText('conso-energie');
    await expect(page.getByTestId('workspace-detail').locator('[data-status]').first()).toHaveAttribute(
      'data-status',
      'running',
    );
    await page.getByTestId('workspace-stop-wks-jupyter-conso').click();
    await expect(page.getByText(/arrêt demandé/u)).toBeVisible();
    await expect(page.getByTestId('workspace-detail').locator('[data-status]').first()).toHaveAttribute(
      'data-status',
      'stopped',
    );
    // Arrêté : « Ouvrir » est inerte, « Démarrer » prend la place d'« Arrêter ».
    await page.getByTestId('workspace-start-wks-jupyter-conso').click();
    await expect(page.getByText(/démarrage demandé/u)).toBeVisible();
    await expect(page.getByTestId('workspace-detail').locator('[data-status]').first()).toHaveAttribute(
      'data-status',
      'starting',
    );
    await expect(page.getByTestId('workspace-start-wks-jupyter-conso')).toHaveCount(0);
    await shoot(page, 'espace-demarrer-arreter');
    // La liste : colonne Projet, et les deux gestes par ligne.
    await page.goto(`/${TENANT}/workspaces`);
    await expect(page.getByTestId('workspaces-list')).toContainText('conso-energie');
    await expect(page.getByTestId('workspace-stop-wks-jupyter-conso')).toBeVisible();
    await expect(page.getByTestId('workspace-start-wks-vscode-pipelines')).toBeVisible();
    clean(watch);
  });

  test('créer un espace rattaché au projet, puis le détacher en définition', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/workspaces/new?type=vscode`);
    await page.locator('#field-name').fill('vscode-conso');
    await choose(page, 'project', 'conso-energie');
    await shoot(page, 'espace-projet-creation');
    await page.getByTestId('workspace-form-submit').click();
    await atPath(page, /\/workspaces\/wks-vscode-conso-/u);
    await expect(page.getByTestId('workspace-project')).toContainText('conso-energie');
    await page.getByTestId('tab-definition').click();
    await choose(page, 'project', 'Aucun projet');
    await page.getByTestId('workspace-definition-submit').click();
    await expect(page.getByText('Modifications enregistrées.')).toBeVisible();
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('workspace-project')).toContainText('Aucun projet');
    clean(watch);
  });
});

test.describe('gabarits low-code', () => {
  test('partir d’un gabarit : galerie, versions, rendu ouvert dans l’éditeur, puis « Vérifier »', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/editor`);
    await page.getByTestId('graphs-from-template').click();
    await atPath(page, `/${TENANT}/editor/templates`);
    const list = page.getByTestId('templates-list');
    await expect(list).toContainText('filtrer-parquet-s3');
    await expect(list).toContainText('moyenne-par-groupe-s3');
    await shoot(page, 'gabarits-galerie');
    await list
      .getByRole('row', { name: /moyenne-par-groupe-s3/u })
      .getByRole('link')
      .first()
      .click();
    await atPath(page, `/${TENANT}/editor/templates/moyenne-par-groupe-s3`);
    // Deux versions ; la plus récente d'office, 6 paramètres décrits, champs préremplis des exemples.
    await expect(page.getByTestId('template-version-1.0.0')).toHaveAttribute('data-state', 'on');
    await expect(page.getByTestId('template-parameters')).toContainText('6 paramètres');
    await expect(page.locator('#field-p_measure_column')).toHaveValue('consommation');
    await page.getByTestId('template-version-0.9.0').click();
    await expect(page.getByTestId('template-version-0.9.0')).toHaveAttribute('data-state', 'on');
    await page.getByTestId('template-version-1.0.0').click();
    await page.locator('#field-graphName').fill('moyenne-conso');
    await shoot(page, 'gabarit-detail');
    await page.getByTestId('template-form-submit').click();
    await atPath(page, /\/editor\/gph_/u);
    await expect(page.getByText(/créé depuis le gabarit/u).first()).toBeVisible();
    // Le DAG rendu est sur le canevas : lecture → moyenne → écriture, et il passe la vérification locale.
    await expect(page.getByTestId('editor-canvas').locator('.react-flow__node')).toHaveCount(3);
    await expect(page.getByTestId('editor-valid')).toBeVisible();
    await page.getByTestId('editor-verify').click();
    const dialog = page.getByTestId('editor-verify-dialog');
    await expect(dialog).toContainText('Le moteur accepte ce DAG');
    await expect(page.getByTestId('editor-verify-frameworks')).toContainText('pyspark');
    await expect(page.getByTestId('editor-verify-schemas')).toContainText('mean_consommation:double');
    await shoot(page, 'editeur-verifier');
    clean(watch);
  });

  test('membre sans /lowcode/execute : voit la galerie et les paramètres, ne rend ni ne vérifie', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.sans-admin', '1'));
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/templates/filtrer-parquet-s3`);
    await expect(page.getByTestId('template-parameters')).toContainText('output_path');
    await expect(page.getByTestId('template-detail').getByTestId('resource-state-forbidden')).toBeVisible();
    await expect(page.getByTestId('template-form-submit')).toHaveCount(0);
    await expect(page.getByText(/You need at one/u)).toHaveCount(0);
    await shoot(page, 'gabarit-sans-droit');
    await page.goto(`/${TENANT}/editor/gph_conso`);
    await expect(page.getByTestId('editor-verify')).toBeDisabled();
    clean(watch);
  });
});
