// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des écrans de gouvernance de la **vague 2** (`docs/porting/vague-2/securite-*.md`) :
 * rôles (liste, nouveau, détail), affectations (avec LA révocation de l'acte 7b), audit.
 * Mode mock (MSW) : la graine porte `agent-mcp`, identité de type agent, Project Contributor
 * sur `conso-energie`. Le pendant live est `e2e/live/gouvernance.spec.ts`.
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

test('/$tenant/roles — liste des rôles, entrée de navigation, filtre par type', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);

  await expect(page.getByTestId('roles-list')).toBeVisible();
  await expect(page.getByTestId('roles-list-range')).toContainText('5');
  // L'entrée de navigation existe et mène ici.
  await expect(page.getByRole('link', { name: 'Rôles et affectations' })).toHaveAttribute(
    'href',
    `/${TENANT}/roles`,
  );
  // Le nombre de titulaires vient de GET /assignments : Project Contributor en a 1 (agent-mcp).
  await expect(page.getByRole('row', { name: /Project Contributor/ })).toContainText('1');
  await shoot(page, 'vague2-roles');

  await page.getByRole('combobox', { name: 'Type' }).click();
  await page.getByRole('option', { name: 'Personnalisé', exact: true }).click();
  await expect(page.getByTestId('resource-state-no-results')).toBeVisible();
  await page.getByTestId('roles-list-clear-filters').click();

  expect(errors).toEqual([]);
});

test('/$tenant/roles/new — créer un rôle mène à son détail', async ({ page }) => {
  const errors = watchConsole(page, true);
  await signIn(page, `/${TENANT}/roles`);
  await page.getByTestId('resource-list-primary-action').click();
  await page.waitForURL(`**/${TENANT}/roles/new`);

  await page.getByTestId('role-form-submit').click();
  await expect(page.getByTestId('role-form')).toBeVisible();

  await page.locator('#field-name').fill('Data steward');
  await page.locator('#field-description').fill('Lecture du catalogue et des tables.');
  await shoot(page, 'vague2-role-nouveau');
  await page.getByTestId('role-form-submit').click();
  await page.waitForURL(new RegExp(`/${TENANT}/roles/rol_data_steward`));
  await expect(page.getByTestId('role-detail')).toContainText('Data steward');
  // Un rôle personnalisé peut être supprimé ; un rôle système, non.
  await expect(page.getByTestId('role-delete')).toBeVisible();

  expect(errors).toEqual([]);
});

test('/$tenant/roles/$roleId — permissions, titulaires avec badge Agent, révocation en direct', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);
  await page.getByRole('link', { name: 'Project Contributor' }).click();
  await page.waitForURL(/\/roles\/rol_project_contributor(\?|$)/);

  await expect(page.getByTestId('role-detail')).toBeVisible();
  await expect(page.getByTestId('role-permissions').locator('li')).toHaveCount(8);
  await expect(page.getByTestId('role-permissions')).toContainText('/job/run');
  // Aucune permission de suppression : « il n'a aucun outil de suppression ».
  await expect(page.getByTestId('role-permissions')).not.toContainText('/delete');
  await expect(page.getByTestId('role-delete')).toHaveCount(0);
  await shoot(page, 'vague2-role-detail');

  await page.getByTestId('tab-holders').click();
  await expect(page.getByTestId('role-holders')).toBeVisible();
  const agentRow = page.getByRole('row', { name: /agent-mcp/ });
  await expect(agentRow).toBeVisible();
  await expect(agentRow.locator('[data-principal-type="identity"]')).toBeVisible();
  await expect(agentRow.getByText('Agent', { exact: true })).toBeVisible();
  await shoot(page, 'vague2-role-titulaires');

  // LA révocation de l'acte 7b : confirmation, DELETE, disparition de la ligne, toast.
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
  await shoot(page, 'vague2-role-revocation');

  expect(errors).toEqual([]);
});

test('/$tenant/roles/assignments — vue d’ensemble, permissions à la demande, révocation', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles/assignments`);

  await expect(page.getByTestId('assignments-list')).toBeVisible();
  await expect(page.getByTestId('assignments-list-range')).toContainText('4');
  const agentRow = page.getByRole('row', { name: /agent-mcp/ });
  await expect(agentRow.locator('[data-principal-type="identity"]')).toBeVisible();
  await shoot(page, 'vague2-assignations');

  // Les permissions d'un rôle se chargent à la demande, ligne par ligne.
  await agentRow.getByTestId('assignment-permissions-rol_project_contributor').click();
  await expect(page.getByTestId('assignment-permissions')).toContainText('/job/run');
  await page.keyboard.press('Escape');

  // Filtre en mémoire : seuls les agents.
  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Agent', exact: true }).click();
  await expect(page.getByTestId('assignments-list-range')).toContainText('1');
  // `<testId>-clear-filters` n'existe QUE dans l'état « aucun résultat » : ici on repasse par
  // l'option de réinitialisation du filtre.
  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Tous : Principal' }).click();
  await expect(page.getByTestId('assignments-list-range')).toContainText('4');

  await page.getByTestId('revoke-asg_agent_mcp').click();
  await expect(page.getByTestId('revoke-dialog')).toContainText('agent-mcp');
  await page.getByTestId('revoke-dialog-confirm').click();
  await expect(page.getByRole('row', { name: /agent-mcp/ })).toHaveCount(0);
  await expect(page.getByTestId('assignments-list-range')).toContainText('3');
  await shoot(page, 'vague2-assignations-revocation');

  expect(errors).toEqual([]);
});

test('simple membre (6d75ab2f) : 403 sur la liste globale des affectations → repli par ressource, les siennes seulement', async ({
  page,
}) => {
  // Mocks : membre ordinaire — ni /tenant/admin ni /<type>/grant. GET /assignments global → 403 ;
  // par ressource → ses propres affectations seulement, comme le backend.
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.sans-admin', '1'));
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
  // Révoquer exige de pouvoir accorder sur la ressource (/<type>/grant) : grisé pour lui.
  await expect(page.getByTestId('revoke-asg_camille_admin')).toBeDisabled();
  await expect(page.getByTestId('revoke-asg_camille_owner')).toBeDisabled();
  await shoot(page, 'affectations-simple-membre');

  // Ses droits à lui : lus par le même repli. Ceux d'un autre membre : rien de visible, sans erreur.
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

test('/$tenant/audit — connexions, agent reconnu, filtres, rafraîchissement réel', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/audit`);

  await expect(page.getByTestId('audit-list')).toBeVisible();
  await expect(page.getByTestId('audit-list-range')).toContainText('8');
  // L'entrée liée à agent-mcp porte le badge Agent : « ce que l'agent a fait, je le vois ».
  await expect(page.locator('[data-audit-agent="true"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-type="login_error"]')).toHaveCount(1);
  await shoot(page, 'vague2-audit');

  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Agent', exact: true }).click();
  await expect(page.getByTestId('audit-list-range')).toContainText('2');
  await page.getByRole('combobox', { name: 'Principal' }).click();
  await page.getByRole('option', { name: 'Tous : Principal' }).click();
  await expect(page.getByTestId('audit-list-range')).toContainText('8');

  // Le rafraîchissement du legacy était vide : ici il relance GET /auditlogs.
  const gets: string[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/auditlogs')) gets.push(request.url());
  });
  await page.getByTestId('audit-refresh').click();
  await expect.poll(() => gets.length).toBeGreaterThan(0);

  expect(errors).toEqual([]);
});

test('/$tenant/audit-trail — journal d’audit des actions : humain ou agent, filtres serveur, curseur', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const requests: string[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/audit/actions')) requests.push(request.url());
  });
  await signIn(page, `/${TENANT}/audit-trail`);

  await expect(page.getByTestId('audit-actions-list')).toBeVisible();
  // L'entrée de navigation existe et mène ici.
  await expect(
    page
      .getByRole('navigation', { name: 'Navigation principale' })
      .getByRole('link', { name: 'Journal d’audit' }),
  ).toHaveAttribute('href', `/${TENANT}/audit-trail`);
  // Première page du serveur : 50 lignes sur 60, et « Charger plus » pour la suite (X-Cursor).
  await expect(page.getByTestId('audit-actions-list-range')).toContainText('50');
  // Les filtres serveur sont posés dans l'emplacement `serverFilters` du pattern.
  await expect(
    page.getByTestId('audit-actions-list-server-filters').getByTestId('audit-actions-filters'),
  ).toBeVisible();
  // Humain et agent se distinguent sur chaque ligne.
  await expect(page.locator('[data-audit-principal-type="CLIENT"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-principal-type="USER"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-result="DENIED"]').first()).toBeVisible();
  await shoot(page, 'r24-journal-audit');

  await page.getByTestId('audit-actions-more').click();
  await expect(page.getByTestId('audit-actions-list-range')).toContainText('60');
  expect(requests.some((url) => url.includes('cursor='))).toBe(true);
  await expect(page.getByTestId('audit-actions-more')).toHaveCount(0);

  // F8.10 : chaque ligne dit son acteur et sa sorte d'accès ; les lectures sont journalisées.
  await expect(page.locator('[data-audit-actor="AGENT"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-actor="HUMAN"]').first()).toBeVisible();
  await expect(page.locator('[data-audit-kind="READ"]').first()).toBeVisible();

  // Le filtre part dans la requête (actor=AGENT), il ne filtre pas la page en mémoire.
  await page.getByTestId('audit-actions-filter-actor').click();
  await page.getByRole('option', { name: 'Agent', exact: true }).click();
  await expect.poll(() => requests.some((url) => url.includes('actor=AGENT'))).toBe(true);
  await expect(page.getByTestId('audit-actions-list-range')).toContainText('40');
  await expect(page.locator('[data-audit-principal-type="USER"]')).toHaveCount(0);
  await expect(page.locator('[data-audit-actor="HUMAN"]')).toHaveCount(0);

  // Les LECTURES des agents seulement (kind=READ).
  await page.getByTestId('audit-actions-filter-kind').click();
  await page.getByRole('option', { name: 'Lecture', exact: true }).click();
  await expect.poll(() => requests.some((url) => url.includes('kind=READ'))).toBe(true);
  await expect(page.locator('[data-audit-kind="WRITE"]')).toHaveCount(0);
  await expect(page.locator('[data-audit-kind="READ"]').first()).toBeVisible();
  await shoot(page, 'l9-journal-audit-lectures-agents');

  // « Exporter » en JSON : la VRAIE API (mutator, jeton en en-tête), les MÊMES filtres, un fichier
  // nommé par Content-Disposition — jamais un window.open porteur du jeton.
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

  // Puis en CSV : une ligne d'en-tête, les refus des agents seulement.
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

  // Le lien vers les connexions (GET /auditlogs) reste là.
  await page.getByTestId('audit-actions-logins').click();
  await page.waitForURL(`**/${TENANT}/audit`);
  await expect(page.getByTestId('audit-list')).toBeVisible();

  expect(errors).toEqual([]);
});

test('la cloche reflète GET /notifications : l’entrée agent est là, « tout marquer comme lu » l’éteint', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/roles`);

  await expect(page.getByTestId('notifications-unread')).toBeVisible();
  await page.getByRole('button', { name: 'Notifications' }).click();
  await expect(page.locator('[data-notification-kind="agent"]').first()).toBeVisible();
  await shoot(page, 'vague2-notifications');
  await page.getByRole('button', { name: 'Tout marquer comme lu' }).click();
  await expect(page.getByTestId('notifications-unread')).toHaveCount(0);

  expect(errors).toEqual([]);
});
