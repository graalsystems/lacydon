// SPDX-License-Identifier: Apache-2.0
import { expect, request, test, type Page } from '@playwright/test';

/**
 * End-to-end workspaces on a DEPLOYED platform (C13, ADR 0028): the console, graal-api,
 * Keycloak and a real Jupyter / code-server pod in `graal-run`. Nothing is simulated.
 *
 * Unlike the other live smoke tests (local stack, without Kubernetes), this one targets a
 * deployed console, because a workspace needs a cluster:
 *   GRAAL_WS_ORIGIN=https://app.dev.graal.systems GRAAL_WS_TENANT=energie-demo GRAAL_WS_USER=claire \
 *   GRAAL_WS_PASSWORD=… pnpm -C web/apps/console exec playwright test e2e/live/workspaces.spec.ts
 * The password comes from the vault; it is written neither to a tracked file nor to a capture.
 *
 * Proofs: claire opens a Jupyter from the console; the tab arrives on the workspace host
 * (`<id>.ws.<domain>`), a cell runs in the kernel (`1+1` → `2`) through the WebSocket relay;
 * claire opens a VS Code; without a session, the workspace host answers 401; a replayed ticket, 401.
 */
const ORIGIN = process.env['GRAAL_WS_ORIGIN'];
const TENANT = process.env['GRAAL_WS_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_WS_USER'] ?? 'claire';
const PASSWORD = process.env['GRAAL_WS_PASSWORD'];

test.skip(!ORIGIN || !PASSWORD, 'GRAAL_WS_ORIGIN / GRAAL_WS_PASSWORD not set: workspaces smoke test skipped');
// Cold start: image pull (≈ 1 GB for Jupyter) then tool startup.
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

/** Creates a workspace through the console form and returns its id. */
async function createWorkspace(
  page: Page,
  type: 'jupyter' | 'vscode' | 'rstudio',
  name: string,
): Promise<string> {
  await page.goto(`${ORIGIN}/${TENANT}/workspaces/new?type=${type}`);
  await page.locator('#field-name').fill(name);
  await page.locator('#field-description').fill('Smoke C13 — supprimé à la fin du test.');
  await page.getByTestId('workspace-form-submit').click();
  // The detail opens on a tab (`?tab=summary`, since lots L01–L12): the query is allowed.
  await page.waitForURL(/\/workspaces\/[0-9a-f-]{36}(?:\?.*)?$/u, { timeout: 60_000 });
  return new URL(page.url()).pathname.split('/').pop() ?? '';
}

/** Clicks "Open" when the workspace is running, and returns the workspace tab. */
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

test('claire opens a Jupyter and a cell executes; without a session, the workspace host refuses', async ({
  page,
}) => {
  await signIn(page);
  const id = await createWorkspace(page, 'jupyter', `smoke-c13-jupyter-${Date.now()}`);
  try {
    const tab = await open(page, id);
    const workspaceOrigin = new URL(tab.url()).origin;
    expect(new URL(workspaceOrigin).hostname).toMatch(new RegExp(`^${id}\\.ws\\.`, 'u'));
    await expect(tab.locator('#jp-main-dock-panel, .jp-LabShell').first()).toBeVisible({ timeout: 120_000 });

    // A cell, run in the REAL kernel, from the workspace page: REST to start the kernel,
    // WebSocket for execution — both go through the graal-api relay.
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
        const timer = window.setTimeout(() => reject(new Error('no result within 60 s')), 60_000);
        socket.onerror = () => reject(new Error('WebSocket refused'));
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

    // Refusal: a client WITHOUT the workspace session (new context, no cookie) reaches nothing.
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

test('claire opens a VS Code on the host of their workspace', async ({ page }) => {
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

test('claire opens an RStudio: the session is opened by graal-api, R computes', async ({ page }) => {
  await signIn(page);
  const id = await createWorkspace(page, 'rstudio', `smoke-c13-rstudio-${Date.now()}`);
  try {
    const tab = await open(page, id);
    expect(new URL(tab.url()).hostname).toMatch(new RegExp(`^${id}\\.ws\\.`, 'u'));
    // Never the login page: graal-api opened the RStudio session when exchanging the ticket.
    expect(new URL(tab.url()).pathname).not.toContain('auth-sign-in');
    // The console itself: `.rstudio-themes-flat` also exists on hidden elements (strict mode).
    await expect(tab.locator('#rstudio_console_input')).toBeVisible({
      timeout: 180_000,
    });
    // Some R, in the real session: the console receives the expression and displays the result.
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
