// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Lot L08 — agents gouvernés et IA souveraine (ADR 0080), sur les mocks MSW (`mocks/ai-handlers.ts`) :
 *   - Administration → Passerelle LLM : modèles (fournisseurs, test de connexion), budgets, journal ;
 *   - Projet → Clés de la passerelle (la clé une fois), Assistant documentaire (conversation sourcée,
 *     documents), Agents (fil EN DIRECT par SSE), Validations (décision, ré-authentification, rejeu) ;
 *   - Administration → Politiques d'agents (révoquer avec motif, rétablir) ;
 *   - Éditeur low-code « Décrire le pipeline », catalogue « Générer la description », assistant de code.
 *
 * Definition of done : chaque route se rend SANS erreur de console, et laisse une capture dans
 * `docs/porting/captures/l08-*.png`. L'état du mock vit dans la page : `page.goto` le remet à zéro.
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

/** Aucune erreur de console ; les ressources en échec attendues seulement (un 401 ou 429 voulu). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('passerelle LLM', () => {
  test('modèles, test de connexion, budgets et journal ; mention du masquage', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/llm`);
    await expect(page.getByTestId('llm-gateway')).toBeVisible();
    await expect(page.getByTestId('llm-pii-notice').first()).toContainText('Données personnelles masquées');
    // Entrée de navigation gardée par `/llm/admin` : visible pour l'administratrice.
    await expect(
      page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Passerelle LLM' }),
    ).toBeVisible();
    await expect(page.getByTestId('llm-providers')).toContainText('Modèles de la plateforme');
    await expect(page.getByTestId('llm-models')).toContainText('mistral-small');
    await shoot(page, 'passerelle-modeles');

    await page.getByTestId('tab-budgets').click();
    await expect(page.getByTestId('llm-budget-meter-prj_conso')).toBeVisible();
    await expect(page.getByTestId('llm-budgets')).toContainText('Défaut de la plateforme');
    await shoot(page, 'passerelle-budgets');

    await page.getByTestId('tab-usages').click();
    await expect(page.getByTestId('llm-usages')).toContainText('llm_quota_exceeded');
    await expect(page.getByTestId('llm-usages')).toContainText('masqué');
    await shoot(page, 'passerelle-journal');

    // Un fournisseur du locataire : test de connexion.
    await page.goto(`/${TENANT}/llm/providers/prv_ollama_dc`);
    await page.getByTestId('llm-provider-check-run').click();
    await expect(page.getByTestId('llm-provider-check-result')).toHaveAttribute('data-reachable', 'true');
    await shoot(page, 'passerelle-fournisseur');

    // Le budget d'un projet : consommation de la fenêtre.
    await page.goto(`/${TENANT}/llm/budgets/prj_conso`);
    await expect(page.getByTestId('llm-budget-meter')).toBeVisible();
    await expect(page.getByTestId('llm-budget-summary')).toContainText('Consommés');
    clean(watch);
  });
});

test.describe('projet : clés, assistant documentaire, assistant de code', () => {
  test('une clé de passerelle n’est affichée qu’une fois', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/llm-keys`);
    await expect(page.getByTestId('llm-keys')).toContainText('job-resume-incidents');
    await page.getByTestId('resource-list-primary-action').click();
    await page.locator('#field-name').fill('job-essai');
    await page.getByTestId('llm-key-form-submit').click();
    const secret = page.getByTestId('llm-key-secret');
    await expect(secret).toContainText('gk1.energie-demo.');
    const key = (await secret.textContent()) ?? '';
    await shoot(page, 'cles-revelation');
    await page.getByTestId('llm-key-done').click();
    await expect(secret).toHaveCount(0);
    expect(await page.locator('body').textContent()).not.toContain(key);
    await expect(page.getByTestId('llm-keys')).toContainText('job-essai');
    clean(watch);
  });

  test('conversation sourcée : citations cliquables, puis ajout d’un texte', async ({ page }) => {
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
    await expect(page.getByTestId('rag-documents')).toContainText('Procédure incident poste source');
    await page.getByTestId('rag-add-text-open').click();
    await page.locator('#field-title').fill('Note de quart');
    await page.locator('#field-content').fill('Le poste de Saint-Denis est en maintenance jusqu’à vendredi.');
    await page.getByTestId('rag-text-form-submit').click();
    await expect(page.getByTestId('rag-documents')).toContainText('Note de quart');
    await shoot(page, 'assistant-documents');

    // Budget épuisé : 429 dit et traduit, avec le délai.
    await page.getByTestId('tab-chat').click();
    await page.locator('#field-question').fill('budget épuisé ?');
    await page.getByTestId('rag-chat-form-submit').click();
    await expect(page.getByTestId('rag-chat-error')).toHaveAttribute('data-code', 'llm_quota_exceeded');
    await expect(page.getByTestId('rag-chat-error')).toContainText('120');
    clean(watch, [/status of 429/u]);
  });

  test('assistant de code : page outil, et panneau d’un job prérempli', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/code-assistant`);
    await page.locator('#field-instruction').fill('Moyenne de la consommation par région');
    await page.getByTestId('code-assistant-form-submit').click();
    await expect(page.getByTestId('code-assistant-result')).toContainText('groupby');
    await shoot(page, 'assistant-code');

    await page.goto(`${PROJECT}/jobs/job_8f2c`);
    await page.getByTestId('job-code-assistant').click();
    await expect(page.getByTestId('job-code-assistant-panel')).toBeVisible();
    clean(watch);
  });
});

test.describe('agents gouvernés', () => {
  test('agents connectés et fil d’activité EN DIRECT (SSE)', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/agents`);
    await expect(page.getByTestId('agents-list')).toContainText('agent-mcp');
    await expect(page.getByTestId('agents-list')).toContainText('Révoqué');
    await expect(page.getByTestId('agent-feed-mode')).toHaveAttribute('data-mode', 'live');
    const before = await page.getByTestId('agent-event').count();
    // Le mock pousse un `agent-call` toutes les 4 s sur le flux ouvert.
    await expect
      .poll(() => page.getByTestId('agent-event').count(), { timeout: 15_000 })
      .toBeGreaterThan(before);
    await expect(page.getByTestId('validations-count')).toHaveText('2');
    await shoot(page, 'agents-fil-direct');
    clean(watch);
  });

  test('validation : corps figé, Approuver ; jeton trop ancien → reconnexion puis décision rejouée', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `${PROJECT}/agents`);
    await page.getByTestId('tab-validations').click();
    await expect(page.getByTestId('approvals-list')).toContainText('deleteJobById');
    await shoot(page, 'validations-liste');

    await page.goto(`${PROJECT}/approvals/apr_create_job`);
    await expect(page.getByTestId('approval-body')).toContainText('conso-anomalies');
    await shoot(page, 'validation-detail');

    // Jeton émis il y a une heure : la décision exige une connexion de moins de 5 minutes.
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
    // 401 REAUTHENTICATION_REQUIRED → /callback (connexion relancée) → retour sur la validation,
    // et la décision part seule : la page finit « Approuvée ».
    await page.waitForURL((url) => url.pathname === '/callback');
    await atPath(page, `${PROJECT}/approvals/apr_delete_job`);
    await expect(page.getByTestId('approval-status')).toHaveAttribute('data-status', 'approved');
    await expect(page.getByTestId('approval-summary')).toContainText('Job obsolète');
    await shoot(page, 'validation-approuvee-apres-reconnexion');
    clean(watch, [/status of 401/u]);
  });

  test('politiques : révoquer avec motif, rétablir', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/agent-policies`);
    await expect(page.getByTestId('policies-list')).toContainText('ci-deploy-bot');
    await shoot(page, 'politiques');
    await page.goto(`/${TENANT}/agent-policies/pol_agent_mcp`);
    await expect(page.getByTestId('policy-summary')).toContainText('delete*');
    await page.getByTestId('policy-revoke').click();
    await page.locator('#field-reason').fill('Boucle de relances détectée');
    await page.getByTestId('policy-revoke-form-submit').click();
    await expect(page.getByTestId('policy-revoked')).toContainText('Boucle de relances détectée');
    // Attendre la fin de la fermeture du dialogue AVANT la capture : `shoot` coupe les animations, et
    // un voile Radix en cours de fermeture resterait alors posé sur la page (artefact de capture).
    await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
    await shoot(page, 'politique-revoquee');
    await page.getByTestId('policy-restore').click();
    await page.getByTestId('policy-restore-dialog-confirm').click();
    await expect(page.getByTestId('policy-revoked')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('assistants dans les écrans existants', () => {
  test('éditeur low-code : « Décrire le pipeline », DAG vérifié, chargé dans le canevas', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/editor/gph_conso`);
    await page.getByTestId('editor-describe').click();
    await page
      .locator('#field-description')
      .fill('Joindre consommation et température, moyenne par région et par mois');
    await page.getByTestId('pipeline-form-submit').click();
    await expect(page.getByTestId('pipeline-result')).toHaveAttribute('data-status', 'valid');
    await shoot(page, 'editeur-decrire-pipeline');
    await page.getByTestId('pipeline-load').click();
    await expect(page.getByTestId('pipeline-dialog')).toHaveCount(0);
    await expect(page.getByTestId('editor-save')).toBeEnabled();
    clean(watch);
  });

  test('catalogue : « Générer la description », aperçu, écrit au catalogue, badge « générée »', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog/raw/energie_demo/eco2mix`);
    await expect(page.getByTestId('catalog-description-generated')).toHaveCount(0);
    await page.getByTestId('catalog-describe').click();
    await page.getByTestId('describe-form-submit').click();
    await expect(page.getByTestId('describe-text')).toContainText('eco2mix');
    await shoot(page, 'catalogue-description-apercu');
    await page.getByTestId('describe-apply').click();
    await expect(page.getByTestId('catalog-description-generated')).toBeVisible();
    await shoot(page, 'catalogue-description-generee');
    clean(watch);
  });
});
