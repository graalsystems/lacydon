// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';
import {
  accessToken,
  ensureShots,
  LIVE,
  LIVE_TIMEOUT,
  ORIGIN,
  shoot,
  signInLive,
  TENANT,
  watchConsole,
} from './live';

/**
 * Social panel (#52), attached and startable workspaces (#55), low-code templates (#54) on the REAL
 * API. Same foundation as the other live smoke tests (`live.ts`): skipped without `GRAAL_KC_PASSWORD`.
 *
 * Local stack (default, `platform-admin` on `graal-admin`):
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/social-workspaces-templates.spec.ts
 * Deployed platform (dev), a user of the demo tenant:
 *   GRAAL_LIVE_ORIGIN=https://app.dev.graal.systems GRAAL_KC_URL=<dev Keycloak> \
 *   GRAAL_LIVE_TENANT=energie-demo GRAAL_LIVE_REALM=<tenant realm> GRAAL_KC_USER=claire \
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/social-workspaces-templates.spec.ts
 * The password is written nowhere (neither tracked file nor capture).
 *
 * Starting / stopping a workspace requires a cluster: the test only runs if
 * `GRAAL_LIVE_WORKSPACE_ID` designates an EXISTING workspace of the tenant (it puts it back in the state found).
 *
 * Everything the tests create (graph, comment, reaction, subscription) is removed at the end.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');
test.beforeAll(ensureShots);

const WORKSPACE = process.env['GRAAL_LIVE_WORKSPACE_ID'];

/** Direct call to the API, session token: measurements and cleanup. */
async function api(
  page: Page,
  method: 'GET' | 'POST' | 'DELETE',
  path: string,
  accept = 'application/*+json',
) {
  const token = await accessToken(page);
  return page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, 'X-Tenant': TENANT, Accept: accept },
  });
}

async function firstProject(page: Page): Promise<{ id: string; name?: string }> {
  const response = await api(page, 'GET', '/projects');
  expect(response.status()).toBe(200);
  const body = (await response.json()) as { id: string; name?: string }[] | { content?: { id: string }[] };
  const projects = Array.isArray(body) ? body : (body.content ?? []);
  expect(projects.length, 'aucun projet lisible dans le locataire').toBeGreaterThan(0);
  return projects[0]!;
}

test('activity: the project feed, “Suivre” writes an activity, real reaction and comment', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/projects`);
  const project = await firstProject(page);
  const me = (await (await api(page, 'GET', '/me')).json()) as { id: string };
  const followers = (await (await api(page, 'GET', `/projects/${project.id}/followers`)).json()) as {
    id: string;
  }[];
  const wasFollowing = followers.some((follower) => follower.id === me.id);

  await page.goto(`${ORIGIN}/${TENANT}/projects/${project.id}`);
  const follow = page.getByTestId('project-follow');
  await expect(follow).toHaveAttribute('data-following', wasFollowing ? 'true' : 'false', {
    timeout: LIVE_TIMEOUT,
  });
  // Unfollow then follow (or the reverse): the final state is the one found, and a `projectfollow`
  // has just been written by graal-api.
  if (wasFollowing) await follow.click();
  await expect(follow).toHaveAttribute('data-following', 'false', { timeout: LIVE_TIMEOUT });
  await follow.click();
  await expect(follow).toHaveAttribute('data-following', 'true', { timeout: LIVE_TIMEOUT });

  await page.getByTestId('overview-activity').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/projects/${project.id}/activity`);
  const feed = page.getByTestId('project-feed');
  await expect(feed).toBeVisible({ timeout: LIVE_TIMEOUT });
  const item = feed.locator('li[data-verb="projectfollow"]').first();
  await expect(item).toBeVisible({ timeout: LIVE_TIMEOUT });
  const activityId = ((await item.getAttribute('data-testid')) ?? '').replace(/^activity-/u, '');
  expect(activityId).not.toBe('');

  // Reaction: set then removed (one per user in the backend).
  const like = page.getByTestId(`activity-${activityId}-react-like`);
  await like.click();
  await expect(like).toHaveAttribute('aria-pressed', 'true', { timeout: LIVE_TIMEOUT });
  // Comment: written, re-read, then deleted by its author.
  await page.getByTestId(`activity-${activityId}-comments-toggle`).click();
  const text = `smoke live ${Date.now().toString(36)}`;
  await page.getByTestId(`activity-${activityId}-comment-form`).locator('#field-comment').fill(text);
  await page.getByTestId(`activity-${activityId}-comment-form-submit`).click();
  const comments = page.getByTestId(`activity-${activityId}-comments`);
  await expect(comments).toContainText(text, { timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-social-activity');
  await comments.locator('li', { hasText: text }).locator('[data-testid$="-delete"]').click();
  await expect(comments).not.toContainText(text, { timeout: LIVE_TIMEOUT });
  await like.click();
  await expect(like).toHaveAttribute('aria-pressed', 'false', { timeout: LIVE_TIMEOUT });

  // Profile: "My feed" and "Following" (the followed project appears there).
  await page.goto(`${ORIGIN}/${TENANT}/me?tab=following`);
  await expect(page.getByTestId('following-list')).toContainText(project.name ?? project.id, {
    timeout: LIVE_TIMEOUT,
  });
  await shoot(page, 'live-social-subscriptions');

  // Original state.
  if (!wasFollowing) {
    const removed = await api(page, 'DELETE', `/following/projects/${project.id}`);
    expect(removed.status()).toBe(204);
  }
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('workspace: stop then restart, status read back', async ({ page }) => {
  test.skip(!WORKSPACE, 'GRAAL_LIVE_WORKSPACE_ID not set: an existing workspace on a cluster is needed');
  test.setTimeout(6 * 60_000);
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/workspaces/${WORKSPACE}`);
  const status = page.getByTestId('workspace-detail').locator('[data-status]').first();
  await expect(status).toBeVisible({ timeout: LIVE_TIMEOUT });
  const start = page.getByTestId(`workspace-start-${WORKSPACE}`);
  const stop = page.getByTestId(`workspace-stop-${WORKSPACE}`);
  const wasUp = await stop.isVisible();
  if (wasUp) {
    await stop.click();
    await expect(status).toHaveAttribute('data-status', 'stopped', { timeout: 3 * 60_000 });
    await shoot(page, 'live-space-stopped');
    await start.click();
    await expect(status).toHaveAttribute('data-status', /starting|pending|running/u, { timeout: 60_000 });
  } else {
    await start.click();
    await expect(status).toHaveAttribute('data-status', /starting|pending|running/u, { timeout: 60_000 });
    await shoot(page, 'live-space-starting');
    await stop.click();
    await expect(status).toHaveAttribute('data-status', 'stopped', { timeout: 3 * 60_000 });
  }
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('template: gallery, render opened in the editor, “Vérifier” through the real engine', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/editor/templates`);
  const list = page.getByTestId('templates-list');
  await expect(list).toContainText('average-per-group-s3', { timeout: LIVE_TIMEOUT });
  await page.goto(`${ORIGIN}/${TENANT}/editor/templates/average-per-group-s3`);
  await expect(page.getByTestId('template-parameters')).toContainText('measure_column', {
    timeout: LIVE_TIMEOUT,
  });
  const name = `c13-live-template-${Date.now().toString(36)}`;
  await page.locator('#field-graphName').fill(name);
  await page.getByTestId('template-form-submit').click();
  await page.waitForURL(
    (url) => /\/editor\/[^/]+$/u.test(url.pathname) && !url.pathname.endsWith('/templates'),
    {
      timeout: 20_000,
    },
  );
  const graphId = page.url().split('/').pop() ?? '';
  try {
    await expect(page.getByTestId('editor-canvas').locator('.react-flow__node')).toHaveCount(3, {
      timeout: LIVE_TIMEOUT,
    });
    await page.getByTestId('editor-verify').click();
    const dialog = page.getByTestId('editor-verify-dialog');
    await expect(dialog).toContainText('Le moteur accepte ce DAG', { timeout: 30_000 });
    await expect(page.getByTestId('editor-verify-schemas')).toContainText('mean_consommation');
    await shoot(page, 'live-template-verify');
  } finally {
    const removed = await api(page, 'DELETE', `/graphs/${graphId}`);
    test.info().annotations.push({ type: 'delete-graph', description: String(removed.status()) });
  }
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});
