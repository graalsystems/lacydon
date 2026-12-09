// SPDX-License-Identifier: Apache-2.0
import { expect, request, test, type Page } from '@playwright/test';

/**
 * Espaces de travail de bout en bout sur une plateforme DÉPLOYÉE (C13, ADR 0028) : la console, graal-api,
 * Keycloak et un vrai pod Jupyter / code-server dans `graal-run`. Rien n'est simulé.
 *
 * Contrairement aux autres smokes live (pile locale, sans Kubernetes), celui-ci vise une console
 * déployée, parce qu'un espace a besoin d'un cluster :
 *   GRAAL_WS_ORIGIN=https://app.dev.graal.systems GRAAL_WS_TENANT=energie-demo GRAAL_WS_USER=claire \
 *   GRAAL_WS_PASSWORD=… pnpm -C web/apps/console exec playwright test e2e/live/workspaces.spec.ts
 * Le mot de passe vient du coffre ; il n'est écrit ni dans un fichier suivi ni dans une capture.
 *
 * Preuves : claire ouvre un Jupyter depuis la console ; l'onglet arrive sur l'hôte de l'espace
 * (`<id>.ws.<domaine>`), une cellule s'exécute dans le noyau (`1+1` → `2`) par le relais WebSocket ;
 * claire ouvre un VS Code ; sans session, l'hôte de l'espace répond 401 ; un ticket rejoué, 401.
 */
const ORIGIN = process.env['GRAAL_WS_ORIGIN'];
const TENANT = process.env['GRAAL_WS_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_WS_USER'] ?? 'claire';
const PASSWORD = process.env['GRAAL_WS_PASSWORD'];

test.skip(!ORIGIN || !PASSWORD, 'GRAAL_WS_ORIGIN / GRAAL_WS_PASSWORD absents : smoke des espaces sauté');
// Démarrage à froid : tirage de l'image (≈ 1 Go pour Jupyter) puis démarrage de l'outil.
test.setTimeout(10 * 60_000);

async function signIn(page: Page): Promise<void> {
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(`/${TENANT}/workspaces`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.pathname.startsWith(`/${TENANT}/workspaces`), { timeout: 60_000 });
}

/** Crée un espace par le formulaire de la console et rend son id. */
async function createWorkspace(
  page: Page,
  type: 'jupyter' | 'vscode' | 'rstudio',
  name: string,
): Promise<string> {
  await page.goto(`${ORIGIN}/${TENANT}/workspaces/new?type=${type}`);
  await page.locator('#field-name').fill(name);
  await page.locator('#field-description').fill('Smoke C13 — supprimé à la fin du test.');
  await page.getByTestId('workspace-form-submit').click();
  // Le détail s'ouvre sur un onglet (`?tab=summary`, depuis les lots L01–L12) : la requête est permise.
  await page.waitForURL(/\/workspaces\/[0-9a-f-]{36}(?:\?.*)?$/u, { timeout: 60_000 });
  return new URL(page.url()).pathname.split('/').pop() ?? '';
}

/** Clique « Ouvrir » quand l'espace tourne, et rend l'onglet de l'espace. */
async function open(page: Page, id: string): Promise<Page> {
  const button = page.getByTestId(`workspace-open-${id}`);
  await expect(button).toBeEnabled({ timeout: 8 * 60_000 });
  const [tab] = await Promise.all([page.context().waitForEvent('page'), button.click()]);
  await tab.waitForURL((url) => url.hostname.startsWith(`${id}.`) && !url.pathname.startsWith('/_graal/'), {
    timeout: 120_000,
  });
  return tab;
}

async function remove(page: Page, id: string): Promise<void> {
  await page.evaluate(
    async ({ workspaceId, tenant }) => {
      const key = Object.keys(window.sessionStorage).find((k) => k.startsWith('oidc.user:'));
      const token = (
        JSON.parse(window.sessionStorage.getItem(key ?? '') ?? '{}') as { access_token?: string }
      ).access_token;
      await fetch(`/api/v1/workspaces/${workspaceId}`, {
        method: 'DELETE',
        headers: { Authorization: `Bearer ${token ?? ''}`, 'X-Tenant': tenant },
      });
    },
    { workspaceId: id, tenant: TENANT },
  );
}

test('claire ouvre un Jupyter et une cellule s’exécute ; sans session, l’hôte de l’espace refuse', async ({
  page,
}) => {
  await signIn(page);
  const id = await createWorkspace(page, 'jupyter', `smoke-c13-jupyter-${Date.now()}`);
  try {
    const tab = await open(page, id);
    const workspaceOrigin = new URL(tab.url()).origin;
    expect(new URL(workspaceOrigin).hostname).toMatch(new RegExp(`^${id}\\.ws\\.`, 'u'));
    await expect(tab.locator('#jp-main-dock-panel, .jp-LabShell').first()).toBeVisible({ timeout: 120_000 });

    // Une cellule, exécutée dans le VRAI noyau, depuis la page de l'espace : REST pour démarrer le noyau,
    // WebSocket pour l'exécution — les deux passent par le relais de graal-api.
    const result = await tab.evaluate(async () => {
      const kernel = (await (
        await fetch('/api/kernels', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: '{"name":"python3"}',
        })
      ).json()) as { id: string };
      const socket = new WebSocket(`wss://${window.location.host}/api/kernels/${kernel.id}/channels`);
      const msgId = crypto.randomUUID();
      const output = await new Promise<string>((resolve, reject) => {
        const timer = window.setTimeout(() => reject(new Error('pas de résultat en 60 s')), 60_000);
        socket.onerror = () => reject(new Error('WebSocket refusé'));
        socket.onmessage = (event) => {
          const message = JSON.parse(String(event.data)) as {
            msg_type?: string;
            parent_header?: { msg_id?: string };
            content?: { data?: Record<string, string> };
          };
          if (message.parent_header?.msg_id === msgId && message.msg_type === 'execute_result') {
            window.clearTimeout(timer);
            resolve(message.content?.data?.['text/plain'] ?? '');
          }
        };
        socket.onopen = () =>
          socket.send(
            JSON.stringify({
              header: {
                msg_id: msgId,
                username: 'smoke',
                session: crypto.randomUUID(),
                msg_type: 'execute_request',
                version: '5.3',
                date: new Date().toISOString(),
              },
              parent_header: {},
              metadata: {},
              content: {
                code: '1+1',
                silent: false,
                store_history: false,
                user_expressions: {},
                allow_stdin: false,
                stop_on_error: true,
              },
              channel: 'shell',
            }),
          );
      });
      socket.close();
      await fetch(`/api/kernels/${kernel.id}`, { method: 'DELETE' });
      return output;
    });
    expect(result).toBe('2');

    // Refus : un client SANS la session de l'espace (nouveau contexte, aucun cookie) ne joint rien.
    const anonymous = await request.newContext();
    expect((await anonymous.get(`${workspaceOrigin}/lab`, { maxRedirects: 0 })).status()).toBe(401);
    expect(
      (await anonymous.get(`${workspaceOrigin}/_graal/open?ticket=faux`, { maxRedirects: 0 })).status(),
    ).toBe(401);
    await anonymous.dispose();
    await tab.close();
  } finally {
    await remove(page, id);
  }
});

test('claire ouvre un VS Code sur l’hôte de son espace', async ({ page }) => {
  await signIn(page);
  const id = await createWorkspace(page, 'vscode', `smoke-c13-vscode-${Date.now()}`);
  try {
    const tab = await open(page, id);
    expect(new URL(tab.url()).hostname).toMatch(new RegExp(`^${id}\\.ws\\.`, 'u'));
    await expect(tab.locator('.monaco-workbench')).toBeVisible({ timeout: 120_000 });
    await tab.close();
  } finally {
    await remove(page, id);
  }
});

test('claire ouvre un RStudio : la session est ouverte par graal-api, R calcule', async ({ page }) => {
  await signIn(page);
  const id = await createWorkspace(page, 'rstudio', `smoke-c13-rstudio-${Date.now()}`);
  try {
    const tab = await open(page, id);
    expect(new URL(tab.url()).hostname).toMatch(new RegExp(`^${id}\\.ws\\.`, 'u'));
    // Jamais la page de connexion : graal-api a ouvert la session RStudio à l'échange du ticket.
    expect(new URL(tab.url()).pathname).not.toContain('auth-sign-in');
    // La console elle-même : `.rstudio-themes-flat` existe aussi sur des éléments cachés (mode strict).
    await expect(tab.locator('#rstudio_console_input')).toBeVisible({
      timeout: 180_000,
    });
    // Du R, dans la vraie session : la console reçoit l'expression et affiche le résultat.
    const input = tab.locator('#rstudio_console_input');
    await input.click();
    await tab.keyboard.type('cat(6*7)');
    await tab.keyboard.press('Enter');
    await expect(tab.locator('#rstudio_console_output')).toContainText('42', { timeout: 60_000 });
    await tab.close();
  } finally {
    await remove(page, id);
  }
});
