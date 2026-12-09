// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';
import { ensureShots, KC, ORIGIN, PASSWORD, REALM, serveLiveEnv, shoot, TENANT, watchConsole } from './live';

/**
 * Lot L08 (ADR 0080) sur la VRAIE API et le VRAI modèle : passerelle LLM (modèles de la plateforme,
 * budgets, journal), clé de projet (affichée une fois, révoquée), assistant documentaire (réponse
 * RÉELLE du modèle CPU, sources citées), agents et fil d'activité en SSE, politiques, et une validation
 * humaine décidée dans la console par une utilisatrice fraîchement connectée — c'est la preuve que le
 * jeton Keycloak porte `auth_time`, que lit `AiCallers.authTime`.
 *
 * Pile A, locataire de démonstration (le realm vient de `GET /tenants/<id>?attribute=realm`) :
 *   GRAAL_API_URL=http://localhost:8180 GRAAL_LIVE_ORIGIN=http://localhost:5173 \
 *   GRAAL_LIVE_TENANT=energie-demo GRAAL_LIVE_REALM=<realm> GRAAL_KC_USER=admin-demo \
 *   GRAAL_KC_PASSWORD=<GRAAL_DEMO_PASSWORD> \
 *   pnpm exec playwright test e2e/live/ia.spec.ts
 * graal-api doit joindre un serveur de vecteurs (`GRAAL_AI_PLATFORM_PROVIDER_URL`, composant `llm`) et le
 * locataire déclarer un fournisseur de conversation (ADR 0115).
 * Rien n'est écrit dans un fichier suivi ni dans une capture : ni mot de passe, ni clé, ni secret.
 * Ce que les tests créent (clé, index, politique, validation) est retiré ou révoqué à la fin.
 */
const ADMIN = process.env['GRAAL_KC_USER'] ?? 'admin-demo';
const APPROVER = process.env['GRAAL_LIVE_APPROVER'] ?? 'claire';
const LIVE_IA = Boolean(PASSWORD) && TENANT !== 'graal-admin';
const MODEL_TIMEOUT = 120_000;
const NAV = 'Navigation principale';

test.skip(!LIVE_IA, 'GRAAL_KC_PASSWORD et GRAAL_LIVE_TENANT (locataire de démonstration) requis');
test.setTimeout(240_000);
test.beforeAll(ensureShots);

async function signInAs(page: Page, user: string, target: string): Promise<void> {
  await serveLiveEnv(page);
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(user);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.href.startsWith(`${ORIGIN}${target}`), { timeout: 30_000 });
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function token(page: Page): Promise<string> {
  return page.evaluate(
    ({ kc, realm }) => {
      const raw = window.sessionStorage.getItem(`oidc.user:${kc}/realms/${realm}:graal-ui`);
      return (JSON.parse(raw ?? '{}') as { access_token?: string }).access_token ?? '';
    },
    { kc: KC, realm: REALM },
  );
}

async function api(page: Page, bearer: string, method: string, path: string, data?: unknown, headers = {}) {
  return page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${bearer}`,
      'X-Tenant': TENANT,
      Accept: 'application/*+json',
      ...(data !== undefined ? { 'Content-Type': 'application/json' } : {}),
      ...headers,
    },
    ...(data !== undefined ? { data: typeof data === 'string' ? data : JSON.stringify(data) } : {}),
  });
}

async function demoProject(page: Page, bearer: string): Promise<string> {
  const projects = (await (await api(page, bearer, 'GET', '/projects')).json()) as {
    id: string;
    name: string;
  }[];
  const project = projects.find((p) => /vision|énergie|energie/iu.test(p.name)) ?? projects[0];
  expect(project, 'un projet dans le locataire').toBeDefined();
  return project!.id;
}

/** Les erreurs de console sont toutes refusées ; seules les réponses d'erreur nommées sont permises. */
/** `watchConsole` plus l'adresse de chaque réponse d'erreur : un « 403 » de Chromium ne dit pas laquelle. */
function watch(page: Page) {
  const watched = watchConsole(page);
  const failed: string[] = [];
  page.on('response', (response) => {
    if (response.status() >= 400)
      failed.push(`${response.status()} ${response.request().method()} ${response.url()}`);
  });
  return { ...watched, failed };
}

/**
 * Réponses d'erreur permises partout : `GET /tenants` (sélecteur de locataire de la coquille) est réservé à
 * l'administrateur de la PLATEFORME depuis le 2026-10-03 (`TenantsArePlatformOnlyContextTest`) ; un utilisateur
 * du locataire reçoit 403. Défaut de la coquille, hors lot L08 : constaté ici, pas corrigé.
 */
const ALWAYS_ALLOWED = [/^403 GET \S+\/api\/v1\/tenants$/u];

function clean(watched: ReturnType<typeof watch>, expected: RegExp[] = []) {
  expect(watched.errors).toEqual([]);
  const allowed = [...ALWAYS_ALLOWED, ...expected];
  expect(watched.failed.filter((line) => !allowed.some((pattern) => pattern.test(line)))).toEqual([]);
}

test('passerelle : les modèles réels de la plateforme, les budgets et le journal', async ({ page }) => {
  const seen = watch(page);
  await signInAs(page, ADMIN, `/${TENANT}/llm`);
  await expect(page.getByTestId('llm-gateway')).toBeVisible();
  await expect(page.getByTestId('llm-models')).toContainText('nomic-embed-text', { timeout: 15_000 });
  await shoot(page, 'l08-live-passerelle-modeles');
  await page.getByTestId('tab-budgets').click();
  await expect(page.getByTestId('llm-budgets')).toBeVisible();
  await shoot(page, 'l08-live-passerelle-budgets');
  await page.getByTestId('tab-usages').click();
  await expect(page.getByTestId('llm-usages')).toBeVisible();
  await shoot(page, 'l08-live-passerelle-journal');
  clean(seen);
});

test('clé de projet : affichée une fois, sert la passerelle, puis révoquée', async ({ page }) => {
  const seen = watch(page);
  await signInAs(page, ADMIN, `/${TENANT}/llm`);
  const project = await demoProject(page, await token(page));
  await page.goto(`${ORIGIN}/${TENANT}/projects/${project}/llm-keys`);
  await page.getByTestId('llm-keys').getByTestId('resource-list-primary-action').click();
  const name = `live-${Date.now()}`;
  await page.locator('#field-name').fill(name);
  await page.getByTestId('llm-key-form-submit').click();
  const secret = page.getByTestId('llm-key-secret');
  await expect(secret).toContainText(`gk1.${TENANT}.`, { timeout: 15_000 });
  const key = ((await secret.textContent()) ?? '').trim();
  // La clé sert la passerelle sans X-Tenant (avant la capture : la capture masque la clé ci-dessous).
  const models = await page.request.fetch(`${ORIGIN}/api/v1/llm/v1/models`, {
    headers: { Authorization: `Bearer ${key}` },
  });
  expect(models.status()).toBe(200);
  await secret.evaluate((node) => (node.textContent = 'gk1.••••••••'));
  await shoot(page, 'l08-live-cle-revelation');
  await page.getByTestId('llm-key-done').click();
  await expect(secret).toHaveCount(0);
  expect(await page.locator('body').textContent()).not.toContain(key);
  const row = page.getByTestId('llm-keys').getByRole('row').filter({ hasText: name });
  await row.getByTestId('llm-key-revoke').click();
  await page.getByTestId('llm-key-revoke-dialog-confirm').click();
  await expect(row).toContainText('Révoquée', { timeout: 10_000 });
  const after = await page.request.fetch(`${ORIGIN}/api/v1/llm/v1/models`, {
    headers: { Authorization: `Bearer ${key}` },
  });
  expect(after.status()).toBe(401);
  clean(seen);
});

test('assistant documentaire : une réponse réelle du modèle, sources citées', async ({ page }) => {
  const seen = watch(page);
  await signInAs(page, ADMIN, `/${TENANT}/llm`);
  const bearer = await token(page);
  const project = await demoProject(page, bearer);
  const created = await api(page, bearer, 'POST', '/rag/indexes', {
    project_id: project,
    name: `live-${Date.now()}`,
  });
  expect(created.status()).toBe(201);
  const index = ((await created.json()) as { id: string }).id;
  try {
    await page.goto(`${ORIGIN}/${TENANT}/projects/${project}/assistant/${index}`);
    await page.getByTestId('tab-documents').click();
    await page.getByTestId('rag-add-text-open').click();
    await page.locator('#field-title').fill('Procédure sinistres');
    await page
      .locator('#field-content')
      .fill('Les dossiers de sinistre clos sont conservés cinq ans, puis archivés au service des archives.');
    await page.getByTestId('rag-text-form-submit').click();
    await expect(page.getByTestId('rag-documents')).toContainText('Procédure sinistres', { timeout: 60_000 });
    await page.getByTestId('tab-chat').click();
    await page
      .locator('#field-question')
      .fill('Combien de temps conserve-t-on un dossier de sinistre clos ?');
    await page.getByTestId('rag-chat-form-submit').click();
    const answer = page.getByTestId('rag-answer-0');
    await expect(answer.getByTestId('rag-answer-0-source-1')).toBeVisible({ timeout: MODEL_TIMEOUT });
    await expect(answer.getByTestId('rag-answer-0-source-1')).toContainText('Procédure sinistres');
    await shoot(page, 'l08-live-assistant-conversation');
  } finally {
    await api(page, bearer, 'DELETE', `/rag/indexes/${index}`);
  }
  clean(seen);
});

test('agents et politiques : fil en direct (SSE) ; validation décidée dans la console après connexion fraîche', async ({
  browser,
}) => {
  const adminPage = await browser.newPage();
  const watchAdmin = watch(adminPage);
  await signInAs(adminPage, ADMIN, `/${TENANT}/agent-policies`);
  const adminToken = await token(adminPage);
  const project = await demoProject(adminPage, adminToken);

  // Un agent NEUF, créé par l'administratrice : elle est l'auteure de sa politique ET la propriétaire de son
  // identité, donc elle ne peut pas valider ses actions (APPROVER_IS_AGENT_OWNER) — claire le fera. L'agent
  // `agent-mcp` du seed ne convient pas : son Application appartient à claire.
  const VND = (resource: string) => ({
    'Content-Type': `application/vnd.graal.systems.v1.${resource}+json`,
    Accept: `application/vnd.graal.systems.v1.${resource}+json`,
  });
  const identity = (await (
    await api(
      adminPage,
      adminToken,
      'POST',
      '/identities',
      { name: `agent-live-${Date.now()}` },
      VND('identity'),
    )
  ).json()) as { id: string; secret: string };
  expect(identity.secret, 'secret de l’identité rendu à la création').toBeTruthy();
  const principal = identity.id;
  const granted = await api(
    adminPage,
    adminToken,
    'POST',
    '/assignments',
    {
      role_id: '0000-0000-0000-0004',
      principal_type: 'client',
      principal_id: principal,
      resource_type: 'project',
      resource_id: project,
    },
    VND('assignment'),
  );
  expect(granted.status(), await granted.text()).toBeLessThan(300);
  // Le jeton de l'agent (client_credentials), lu hors du navigateur.
  const issued = await adminPage.request.post(`${KC}/realms/${REALM}/protocol/openid-connect/token`, {
    form: { grant_type: 'client_credentials', client_id: identity.id, client_secret: identity.secret },
  });
  expect(issued.status()).toBe(200);
  const agentToken = ((await issued.json()) as { access_token: string }).access_token;

  const created = await api(adminPage, adminToken, 'POST', '/agent-policies', {
    principal_id: principal,
    allowed_operations: ['find*', 'updateProject'],
    approval_operations: ['updateProject'],
  });
  expect(created.status()).toBe(201);
  const policy = ((await created.json()) as { id: string }).id;
  const claire = await browser.newPage();
  try {
    await adminPage.goto(`${ORIGIN}/${TENANT}/agent-policies`);
    await expect(adminPage.getByTestId('policies-list')).toContainText(principal, { timeout: 15_000 });
    await shoot(adminPage, 'l08-live-politiques');

    // Le fil EN DIRECT : un appel de l'agent pendant que la page est ouverte.
    await adminPage.goto(`${ORIGIN}/${TENANT}/projects/${project}/agents`);
    await expect(adminPage.getByTestId('agent-feed-mode')).toHaveAttribute('data-mode', 'live', {
      timeout: 15_000,
    });
    const before = await adminPage.getByTestId('agent-event').count();
    expect((await api(adminPage, agentToken, 'GET', `/projects/${project}`)).status()).toBe(200);
    expect((await api(adminPage, agentToken, 'DELETE', `/projects/${project}`)).status()).toBe(403);
    await expect
      .poll(() => adminPage.getByTestId('agent-event').count(), { timeout: 20_000 })
      .toBeGreaterThan(before);
    await shoot(adminPage, 'l08-live-agents-fil-direct');

    // Une écriture soumise à validation : 202, puis claire décide dans la console.
    const original = (
      (await (await api(adminPage, adminToken, 'GET', `/projects/${project}`)).json()) as {
        description?: string;
      }
    ).description;
    const patch = JSON.stringify([
      { op: 'replace', path: '/description', value: `validé dans la console ${Date.now()}` },
    ]);
    const pending = await api(adminPage, agentToken, 'PATCH', `/projects/${project}`, patch, {
      'Content-Type': 'application/json-patch+json',
    });
    expect(pending.status()).toBe(202);
    const approval = ((await pending.json()) as { approval_id: string }).approval_id;

    const watchClaire = watch(claire);
    await signInAs(claire, APPROVER, `/${TENANT}/projects/${project}/approvals/${approval}`);
    await expect(claire.getByTestId('approval-status')).toHaveAttribute('data-status', 'pending', {
      timeout: 15_000,
    });
    await expect(claire.getByTestId('approval-body')).toContainText('validé dans la console');
    await shoot(claire, 'l08-live-validation-detail');
    await claire.getByTestId('approval-approve').click();
    await claire.locator('#field-comment').fill('Vu en direct.');
    const decided = claire.waitForResponse((r) => r.url().includes(`/approvals/${approval}/approve`));
    await claire.getByTestId('approval-form-submit').click();
    const decision = await decided;
    if (decision.status() === 401) {
      // Connexion trop ancienne pour décider (auth_time > 5 min) : la console relance Keycloak avec
      // prompt=login et rejoue la décision au retour. On saisit à nouveau le mot de passe, comme un humain.
      expect(await decision.text()).toContain('REAUTHENTICATION_REQUIRED');
      await claire.locator('#password').waitFor({ timeout: 30_000 });
      if (await claire.locator('#username').isVisible()) await claire.locator('#username').fill(APPROVER);
      await claire.locator('#password').fill(PASSWORD ?? '');
      await claire.locator('#kc-login').click();
    } else {
      expect(decision.status(), await decision.text()).toBe(200);
    }
    await expect(claire.getByTestId('approval-status')).toHaveAttribute('data-status', 'approved', {
      timeout: 20_000,
    });
    await shoot(claire, 'l08-live-validation-approuvee');
    clean(watchClaire);

    const replay = await api(adminPage, agentToken, 'PATCH', `/projects/${project}`, patch, {
      'Content-Type': 'application/json-patch+json',
      'X-Graal-Approval': approval,
    });
    expect(replay.status()).toBe(200);
    await api(
      adminPage,
      adminToken,
      'PATCH',
      `/projects/${project}`,
      JSON.stringify([{ op: 'replace', path: '/description', value: original ?? '' }]),
      { 'Content-Type': 'application/json-patch+json' },
    );
  } finally {
    await api(adminPage, adminToken, 'DELETE', `/agent-policies/${policy}`);
    await api(adminPage, adminToken, 'DELETE', `/identities/${identity.id}`, undefined, VND('identity'));
    await claire.close();
  }
  clean(watchAdmin);
  await adminPage.close();
});
