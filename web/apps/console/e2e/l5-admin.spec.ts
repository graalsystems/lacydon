// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **console L5 — Administration et exécution** (revue du 27/09 : §4 C11 côté front,
 * C13, C20, §1 « Console ») : activité (notifications), usage et coûts, quotas et capacité,
 * support, pare-feu, infrastructures, types d'instance, runtimes, appareils, bridges, streams,
 * espaces de travail (Jupyter, VS Code, RStudio) et endpoints de serving. Puis : plus AUCUNE entrée
 * de navigation inerte.
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console** et laisse
 * une capture `l5-*.png` dans `docs/design/routes/`. Tout passe par MSW (`admin-handlers.ts`,
 * `workloads-handlers.ts`). L'état du mock vit dans la page : après un geste qui le modifie, on
 * revient par l'application, jamais par `page.goto`.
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

/** Aucune erreur de console ; les ressources en échec attendues seulement (un 501 voulu). */
function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('plus AUCUNE entrée inerte : chaque entrée de la barre latérale est un lien qui ouvre son écran', async ({
    page,
  }) => {
    // ADR 0114 (KG2e) : sans KDC, l'écran « Kerberos » s'ouvre sur le 404 « aucun KDC » (création), journalisé par
    // Chromium. Le scénario `demo` lui donne un KDC : la page s'ouvre sans aucune ressource en échec.
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.kerberos', 'demo'));
    const watch = watchConsole(page);
    await signIn(page, PROJECT);
    const nav = page.getByRole('navigation', { name: NAV });
    // Aucun bouton désactivé dans la navigation : toutes les entrées sont des liens.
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
    // Chaque lien de la navigation ouvre un écran (et non la page d'erreur du routeur).
    const hrefs = await nav
      .getByRole('link')
      .evaluateAll((links) => links.map((link) => link.getAttribute('href') ?? ''));
    // 32 depuis R2.4 (« Journal d'audit »), 35 depuis le lot L01 (facturation), 36 depuis F9.11
    // (« Marque blanche »), 37 depuis F8.8 (« Double facteur »), 38 depuis l'orchestration
    // (« Déclencheurs »), 44 depuis le lot L08 (IA et agents), 46 depuis le lot L07 (connexions, lignage) :
    // 47 avec les sessions du lot L02 (intégration du 14/10), 48 avec le glossaire (gouvernance du
    // catalogue), 49 avec « Abonnement » (ADR 0089, self-hosted et administrateur de la plateforme) : le même compte
    // que `nav-targets.test.ts` ; 50 avec « Tarifs » (ADR 0089) ; Camille porte `/llm/admin` et `/agent/read`, aucune
    // entrée n'est masquée ; 51 avec « Coffre des secrets » (ADR 0095, `/tenant/admin`) ; 52 avec « Kerberos » (ADR 0114) ;
    // 54 avec « Stockage » et « Moteurs de stockage » (ADR 0120) ; 55 avec « Identités Kerberos » (ADR 0114, lot K2 ;
    // « Kerberos » se cherche donc au nom EXACT).
    expect(hrefs).toHaveLength(55);
    for (const [label, href] of expected) {
      // 2026-11-04 (bloc « Projet ») : hors projet, la barre latérale ne liste pas les entrées du projet ;
      // on rouvre le projet avant d'en cliquer une.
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

test.describe('activité', () => {
  test('page des notifications : badge Agent, filtre, tout marquer comme lu', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/notifications`);
    const list = page.getByTestId('notifications-list');
    await expect(list.getByRole('row').nth(1)).toBeVisible();
    await expect(list).toContainText('agent-mcp');
    await shoot(page, 'l5-activite');
    await page.getByTestId('notifications-mark-read').click();
    await expect(page.getByTestId('notifications-mark-read')).toBeDisabled();
    // La cloche suit : plus de pastille « non lue ».
    await expect(page.getByTestId('notifications-unread')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('usage et coûts', () => {
  test('tenant : total, coût par jour, coûts par projet, consommation ; puis un projet', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/usage`);
    await expect(page.getByTestId('usage-tenant-total')).toContainText('€');
    await expect(page.getByTestId('usage-tenant-chart-bar')).toHaveCount(30);
    await expect(
      page.getByTestId('usage-projects').getByRole('row', { name: /conso-energie/u }),
    ).toContainText('€');
    await expect(page.getByTestId('usage-lines')).toContainText('Standard_General_D4_v1');
    // F8.12 : « Coûts par projet » en UN appel (GET /costs/projects) — ventilation par type, ligne
    // « Sans projet » (un espace sans projet), produits non tarifés nommés.
    const byProject = page.getByTestId('usage-projects');
    await expect(byProject.getByRole('row', { name: /conso-energie/u })).toContainText('Instances');
    await expect(page.getByTestId('usage-projects-none')).toHaveText('Sans projet');
    await expect(page.getByTestId('usage-unpriced-prj_reseau')).toContainText('INSTANCE/Standard_GPU_N16_v2');
    await expect(page.getByTestId('usage-projects-unpriced')).toBeVisible();
    await byProject.scrollIntoViewIfNeeded();
    await shoot(page, 'l9-couts-par-projet');
    // Le graphique au clavier : la valeur d'une période sans survol.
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
    await shoot(page, 'l5-couts-projet');
    clean(watch);
  });
});

test.describe('quotas et capacité', () => {
  test('jauges, capacité ; demander plus ouvre un ticket de quota', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/quotas`);
    await expect(page.getByTestId('tenant-capacity')).toContainText('64');
    // Les vraies clés de Quotas.java ; 9 appareils sur 10 = danger, 17 jobs sur 50 = normal.
    await expect(page.getByTestId('quota-meter-devices.max')).toHaveAttribute('data-level', 'danger');
    await expect(page.getByTestId('quota-meter-jobs.max')).toHaveAttribute('data-level', 'normal');
    // D6 : la jauge des vCPU en cours = l'usage (6 vCPU d'espaces en marche) contre le plafond effectif (12,
    // fixé pour l'organisation par la plateforme) ; un plafond par défaut le dit.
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
    await expect(page.getByTestId('quota-pending')).toContainText('Relever le plafond de vCPU en cours à 16');
    await page.getByTestId('tab-increase').click();
    await page.locator('#field-newValue').fill('12');
    await page.getByTestId('quota-increase-submit').click();
    await expect(page.locator('#field-newValue-error')).toContainText('Au-dessus de la limite actuelle (12)');
    await page.locator('#field-newValue').fill('24');
    await page.locator('#field-reason').fill('Consolidation régionale du lundi : 12 vCPU sur 12 en pointe.');
    await shoot(page, 'l5-quota-demande');
    await page.getByTestId('quota-increase-submit').click();
    await atPath(page, `/${TENANT}/support/tkt_001`);
    await expect(page.getByTestId('ticket-summary')).toContainText('Quota runs.cpu.max → 24');
    clean(watch);
  });
});

test.describe('support', () => {
  test('liste, nouveau ticket d’incident, clôture', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/support`);
    await expect(page.getByTestId('tickets-list').getByRole('row', { name: /Run bloqué/u })).toContainText(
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
    await shoot(page, 'l5-ticket-nouveau');
    await page.getByTestId('ticket-form-submit').click();
    await atPath(page, `/${TENANT}/support/tkt_001`);
    // La ressource concernée est nommée et liée (`ResourceRef`), plus affichée `job/job_8f2c`.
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
  test('règles, vérification d’une adresse, nouvelle règle sortante', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/firewall`);
    await expect(page.getByTestId('firewall-list').getByRole('row')).toHaveCount(4);
    await page.locator('#field-ip').fill('10.12.4.2');
    await page.getByTestId('firewall-check-form-submit').click();
    await expect(page.getByTestId('firewall-check-verdict')).toHaveAttribute('data-granted', 'true');
    await shoot(page, 'l5-pare-feu');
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
    await shoot(page, 'l5-pare-feu-nouvelle-regle');
    await page.getByTestId('firewall-form-submit').click();
    await atPath(page, `/${TENANT}/firewall/fw_001`);
    await expect(page.getByTestId('firewall-rule-summary')).toContainText('193.51.24.0/24');
    await expect(page.getByTestId('firewall-rule-summary')).toContainText('Sortante');
    await shoot(page, 'l5-pare-feu-regle');
    clean(watch);
  });
});

test.describe('infrastructures et types d’instance', () => {
  test('liste, création en mode in-cluster, capacité et services', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/infrastructures`);
    await expect(page.getByTestId('infrastructures-list')).toContainText('graal-run');
    await shoot(page, 'l5-infrastructures');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/resources/infrastructures/new`);
    await expect(page.getByTestId('infrastructure-connection-hint')).toContainText('droits');
    // Mode par défaut : le cluster de la plateforme ; le champ kubeconfig n'apparaît pas.
    await expect(page.locator('#field-mode')).toContainText('Cluster de la plateforme');
    await expect(page.locator('#field-kubeconfig')).toHaveCount(0);
    // Administrateur de la plateforme (mock) : aucun avertissement « non fiable ».
    await expect(page.getByTestId('infrastructure-untrusted-warning')).toHaveCount(0);
    await page.locator('#field-name').fill('graal-run-batch');
    await page.locator('#field-location').fill('fr-par-2');
    await shoot(page, 'l5-infrastructure-nouvelle');
    await page.getByTestId('infrastructure-form-submit').click();
    await atPath(page, `/${TENANT}/resources/infrastructures/inf_001`);
    await expect(page.getByTestId('infrastructure-summary')).toContainText('dans le cluster');
    await page.getByTestId('tab-capacity').click();
    await expect(page.getByTestId('infrastructure-capacity')).toContainText('vCPU');
    await expect(page.getByTestId('infrastructure-public-ips')).toContainText('51.159.24.10');
    await shoot(page, 'l5-infrastructure-capacite');
    await page.getByTestId('tab-services').click();
    await expect(page.getByTestId('infrastructure-services')).toContainText('Planificateur');
    clean(watch);
  });

  test('création par kubeconfig importé, dans un namespace ; droits vérifiés : prêt', async ({ page }) => {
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
          '    server: https://api.cluster-client.exemple.fr:6443',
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
    // Namespace invalide : refusé avant l'envoi.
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
    // Le kubeconfig n'est jamais réaffiché.
    await expect(page.getByText('api.cluster-client.exemple.fr:6443 ')).toHaveCount(0);
    await page.getByTestId('tab-check').click();
    await page.getByTestId('infrastructure-check-run').click();
    await expect(
      page.getByTestId('infrastructure-check-result').locator('[data-status="ready"]'),
    ).toBeVisible();
    await expect(page.getByTestId('infrastructure-check-result')).toContainText('graal-runs');
    await expect(page.getByTestId('infrastructure-check-rights')).toContainText('serviceaccounts graal-run');
    await shoot(page, 'l5-infrastructure-droits-prete');
    // Définition : le kubeconfig n'est pas pré-rempli ; vide = garder l'enregistré.
    await page.getByTestId('tab-definition').click();
    await expect(page.locator('#field-kubeconfig')).toHaveValue('');
    await expect(page.getByTestId('infrastructure-definition')).toContainText('Laisser vide pour garder');
    clean(watch);
  });

  test('création refusée : droits insuffisants dans le namespace, liste des droits manquants', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/infrastructures/new`);
    await choose(page, 'mode', 'Kubeconfig');
    await page.locator('#field-name').fill('cluster-lecture');
    await page
      .locator('#field-kubeconfig')
      .fill(
        'apiVersion: v1\nclusters:\n- cluster:\n    server: https://api.cluster-client.exemple.fr:6443\n',
      );
    await page.locator('#field-namespace').fill('graal-lecture');
    await page.getByTestId('infrastructure-form-submit').click();
    const banner = page.getByTestId('infrastructure-form-error');
    await expect(banner).toContainText('Droits manquants : create pods · get pods/log');
    await expect(banner).toContainText('graal-lecture');
    // Le bandeau du pattern est en tête du formulaire : le ramener à l'écran pour la capture.
    await banner.scrollIntoViewIfNeeded();
    await shoot(page, 'l5-infrastructure-droits-refus');
    clean(watch, [/status of 400/u]);
  });

  test('vérification des droits : verdict incomplet (ServiceAccount absent)', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, '/graal-admin/resources/infrastructures/inf_graal_run_gpu?tab=check', 'graal-admin');
    await page.getByTestId('infrastructure-check-run').click();
    await expect(
      page.getByTestId('infrastructure-check-result').locator('[data-status="insufficient"]'),
    ).toBeVisible();
    await expect(page.getByTestId('infrastructure-check-rights')).toContainText('absent');
    await shoot(page, 'l5-infrastructure-droits-incomplete');
    clean(watch);
  });

  test('admin de locataire : avertissement avant l’envoi, puis badge « Cluster non fiable »', async ({
    page,
  }) => {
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
    await shoot(page, 'l5-infrastructure-non-fiable');
    clean(watch);
  });

  test('catalogue des types d’instance, et les infrastructures qui acceptent un type', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/instance-types`);
    const list = page.getByTestId('instance-types-list');
    await expect(list.getByRole('row')).toHaveCount(5);
    // Le serveur rend des OCTETS (« 25769803776B », `DataSize#toString`) : la console les dit lisiblement (2026-10-30).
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
  test('catalogue en lecture ; runtime de l’organisation : version épinglée, construction suivie, image épinglée (ADR 0097)', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/runtimes`);
    await expect(page.getByTestId('runtimes-list').getByRole('row')).toHaveCount(6);
    await shoot(page, 'l5-runtimes');
    // Le catalogue de la plateforme : versions et dépendances lisibles, aucune construction depuis la console.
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

    // Un runtime de l'organisation : la version construite porte son image épinglée par digest.
    await page.goto(`/${TENANT}/runtimes/rtm_pandas/versions/rtv_pandas_1`);
    await expect(page.getByTestId('runtime-built-image')).toContainText(
      'graal-builds/acme/runtime-rtm_pandas@sha256:',
    );
    await expect(page.getByTestId('runtime-dependencies')).toContainText('tabulate');
    await shoot(page, 'l5-runtime-version');

    // Nouvelle version : une version non épinglée est refusée avant l'envoi.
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
    await shoot(page, 'l5-runtime-nouvelle-version');
    await page.getByTestId('runtime-version-form-submit').click();
    await page.waitForURL((url) => /\/runtimes\/rtm_pandas\/versions\/rtv_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('runtime-dependencies')).toContainText('pyarrow');
    await expect(page.getByTestId('runtime-built-image')).toContainText('Pas encore construite');

    // Construire : version et infrastructure, puis le suivi (statut relu, journal, image produite).
    await page.getByRole('link', { name: 'Versions' }).click();
    await page.getByTestId('tab-builds').click();
    await page.getByTestId('runtime-build').click();
    await atPath(page, `/${TENANT}/runtimes/rtm_pandas/builds/new`);
    await shoot(page, 'l5-runtime-construire');
    await page.getByTestId('runtime-build-form-submit').click();
    await page.waitForURL((url) => /\/runtimes\/rtm_pandas\/builds\/bld_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('runtime-build-logs')).toContainText('Successfully installed');
    await expect(page.getByTestId('runtime-built-image')).toContainText('@sha256:', { timeout: 15_000 });
    await expect(page.getByTestId('runtime-build-logs')).toContainText('[graal] image');
    await shoot(page, 'l5-runtime-construction');

    // Nouveau runtime : une base de la plateforme et un projet, jamais de Dockerfile.
    await page.goto(`/${TENANT}/runtimes/new`);
    await page.locator('#field-name').fill('Pandas 3');
    await page.locator('#field-technicalName').fill('Pandas 3');
    await page.getByTestId('runtime-form-submit').click();
    await expect(page.locator('#field-technicalName-error')).toBeVisible();
    await expect(page.locator('#field-dockerfile')).toHaveCount(0);
    await page.locator('#field-technicalName').fill('pandas-3');
    await shoot(page, 'l5-runtime-nouveau');
    await page.getByTestId('runtime-form-submit').click();
    await page.waitForURL((url) => /\/runtimes\/rtm_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('runtime-summary')).toContainText('pandas-3');
    await expect(page.getByTestId('runtime-summary')).toContainText('python');
    clean(watch);
  });
});

test.describe('appareils', () => {
  // Depuis l'ADR 0085 (lot E4), le parcours par défaut est « Ajouter un site edge » (`e4-edge.spec.ts`) ;
  // le certificat PKCS#12 de l'ADR 0027 est l'option repliée « mode kubeconfig », éprouvée ici.
  test('liste, enrôlement (certificat, mode kubeconfig), détail', async ({ page, context }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/resources/devices`);
    await expect(page.getByTestId('devices-list')).toContainText('poste-source-nantes');
    await shoot(page, 'l5-appareils');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/resources/devices/enroll`);
    await expect(page.getByTestId('enrollments-list')).toContainText('Cholet');
    await expect(page.locator('#field-description')).toBeHidden();
    await page.getByTestId('enrollment-kubeconfig-toggle').click();
    await page.locator('#field-description').fill('Poste source de Saumur, armoire A');
    await page.getByTestId('enrollment-form-submit').click();
    await expect(page.getByTestId('enrollment-certificate')).toBeVisible();
    await expect(page.getByTestId('enrollment-command')).toContainText('graal-device-agent.sh enroll');
    await page.getByTestId('enrollment-copy').click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toMatch(/^[A-Za-z0-9+/]+=*$/u);
    await expect(page.getByTestId('enrollments-list')).toContainText('Saumur');
    await shoot(page, 'l5-appareil-enrolement');
    await page.goto(`/${TENANT}/resources/devices/dev_poste_source_nantes`);
    // Le mode que l'API publie (ADR 0085) ; la cible d'un site agent n'est plus publiée (#230).
    await expect(page.getByTestId('device-summary')).toContainText('Agent (sortie 443)');
    await shoot(page, 'l5-appareil');
    clean(watch);
  });
});

test.describe('bridges et streams', () => {
  test('bridge YARN : métadonnées exigées, fichiers client et jetons téléchargeables, définition éditable', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/bridges`);
    await expect(page.getByTestId('bridges-list')).toContainText('CDH');
    await shoot(page, 'l5-bridges');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/bridges/new`);
    // Les quatre métadonnées de `BridgeManager#checkYarnBridge` sont exigées avant tout envoi.
    await page.getByTestId('bridge-form-submit').click();
    for (const field of ['projectId', 'identityId', 'infrastructureId', 'bucket'])
      await expect(page.locator(`#field-${field}-error`)).toBeVisible();
    await choose(page, 'projectId', 'conso-energie');
    await choose(page, 'identityId', 'agent-mcp');
    await choose(page, 'infrastructureId', /^graal-run · /u);
    // Le NOM S3 du bucket (hôte de son uri), pas son id.
    await choose(page, 'bucket', /^s3:\/\/energie-demo$/u);
    await choose(page, 'mode', 'Réparti');
    await page.locator('#field-s3Endpoint').fill('https://s3.energie.example');
    await page.locator('#field-description').fill('Pont YARN des clients Hadoop du cluster HDP d’Angers.');
    await shoot(page, 'l5-bridge-nouveau');
    await page.getByTestId('bridge-form-submit').click();
    await atPath(page, `/${TENANT}/bridges/brg_yarn_001`);
    await expect(page.getByTestId('bridge-summary')).toContainText('energie-demo');
    // L'identité est nommée (`agent-mcp`) et liée à sa page, plus affichée par son identifiant.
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

  test('bridge YARN : sans droit sur l’identité, pas de fichier de jetons mais un message', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.sans-admin', '1'));
    await signIn(page, `/${TENANT}/bridges/brg_yarn_cdh_nantes?tab=configuration`);
    await expect(page.getByTestId('bridge-file-core-site.xml')).toContainText('s3a://energie-demo');
    await expect(page.getByTestId('bridge-download-tokens')).toHaveCount(0);
    await expect(page.getByTestId('bridge-token-missing')).toBeVisible();
    clean(watch);
  });

  test('streams : liste, création d’un Kafka géré (clé réservée refusée et traduite), détail', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/streams`);
    const list = page.getByTestId('streams-list');
    await expect(list).toContainText('mesures-postes-sources');
    await expect(list).toContainText('Kafka géré');
    await expect(list).toContainText('Externe');
    await shoot(page, 'l5-streams');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/streams/new`);
    await page.locator('#field-name').fill('Releves Compteurs');
    await page.getByTestId('stream-form-submit').click();
    await expect(page.locator('#field-name-error')).toBeVisible();
    await page.locator('#field-name').fill('releves-compteurs');
    await choose(page, 'infrastructure', /graal-run/u);
    // L'identité est OBLIGATOIRE (colonne NOT NULL, 400 MISSING_PARAMETER sur dev sans elle).
    await choose(page, 'identity', 'agent-mcp');
    // Une clé posée par la plateforme : refusée par le serveur (400 STREAM_INVALID), raison traduite.
    await page.locator('#field-conf').fill('log.retention.hours=24\nlisteners=PLAINTEXT://:9092');
    await page.getByTestId('stream-form-submit').click();
    const error = page.getByTestId('stream-form-error');
    await expect(error).toContainText('« listeners » est posée par la plateforme');
    await expect(error).not.toContainText('Stream invalid');
    await page.locator('#field-conf').fill('log.retention.hours=24');
    await page.getByTestId('stream-form-submit').click();
    await atPath(page, /^\/energie-demo\/streams\/str_releves_compteurs_\d+$/u);
    const summary = page.getByTestId('stream-summary');
    await expect(summary).toContainText('Kafka géré');
    await expect(summary).toContainText('agent-mcp');
    await expect(summary).toContainText('Démarrage');
    await expect(summary).toContainText('4.3.1');
    await expect(page.getByTestId('stream-address')).toContainText('.graal-run.svc:9092');
    // Le mock passe `starting` → `running` en 5 s ; la page relit seule un flux qui démarre.
    await expect(summary).toContainText('En service', { timeout: 15_000 });
    await shoot(page, 'l5-stream');
    clean(watch, [/status of 400/u]);
  });

  test('streams : déclarer un flux externe (identifiants), sans moteur ni adresse', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/streams/new`);
    await page.locator('#field-name').fill('amont-partenaire');
    await choose(page, 'engine', 'Externe');
    await choose(page, 'identity', 'agent-mcp');
    await expect(page.locator('#field-infrastructure')).toHaveCount(0);
    await page.locator('#field-username').fill('lecteur');
    await page.locator('#field-password').fill('mot-de-passe-de-test');
    await page.getByTestId('stream-form-submit').click();
    await atPath(page, /^\/energie-demo\/streams\/str_amont_partenaire_\d+$/u);
    const summary = page.getByTestId('stream-summary');
    await expect(summary).toContainText('Externe');
    await expect(summary).toContainText('lecteur');
    await expect(summary).toContainText('agent-mcp');
    await expect(page.getByTestId('stream-address')).toHaveCount(0);
    clean(watch);
  });
});

test.describe('espaces de travail', () => {
  test('Jupyter : liste, création, démarrage, ouverture par la passerelle, journal', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/jupyter`);
    const list = page.getByTestId('workspaces-list');
    await expect(list.getByRole('row', { name: /jupyter-conso/u })).toBeVisible();
    await expect(list.getByRole('row', { name: /vscode-pipelines/u })).toHaveCount(0);
    // « Ouvrir » est un bouton (ADR 0028) : la session se demande au clic, pas par un lien.
    await expect(list.getByRole('button', { name: 'Ouvrir' }).first()).toBeEnabled();
    await shoot(page, 'l5-jupyter');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/workspaces/new`);
    await expect(page.locator('#field-type')).toContainText('Jupyter');
    await page.locator('#field-name').fill('jupyter-previsions');
    await page.locator('#field-description').fill('Carnets de prévision J+1.');
    await shoot(page, 'l5-espace-nouveau');
    await page.getByTestId('workspace-form-submit').click();
    await atPath(page, /\/energie-demo\/workspaces\/wks-jupyter-previsions-001$/u);
    await expect(
      page.getByTestId('workspace-detail').locator('[data-status="starting"]').first(),
    ).toBeVisible();
    // Démarrage à froid (5 s dans le mock) : la page se relit seule, puis « Ouvrir » s'active.
    const open = page.getByTestId('workspace-open-wks-jupyter-previsions-001');
    await expect(open).toBeEnabled({ timeout: 15_000 });
    // Le clic (ADR 0028) : POST /api/w/<id>/_session avec le jeton et le locataire, puis un onglet sur
    // l'HÔTE DE L'ESPACE avec le ticket. `/api/w/` est hors contrat (pas de handler MSW) : la réponse
    // de graal-api et l'hôte de l'espace sont simulés ici, au niveau du navigateur.
    const sessions: { authorization: string | null; tenant: string | null }[] = [];
    // Au niveau du CONTEXTE : MSW (`onUnhandledRequest: 'bypass'`) relance la requête depuis son
    // service worker, que `page.route` ne voit pas.
    await page.context().route('**/api/w/wks-jupyter-previsions-001/_session', async (route) => {
      sessions.push({
        authorization: route.request().headers()['authorization'] ?? null,
        tenant: route.request().headers()['x-tenant'] ?? null,
      });
      await route.fulfill({
        status: 201,
        json: {
          url: 'https://wks-jupyter-previsions-001.ws.graal.test/_graal/open?ticket=ticket-du-mock',
          expires_at: 0,
        },
      });
    });
    await page
      .context()
      .route('https://wks-jupyter-previsions-001.ws.graal.test/**', (route) =>
        route.fulfill({ status: 200, contentType: 'text/html', body: '<title>espace</title>' }),
      );
    const [tab] = await Promise.all([page.context().waitForEvent('page'), open.click()]);
    await tab.waitForURL(
      'https://wks-jupyter-previsions-001.ws.graal.test/_graal/open?ticket=ticket-du-mock',
    );
    expect(sessions).toHaveLength(1);
    expect(sessions[0]?.authorization).toMatch(/^Bearer \S+/u);
    expect(sessions[0]?.tenant).toBe(TENANT);
    await tab.close();
    await shoot(page, 'l5-espace-detail');
    await page.getByTestId('tab-logs').click();
    await expect(page.getByTestId('workspace-logs')).toContainText('apps-gateway');
    await shoot(page, 'l5-espace-journal');
    clean(watch);
  });

  test('F8.12 : créer un espace au-delà d’un quota de ressources est refusé, quota nommé', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/workspaces/new?type=jupyter`);
    await page.locator('#field-name').fill('jupyter-gros');
    // 6 vCPU tournent déjà (graine) : un E8 (8 vCPU) dépasse runs.cpu.max = 12.
    await choose(page, 'instanceType', /Standard_Memory_E8_v1/u);
    await page.getByTestId('workspace-form-submit').click();
    const error = page.getByTestId('workspace-form-error');
    await expect(error).toContainText('runs.cpu.max');
    await expect(error).toContainText('plafond 12 vCPU');
    await expect(error).not.toContainText('Operation results');
    await shoot(page, 'l9-espace-quota-depasse');
    clean(watch, [/status of 400/u]);
  });

  test('VS Code, RStudio et la liste complète ; SAS Studio répond « fonction indisponible »', async ({
    page,
  }) => {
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
    await shoot(page, 'l5-espaces');
    await page.goto(`/${TENANT}/workspaces/new?type=sas-studio`);
    await expect(page.locator('#field-type')).toContainText('SAS Studio — bientôt');
    await page.locator('#field-name').fill('sas-essai');
    await page.getByTestId('workspace-form-submit').click();
    await expect(page.getByTestId('workspace-form-error')).toHaveAttribute('data-kind', 'unavailable');
    await shoot(page, 'l5-espace-sas-501');
    clean(watch, [/status of 501/u]);
    expect(watch.resources).toHaveLength(1);
  });
});

test.describe('endpoints de serving', () => {
  test('liste du projet, test d’inférence, nouvel endpoint ; hors projet, la redirection', async ({
    page,
  }) => {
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
    // Répliques (ADR 0063) : 0 arrête l'endpoint, le statut suit.
    await page.getByTestId('tab-definition').click();
    await page.locator('#field-replicas').fill('0');
    await page.getByTestId('endpoint-definition-submit').click();
    await expect(page.getByTestId('endpoint-detail')).toContainText(/arrêté|stopped/iu);
    await page.goto(`${PROJECT}/endpoints/new`);
    await page.locator('#field-name').fill('prevision-pointe');
    // Le modèle : une VERSION du registre de modèles du projet, choisie dans la liste.
    await choose(page, 'model', 'conso-temperature · v2');
    // Le `blur` d'un select valide AVANT sa nouvelle valeur (pattern gelé) : un champ texte quitté revalide.
    await page.locator('#field-description').fill('Prévision à la pointe');
    await page.locator('#field-description').blur();
    await expect(page.getByTestId('endpoint-form')).not.toContainText('Ce champ est obligatoire');
    await shoot(page, 'l5-endpoint-nouveau');
    await page.getByTestId('endpoint-form-submit').click();
    await atPath(page, `${PROJECT}/endpoints/ept_prevision_pointe_001`);
    // Le modèle est une référence (règle 21) : son texte passe de l'identifiant court au nom quand la liste des
    // modèles arrive. Le lien, lui, est stable.
    await expect(
      page.getByTestId('endpoint-summary').locator('a[href*="/models/mdl_conso_temperature"]'),
    ).toBeVisible();
    clean(watch);
  });
});

test('membre sans /tenant/admin (d40545fa, ccfeabee, 9a9b9a95) : ticket, pare-feu et audit refusés dès la lecture, en 403 traduit', async ({
  page,
}) => {
  // Mocks : `/permissions` rend tout SAUF `/tenant/admin` (sessionStorage, posé avant tout script).
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.sans-admin', '1'));
  const watch = watchConsole(page);
  // ccfeabee : la LECTURE d'un ticket ou d'une règle de pare-feu est réservée à `/tenant/admin`. Le
  // membre voit l'état « accès refusé » traduit, jamais le message anglais du contrat ni un écran
  // d'erreur.
  await signIn(page, `/${TENANT}/support/tkt_run_bloque`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByTestId('ticket-summary')).toHaveCount(0);
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'l5-ticket-sans-admin');
  await page.goto(`/${TENANT}/support`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);

  await page.goto(`/${TENANT}/libraries`);
  await expect(page.getByTestId('libraries-list')).toBeVisible();
  // Bibliothèque : son propriétaire peut la supprimer (b445d7b9), la liste ne dit pas qui c'est —
  // bouton actif, et le refus d'un non-propriétaire est un toast TRADUIT, pas le texte du contrat.
  await page.getByTestId('library-delete').first().click();
  await page
    .getByTestId('library-delete-dialog')
    .getByRole('button', { name: /Supprimer/u })
    .click();
  await expect(page.getByText(/Suppression refusée/u)).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  // Télécharger reste ouvert : seul le geste d'administration est réservé.
  await expect(page.getByTestId('library-download').first()).toBeEnabled();

  await page.goto(`/${TENANT}/firewall`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await expect(page.getByTestId('resource-list-primary-action')).toBeDisabled();
  await shoot(page, 'l5-pare-feu-sans-admin');
  await page.goto(`/${TENANT}/firewall/fw_001`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();

  // 9a9b9a95 : l'audit du locataire exige /tenant/admin ou /audit/read ; les connexions d'un membre
  // ne s'ouvrent qu'à lui-même ou selon la même règle.
  await page.goto(`/${TENANT}/audit`);
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'audit-sans-droit');
  // 2026-10-05 : l'usage et les coûts du LOCATAIRE exigent /tenant/admin ; ceux d'un job, sa lecture.
  await page.goto(`/${TENANT}/usage`);
  await expect(page.getByTestId('resource-state-forbidden').first()).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await shoot(page, 'usage-sans-droit');
  await page.goto(`${PROJECT}/jobs/job_8f2c`);
  await page.getByTestId('tab-costs').click();
  await expect(page.getByTestId('job-costs')).toContainText('€');
  await shoot(page, 'job-couts');
  await page.goto(`/${TENANT}/members/usr_yanis`);
  await page.getByTestId('tab-activity').click();
  await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
  await expect(page.getByText(/You need at one/u)).toHaveCount(0);
  await page.goto(`/${TENANT}/members/usr_camille`);
  await page.getByTestId('tab-activity').click();
  await expect(page.getByTestId('member-activity')).toContainText('Nantes');

  expect(watch.errors).toEqual([]);
});
