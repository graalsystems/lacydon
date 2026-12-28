// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the **console L5 lot — Administration and execution** (27/09 review: §4 front-end side of C11,
 * C13, C20, §1 "Console"): activity (notifications), usage and costs, quotas and capacity,
 * support, firewall, infrastructures, instance types, runtimes, devices, bridges, streams,
 * workspaces (Jupyter, VS Code, RStudio) and serving endpoints. Then: NO inert navigation
 * entry left.
 *
 * Repository definition of done: every route renders **without a single console error** and leaves
 * an `l5-*.png` capture in `docs/design/routes/`. Everything goes through MSW (`admin-handlers.ts`,
 * `workloads-handlers.ts`). The mock state lives in the page: after a gesture that changes it, we
 * navigate back through the application, never with `page.goto`.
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

async function signIn(page: Page, target: string, tenant = TENANT) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(tenant);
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

/** No console error; only the expected failed resources (an intended 501). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('no inert entry AT ALL: every sidebar entry is a link that opens its screen', async ({ page }) => {
    // ADR 0114 (KG2e): without a KDC, the "Kerberos" screen opens on the "no KDC" 404 (creation), logged by
    // Chromium. The `demo` scenario gives it a KDC: the page opens without any failed resource.
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.kerberos', 'demo'));
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    const nav = page.getByRole('navigation', { name: NAV });
    // No disabled button in the navigation: all entries are links.
    await expect(nav.locator('[data-sidebar="menu-button"]:disabled')).toHaveCount(0);
    const expected: [string, string][] = [
      ['Activité', `/${TENANT}/notifications`],
      ['Streams', `/${TENANT}/streams`],
      ['Jupyter', `/${TENANT}/jupyter`],
      ['VS Code', `/${TENANT}/vscode`],
      ['RStudio', `/${TENANT}/rstudio`],
      ['Endpoints', `${PROJECT}/endpoints`],
      ['Infrastructures', `/${TENANT}/resources/infrastructures`],
      ['Types d’instance', `/${TENANT}/resources/instance-types`],
      ['Runtimes', `/${TENANT}/runtimes`],
      ['Appareils', `/${TENANT}/resources/devices`],
      ['Bridges', `/${TENANT}/bridges`],
      ['Pare-feu', `/${TENANT}/firewall`],
      ['Marque blanche', `/${TENANT}/branding`],
      ['Double facteur', `/${TENANT}/mfa`],
      ['Kerberos', `/${TENANT}/kerberos`],
      ['Usage et coûts', `/${TENANT}/usage`],
      ['Quotas et capacité', `/${TENANT}/resources/quotas`],
      ['Support', `/${TENANT}/support`],
    ];
    for (const [label, href] of expected)
      await expect(nav.getByRole('link', { name: label, exact: true })).toHaveAttribute('href', href);
    // Each navigation link opens a screen (and not the router's error page).
    const hrefs = await nav
      .getByRole('link')
      .evaluateAll((links) => links.map((link) => link.getAttribute('href') ?? ''));
    // 32 since R2.4 ("Audit trail"), 35 since lot L01 (billing), 36 since F9.11
    // ("White label"), 37 since F8.8 ("Two-factor"), 38 since orchestration
    // ("Triggers"), 44 since lot L08 (AI and agents), 46 since lot L07 (connections, lineage):
    // 47 with the sessions of lot L02 (14/10 integration), 48 with the glossary (catalog
    // governance), 49 with "Subscription" (ADR 0089, self-hosted and platform administrator): the same count
    // as `nav-targets.test.ts`; 50 with "Pricing" (ADR 0089); Camille holds `/llm/admin` and `/agent/read`, no
    // entry is hidden; 51 with "Secret store" (ADR 0095, `/tenant/admin`); 52 with "Kerberos" (ADR 0114);
    // 54 with "Storage" and "Storage engines" (ADR 0120); 55 with "Kerberos identities" (ADR 0114, lot K2;
    // "Kerberos" is therefore searched by its EXACT name).
    expect(hrefs).toHaveLength(55);
    for (const [label, href] of expected) {
      // 2026-11-04 ("Project" block): outside a project, the sidebar does not list the project entries;
      // we reopen the project before clicking one.
      if (href.startsWith(`${PROJECT}/`)) {
        await page.goto(PROJECT);
        await expect(nav).toBeVisible();
      }
      await nav.getByRole('link', { name: label, exact: true }).click();
      await expect(page.locator('main h1').first()).toBeVisible();
      await expect(page.getByText('Not Found')).toHaveCount(0);
    }
    await shoot(page, 'l5-navigation');
    clean(watch);
  });
});

test.describe('activity', () => {
  test('notifications page: Agent badge, filter, mark all as read', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/notifications`);
    const list = page.getByTestId('notifications-list');
    await expect(list.getByRole('row').nth(1)).toBeVisible();
    await expect(list).toContainText('agent-mcp');
    await shoot(page, 'l5-activity');
    await page.getByTestId('notifications-mark-read').click();
    await expect(page.getByTestId('notifications-mark-read')).toBeDisabled();
    // The bell follows: no more "unread" badge.
    await expect(page.getByTestId('notifications-unread')).toHaveCount(0);
    clean(watch);
  });

  test('mark all as read in the bell holds on the page, and after the tab is closed', async ({
    page,
    context,
  }) => {
    // Not `/overview`: it goes on to a project, and the bell opened before that closes with its page.
    await signIn(page, PROJECT);
    await page.getByRole('button', { name: /^Notifications/u }).click();
    await page.getByRole('button', { name: 'Tout marquer comme lu' }).click();
    await expect(page.getByTestId('notifications-unread')).toHaveCount(0);

    // A new tab shares nothing of the first but `localStorage`.
    const next = await context.newPage();
    const watch = watchConsole(next);
    await signIn(next, `/${TENANT}/notifications`);
    await expect(next.getByTestId('notifications-list').getByRole('row').nth(1)).toBeVisible();
    await expect(next.getByTestId('notifications-mark-read')).toBeDisabled();
    await expect(next.getByTestId('notifications-unread')).toHaveCount(0);
    await next.reload();
    await expect(next.getByTestId('notifications-list').getByRole('row').nth(1)).toBeVisible();
    await expect(next.getByTestId('notifications-mark-read')).toBeDisabled();
    await expect(next.getByTestId('notifications-unread')).toHaveCount(0);
    clean(watch);
  });

  test('the focus stays on its row when a notification arrives while the list is full', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    /** As a sender does; the mock keeps the last 100 and the bell loads 20. */
    const send = (runs: number[]) =>
      page.evaluate(async (numbers) => {
        for (const number of numbers) {
          await fetch('/api/v1/notifications', {
            method: 'POST',
            headers: { 'Content-Type': 'application/vnd.graal.systems.v1.notification+json' },
            body: JSON.stringify({ subject: `run ${number}.`, body: 'done', link: `/jobs/j/runs/${number}` }),
          });
        }
      }, runs);
    await send(Array.from({ length: 20 }, (_, index) => index + 1));
    await page.getByRole('button', { name: /^Notifications/u }).click();
    const bell = page.getByRole('dialog');
    await expect(bell.getByText('20+ non lues')).toBeVisible();
    const row = bell.getByRole('link', { name: /run 10\./u });
    await row.focus();
    await expect(row).toBeFocused();

    await send([21]);
    // Read again every 4 s: the oldest row leaves, the new one comes first.
    await expect(bell.getByRole('link', { name: /run 21\./u })).toBeVisible({ timeout: 15_000 });
    await expect(bell.getByRole('link', { name: /run 1\./u })).toHaveCount(0);
    await expect(row).toBeFocused();
    clean(watch);
  });
});

test.describe('usage and costs', () => {
  test('tenant: total, cost per day, costs per project, consumption; then one project', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/usage`);
    await expect(page.getByTestId('usage-tenant-total')).toContainText('€');
    await expect(page.getByTestId('usage-tenant-chart-bar')).toHaveCount(30);
    await expect(
      page.getByTestId('usage-projects').getByRole('row', { name: /conso-energie/u }),
    ).toContainText('€');
    await expect(page.getByTestId('usage-lines')).toContainText('Standard_General_D4_v1');
    // F8.12: "Costs per project" in ONE call (GET /costs/projects) — breakdown by type, a
    // "No project" row (a workspace without a project), unpriced products named.
    const byProject = page.getByTestId('usage-projects');
    await expect(byProject.getByRole('row', { name: /conso-energie/u })).toContainText('Instances');
    await expect(page.getByTestId('usage-projects-none')).toHaveText('Sans projet');
    await expect(page.getByTestId('usage-unpriced-prj_reseau')).toContainText('INSTANCE/Standard_GPU_N16_v2');
    await expect(page.getByTestId('usage-projects-unpriced')).toBeVisible();
    await byProject.scrollIntoViewIfNeeded();
    await shoot(page, 'l9-costs-per-project');
    // The chart by keyboard: the value of a period without hovering.
    await page.getByRole('slider').focus();
    await page.keyboard.press('End');
    await expect(page.getByRole('status').filter({ hasText: '€' })).toBeVisible();
    await shoot(page, 'l5-usage');
    await page
      .getByTestId('usage-projects')
      .getByRole('row', { name: /meteo-references/u })
      .getByRole('link')
      .first()
      .click();
    await atPath(page, `/${TENANT}/projects/prj_meteo/costs`);
    await expect(page.getByTestId('project-costs-total')).toContainText('€');
    await expect(page.getByTestId('project-usage-lines')).toContainText('Standard_Development_D2_v1');
    await shoot(page, 'l5-costs-project');
    clean(watch);
  });
});

test.describe('quotas and capacity', () => {
  test('gauges, capacity; asking for more opens a quota ticket', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/quotas`);
    await expect(page.getByTestId('tenant-capacity')).toContainText('64');
    // The real keys of Quotas.java; 9 devices out of 10 = danger, 17 jobs out of 50 = normal.
    await expect(page.getByTestId('quota-meter-devices.max')).toHaveAttribute('data-level', 'danger');
    await expect(page.getByTestId('quota-meter-jobs.max')).toHaveAttribute('data-level', 'normal');
    // D6: the gauge of running vCPUs = usage (6 vCPUs of running workspaces) against the effective cap (12,
    // set for the organization by the platform); a default cap says so.
    const cpu = page.getByTestId('quotas-list').getByRole('row', { name: /runs\.cpu\.max/u });
    await expect(cpu).toContainText('6');
    await expect(cpu).toContainText('12');
    await expect(cpu).toContainText('Fixé par la plateforme');
    await expect(
      page.getByTestId('quotas-list').getByRole('row', { name: /run\.max\.parallel/u }),
    ).toContainText('Défaut de la plateforme');
    await shoot(page, 'l5-quotas');
    await cpu.getByRole('link').first().click();
    await atPath(page, `/${TENANT}/resources/quotas/runs.cpu.max`);
    await expect(page.getByTestId('quota-pending')).toContainText('Raise the running vCPU limit to 16');
    await page.getByTestId('tab-increase').click();
    await page.locator('#field-newValue').fill('12');
    await page.getByTestId('quota-increase-submit').click();
    await expect(page.locator('#field-newValue-error')).toContainText('Au-dessus de la limite actuelle (12)');
    await page.locator('#field-newValue').fill('24');
    await page.locator('#field-reason').fill('Consolidation régionale du lundi : 12 vCPU sur 12 en pointe.');
    await shoot(page, 'l5-quota-request');
    await page.getByTestId('quota-increase-submit').click();
    await atPath(page, `/${TENANT}/support/tkt_001`);
    await expect(page.getByTestId('ticket-summary')).toContainText('Quota runs.cpu.max → 24');
    clean(watch);
  });
});

test.describe('support', () => {
  test('list, new incident ticket, closing', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/support`);
    await expect(page.getByTestId('tickets-list').getByRole('row', { name: /Run stuck/u })).toContainText(
      'Clos',
    );
    await shoot(page, 'l5-support');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/support/new`);
    await page.locator('#field-title').fill('Le run de conso-regionale reste en file');
    await choose(page, 'severity', 'Critique');
    await choose(page, 'resourceType', 'Job');
    await page.getByTestId('ticket-form-submit').click();
    await expect(page.locator('#field-resourceId-error')).toBeVisible();
    await page.locator('#field-resourceId').fill('job_8f2c');
    await page.locator('#field-description').fill('Depuis 9 h, le run #42 reste « queued ».');
    await shoot(page, 'l5-ticket-new');
    await page.getByTestId('ticket-form-submit').click();
    await atPath(page, `/${TENANT}/support/tkt_001`);
    // The resource concerned is named and linked (`ResourceRef`), no longer shown as `job/job_8f2c`.
    await expect(page.getByTestId('ticket-summary')).toContainText('conso-regionale-daily');
    await expect(page.getByTestId('ticket-summary').locator('[data-reference="job"]')).toHaveAttribute(
      'href',
      `/${TENANT}/projects/prj_conso/jobs/job_8f2c`,
    );
    await page.getByTestId('ticket-toggle').click();
    await expect(page.getByText('Ticket clos.')).toBeVisible();
    await expect(page.getByTestId('ticket-detail').locator('[data-status="CLOSED"]').first()).toBeVisible();
    await shoot(page, 'l5-ticket-detail');
    clean(watch);
  });
});

test.describe('pare-feu', () => {
  test('rules, address check, new outbound rule', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/firewall`);
    await expect(page.getByTestId('firewall-list').getByRole('row')).toHaveCount(4);
    await page.locator('#field-ip').fill('10.12.4.2');
    await page.getByTestId('firewall-check-form-submit').click();
    await expect(page.getByTestId('firewall-check-verdict')).toHaveAttribute('data-granted', 'true');
    await shoot(page, 'l5-firewall');
    await page.locator('#field-ip').fill('198.51.100.7');
    await page.getByTestId('firewall-check-form-submit').click();
    await expect(page.getByTestId('firewall-check-verdict')).toHaveAttribute('data-granted', 'false');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/firewall/new`);
    await choose(page, 'type', 'Sortante');
    await expect(page.locator('label[for="field-address"]')).toContainText('Destination externe');
    await page.locator('#field-address').fill('partout');
    await page.getByTestId('firewall-form-submit').click();
    await expect(page.locator('#field-address-error')).toBeVisible();
    await page.locator('#field-address').fill('193.51.24.0/24');
    await choose(page, 'platform', 'Runs (graal-run)');
    await page.locator('#field-description').fill('Dépôt des prévisions sur le SFTP de la région.');
    await shoot(page, 'l5-firewall-new-rule');
    await page.getByTestId('firewall-form-submit').click();
    await atPath(page, `/${TENANT}/firewall/fw_001`);
    await expect(page.getByTestId('firewall-rule-summary')).toContainText('193.51.24.0/24');
    await expect(page.getByTestId('firewall-rule-summary')).toContainText('Sortante');
    await shoot(page, 'l5-firewall-rule');
    clean(watch);
  });
});

test.describe('infrastructures and instance types', () => {
  test('list, creation in in-cluster mode, capacity and services', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/infrastructures`);
    await expect(page.getByTestId('infrastructures-list')).toContainText('graal-run');
    await shoot(page, 'l5-infrastructures');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/resources/infrastructures/new`);
    await expect(page.getByTestId('infrastructure-connection-hint')).toContainText('droits');
    // Default mode: the platform cluster; the kubeconfig field does not appear.
    await expect(page.locator('#field-mode')).toContainText('Cluster de la plateforme');
    await expect(page.locator('#field-kubeconfig')).toHaveCount(0);
    // Platform administrator (mock): no "untrusted" warning.
    await expect(page.getByTestId('infrastructure-untrusted-warning')).toHaveCount(0);
    await page.locator('#field-name').fill('graal-run-batch');
    await page.locator('#field-location').fill('fr-par-2');
    await shoot(page, 'l5-infrastructure-new');
    await page.getByTestId('infrastructure-form-submit').click();
    await atPath(page, `/${TENANT}/resources/infrastructures/inf_001`);
    await expect(page.getByTestId('infrastructure-summary')).toContainText('dans le cluster');
    await page.getByTestId('tab-capacity').click();
    await expect(page.getByTestId('infrastructure-capacity')).toContainText('vCPU');
    await expect(page.getByTestId('infrastructure-public-ips')).toContainText('51.159.24.10');
    await shoot(page, 'l5-infrastructure-capacity');
    await page.getByTestId('tab-services').click();
    await expect(page.getByTestId('infrastructure-services')).toContainText('Planificateur');
    clean(watch);
  });

  test('creation by imported kubeconfig, in a namespace; permissions verified: ready', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/infrastructures/new`);
    await choose(page, 'mode', 'Kubeconfig');
    await expect(page.locator('#field-kubeconfig')).toBeVisible();
    await page.locator('#field-name').fill('cluster-client');
    await page.getByTestId('field-kubeconfig-file').setInputFiles({
      name: 'client.kubeconfig',
      mimeType: 'application/yaml',
      buffer: Buffer.from(
        [
          'apiVersion: v1',
          'kind: Config',
          'clusters:',
          '- name: client',
          '  cluster:',
          '    server: https://api.cluster-client.example.com:6443',
          'contexts:',
          '- name: prod',
          '  context: { cluster: client, user: graal }',
          'current-context: prod',
          'users:',
          '- name: graal',
          '  user: { token: REDACTED }',
          '',
        ].join('\n'),
      ),
    });
    await expect(page.locator('#field-kubeconfig')).toHaveValue(/server: https:\/\/api\.cluster-client/u);
    await page.locator('#field-context').fill('prod');
    // Invalid namespace: refused before sending.
    await page.locator('#field-namespace').fill('Graal_Runs');
    await page.locator('#field-namespace').blur();
    await expect(page.locator('#field-namespace-error')).toContainText('Namespace invalide');
    await page.locator('#field-namespace').fill('graal-runs');
    await shoot(page, 'l5-infrastructure-kubeconfig');
    await page.getByTestId('infrastructure-form-submit').click();
    await atPath(page, `/${TENANT}/resources/infrastructures/inf_001`);
    const summary = page.getByTestId('infrastructure-summary');
    await expect(summary).toContainText('par kubeconfig');
    await expect(summary).toContainText('graal-runs');
    await expect(summary).toContainText('prod');
    // The kubeconfig is never shown again.
    await expect(page.getByText('api.cluster-client.example.com:6443 ')).toHaveCount(0);
    await page.getByTestId('tab-check').click();
    await page.getByTestId('infrastructure-check-run').click();
    await expect(
      page.getByTestId('infrastructure-check-result').locator('[data-status="ready"]'),
    ).toBeVisible();
    await expect(page.getByTestId('infrastructure-check-result')).toContainText('graal-runs');
    await expect(page.getByTestId('infrastructure-check-rights')).toContainText('serviceaccounts graal-run');
    await shoot(page, 'l5-infrastructure-rights-ready');
    // Definition: the kubeconfig is not prefilled; empty = keep the saved one.
    await page.getByTestId('tab-definition').click();
    await expect(page.locator('#field-kubeconfig')).toHaveValue('');
    await expect(page.getByTestId('infrastructure-definition')).toContainText('Laisser vide pour garder');
    clean(watch);
  });

  test('creation refused: insufficient permissions in the namespace, list of missing permissions', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/infrastructures/new`);
    await choose(page, 'mode', 'Kubeconfig');
    await page.locator('#field-name').fill('cluster-read');
    await page
      .locator('#field-kubeconfig')
      .fill(
        'apiVersion: v1\nclusters:\n- cluster:\n    server: https://api.cluster-client.example.com:6443\n',
      );
    await page.locator('#field-namespace').fill('graal-read');
    await page.getByTestId('infrastructure-form-submit').click();
    const banner = page.getByTestId('infrastructure-form-error');
    await expect(banner).toContainText('Droits manquants : create pods · get pods/log');
    await expect(banner).toContainText('graal-read');
    // The pattern's banner is at the top of the form: bring it into view for the capture.
    await banner.scrollIntoViewIfNeeded();
    await shoot(page, 'l5-infrastructure-rights-refusal');
    clean(watch, [/status of 400/u]);
  });

  test('permission check: incomplete verdict (ServiceAccount missing)', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, '/graal-admin/resources/infrastructures/inf_graal_run_gpu?tab=check', 'graal-admin');
    await page.getByTestId('infrastructure-check-run').click();
    await expect(
      page.getByTestId('infrastructure-check-result').locator('[data-status="insufficient"]'),
    ).toBeVisible();
    await expect(page.getByTestId('infrastructure-check-rights')).toContainText('absent');
    await shoot(page, 'l5-infrastructure-rights-incomplete');
    clean(watch);
  });

  test('tenant admin: warning before sending, then “Cluster non trusted” badge', async ({ page }) => {
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/infrastructures/new`);
    await expect(page.getByTestId('infrastructure-untrusted-warning')).toContainText('non fiable');
    await page.locator('#field-name').fill('graal-batch');
    await page.locator('#field-namespace').fill('graal-batch');
    await page.getByTestId('infrastructure-form-submit').click();
    await atPath(page, `/${TENANT}/resources/infrastructures/inf_001`);
    await expect(page.getByTestId('infrastructure-untrusted')).toContainText('Cluster non fiable');
    await expect(page.getByTestId('infrastructure-untrusted-help')).toContainText('aucun secret');
    await shoot(page, 'l5-infrastructure-non-trusted');
    clean(watch);
  });

  test('catalog of instance types, and the infrastructures that accept a type', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/instance-types`);
    const list = page.getByTestId('instance-types-list');
    await expect(list.getByRole('row')).toHaveCount(5);
    // The server returns BYTES ("25769803776B", `DataSize#toString`): the console states them readably (2026-10-30).
    const gpuRow = list.getByRole('row', { name: /Standard_GPU_N8_v1/u });
    await expect(gpuRow).toContainText(/1 GPU · 24\sGo/u);
    await expect(gpuRow).toContainText(/64\sGo/u);
    await expect(gpuRow).not.toContainText(/\d{6,}B/u);
    await shoot(page, 'l5-types-instance');
    await list
      .getByRole('row', { name: /Standard_General_D4_v1/u })
      .getByRole('link')
      .first()
      .click();
    await atPath(page, `/${TENANT}/resources/instance-types/Standard_General_D4_v1`);
    await page.getByTestId('tab-infrastructures').click();
    await expect(page.getByTestId('instance-type-infrastructures')).toContainText('graal-run');
    await shoot(page, 'l5-type-instance');
    clean(watch);
  });
});

test.describe('runtimes', () => {
  test('read-only catalog; organization runtime: pinned version, build followed, pinned image (ADR 0097)', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/runtimes`);
    await expect(page.getByTestId('runtimes-list').getByRole('row')).toHaveCount(6);
    await shoot(page, 'l5-runtimes');
    // The platform catalog: versions and dependencies readable, no build from the console.
    await page.getByTestId('runtimes-list').getByRole('link', { name: 'Python', exact: true }).click();
    await atPath(page, `/${TENANT}/runtimes/rtm_python`);
    await page.getByTestId('tab-versions').click();
    await page
      .getByTestId('runtime-versions')
      .getByRole('row', { name: /3\.11/u })
      .getByRole('link')
      .first()
      .click();
    await atPath(page, `/${TENANT}/runtimes/rtm_python/versions/rtv_python_311`);
    await expect(page.getByTestId('runtime-dependencies')).toContainText('pyarrow');
    await page.getByRole('link', { name: 'Versions' }).click();
    await atPath(page, `/${TENANT}/runtimes/rtm_python`);
    await page.getByTestId('tab-builds').click();
    await expect(page.getByTestId('runtime-build')).toHaveCount(0);

    // An organization runtime: the built version carries its digest-pinned image.
    await page.goto(`/${TENANT}/runtimes/rtm_pandas/versions/rtv_pandas_1`);
    await expect(page.getByTestId('runtime-built-image')).toContainText(
      'graal-builds/acme/runtime-rtm_pandas@sha256:',
    );
    await expect(page.getByTestId('runtime-dependencies')).toContainText('tabulate');
    await shoot(page, 'l5-runtime-version');

    // New version: an unpinned version is refused before sending.
    await page.getByRole('link', { name: 'Versions' }).click();
    await atPath(page, `/${TENANT}/runtimes/rtm_pandas`);
    await page.getByTestId('tab-versions').click();
    await page.getByRole('link', { name: 'Nouvelle version' }).click();
    await atPath(page, `/${TENANT}/runtimes/rtm_pandas/versions/new`);
    await page.locator('#field-name').fill('2.0');
    await page.locator('#field-technicalName').fill('v2');
    await page.locator('#field-dependencies').fill('pandas>=2');
    await page.getByTestId('runtime-version-form-submit').click();
    await expect(page.locator('#field-dependencies-error')).toBeVisible();
    await page.locator('#field-dependencies').fill('pandas==2.2.3\ntabulate==0.9.0\npyarrow==17.0.0');
    await shoot(page, 'l5-runtime-new-version');
    await page.getByTestId('runtime-version-form-submit').click();
    await page.waitForURL((url) => /\/runtimes\/rtm_pandas\/versions\/rtv_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('runtime-dependencies')).toContainText('pyarrow');
    await expect(page.getByTestId('runtime-built-image')).toContainText('Pas encore construite');

    // Build: version and infrastructure, then tracking (status re-read, log, image produced).
    await page.getByRole('link', { name: 'Versions' }).click();
    await page.getByTestId('tab-builds').click();
    await page.getByTestId('runtime-build').click();
    await atPath(page, `/${TENANT}/runtimes/rtm_pandas/builds/new`);
    await shoot(page, 'l5-runtime-build');
    await page.getByTestId('runtime-build-form-submit').click();
    await page.waitForURL((url) => /\/runtimes\/rtm_pandas\/builds\/bld_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('runtime-build-logs')).toContainText('Successfully installed');
    await expect(page.getByTestId('runtime-built-image')).toContainText('@sha256:', { timeout: 15_000 });
    await expect(page.getByTestId('runtime-build-logs')).toContainText('[graal] image');
    await shoot(page, 'l5-runtime-construction');

    // New runtime: a platform base and a project, never a Dockerfile.
    await page.goto(`/${TENANT}/runtimes/new`);
    await page.locator('#field-name').fill('Pandas 3');
    await page.locator('#field-technicalName').fill('Pandas 3');
    await page.getByTestId('runtime-form-submit').click();
    await expect(page.locator('#field-technicalName-error')).toBeVisible();
    await expect(page.locator('#field-dockerfile')).toHaveCount(0);
    await page.locator('#field-technicalName').fill('pandas-3');
    await shoot(page, 'l5-runtime-new');
    await page.getByTestId('runtime-form-submit').click();
    await page.waitForURL((url) => /\/runtimes\/rtm_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('runtime-summary')).toContainText('pandas-3');
    await expect(page.getByTestId('runtime-summary')).toContainText('python');
    clean(watch);
  });
});

test.describe('devices', () => {
  // Since ADR 0085 (lot E4), the default journey is "Add an edge site" (`e4-edge.spec.ts`);
  // the PKCS#12 certificate of ADR 0027 is the collapsed "kubeconfig mode" option, exercised here.
  test('list, enrollment (certificate, kubeconfig mode), detail', async ({ page, context }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices`);
    await expect(page.getByTestId('devices-list')).toContainText('substation-nantes');
    await shoot(page, 'l5-devices');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/resources/devices/enroll`);
    await expect(page.getByTestId('enrollments-list')).toContainText('Cholet');
    await expect(page.locator('#field-description')).toBeHidden();
    await page.getByTestId('enrollment-kubeconfig-toggle').click();
    await page.locator('#field-description').fill('Saumur substation, cabinet A');
    await page.getByTestId('enrollment-form-submit').click();
    await expect(page.getByTestId('enrollment-certificate')).toBeVisible();
    await expect(page.getByTestId('enrollment-command')).toContainText('graal-device-agent.sh enroll');
    await page.getByTestId('enrollment-copy').click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toMatch(/^[A-Za-z0-9+/]+=*$/u);
    await expect(page.getByTestId('enrollments-list')).toContainText('Saumur');
    await shoot(page, 'l5-device-enrollment');
    await page.goto(`/${TENANT}/resources/devices/dev_substation_nantes`);
    // The mode the API publishes (ADR 0085); the target of an agent site is no longer published (#230).
    await expect(page.getByTestId('device-summary')).toContainText('Agent (sortie 443)');
    await shoot(page, 'l5-device');
    clean(watch);
  });
});

test.describe('bridges and streams', () => {
  test('YARN bridge: required metadata, downloadable client files and tokens, editable definition', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/bridges`);
    await expect(page.getByTestId('bridges-list')).toContainText('CDH');
    await shoot(page, 'l5-bridges');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/bridges/new`);
    // The four metadata of `BridgeManager#checkYarnBridge` are required before anything is sent.
    await page.getByTestId('bridge-form-submit').click();
    for (const field of ['projectId', 'identityId', 'infrastructureId', 'bucket'])
      await expect(page.locator(`#field-${field}-error`)).toBeVisible();
    await choose(page, 'projectId', 'conso-energie');
    await choose(page, 'identityId', 'agent-mcp');
    await choose(page, 'infrastructureId', /^graal-run · /u);
    // The bucket's S3 NAME (host of its uri), not its id.
    await choose(page, 'bucket', /^s3:\/\/energie-demo$/u);
    await choose(page, 'mode', 'Réparti');
    await page.locator('#field-s3Endpoint').fill('https://s3.energie.example');
    await page
      .locator('#field-description')
      .fill('YARN bridge of the Hadoop clients of the Angers HDP cluster.');
    await shoot(page, 'l5-bridge-new');
    await page.getByTestId('bridge-form-submit').click();
    await atPath(page, `/${TENANT}/bridges/brg_yarn_001`);
    await expect(page.getByTestId('bridge-summary')).toContainText('energie-demo');
    // The identity is named (`agent-mcp`) and linked to its page, no longer shown by its id.
    await expect(page.getByTestId('bridge-summary')).toContainText('agent-mcp');

    await page.getByTestId('tab-configuration').click();
    await expect(page.getByTestId('bridge-file-core-site.xml')).toContainText('s3a://energie-demo');
    await expect(page.getByTestId('bridge-file-core-site.xml')).toContainText('https://s3.energie.example');
    await expect(page.getByTestId('bridge-usage')).toContainText('HADOOP_TOKEN_FILE_LOCATION');
    const xml = page.waitForEvent('download');
    await page.getByTestId('bridge-download-yarn-site.xml').click();
    expect((await xml).suggestedFilename()).toBe('yarn-site.xml');
    const tokens = page.waitForEvent('download');
    await page.getByTestId('bridge-download-tokens').click();
    expect((await tokens).suggestedFilename()).toBe('graal-yarn.tokens');
    await shoot(page, 'l5-bridge');

    await page.getByTestId('tab-definition').click();
    await choose(page, 'mode', 'Local');
    await page.getByTestId('bridge-definition-submit').click();
    await expect(page.getByText('Modifications enregistrées.')).toBeVisible();
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('bridge-summary')).toContainText('local');
    clean(watch);
  });

  test('YARN bridge: without permission on the identity, no token file but a message', async ({ page }) => {
    const watch = watchConsole(page);
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
    await signIn(page, `/${TENANT}/bridges/brg_yarn_cdh_nantes?tab=configuration`);
    await expect(page.getByTestId('bridge-file-core-site.xml')).toContainText('s3a://energie-demo');
    await expect(page.getByTestId('bridge-download-tokens')).toHaveCount(0);
    await expect(page.getByTestId('bridge-token-missing')).toBeVisible();
    clean(watch);
  });

  test('streams: list, creation of a managed Kafka (reserved key refused and translated), detail', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/streams`);
    const list = page.getByTestId('streams-list');
    await expect(list).toContainText('substation-measurements');
    await expect(list).toContainText('Kafka géré');
    await expect(list).toContainText('Externe');
    await shoot(page, 'l5-streams');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/streams/new`);
    await page.locator('#field-name').fill('Meter readings');
    await page.getByTestId('stream-form-submit').click();
    await expect(page.locator('#field-name-error')).toBeVisible();
    await page.locator('#field-name').fill('meter-readings');
    await choose(page, 'infrastructure', /graal-run/u);
    // The identity is MANDATORY (NOT NULL column, 400 MISSING_PARAMETER on dev without it).
    await choose(page, 'identity', 'agent-mcp');
    // A key set by the platform: refused by the server (400 STREAM_INVALID), reason translated.
    await page.locator('#field-conf').fill('log.retention.hours=24\nlisteners=PLAINTEXT://:9092');
    await page.getByTestId('stream-form-submit').click();
    const error = page.getByTestId('stream-form-error');
    await expect(error).toContainText('« listeners » est posée par la plateforme');
    await expect(error).not.toContainText('Stream invalid');
    await page.locator('#field-conf').fill('log.retention.hours=24');
    await page.getByTestId('stream-form-submit').click();
    await atPath(page, /^\/energie-demo\/streams\/str_meter_readings_\d+$/u);
    const summary = page.getByTestId('stream-summary');
    await expect(summary).toContainText('Kafka géré');
    await expect(summary).toContainText('agent-mcp');
    await expect(summary).toContainText('Démarrage');
    await expect(summary).toContainText('4.3.2');
    await expect(page.getByTestId('stream-address')).toContainText('.graal-run.svc:9092');
    // The mock goes `starting` → `running` in 5 s; the page re-reads a starting stream on its own.
    await expect(summary).toContainText('En service', { timeout: 15_000 });
    await shoot(page, 'l5-stream');
    clean(watch, [/status of 400/u]);
  });

  test('streams: declare an external stream (credentials), with no engine or address', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/streams/new`);
    await page.locator('#field-name').fill('upstream-partner');
    await choose(page, 'engine', 'Externe');
    await choose(page, 'identity', 'agent-mcp');
    await expect(page.locator('#field-infrastructure')).toHaveCount(0);
    await page.locator('#field-username').fill('reader');
    await page.locator('#field-password').fill('test-password');
    await page.getByTestId('stream-form-submit').click();
    await atPath(page, /^\/energie-demo\/streams\/str_upstream_partner_\d+$/u);
    const summary = page.getByTestId('stream-summary');
    await expect(summary).toContainText('Externe');
    await expect(summary).toContainText('reader');
    await expect(summary).toContainText('agent-mcp');
    await expect(page.getByTestId('stream-address')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('workspaces', () => {
  test('Jupyter: list, creation, start, opening through the gateway, log', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/jupyter`);
    const list = page.getByTestId('workspaces-list');
    await expect(list.getByRole('row', { name: /jupyter-conso/u })).toBeVisible();
    await expect(list.getByRole('row', { name: /vscode-pipelines/u })).toHaveCount(0);
    // "Open" is a button (ADR 0028): the session is requested on click, not through a link.
    await expect(list.getByRole('button', { name: 'Ouvrir' }).first()).toBeEnabled();
    await shoot(page, 'l5-jupyter');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/workspaces/new`);
    await expect(page.locator('#field-type')).toContainText('Jupyter');
    await page.locator('#field-name').fill('jupyter-previsions');
    await page.locator('#field-description').fill('Carnets de prévision J+1.');
    await shoot(page, 'l5-space-new');
    await page.getByTestId('workspace-form-submit').click();
    await atPath(page, /\/energie-demo\/workspaces\/wks-jupyter-previsions-001$/u);
    await expect(
      page.getByTestId('workspace-detail').locator('[data-status="starting"]').first(),
    ).toBeVisible();
    // Cold start (5 s in the mock): the page re-reads itself, then "Open" becomes enabled.
    const open = page.getByTestId('workspace-open-wks-jupyter-previsions-001');
    await expect(open).toBeEnabled({ timeout: 15_000 });
    // The click (ADR 0028): POST /api/w/<id>/_session with the token and the tenant, then a tab on
    // the WORKSPACE HOST with the ticket. `/api/w/` is outside the contract (no MSW handler): the graal-api
    // response and the workspace host are simulated here, at browser level.
    const sessions: { authorization: string | null; tenant: string | null }[] = [];
    // At CONTEXT level: MSW (`onUnhandledRequest: 'bypass'`) replays the request from its
    // service worker, which `page.route` does not see.
    await page.context().route('**/api/w/wks-jupyter-previsions-001/_session', async (route) => {
      sessions.push({
        authorization: route.request().headers()['authorization'] ?? null,
        tenant: route.request().headers()['x-tenant'] ?? null,
      });
      await route.fulfill({
        status: 201,
        json: {
          url: 'https://wks-jupyter-previsions-001.ws.graal.test/_graal/open?ticket=mock-ticket',
          expires_at: 0,
        },
      });
    });
    await page
      .context()
      .route('https://wks-jupyter-previsions-001.ws.graal.test/**', (route) =>
        route.fulfill({ status: 200, contentType: 'text/html', body: '<title>space</title>' }),
      );
    const [tab] = await Promise.all([page.context().waitForEvent('page'), open.click()]);
    await tab.waitForURL('https://wks-jupyter-previsions-001.ws.graal.test/_graal/open?ticket=mock-ticket');
    expect(sessions).toHaveLength(1);
    expect(sessions[0]?.authorization).toMatch(/^Bearer \S+/u);
    expect(sessions[0]?.tenant).toBe(TENANT);
    await tab.close();
    await shoot(page, 'l5-space-detail');
    await page.getByTestId('tab-logs').click();
    await expect(page.getByTestId('workspace-logs')).toContainText('apps-gateway');
    await shoot(page, 'l5-space-journal');
    clean(watch);
  });

  test('F8.12: creating a workspace beyond a resource quota is refused, quota named', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/workspaces/new?type=jupyter`);
    await page.locator('#field-name').fill('jupyter-large');
    // 6 vCPUs are already running (seed): an E8 (8 vCPUs) exceeds runs.cpu.max = 12.
    await choose(page, 'instanceType', /Standard_Memory_E8_v1/u);
    await page.getByTestId('workspace-form-submit').click();
    const error = page.getByTestId('workspace-form-error');
    await expect(error).toContainText('runs.cpu.max');
    await expect(error).toContainText('plafond 12 vCPU');
    await expect(error).not.toContainText('Operation results');
    await shoot(page, 'l9-space-quota-exceeded');
    clean(watch, [/status of 400/u]);
  });

  test('VS Code, RStudio and the full list; SAS Studio answers “fonction indisponible”', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/vscode`);
    await expect(page.getByTestId('workspaces-list')).toContainText('vscode-pipelines');
    await shoot(page, 'l5-vscode');
    await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'RStudio' }).click();
    await atPath(page, `/${TENANT}/rstudio`);
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    await shoot(page, 'l5-rstudio');
    await page.goto(`/${TENANT}/workspaces`);
    await expect(page.getByTestId('workspaces-list').getByRole('row')).toHaveCount(4);
    await shoot(page, 'l5-spaces');
    await page.goto(`/${TENANT}/workspaces/new?type=sas-studio`);
    await expect(page.locator('#field-type')).toContainText('SAS Studio — bientôt');
    await page.locator('#field-name').fill('sas-trial');
    await page.getByTestId('workspace-form-submit').click();
    await expect(page.getByTestId('workspace-form-error')).toHaveAttribute('data-kind', 'unavailable');
    await shoot(page, 'l5-space-sas-501');
    clean(watch, [/status of 501/u]);
    expect(watch.resources).toHaveLength(1);
  });
});

test.describe('endpoints de serving', () => {
  test('project list, inference test, new endpoint; outside a project, the redirection', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/endpoints`);
    await atPath(page, `${PROJECT}/endpoints`);
    await expect(page.getByTestId('endpoints-list')).toContainText('prevision-conso');
    await shoot(page, 'l5-endpoints');
    await page
      .getByTestId('endpoints-list')
      .getByRole('row', { name: /prevision-conso/u })
      .getByRole('link')
      .first()
      .click();
    await atPath(page, `${PROJECT}/endpoints/ept_prevision_conso`);
    await page.getByTestId('tab-test').click();
    await page.getByTestId('endpoint-test-form-submit').click();
    await expect(page.getByTestId('endpoint-test-response')).toContainText('predictions');
    await shoot(page, 'l5-endpoint-test');
    await page.getByTestId('tab-logs').click();
    await expect(page.getByTestId('endpoint-logs')).toContainText('Loaded model');
    // Replicas (ADR 0063): 0 stops the endpoint, the status follows.
    await page.getByTestId('tab-definition').click();
    await page.locator('#field-replicas').fill('0');
    await page.getByTestId('endpoint-definition-submit').click();
    await expect(page.getByTestId('endpoint-detail')).toContainText(/arrêté|stopped/iu);
    await page.goto(`${PROJECT}/endpoints/new`);
    await page.locator('#field-name').fill('peak-forecast');
    // The model: a VERSION from the project's model registry, chosen in the list.
    await choose(page, 'model', 'conso-temperature · v2');
    // A select's `blur` validates BEFORE its new value (frozen pattern): a text field that is left revalidates.
    await page.locator('#field-description').fill('Prévision à la pointe');
    await page.locator('#field-description').blur();
    await expect(page.getByTestId('endpoint-form')).not.toContainText('Ce champ est obligatoire');
    await shoot(page, 'l5-endpoint-new');
    await page.getByTestId('endpoint-form-submit').click();
    await atPath(page, `${PROJECT}/endpoints/ept_peak_forecast_001`);
    // The model is a reference (rule 21): its text changes from the short id to the name when the list of
    // models arrives. The link, however, is stable.
    await expect(
      page.getByTestId('endpoint-summary').locator('a[href*="/models/mdl_conso_temperature"]'),
    ).toBeVisible();
    clean(watch);
  });
});

test('member without /tenant/admin (d40545fa, ccfeabee, 9a9b9a95): ticket, firewall and audit refused at read time, with a translated 403', async ({
  page,
}) => {
  // Mocks: `/permissions` returns everything EXCEPT `/tenant/admin` (sessionStorage, set before any script).
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
  const watch = watchConsole(page);
  // ccfeabee: READING a ticket or a firewall rule is reserved to `/tenant/admin`. The
  // member sees the translated "access denied" state, never the contract's English message nor an error
  // screen.
  await signIn(page, `/${TENANT}/support/tkt_run_bloque`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByTestId('ticket-summary')).toHaveCount(0);
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'l5-ticket-without-admin');
  await page.goto(`/${TENANT}/support`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);

  await page.goto(`/${TENANT}/libraries`);
  await expect(page.getByTestId('libraries-list')).toBeVisible();
  // Library: its owner can delete it (b445d7b9), the list does not say who that is —
  // button enabled, and the refusal to a non-owner is a TRANSLATED toast, not the contract text.
  await page.getByTestId('library-delete').first().click();
  await page
    .getByTestId('library-delete-dialog')
    .getByRole('button', { name: /Supprimer/u })
    .click();
  await expect(page.getByText(/Suppression refusée/u)).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  // Download stays open: only the administration gesture is reserved.
  await expect(page.getByTestId('library-download').first()).toBeEnabled();

  await page.goto(`/${TENANT}/firewall`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await expect(page.getByTestId('resource-list-primary-action')).toBeDisabled();
  await shoot(page, 'l5-firewall-without-admin');
  await page.goto(`/${TENANT}/firewall/fw_001`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();

  // 9a9b9a95: the tenant audit requires /tenant/admin or /audit/read; a member's sign-ins
  // open only to that member or under the same rule.
  await page.goto(`/${TENANT}/audit`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'audit-without-rights');
  // 2026-10-05: the TENANT's usage and costs require /tenant/admin; those of a job, its read permission.
  await page.goto(`/${TENANT}/usage`);
  await expect(page.getByTestId('resource-state-forbidden').first()).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'usage-without-rights');
  await page.goto(`${PROJECT}/jobs/job_8f2c`);
  await page.getByTestId('tab-costs').click();
  await expect(page.getByTestId('job-costs')).toContainText('€');
  await shoot(page, 'job-costs');
  await page.goto(`/${TENANT}/members/usr_yanis`);
  await page.getByTestId('tab-activity').click();
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await page.goto(`/${TENANT}/members/usr_camille`);
  await page.getByTestId('tab-activity').click();
  await expect(page.getByTestId('member-activity')).toContainText('Nantes');

  expect(watch.errors).toEqual([]);
});
