// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the three panels served by graal-api on 2026-10-06 and wired into the console:
 *   - social panel (#52): a project's activity feed (reactions, comments, cursor), "Follow"
 *     a project, a job, a workflow; switched-off panel (501) says "unavailable", without red;
 *   - workspaces (#55): attachment project at creation and in definition,
 *     "Start" / "Stop" with state feedback;
 *   - template gallery (#54): "Start from a template", versions and parameters, rendering opened
 *     in the editor, "Check"; a member without `/lowcode/execute` neither renders nor verifies.
 *
 * Repository definition of done: every route renders **without a single console error** and leaves
 * a capture in `docs/design/routes/`. Everything goes through MSW (`social-handlers.ts`,
 * `workloads-handlers.ts`, `lowcode-handlers.ts`). The mock state lives in the page: after a gesture
 * that changes it, we navigate back through the application, never with `page.goto`.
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

/** No console error; only the expected failed resources (an intended 403 or 501). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('panel social', () => {
  test('project activity: feed, reactions, comments (author only), next page', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/activity`);
    const feed = page.getByTestId('project-feed');
    await expect(feed).toBeVisible();
    await expect(page.getByTestId('project-activity-summary')).toContainText('Contributions');
    // The sentence: the author, the translated verb, the target as a link to its screen, the run.
    const first = page.getByTestId('activity-act-0001');
    await expect(first).toContainText('Camille Martin');
    await expect(first).toContainText('a lancé le job');
    await expect(first.getByRole('link', { name: 'conso-regionale-daily', exact: true })).toHaveAttribute(
      'href',
      `${PROJECT}/jobs/job_8f2c`,
    );
    // Reactions: two "Celebrate" already set; I set one, then remove it.
    const celebrate = page.getByTestId('activity-act-0001-react-celebrate');
    await expect(celebrate).toHaveAttribute('aria-pressed', 'false');
    await expect(celebrate).toContainText('2');
    await celebrate.click();
    await expect(celebrate).toHaveAttribute('aria-pressed', 'true');
    await expect(celebrate).toContainText('3');
    // One reaction per user: choosing another one REPLACES mine.
    await page.getByTestId('activity-act-0001-react-like').click();
    await expect(page.getByTestId('activity-act-0001-react-like')).toHaveAttribute('aria-pressed', 'true');
    await expect(celebrate).toHaveAttribute('aria-pressed', 'false');
    await expect(celebrate).toContainText('2');
    // Comments: Yanis's has neither "modifier" nor "delete"; mine does.
    await page.getByTestId('activity-act-0001-comments-toggle').click();
    await expect(page.getByTestId('comment-cmt-0001')).toContainText('five minutes');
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
    // A new comment, and the form starts empty again.
    const form = page.getByTestId('activity-act-0001-comment-form');
    await form.locator('#field-comment').fill('Je relance ce soir avec les données de septembre.');
    await page.getByTestId('activity-act-0001-comment-form-submit').click();
    await expect(page.getByTestId('activity-act-0001-comments')).toContainText('données de septembre');
    await expect(form.locator('#field-comment')).toHaveValue('');
    await shoot(page, 'social-activity-project');
    // `X-Cursor` cursor: the next page is appended to the feed.
    const before = await feed.locator('li[data-verb]').count();
    await page.getByTestId('project-feed-more').click();
    await expect(page.getByTestId('activity-act-9999')).toBeVisible();
    expect(await feed.locator('li[data-verb]').count()).toBeGreaterThan(before);
    await expect(page.getByTestId('project-feed-more')).toHaveCount(0);
    clean(watch);
  });

  test('follow: the project from the overview, a job, a workflow', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    // Camille follows their project (the creator follows, as in the backend): "Follow", two followers.
    const project = page.getByTestId('project-follow');
    await expect(project).toHaveAttribute('data-following', 'true');
    await expect(page.getByTestId('project-followers-count')).toHaveText('2');
    await project.click();
    await expect(project).toHaveAttribute('data-following', 'false');
    await expect(page.getByTestId('project-followers-count')).toHaveText('1');
    await expect(page.getByText(/Vous ne suivez plus/u)).toBeVisible();
    await project.click();
    await expect(project).toHaveAttribute('data-following', 'true');
    // "Activity" leads to the feed, where the subscription was recorded.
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
    await shoot(page, 'social-follow-job');

    await page.goto(`${PROJECT}/workflows/wf_conso_daily`);
    const workflow = page.getByTestId('workflow-follow');
    await expect(workflow).toHaveAttribute('data-following', 'false');
    await workflow.click();
    await expect(workflow).toHaveAttribute('data-following', 'true');
    clean(watch);
  });

  test('profile: “Mon fil” (my actions and what I follow) and “Subscriptions”, from the user menu', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    await page.getByRole('button', { name: 'Menu utilisateur' }).click();
    await page.getByTestId('user-menu-profile').click();
    await atPath(page, `/${TENANT}/me`);
    const feed = page.getByTestId('profile-feed');
    // My gestures (Camille launched the job) AND the activity of the project I follow (Yanis modified the job).
    await expect(feed.getByTestId('activity-act-0001')).toBeVisible();
    await expect(feed.getByTestId('activity-act-0002')).toContainText('Yanis Benali');
    await shoot(page, 'profile-feed');
    await page.getByTestId('tab-following').click();
    const list = page.getByTestId('following-list');
    await expect(list).toContainText('conso-energie');
    await expect(list.getByRole('link', { name: 'conso-energie' })).toHaveAttribute('href', PROJECT);
    await shoot(page, 'profile-subscriptions');
    // Unfollow: the list empties (the pattern's empty state), the toast says so.
    await page.getByTestId('following-unfollow-prj_conso').click();
    await expect(page.getByText('Abonnement retiré.')).toBeVisible();
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    // "Following" from the menu opens the tab directly.
    await page.getByRole('button', { name: 'Menu utilisateur' }).click();
    await page.getByTestId('user-menu-following').click();
    await expect(page).toHaveURL(/\/me\?tab=following$/u);
    clean(watch);
  });

  test('panel cut off (501): “fonction indisponible”, without red, inert button that says why', async ({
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
    await shoot(page, 'social-unavailable');
    // The intended 501s appear as failed browser resources, nothing else.
    clean(watch, [/status of 501/u]);
  });
});

test.describe('workspaces', () => {
  test('stop then start: state feedback; parent project displayed', async ({ page }) => {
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
    // Stopped: "Open" is inert, "Start" takes the place of "Stop".
    await page.getByTestId('workspace-start-wks-jupyter-conso').click();
    await expect(page.getByText(/démarrage demandé/u)).toBeVisible();
    await expect(page.getByTestId('workspace-detail').locator('[data-status]').first()).toHaveAttribute(
      'data-status',
      'starting',
    );
    await expect(page.getByTestId('workspace-start-wks-jupyter-conso')).toHaveCount(0);
    await shoot(page, 'space-start-stop');
    // The list: Project column, and the two per-row gestures.
    await page.goto(`/${TENANT}/workspaces`);
    await expect(page.getByTestId('workspaces-list')).toContainText('conso-energie');
    await expect(page.getByTestId('workspace-stop-wks-jupyter-conso')).toBeVisible();
    await expect(page.getByTestId('workspace-start-wks-vscode-pipelines')).toBeVisible();
    clean(watch);
  });

  test('create a workspace attached to the project, then detach it in definition', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/workspaces/new?type=vscode`);
    await page.locator('#field-name').fill('vscode-conso');
    await choose(page, 'project', 'conso-energie');
    await shoot(page, 'space-project-creation');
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

test.describe('templates low-code', () => {
  test('start from a template: gallery, versions, render opened in the editor, then “Vérifier”', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/editor`);
    await page.getByTestId('graphs-from-template').click();
    await atPath(page, `/${TENANT}/editor/templates`);
    const list = page.getByTestId('templates-list');
    await expect(list).toContainText('filter-parquet-s3');
    await expect(list).toContainText('average-per-group-s3');
    await shoot(page, 'templates-gallery');
    await list
      .getByRole('row', { name: /average-per-group-s3/u })
      .getByRole('link')
      .first()
      .click();
    await atPath(page, `/${TENANT}/editor/templates/average-per-group-s3`);
    // Two versions; the newest by default, 6 parameters described, fields prefilled from the examples.
    await expect(page.getByTestId('template-version-1.0.0')).toHaveAttribute('data-state', 'on');
    await expect(page.getByTestId('template-parameters')).toContainText('6 paramètres');
    await expect(page.locator('#field-p_measure_column')).toHaveValue('consommation');
    await page.getByTestId('template-version-0.9.0').click();
    await expect(page.getByTestId('template-version-0.9.0')).toHaveAttribute('data-state', 'on');
    await page.getByTestId('template-version-1.0.0').click();
    await page.locator('#field-graphName').fill('average-conso');
    await shoot(page, 'template-detail');
    await page.getByTestId('template-form-submit').click();
    await atPath(page, /\/editor\/gph_/u);
    await expect(page.getByText(/créé depuis le gabarit/u).first()).toBeVisible();
    // The rendered DAG is on the canvas: read → mean → write, and it passes the local check.
    await expect(page.getByTestId('editor-canvas').locator('.react-flow__node')).toHaveCount(3);
    await expect(page.getByTestId('editor-valid')).toBeVisible();
    await page.getByTestId('editor-verify').click();
    const dialog = page.getByTestId('editor-verify-dialog');
    await expect(dialog).toContainText('Le moteur accepte ce DAG');
    await expect(page.getByTestId('editor-verify-frameworks')).toContainText('pyspark');
    await expect(page.getByTestId('editor-verify-schemas')).toContainText('mean_consommation:double');
    await shoot(page, 'editor-verify');
    clean(watch);
  });

  test('member without /lowcode/execute: sees the gallery and parameters, neither renders nor verifies', async ({
    page,
  }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/templates/filter-parquet-s3`);
    await expect(page.getByTestId('template-parameters')).toContainText('output_path');
    await expect(page.getByTestId('template-detail').getByTestId('resource-state-forbidden')).toBeVisible();
    await expect(page.getByTestId('template-form-submit')).toHaveCount(0);
    await expect(page.getByText(/You need at one/u)).toHaveCount(0);
    await shoot(page, 'template-without-rights');
    await page.goto(`/${TENANT}/editor/gph_conso`);
    await expect(page.getByTestId('editor-verify')).toBeDisabled();
    clean(watch);
  });
});
