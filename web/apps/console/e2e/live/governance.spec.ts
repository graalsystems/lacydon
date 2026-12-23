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
 * Act 7b on the REAL API: roles, assignments (real revocation: `DELETE /assignments/{id}`),
 * audit (real `GET /auditlogs`), and the "Agent" badge that lights up while the console is
 * open, on a `POST /notifications` sent OUTSIDE the browser (`page.request`, the equivalent of a
 * curl). Nothing is simulated.
 *
 * The revoked assignment is created by the test itself (Job Reader for platform-admin on the
 * trial project): we never revoke an assignment used by the demo.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');
test.beforeAll(ensureShots);

const VND = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

async function api(
  page: Page,
  method: 'GET' | 'POST' | 'DELETE',
  path: string,
  resource: string,
  data?: unknown,
) {
  const token = await accessToken(page);
  const headers: Record<string, string> = {
    Authorization: `Bearer ${token}`,
    'X-Tenant': TENANT,
    Accept: VND(resource),
    ...(data !== undefined ? { 'Content-Type': VND(resource) } : {}),
  };
  const response = await page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers,
    ...(data !== undefined ? { data: JSON.stringify(data) } : {}),
  });
  return response;
}

test('roles: the graal-api system catalog, the Project Owner detail and its holders', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/roles`);

  await expect(page.getByTestId('roles-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  // No frozen count: the seeded catalog grows through Liquibase additions (49 → 50 with
  // "Audit Reader", iam-updates-0.8, R2.4). We check the expected roles, through search.
  for (const role of ['Tenant Administrator', 'Audit Reader']) {
    await page.getByTestId('roles-list-search').fill(role);
    await expect(page.getByRole('link', { name: role, exact: true })).toBeVisible({ timeout: LIVE_TIMEOUT });
  }
  await page.getByTestId('roles-list-search').fill('');
  // platform-admin holds Tenant Administrator (created on 2026-09-25, see J3-13): `GET /permissions`
  // returns `["/*"]` and the button becomes enabled. 15 s and not 5: the `/me` → `/permissions` chain
  // goes after the 400 of `/assignments` and the 3 requests of its fallback (measured: ~6 s).
  await expect(page.getByTestId('resource-list-primary-action')).toBeEnabled({ timeout: 15_000 });
  await shoot(page, 'live-roles');

  await page.getByTestId('roles-list-search').fill('Project Owner');
  await page.getByRole('link', { name: 'Project Owner', exact: true }).click();
  await page.waitForURL(/\/roles\/0000-0000-0000-0004(\?|$)/);
  await expect(page.getByTestId('role-detail')).toContainText('Project Owner', { timeout: LIVE_TIMEOUT });
  // Patterns measured on graal-api: ["/job/*","/project/*"].
  await expect(page.getByTestId('role-permissions')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByTestId('role-permissions')).toContainText('/project/*');
  await shoot(page, 'live-role-detail');

  await page.getByTestId('tab-holders').click();
  await expect(page.getByTestId('role-holders')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByRole('row', { name: /platform-admin|Platform Admin/ }).first()).toBeVisible();
  await shoot(page, 'live-role-holders');

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('assignments: REAL revocation of an assignment created for the test', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/roles/assignments`);
  await expect(page.getByTestId('assignments-list')).toBeVisible({ timeout: LIVE_TIMEOUT });

  const me = (await (await api(page, 'GET', '/me', 'user')).json()) as { id: string };
  const projects = (await (await api(page, 'GET', '/projects', 'project')).json()) as {
    id: string;
    name: string;
  }[];
  const project = projects.find((item) => item.name === 'trial-orchestrator') ?? projects[0];
  expect(project).toBeTruthy();

  // ⚠️ FIRST, SET ASIDE AN IDENTICAL ASSIGNMENT LEFT BY A PREVIOUS RUN.
  // `POST /assignments` has an `on conflict … do nothing`: if the same assignment already exists,
  // the API returns — since the 2026-09-27 fix — the REAL id of the existing row, with
  // its original date. But the console list is sorted by date and paginated at 20: an
  // assignment from the day before is then on page 4, and the row searched further down cannot be found on a
  // screen that has nothing wrong. Measured: this test red with an assignment from 26/09, green in 6.2 s
  // as soon as it was removed.
  //
  // Before the fix, this pitfall was HIDDEN: the API returned a phantom id, never written
  // (201 then 404 on that same id). Fixing the API therefore uncovered a fragility of the test,
  // it did not create it. What this test wants is written in its header — "the revoked assignment
  // is created by the test itself" — so we make sure it really is.
  const existing = (await (
    await api(
      page,
      'GET',
      `/assignments?resource_type=project&resource_id=${project!.id}`,
      'roleprincipalassignment',
    )
  ).json()) as { assignment: { id: string; role_id: string; principal_id: string } }[];
  for (const item of existing.filter(
    (x) => x.assignment.role_id === '0000-0000-0000-0010' && x.assignment.principal_id === me.id,
  )) {
    await api(page, 'DELETE', `/assignments/${item.assignment.id}`, 'assignment');
  }

  // Job Reader (0000-0000-0000-0010) for platform-admin on the trial project: to revoke.
  const created = await api(page, 'POST', '/assignments', 'assignment', {
    resource_type: 'project',
    resource_id: project!.id,
    principal_type: 'user',
    principal_id: me.id,
    role_id: '0000-0000-0000-0010',
  });
  expect(created.status()).toBe(201);
  const assignment = (await created.json()) as { id: string };

  await page.reload();
  await expect(page.getByTestId('assignments-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  // The global list is broken on the backend side (`Unknown principal type client`): the console
  // falls back to per-resource assignments, which requires `/projects` then one request per
  // project. Hence the explicit wait.
  // The row of THIS assignment, by its id (`data-row-id`) — not by the role
  // label: the seed also sets up a Job Reader (the job's identity, for `unseal.properties`), and
  // `/Job Reader/` returned two rows on a fresh database (CI web-live, 2026-09-29).
  const row = page.locator(`tr[data-row-id="${assignment.id}"]`);
  await expect(row).toBeVisible({ timeout: 20_000 });
  await expect(row).toContainText('Job Reader');
  await shoot(page, 'live-assignments');

  const deletes: string[] = [];
  page.on('response', (response) => {
    if (response.request().method() === 'DELETE')
      deletes.push(`${response.status()} ${new URL(response.url()).pathname}`);
  });
  await page.getByTestId(`revoke-${assignment.id}`).click();
  await expect(page.getByTestId('revoke-dialog')).toBeVisible();
  await page.getByTestId('revoke-dialog-confirm').click();
  await expect(page.getByText(/Rôle « Job Reader » révoqué pour/)).toBeVisible();
  await expect(row).toHaveCount(0);
  expect(deletes).toContain(`202 /api/v1/assignments/${assignment.id}`);
  await shoot(page, 'live-assignments-revocation');

  // The API no longer knows it.
  expect((await api(page, 'GET', `/assignments/${assignment.id}`, 'assignment')).status()).toBe(404);

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('audit: real GET /auditlogs, the platform-admin sign-ins', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/audit`);

  await expect(page.getByTestId('audit-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.locator('[data-audit-type="login"]').first()).toBeVisible();
  await expect(page.getByRole('row', { name: /platform-admin|Platform Admin/ }).first()).toBeVisible();
  await shoot(page, 'live-audit');

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('Agent badge: a POST /notifications sent outside the browser lights the bell in under 8 s', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/roles`);
  // Everything that was there before is read: only the new notification will count.
  const bell = page.getByRole('button', { name: 'Notifications' });
  if (await page.getByTestId('notifications-unread').count()) {
    await bell.click();
    await page.getByRole('button', { name: 'Tout marquer comme lu' }).click();
    await page.keyboard.press('Escape');
  }
  await expect(page.getByTestId('notifications-unread')).toHaveCount(0);

  const me = (await (await api(page, 'GET', '/me', 'user')).json()) as { id: string };
  const stamp = new Date().toISOString();
  const subject = `agent-mcp a lancé job_conso_temp (${stamp})`;
  const posted = await api(page, 'POST', '/notifications', 'notification', {
    icon: 'agent',
    to: me.id,
    subject,
    body: 'run #1 · via MCP',
    vars: { actor: 'agent-mcp', kind: 'agent', tool: 'run_job', at: stamp },
  });
  expect([200, 201]).toContain(posted.status());
  const before = Date.now();

  // `NotificationManager` keeps `subList(0, 10)` — the FIRST TEN — per recipient, in
  // memory: once the box is full, `POST /notifications` answers 200 and **drops** the
  // notification. Measured (10 before, 10 after, the new one absent). The test then cannot prove
  // anything: it skips itself and names the defect, rather than validating a badge lit by an
  // older notification. See docs/handoff/J3-13.md, "to be done by the backend".
  const stored = (await (await api(page, 'GET', '/notifications', 'notification')).json()) as {
    subject?: string;
  }[];
  test.skip(
    !stored.some((item) => item.subject === subject),
    `boîte pleine (${stored.length} notifications) : le backend a jeté le POST — plafond de 10 dans NotificationManager`,
  );

  await expect(page.getByTestId('notifications-unread')).toBeVisible({ timeout: 8_000 });
  const latency = Date.now() - before;
  await bell.click();
  const item = page.locator('[data-notification-kind="agent"][data-unread="true"]').first();
  await expect(item).toContainText('agent-mcp a lancé job_conso_temp');
  await shoot(page, 'live-badge-agent');
  test.info().annotations.push({ type: 'latence-badge-ms', description: String(latency) });

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});
