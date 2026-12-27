// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the governance screens of **wave 2** (`docs/porting/wave-2/security-*.md`):
 * roles (list, new, detail), assignments (with THE revocation of act 7b), audit.
 * Mock mode (MSW): the seed carries `agent-mcp`, an identity of type agent, Project Contributor
 * on `conso-energie`. The live counterpart is `e2e/live/governance.spec.ts`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';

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
  await page.waitForURL(`**${target}*`);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('/$tenant/roles — list of roles, navigation entry, filter by type', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);

  await expect(page.getByTestId('roles-list')).toBeVisible();
  await expect(page.getByTestId('roles-list-range')).toContainText('8');
  // The navigation entry exists and leads here.
  await expect(page.getByRole('link', { name: 'Rôles et affectations' })).toHaveAttribute(
    'href',
    `/${TENANT}/roles`,
  );
  // The number of holders comes from GET /assignments: Project Contributor has 1 (agent-mcp).
  await expect(page.getByRole('row', { name: /Project Contributor/ })).toContainText('1');
  await shoot(page, 'wave2-roles');

  await page.getByRole('combobox', { name: 'Type' }).click();
  await page.getByRole('option', { name: 'Personnalisé', exact: true }).click();
  await expect(page.getByTestId('resource-state-no-results')).toBeVisible();
  await page.getByTestId('roles-list-clear-filters').click();

  expect(errors).toEqual([]);
});

test('/$tenant/roles/new — creating a role leads to its detail page', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/roles`);
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL(`**/${TENANT}/roles/new`);

  await page.getByTestId('role-form-submit').click();
  await expect(page.getByTestId('role-form')).toBeVisible();

  await page.locator('#field-name').fill('Data steward');
  await page.locator('#field-description').fill('Reads the catalog and the tables.');
  await page.getByTestId('permission-picker').locator('[data-permission="/project/read"]').click();
  await shoot(page, 'wave2-role-new');
  await page.getByTestId('role-form-submit').click();
  await page.waitForURL(new RegExp(`/${TENANT}/roles/rol_data_steward`));
  await expect(page.getByTestId('role-detail')).toContainText('Data steward');
  // A custom role can be deleted and its permissions edited; a system role cannot.
  await expect(page.getByTestId('role-delete')).toBeVisible();
  const picker = page.getByTestId('permission-picker');
  await expect(picker.locator('[data-permission="/project/read"]')).toBeChecked();
  await picker.locator('[data-permission="/job/read"]').click();
  await page.getByTestId('role-permissions-save').click();
  await expect(page.getByTestId('role-permissions-save')).toBeDisabled();

  expect(errors).toEqual([]);
});

test('/$tenant/roles/$roleId — permissions, holders with Agent badge, live revocation', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);
  await page.getByRole('link', { name: 'Project Contributor' }).click();
  await page.waitForURL(/\/roles\/rol_project_contributor(\?|$)/);

  await expect(page.getByTestId('role-detail')).toBeVisible();
  const permissions = page.getByTestId('role-permissions');
  await expect(permissions.locator('[data-permission]')).toHaveCount(6);
  await expect(permissions.locator('[data-permission="/run/create"]')).toBeVisible();
  // No deletion permission: "it has no deletion tool". A built-in role offers no box to tick.
  await expect(permissions.locator('[data-permission$="/delete"]')).toHaveCount(0);
  await expect(page.getByTestId('permission-picker')).toHaveCount(0);
  await expect(page.getByTestId('role-delete')).toHaveCount(0);
  await shoot(page, 'wave2-role-detail');

  await page.getByTestId('tab-holders').click();
  await expect(page.getByTestId('role-holders')).toBeVisible();
  const agentRow = page.getByRole('row', { name: /agent-mcp/ });
  await expect(agentRow).toBeVisible();
  await expect(agentRow.locator('[data-principal-type="identity"]')).toBeVisible();
  await expect(agentRow.getByText('Agent', { exact: true })).toBeVisible();
  await shoot(page, 'wave2-role-holders');

  // THE revocation of act 7b: confirmation, DELETE, disappearance of the row, toast.
  const deletes: string[] = [];
  page.on('request', (request) => {
    if (request.method() === 'DELETE') deletes.push(request.url());
  });
  await page.getByTestId('revoke-asg_agent_mcp').click();
  await expect(page.getByTestId('revoke-dialog')).toBeVisible();
  await page.getByTestId('revoke-dialog-confirm').click();
  await expect(page.getByRole('row', { name: /agent-mcp/ })).toHaveCount(0);
  await expect(page.getByText('Rôle « Project Contributor » révoqué pour agent-mcp.')).toBeVisible();
  expect(deletes.filter((url) => url.includes('/assignments/asg_agent_mcp'))).toHaveLength(1);
  await shoot(page, 'wave2-role-revocation');

  expect(errors).toEqual([]);
});

test('/$tenant/roles/assignments — overview, permissions on demand, revocation', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles/assignments`);

  await expect(page.getByTestId('assignments-list')).toBeVisible();
  await expect(page.getByTestId('assignments-list-range')).toContainText('8');
  const agentRow = page.getByRole('row', { name: /agent-mcp/ });
  await expect(agentRow.locator('[data-principal-type="identity"]')).toBeVisible();
  await shoot(page, 'wave2-assignments');

  // A role’s permissions are loaded on demand, row by row.
  await agentRow.getByTestId('assignment-permissions-rol_project_contributor').click();
  await expect(page.getByTestId('assignment-permissions')).toContainText('/run/create');
  await page.keyboard.press('Escape');

  // In-memory filter: agents only.
  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Agent', exact: true }).click();
  await expect(page.getByTestId('assignments-list-range')).toContainText('1');
  // `<testId>-clear-filters` only exists in the "no result" state: here we go through
  // the filter’s reset option.
  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Tous : Principal' }).click();
  await expect(page.getByTestId('assignments-list-range')).toContainText('8');

  await page.getByTestId('revoke-asg_agent_mcp').click();
  await expect(page.getByTestId('revoke-dialog')).toContainText('agent-mcp');
  await page.getByTestId('revoke-dialog-confirm').click();
  await expect(page.getByRole('row', { name: /agent-mcp/ })).toHaveCount(0);
  await expect(page.getByTestId('assignments-list-range')).toContainText('7');
  await shoot(page, 'wave2-assignments-revocation');

  expect(errors).toEqual([]);
});

test('plain member (6d75ab2f): 403 on the global assignment list → per-resource fallback, their own only', async ({
  page,
}) => {
  // Mocks: ordinary member — neither /tenant/admin nor /<type>/grant. Global GET /assignments → 403;
  // per resource → their own assignments only, like the backend.
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
  const forbidden: string[] = [];
  page.on('response', (response) => {
    if (response.status() === 403 && /\/assignments(\?|$)/u.test(response.url()))
      forbidden.push(response.url());
  });
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/roles/assignments`);
  await expect(page.getByTestId('assignments-list')).toBeVisible();
  await expect(page.getByTestId('assignments-list-range')).toContainText('2');
  await expect(page.getByRole('row', { name: /agent-mcp/ })).toHaveCount(0);
  await expect(page.getByTestId('resource-state-forbidden')).toHaveCount(0);
  expect(forbidden.length).toBeGreaterThan(0);
  // Revoking requires being able to grant on the resource (/<type>/grant): grayed out for them.
  await expect(page.getByTestId('revoke-asg_camille_admin')).toBeDisabled();
  await expect(page.getByTestId('revoke-asg_camille_owner')).toBeDisabled();
  await shoot(page, 'assignments-simple-member');

  // Their own permissions: read through the same fallback. Those of another member: nothing visible, without error.
  await page.goto(`/${TENANT}/members/usr_camille?tab=rights`);
  await expect(
    page.getByTestId('member-rights').getByRole('row', { name: /Tenant Administrator/u }),
  ).toBeVisible();
  await page.goto(`/${TENANT}/members/usr_yanis?tab=rights`);
  await expect(page.getByTestId('member-rights')).toBeVisible();
  await expect(page.getByTestId('member-rights').getByRole('row', { name: /Project/u })).toHaveCount(0);
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);

  expect(errors).toEqual([]);
});

test('/$tenant/audit — sign-ins, agent recognized, filters, real refresh', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/audit`);

  await expect(page.getByTestId('audit-list')).toBeVisible();
  await expect(page.getByTestId('audit-list-range')).toContainText('8');
  // The entry linked to agent-mcp carries the Agent badge: "what the agent did, I see it".
  await expect(page.locator('[data-audit-agent="true"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-type="login_error"]')).toHaveCount(1);
  await shoot(page, 'wave2-audit');

  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Agent', exact: true }).click();
  await expect(page.getByTestId('audit-list-range')).toContainText('2');
  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Tous : Principal' }).click();
  await expect(page.getByTestId('audit-list-range')).toContainText('8');

  // The legacy refresh was empty: here it reissues GET /auditlogs.
  const gets: string[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/auditlogs')) gets.push(request.url());
  });
  await page.getByTestId('audit-refresh').click();
  await expect.poll(() => gets.length).toBeGreaterThan(0);

  expect(errors).toEqual([]);
});

test('/$tenant/audit-trail — audit log of actions: human or agent, server filters, cursor', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const requests: string[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/audit/actions')) requests.push(request.url());
  });
  await signIn(page, `/${TENANT}/audit-trail`);

  await expect(page.getByTestId('audit-actions-list')).toBeVisible();
  // The navigation entry exists and leads here.
  await expect(
    page
      .getByRole('navigation', { name: 'Navigation principale' })
      .getByRole('link', { name: 'Journal d’audit' }),
  ).toHaveAttribute('href', `/${TENANT}/audit-trail`);
  // First page from the server: 50 rows out of 60, and "Load more" for the rest (X-Cursor).
  await expect(page.getByTestId('audit-actions-list-range')).toContainText('50');
  // The server filters are placed in the pattern’s `serverFilters` slot.
  await expect(
    page.getByTestId('audit-actions-list-server-filters').getByTestId('audit-actions-filters'),
  ).toBeVisible();
  // Human and agent are distinguished on each row.
  await expect(page.locator('[data-audit-principal-type="CLIENT"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-principal-type="USER"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-result="DENIED"]').first()).toBeVisible();
  await shoot(page, 'r24-journal-audit');

  await page.getByTestId('audit-actions-more').click();
  await expect(page.getByTestId('audit-actions-list-range')).toContainText('60');
  expect(requests.some((url) => url.includes('cursor='))).toBe(true);
  await expect(page.getByTestId('audit-actions-more')).toHaveCount(0);

  // F8.10: each row says its actor and its kind of access; reads are logged.
  await expect(page.locator('[data-audit-actor="AGENT"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-actor="HUMAN"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-kind="READ"]').first()).toBeVisible();

  // The filter goes into the request (actor=AGENT), it does not filter the page in memory.
  await page.getByTestId('audit-actions-filter-actor').click();
  await page.getByRole('option', { name: 'Agent', exact: true }).click();
  await expect.poll(() => requests.some((url) => url.includes('actor=AGENT'))).toBe(true);
  await expect(page.getByTestId('audit-actions-list-range')).toContainText('40');
  await expect(page.locator('[data-audit-principal-type="USER"]')).toHaveCount(0);
  await expect(page.locator('[data-audit-actor="HUMAN"]')).toHaveCount(0);

  // The agents’ READS only (kind=READ).
  await page.getByTestId('audit-actions-filter-kind').click();
  await page.getByRole('option', { name: 'Lecture', exact: true }).click();
  await expect.poll(() => requests.some((url) => url.includes('kind=READ'))).toBe(true);
  await expect(page.locator('[data-audit-kind="WRITE"]')).toHaveCount(0);
  await expect(page.locator('[data-audit-kind="READ"]').first()).toBeVisible();
  await shoot(page, 'l9-journal-audit-reads-agents');

  // "Export" as JSON: the REAL API (mutator, token in header), the SAME filters, a file
  // named by Content-Disposition — never a window.open carrying the token.
  await page.getByTestId('audit-actions-export').click();
  const [json] = await Promise.all([
    page.waitForEvent('download'),
    page.getByTestId('audit-actions-export-json').click(),
  ]);
  expect(json.suggestedFilename()).toMatch(/^audit-energie-demo-\d{4}-\d{2}-\d{2}\.json$/u);
  const exported = JSON.parse(readFileSync((await json.path())!, 'utf8')) as {
    actor?: string;
    kind?: string;
  }[];
  expect(exported.length).toBeGreaterThan(0);
  expect(exported.every((line) => line.actor === 'AGENT' && line.kind === 'READ')).toBe(true);
  const exportUrl = new URL(requests.find((url) => url.includes('/audit/actions/export'))!);
  expect(Object.fromEntries(exportUrl.searchParams)).toEqual({
    actor: 'AGENT',
    kind: 'READ',
    format: 'json',
  });
  expect(exportUrl.search).not.toMatch(/token|bearer|authorization/iu);

  await page.getByTestId('audit-actions-filter-kind').click();
  await page.getByRole('option', { name: 'Lectures et écritures', exact: true }).click();
  await page.getByTestId('audit-actions-filter-result').click();
  await page.getByRole('option', { name: 'Refusé', exact: true }).click();
  await expect.poll(() => requests.some((url) => url.includes('result=DENIED'))).toBe(true);
  await expect(page.locator('[data-audit-result="ALLOWED"]')).toHaveCount(0);
  await shoot(page, 'r24-journal-audit-agents-refuses');

  // Then as CSV: a header line, the agents’ refusals only.
  await page.getByTestId('audit-actions-export').click();
  const [csv] = await Promise.all([
    page.waitForEvent('download'),
    page.getByTestId('audit-actions-export-csv').click(),
  ]);
  expect(csv.suggestedFilename()).toMatch(/\.csv$/u);
  const rows = readFileSync((await csv.path())!, 'utf8')
    .trim()
    .split('\r\n');
  expect(rows[0]).toMatch(/^id,created,actor,kind,/u);
  expect(rows.length).toBeGreaterThan(1);
  expect(rows.slice(1).every((row) => row.includes(',AGENT,') && row.includes(',DENIED,'))).toBe(true);

  // The link to the logins (GET /auditlogs) stays there.
  await page.getByTestId('audit-actions-logins').click();
  await page.waitForURL(`**/${TENANT}/audit`);
  await expect(page.getByTestId('audit-list')).toBeVisible();

  expect(errors).toEqual([]);
});

test('the bell reflects GET /notifications: the agent entry is there, “tout marquer comme lu” turns it off', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);

  await expect(page.getByTestId('notifications-unread')).toBeVisible();
  await page.getByRole('button', { name: 'Notifications' }).click();
  await expect(page.locator('[data-notification-kind="agent"]').first()).toBeVisible();
  // The server says `failed`, not `failure`.
  await expect(page.locator('[data-notification-kind="failure"]')).toContainText('failed');
  await shoot(page, 'wave2-notifications');
  await page.getByRole('button', { name: 'Tout marquer comme lu' }).click();
  await expect(page.getByTestId('notifications-unread')).toHaveCount(0);

  expect(errors).toEqual([]);
});

test('a notification opens what it is about, and “View all” opens the page', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);
  const bell = page.getByRole('button', { name: 'Notifications' });

  await bell.click();
  await page.getByRole('dialog').getByRole('link', { name: 'Tout voir' }).click();
  await page.waitForURL(`**/${TENANT}/notifications`);
  await expect(page.getByTestId('notifications-list')).toBeVisible();

  await bell.click();
  await page.getByRole('dialog').locator('[data-notification-kind] a').first().click();
  await page.waitForURL(`**/${TENANT}/projects/prj_conso/jobs/job_8f2c/runs/run_01J8Z6K4Q2*`);
  await expect(page.getByRole('dialog')).toHaveCount(0);

  expect(errors).toEqual([]);
});
