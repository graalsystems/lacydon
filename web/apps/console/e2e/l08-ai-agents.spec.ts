// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Lot L08 — governed agents and sovereign AI (ADR 0080), on the MSW mocks (`mocks/ai-handlers.ts`):
 *   - Administration → LLM gateway: models (providers, connection test), budgets, log;
 *   - Project → Gateway keys (the key once), Document assistant (sourced conversation,
 *     documents), Agents (LIVE feed over SSE), Approvals (decision, re-authentication, replay);
 *   - Administration → Agent policies (revoke with a reason, restore);
 *   - Low-code editor "Describe the pipeline", catalog "Generate the description", code assistant.
 *
 * Definition of done: every route renders WITHOUT console errors, and leaves a capture in
 * `docs/porting/captures/l08-*.png`. The mock state lives in the page: `page.goto` resets it.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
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
  await page.waitForTimeout(250);
  await page.screenshot({ path: `${SHOTS}/l08-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);

/** No console error; only the expected failed resources (an intended 401 or 429). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('gateway LLM', () => {
  test('models, connection test, budgets and log; mention of masking', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/llm`);
    await expect(page.getByTestId('llm-gateway')).toBeVisible();
    await expect(page.getByTestId('llm-pii-notice').first()).toContainText('Données personnelles masquées');
    // Navigation entry guarded by `/llm/admin`: visible to the administrator.
    await expect(
      page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Passerelle LLM' }),
    ).toBeVisible();
    await expect(page.getByTestId('llm-providers')).toContainText('Modèles de la plateforme');
    await expect(page.getByTestId('llm-models')).toContainText('mistral-small');
    await shoot(page, 'gateway-models');

    await page.getByTestId('tab-budgets').click();
    await expect(page.getByTestId('llm-budget-meter-prj_conso')).toBeVisible();
    await expect(page.getByTestId('llm-budgets')).toContainText('Défaut de la plateforme');
    await shoot(page, 'gateway-budgets');

    await page.getByTestId('tab-usages').click();
    await expect(page.getByTestId('llm-usages')).toContainText('llm_quota_exceeded');
    await expect(page.getByTestId('llm-usages')).toContainText('masqué');
    await shoot(page, 'gateway-journal');

    // A tenant provider: connection test.
    await page.goto(`/${TENANT}/llm/providers/prv_ollama_dc`);
    await page.getByTestId('llm-provider-check-run').click();
    await expect(page.getByTestId('llm-provider-check-result')).toHaveAttribute('data-reachable', 'true');
    await shoot(page, 'gateway-supplier');

    // A project's budget: consumption over the window.
    await page.goto(`/${TENANT}/llm/budgets/prj_conso`);
    await expect(page.getByTestId('llm-budget-meter')).toBeVisible();
    await expect(page.getByTestId('llm-budget-summary')).toContainText('Consommés');
    clean(watch);
  });
});

test.describe('project: keys, documentation assistant, code assistant', () => {
  test('a gateway key is shown only once', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/llm-keys`);
    await expect(page.getByTestId('llm-keys')).toContainText('job-resume-incidents');
    await page.getByTestId('resource-list-primary-action').click();
    await page.locator('#field-name').fill('trial-job');
    await page.getByTestId('llm-key-form-submit').click();
    const secret = page.getByTestId('llm-key-secret');
    await expect(secret).toContainText('gk1.energie-demo.');
    const key = (await secret.textContent()) ?? '';
    await shoot(page, 'keys-revelation');
    await page.getByTestId('llm-key-done').click();
    await expect(secret).toHaveCount(0);
    expect(await page.locator('body').textContent()).not.toContain(key);
    await expect(page.getByTestId('llm-keys')).toContainText('trial-job');
    clean(watch);
  });

  test('sourced conversation: clickable citations, then adding a text', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/assistant`);
    await expect(page.getByTestId('rag-indexes')).toContainText('doc-exploitation');
    await page.goto(`${PROJECT}/assistant/rag_doc_exploitation`);
    await expect(page.getByTestId('rag-chat')).toBeVisible();
    await page.locator('#field-question').fill('Que faire en cas d’incident sur un poste source ?');
    await page.getByTestId('rag-chat-form-submit').click();
    const answer = page.getByTestId('rag-answer-0');
    await expect(answer.getByTestId('rag-answer-0-cite-1')).toBeVisible();
    await answer.getByTestId('rag-answer-0-cite-1').click();
    await expect(answer.getByTestId('rag-answer-0-source-1')).toHaveAttribute('data-cited', 'true');
    await shoot(page, 'assistant-conversation');

    await page.getByTestId('tab-documents').click();
    await expect(page.getByTestId('rag-documents')).toContainText('Substation incident procedure');
    await page.getByTestId('rag-add-text-open').click();
    await page.locator('#field-title').fill('Note de quart');
    await page.locator('#field-content').fill('Le poste de Saint-Denis est en maintenance jusqu’à vendredi.');
    await page.getByTestId('rag-text-form-submit').click();
    await expect(page.getByTestId('rag-documents')).toContainText('Note de quart');
    await shoot(page, 'assistant-documents');

    // Budget exhausted: 429 stated and translated, with the delay.
    await page.getByTestId('tab-chat').click();
    await page.locator('#field-question').fill('budget épuisé ?');
    await page.getByTestId('rag-chat-form-submit').click();
    await expect(page.getByTestId('rag-chat-error')).toHaveAttribute('data-code', 'llm_quota_exceeded');
    await expect(page.getByTestId('rag-chat-error')).toContainText('120');
    clean(watch, [/status of 429/u]);
  });

  test('code assistant: tool page, and prefilled panel of a job', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/code-assistant`);
    await page.locator('#field-instruction').fill('Average consumption per region');
    await page.getByTestId('code-assistant-form-submit').click();
    await expect(page.getByTestId('code-assistant-result')).toContainText('groupby');
    await shoot(page, 'assistant-code');

    await page.goto(`${PROJECT}/jobs/job_8f2c`);
    await page.getByTestId('job-code-assistant').click();
    await expect(page.getByTestId('job-code-assistant-panel')).toBeVisible();
    clean(watch);
  });
});

test.describe('governed agents', () => {
  test('connected agents and LIVE activity feed (SSE)', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/agents`);
    await expect(page.getByTestId('agents-list')).toContainText('agent-mcp');
    await expect(page.getByTestId('agents-list')).toContainText('Révoqué');
    await expect(page.getByTestId('agent-feed-mode')).toHaveAttribute('data-mode', 'live');
    const before = await page.getByTestId('agent-event').count();
    // The mock pushes an `agent-call` every 4 s on the open stream.
    await expect
      .poll(() => page.getByTestId('agent-event').count(), { timeout: 15_000 })
      .toBeGreaterThan(before);
    await expect(page.getByTestId('validations-count')).toHaveText('2');
    await shoot(page, 'agents-fil-direct');
    clean(watch);
  });

  test('approval: frozen body, Approve; token too old → sign in again then decision replayed', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/agents`);
    await page.getByTestId('tab-validations').click();
    await expect(page.getByTestId('approvals-list')).toContainText('deleteJobById');
    await shoot(page, 'validations-list');

    await page.goto(`${PROJECT}/approvals/apr_create_job`);
    await expect(page.getByTestId('approval-body')).toContainText('conso-anomalies');
    await shoot(page, 'validation-detail');

    // Token issued an hour ago: the decision requires a sign-in less than 5 minutes old.
    await page.goto(`${PROJECT}/approvals/apr_delete_job`);
    await expect(page.getByTestId('approval-status')).toHaveAttribute('data-status', 'pending');
    await page.evaluate((tenant) => {
      const key = `graal.auth.mock.${tenant}`;
      const session = JSON.parse(window.sessionStorage.getItem(key) ?? '{}') as { accessToken: string };
      session.accessToken = `mock.${tenant}.${Math.floor(Date.now() / 1000) - 3600}`;
      window.sessionStorage.setItem(key, JSON.stringify(session));
    }, TENANT);
    await page.reload();
    await page.getByTestId('approval-approve').click();
    await page.locator('#field-comment').fill('Job obsolète, d’accord.');
    await page.getByTestId('approval-form-submit').click();
    // 401 REAUTHENTICATION_REQUIRED → /callback (sign-in restarted) → back to the approval,
    // and the decision is sent on its own: the page ends up "Approved".
    await page.waitForURL((url) => url.pathname === '/callback');
    await atPath(page, `${PROJECT}/approvals/apr_delete_job`);
    await expect(page.getByTestId('approval-status')).toHaveAttribute('data-status', 'approved');
    await expect(page.getByTestId('approval-summary')).toContainText('Job obsolète');
    await shoot(page, 'validation-approved-after-reconnection');
    clean(watch, [/status of 401/u]);
  });

  test('policies: revoke with a reason, restore', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/agent-policies`);
    await expect(page.getByTestId('policies-list')).toContainText('ci-deploy-bot');
    await shoot(page, 'policies');
    await page.goto(`/${TENANT}/agent-policies/pol_agent_mcp`);
    await expect(page.getByTestId('policy-summary')).toContainText('delete*');
    await page.getByTestId('policy-revoke').click();
    await page.locator('#field-reason').fill('Retry loop detected');
    await page.getByTestId('policy-revoke-form-submit').click();
    await expect(page.getByTestId('policy-revoked')).toContainText('Retry loop detected');
    // Wait for the dialog to finish closing BEFORE the capture: `shoot` cuts animations, and
    // a Radix overlay in the middle of closing would then stay on the page (capture artifact).
    await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
    await shoot(page, 'policy-revoked');
    await page.getByTestId('policy-restore').click();
    await page.getByTestId('policy-restore-dialog-confirm').click();
    await expect(page.getByTestId('policy-revoked')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('assistants in the existing screens', () => {
  test('low-code editor: “Describe the pipeline”, verified DAG, loaded into the canvas', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    await page.getByTestId('editor-describe').click();
    await page
      .locator('#field-description')
      .fill('Joindre consommation et température, moyenne par région et par mois');
    await page.getByTestId('pipeline-form-submit').click();
    await expect(page.getByTestId('pipeline-result')).toHaveAttribute('data-status', 'valid');
    await shoot(page, 'editor-describe-pipeline');
    await page.getByTestId('pipeline-load').click();
    await expect(page.getByTestId('pipeline-dialog')).toHaveCount(0);
    await expect(page.getByTestId('editor-save')).toBeEnabled();
    clean(watch);
  });

  test('catalog: “Generate the description”, preview, written to the catalog, “generated” badge', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog/raw/energie_demo/eco2mix`);
    await expect(page.getByTestId('catalog-description-generated')).toHaveCount(0);
    await page.getByTestId('catalog-describe').click();
    await page.getByTestId('describe-form-submit').click();
    await expect(page.getByTestId('describe-text')).toContainText('eco2mix');
    await shoot(page, 'catalog-description-preview');
    await page.getByTestId('describe-apply').click();
    await expect(page.getByTestId('catalog-description-generated')).toBeVisible();
    await shoot(page, 'catalog-description-generated');
    clean(watch);
  });
});
