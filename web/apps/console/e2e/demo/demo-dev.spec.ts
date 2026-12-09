// SPDX-License-Identifier: Apache-2.0
import { execFileSync } from 'node:child_process';
import { mkdirSync, statSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Répétition COMPLÈTE de la démonstration (`docs/strategie/scenario-demo-v0.md`, 7 actes) contre un
 * environnement déployé — dev par défaut, locataire `energie-demo`, utilisatrice `claire`. Rien n'est
 * simulé : vraie console, vraie API, vrai Keycloak, vrai Trino, vrai serveur MCP.
 *
 * Un acte qui échoue n'arrête pas les suivants : le rapport (`dev/data/demo-runs/<stamp>.json`) dit
 * acte par acte vert/rouge, la durée et la preuve. Le test échoue à la fin si un acte est rouge.
 *
 * Variables : `GRAAL_DEMO_PASSWORD` (obligatoire, jamais écrit), `GRAAL_DEMO_ORIGIN`
 * (défaut https://app.dev.graal.systems), `GRAAL_DEMO_MCP` (défaut https://mcp.dev.graal.systems/mcp),
 * `GRAAL_DEMO_TENANT` (energie-demo), `GRAAL_DEMO_USER` (claire), `GRAAL_DEMO_INFRA` (ce-cluster), `GRAAL_DEMO_KUBE` (contexte kubectl,
 * défaut `dev` ; vide = acte 1 sauté), `GRAAL_DEMO_REP` (numéro de répétition, pour le rapport).
 *
 * Ce que l'acte 7 crée (job `agregat-grand-est-<horodatage>`, un run, un cron) est supprimé à la fin.
 */
const ORIGIN = process.env['GRAAL_DEMO_ORIGIN'] ?? 'https://app.dev.graal.systems';
const MCP = process.env['GRAAL_DEMO_MCP'] ?? 'https://mcp.dev.graal.systems/mcp';
const TENANT = process.env['GRAAL_DEMO_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_DEMO_USER'] ?? 'claire';
/** L'infrastructure du run de l'acte 4 quand le locataire en a plusieurs (nom, expression rationnelle). */
const INFRA = process.env['GRAAL_DEMO_INFRA'] ?? 'ce-cluster';
const PASSWORD = process.env['GRAAL_DEMO_PASSWORD'];
const KUBE = process.env['GRAAL_DEMO_KUBE'] ?? 'dev';
const REP = process.env['GRAAL_DEMO_REP'] ?? '1';
const PROJECT_NAME = 'previsions';
const GRAPH_NAME = 'previsions-conso-temperature';
const JOB_NAME = 'job_conso_temp';
const WAREHOUSE = process.env['GRAAL_DEMO_WAREHOUSE'] ?? 'entrepot-dev';
const RUN_BUDGET_S = 90;
const SQL_BUDGET_S = 5;
const ONLY = (process.env['GRAAL_DEMO_ACTS'] ?? '').split(',').filter(Boolean);
const REPORTS =
  process.env['GRAAL_DEMO_REPORTS'] ?? resolve(import.meta.dirname, '../../../../../dev/data/demo-runs');

test.skip(!PASSWORD, 'GRAAL_DEMO_PASSWORD absent : répétition sautée');

interface Result {
  act: string;
  title: string;
  status: 'vert' | 'rouge' | 'saute';
  ms: number;
  proof: string;
}

const VND = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

async function token(page: Page): Promise<string> {
  return page.evaluate(() => {
    const key = Object.keys(window.sessionStorage).find((k) => k.startsWith('oidc.user:'));
    return (
      (JSON.parse(window.sessionStorage.getItem(key ?? '') ?? '{}') as { access_token?: string })
        .access_token ?? ''
    );
  });
}

async function api(page: Page, method: string, path: string, resource: string, data?: unknown) {
  return page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${await token(page)}`,
      'X-Tenant': TENANT,
      Accept: VND(resource),
      ...(data !== undefined ? { 'Content-Type': VND(resource) } : {}),
    },
    ...(data !== undefined ? { data: JSON.stringify(data) } : {}),
  });
}

/** Un appel d'outil MCP, en JSON-RPC sur HTTP (serveur sans session), avec le jeton de claire. */
async function mcpCall(bearer: string, name: string, args: Record<string, unknown>) {
  const response = await fetch(MCP, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${bearer}`,
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
    },
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } }),
    signal: AbortSignal.timeout(60_000),
  });
  const raw = await response.text();
  const line = raw.split('\n').find((l) => l.startsWith('data:'));
  const message = JSON.parse(line ? line.slice(5) : raw) as {
    result?: { isError?: boolean; content?: { text?: string }[] };
    error?: { message?: string };
  };
  if (message.error) throw new Error(`${name} : ${message.error.message ?? 'erreur JSON-RPC'}`);
  const text = message.result?.content?.[0]?.text ?? '{}';
  if (message.result?.isError) throw new Error(`${name} : ${text.slice(0, 300)}`);
  return JSON.parse(text) as Record<string, unknown>;
}

test('répétition de la démonstration — 7 actes', async ({ page }) => {
  const results: Result[] = [];
  let lastRun = '';
  const consoleErrors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error' && !message.text().startsWith('Failed to load resource'))
      consoleErrors.push(message.text());
  });
  page.on('pageerror', (error) => consoleErrors.push(error.message));
  mkdirSync(REPORTS, { recursive: true });

  /** Un acte qui ne peut PAS se jouer avec cet utilisateur : « sauté », raison dans le rapport, jamais vert. */
  class Saute extends Error {}
  const act = async (id: string, title: string, body: () => Promise<string>) => {
    if (ONLY.length > 0 && !ONLY.includes(id) && id !== '2') return;
    const t0 = Date.now();
    try {
      const proof = await body();
      results.push({ act: id, title, status: 'vert', ms: Date.now() - t0, proof });
    } catch (error) {
      const message =
        error instanceof Error ? error.message.split('\n').slice(0, 4).join(' ') : String(error);
      if (error instanceof Saute) {
        results.push({ act: id, title, status: 'saute', ms: Date.now() - t0, proof: message });
        return;
      }
      results.push({ act: id, title, status: 'rouge', ms: Date.now() - t0, proof: message });
      await page.screenshot({ path: `${REPORTS}/echec-rep${REP}-${id}.png` }).catch(() => undefined);
    }
  };

  // ── Acte 1 : le terminal ───────────────────────────────────────────────────────────────────
  await act('1', 'L’accroche — kubectl : deux namespaces, 0 CRD graal', async () => {
    if (!KUBE) throw new Error('GRAAL_DEMO_KUBE vide : acte 1 non joué');
    const run = (...args: string[]) =>
      execFileSync('kubectl', ['--context', KUBE, ...args], { encoding: 'utf8', timeout: 30_000 });
    const ns = run('get', 'ns', '--no-headers')
      .split('\n')
      .filter((l) => /^graal(-run)?\s/u.test(l));
    expect(ns.length).toBe(2);
    const crds = run('get', 'crd', '--no-headers')
      .split('\n')
      .filter((l) => l.includes('graal')).length;
    expect(crds).toBe(0);
    return `${ns.length} namespaces graal, ${crds} CRD graal`;
  });

  // ── Acte 2 : entrer chez soi ───────────────────────────────────────────────────────────────
  await act('2', 'Entrer chez soi — /login, Keycloak au thème, claire, projet previsions', async () => {
    await page.goto(`${ORIGIN}/login`);
    await page.getByLabel('Organisation').fill(TENANT);
    await page.getByRole('button', { name: 'Continuer' }).click();
    await expect(page.locator('#username')).toBeVisible({ timeout: 20_000 });
    // « au thème graal » : une feuille de style du thème est servie par Keycloak.
    const sheets = await page
      .locator('link[rel="stylesheet"]')
      .evaluateAll((nodes) => nodes.map((n) => (n as HTMLLinkElement).href));
    const themed = sheets.some((href) => /\/resources\/[^/]+\/login\/graal\//u.test(href));
    await page.waitForTimeout(1_500);
    await page.locator('#username').fill(USER);
    await page.locator('#password').fill(PASSWORD ?? '');
    await page.locator('#kc-login').click();
    await page.waitForURL((url) => url.href.startsWith(`${ORIGIN}/${TENANT}/`), { timeout: 30_000 });
    await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
    // Le projet `previsions` est celui qui s'ouvre (un seul projet visible).
    await page.goto(`${ORIGIN}/${TENANT}/projects`);
    await expect(page.getByTestId('projects-list')).toContainText(PROJECT_NAME, { timeout: 20_000 });
    await page.waitForTimeout(1_000);
    expect(themed, 'le thème Keycloak `graal` n’est pas servi sur /login').toBe(true);
    return 'login OIDC PKCE, thème graal servi, projet previsions listé';
  });

  const projects = (await (await api(page, 'GET', '/projects', 'project')).json()) as {
    id: string;
    name: string;
  }[];
  const project = projects.find((p) => p.name === PROJECT_NAME);
  const home = project ? `${ORIGIN}/${TENANT}/projects/${project.id}` : '';

  // ── Acte 3 : dessiner, puis exporter le code ───────────────────────────────────────────────
  // Le DAG seedé (« pré-construit à 80 % ») est CLONÉ sous un nom de répétition : poser deux nœuds
  // puis enregistrer (« Créer un job » l'exige) modifierait sinon le graphe de la démo, et la
  // répétition suivante partirait de 6 nœuds. Le clone est supprimé à la fin de l'acte.
  await act(
    '3',
    'Dessiner puis exporter — éditeur, 2 nœuds posés, export PySpark, Créer un job',
    async () => {
      const graphs = (await (await api(page, 'GET', '/graphs', 'graph')).json()) as
        | { id: string; name: string; type?: string; metadata?: unknown; description?: string }[]
        | {
            content: { id: string; name: string; type?: string; metadata?: unknown; description?: string }[];
          };
      const seeded = (Array.isArray(graphs) ? graphs : graphs.content).find((g) => g.name === GRAPH_NAME);
      expect(seeded, `graphe ${GRAPH_NAME} absent : le seed a-t-il été joué ?`).toBeTruthy();
      const cloneName = `${GRAPH_NAME}-rep${REP}-${Date.now().toString(36)}`;
      const clone = await api(page, 'POST', '/graphs', 'graph', {
        name: cloneName,
        type: seeded!.type ?? 'lowcode',
        description: 'copie de répétition — supprimée à la fin',
        metadata: seeded!.metadata,
      });
      expect([200, 201]).toContain(clone.status());
      const cloneId = ((await clone.json()) as { id: string }).id;
      try {
        await page.goto(`${ORIGIN}/${TENANT}/editor`);
        await expect(page.getByTestId('graphs-list')).toContainText(cloneName, { timeout: 20_000 });
        await page.goto(`${ORIGIN}/${TENANT}/editor/${cloneId}`);
        await expect(page.getByTestId('editor')).toBeVisible({ timeout: 20_000 });
        const before = await page.locator('.react-flow__node').count();
        expect(before).toBe(4);
        await page.waitForTimeout(1_500);

        const canvas = page.getByTestId('editor-canvas');
        const box = (await canvas.boundingBox())!;
        /** Pose un nœud depuis la palette, le déplace dans un espace libre, renseigne ses propriétés. */
        const place = async (type: string, slot: number, fields: Record<string, string>) => {
          await page.getByTestId(`editor-add-${type}`).click();
          const node = page.locator(`.react-flow__node[data-id^="${type}"]`).last();
          await expect(node).toBeVisible();
          const nb = (await node.boundingBox())!;
          await page.mouse.move(nb.x + nb.width / 2, nb.y + 14);
          await page.mouse.down();
          await page.mouse.move(box.x + 330 + slot * 300, Math.max(box.y, 0) + 190, { steps: 12 });
          await page.mouse.up();
          for (const [name, value] of Object.entries(fields))
            await page.locator(`#field-${name}`).fill(value);
          return (await node.getAttribute('data-id')) ?? type;
        };
        const aggregate = await place('aggregate', 0, {
          groupBy: 'code_insee_region, date',
          aggregations: 'mean(consommation), mean(tmoy)',
        });
        const sink = await place('writeParquet', 1, {
          path: `s3://${TENANT}/curated/${cloneName}`,
          partitionBy: 'code_insee_region',
        });
        const connect = async (from: string, to: string) => {
          const source = page.locator(`.react-flow__node[data-id="${from}"] .react-flow__handle.source`);
          const target = page.locator(`.react-flow__node[data-id="${to}"] .react-flow__handle.target`);
          const sb = (await source.boundingBox())!;
          const tb = (await target.boundingBox())!;
          await page.mouse.move(sb.x + sb.width / 2, sb.y + sb.height / 2);
          await page.mouse.down();
          await page.mouse.move(tb.x + tb.width / 2, tb.y + tb.height / 2, { steps: 15 });
          await page.mouse.up();
        };
        await connect('filter', aggregate);
        await connect(aggregate, sink);
        await expect(page.getByTestId('editor-valid')).toBeVisible({ timeout: 10_000 });
        await expect(page.locator('.react-flow__node')).toHaveCount(before + 2);

        const exportCalls: string[] = [];
        const onResponse = (response: { url(): string; status(): number }) => {
          if (new URL(response.url()).pathname === '/api/v1/code')
            exportCalls.push(`POST /code → ${response.status()}`);
        };
        page.on('response', onResponse);
        const download = page.waitForEvent('download', { timeout: 30_000 });
        download.catch(() => undefined);
        await page.getByTestId('editor-export').click({ timeout: 10_000 });
        await page.getByTestId('editor-export-pyspark').click();
        await page.waitForTimeout(1_500);
        if (process.env['GRAAL_DEMO_DEBUG']) await page.screenshot({ path: `${REPORTS}/debug-export.png` });
        const file = await download.catch(async () => {
          const toast = await page.locator('[data-sonner-toast]').allTextContents();
          throw new Error(
            `export sans téléchargement : ${exportCalls.join(', ') || 'aucun appel /code'} ; toasts : ${toast.join(' | ')}`,
          );
        });
        page.off('response', onResponse);
        expect(file.suggestedFilename()).toContain('pyspark');
        const size = statSync(await file.path()).size;
        expect(size).toBeGreaterThan(200);
        await page.waitForTimeout(2_500);

        // « Créer un job » : le graphe est enregistré, puis l'assistant s'ouvre prérempli (type lowcode).
        await page.getByTestId('editor-save').click();
        await expect(page.getByTestId('editor-create-job')).toBeEnabled({ timeout: 20_000 });
        await page.getByTestId('editor-create-job').click();
        await page.waitForURL(/\/jobs\/new/u, { timeout: 20_000 });
        await expect(page.getByTestId('job-wizard')).toBeVisible({ timeout: 20_000 });
        await page.waitForTimeout(1_500);
        return `${before}→${before + 2} nœuds posés et reliés, export ${file.suggestedFilename()} (${size} o), assistant de job ouvert`;
      } finally {
        await api(page, 'DELETE', `/graphs/${cloneId}`, 'graph');
      }
    },
  );

  // ── Acte 4 : le mettre en production ───────────────────────────────────────────────────────
  await act(
    '4',
    'Mettre en production — run de job_conso_temp, logs, Parquet sous curated/, workflow',
    async () => {
      expect(home, 'projet previsions introuvable').toBeTruthy();
      await page.goto(`${home}/jobs`);
      // Une page entière : la page par défaut (20) ne contient plus `job_conso_temp` dès que le locataire
      // dépasse 20 jobs (26 sur dev le 2026-10-26 : jobs hadoop, kubeconfig, preuves Iceberg).
      const jobs = (await (await api(page, 'GET', '/jobs?size=500', 'job')).json()) as
        { id: string; name: string }[] | { content: { id: string; name: string }[] };
      const list = Array.isArray(jobs) ? jobs : jobs.content;
      const job = list.find((j) => j.name === JOB_NAME);
      expect(job, `job ${JOB_NAME} introuvable`).toBeTruthy();
      await expect(page.getByText(JOB_NAME, { exact: true }).first()).toBeVisible({ timeout: 20_000 });
      await page.waitForTimeout(1_500);
      // « Exécuter » est sur la fiche du job (le lien de la liste ouvre son DERNIER run).
      await page.goto(`${home}/jobs/${job!.id}`);
      const runNow = page.getByTestId('job-run-now');
      await expect(runNow).toBeEnabled({ timeout: 20_000 });
      await page.waitForTimeout(1_000);
      const t0 = Date.now();
      await runNow.click();
      // Plusieurs infrastructures (le cluster de la plateforme, et depuis le 2026-10-24 celle du namespace
      // `graal-demo`, ADR 0088) : « Exécuter » demande laquelle. La démo tourne sur celle de la plateforme.
      const choice = page.getByTestId('run-launch-dialog');
      const asked = await choice
        .waitFor({ state: 'visible', timeout: 5_000 })
        .then(() => true)
        .catch(() => false);
      if (asked) {
        await page.locator('#field-infrastructureId').click();
        await page.getByRole('option', { name: new RegExp(INFRA, 'u') }).click();
        await page.getByTestId('run-launch-form-submit').click();
      }
      await page.waitForURL(/\/runs\/[0-9a-f-]{36}/u, { timeout: 30_000 });
      // Les logs arrivent en direct, puis le statut passe à « terminé ».
      await expect(page.getByText(/lu : eco2mix/u).first()).toBeVisible({ timeout: 120_000 });
      const firstLog = (Date.now() - t0) / 1000;
      const runId = page.url().split('/').pop() ?? '';
      let status = '';
      await expect
        .poll(
          async () => {
            const r = (await (await api(page, 'GET', `/jobs/${job!.id}/runs/${runId}`, 'jobrun')).json()) as {
              status?: string;
            };
            status = r.status ?? '';
            return status;
          },
          { timeout: 180_000, intervals: [2_000] },
        )
        .toMatch(/^(complete|completed|failed|error)$/u);
      const total = (Date.now() - t0) / 1000;
      expect(status).toMatch(/^complete/u);
      expect(total, `run en ${total.toFixed(0)} s, budget ${RUN_BUDGET_S} s`).toBeLessThan(RUN_BUDGET_S);
      await page.waitForTimeout(2_000);
      // Le Parquet est écrit sous curated/ : on le lit dans le bucket.
      const buckets = (await (await api(page, 'GET', '/buckets', 'bucket')).json()) as {
        id: string;
        name: string;
      }[];
      const bucket = buckets.find((b) => b.name === TENANT);
      expect(bucket, 'bucket du locataire absent').toBeTruthy();
      const parquet = await listParquet(page, bucket!.id);
      expect(parquet, 'aucun Parquet sous curated/').toBeGreaterThan(0);
      lastRun = `${job!.id}/runs/${runId}`;
      return `run ${runId.slice(0, 8)} complete en ${total.toFixed(0)} s (1er log à ${firstLog.toFixed(0)} s), ${parquet} Parquet sous curated/`;
    },
  );

  // 4b : ce que la CONSOLE dit du run terminé (l'API dit `complete`) — « Terminé », pas « En attente ».
  await act('4b', 'Le run terminé s’affiche « Terminé » dans la console', async () => {
    expect(lastRun, 'acte 4 non abouti : pas de run à relire').toBeTruthy();
    const [jobId, , runId] = lastRun.split('/');
    await page.goto(`${home}/jobs/${jobId}/runs/${runId}`);
    await expect(page.getByTestId('run-detail')).toBeVisible({ timeout: 20_000 });
    await page.waitForTimeout(2_000);
    const header = (await page.getByTestId('run-detail').innerText()).slice(0, 400);
    expect(
      /Terminé|Réussi/u.test(header),
      'la console affiche « En attente » pour un run `complete` : asRunStatus (api/contract.ts) ne connaît pas `complete`',
    ).toBe(true);
    return 'statut « Terminé » affiché';
  });

  // 4c : le workflow se planifie — l'assistant se rend (rien n'est créé).
  await act('4c', 'Planifier — l’assistant de workflow se rend', async () => {
    await page.goto(`${home}/workflows/new`);
    await expect(page.getByTestId('workflow-wizard')).toBeVisible({ timeout: 20_000 });
    await page.waitForTimeout(1_500);
    return 'assistant de workflow rendu';
  });

  // ── Acte 5 : trouvable et interrogeable ────────────────────────────────────────────────────
  await act('5', 'Trouvable et interrogeable — catalogue, SQL Trino < 5 s, espaces de travail', async () => {
    await page.goto(`${ORIGIN}/${TENANT}/catalog`);
    await expect(page.getByText(/raw/iu).first()).toBeVisible({ timeout: 20_000 });
    await page.waitForTimeout(1_000);
    await page.goto(`${ORIGIN}/${TENANT}/sql`);
    await page.getByTestId('warehouses-list').getByText(WAREHOUSE, { exact: true }).click();
    await page.getByTestId('warehouse-query').click();
    await page.waitForURL((url) => url.pathname.endsWith('/query'));
    const sql = process.env['GRAAL_DEMO_SQL'] ?? 'SELECT count(*) AS lignes, min(1) AS un FROM preuve_dev';
    await page.locator('#field-sql').fill(sql);
    const t0 = Date.now();
    await page.getByTestId('sql-query-form-submit').click();
    await expect(page.getByTestId('sql-result')).toBeVisible({ timeout: 30_000 });
    const seconds = (Date.now() - t0) / 1000;
    const meta = (await page.getByTestId('sql-result-meta').textContent()) ?? '';
    expect(seconds, `SQL en ${seconds.toFixed(1)} s, budget ${SQL_BUDGET_S} s`).toBeLessThan(SQL_BUDGET_S);
    await page.waitForTimeout(1_500);
    await page.goto(`${ORIGIN}/${TENANT}/workspaces`);
    await expect(page.getByRole('heading', { name: /Espaces de travail|Workspaces/u }).first()).toBeVisible({
      timeout: 20_000,
    });
    await page.waitForTimeout(1_000);
    return `SQL « ${sql.slice(0, 40)} » en ${seconds.toFixed(1)} s (${meta.trim().slice(0, 40)}), catalogue et espaces rendus`;
  });

  // ── Acte 6 : mesurer le modèle (sacrifiable) ───────────────────────────────────────────────
  await act('6', 'Mesurer le modèle — écran Expériences (sacrifiable)', async () => {
    expect(home).toBeTruthy();
    await page.goto(`${home}/experiments`);
    await expect(
      page.getByTestId('experiments-list').or(page.getByTestId('resource-state-empty')).first(),
    ).toBeVisible({ timeout: 20_000 });
    const rows = await page.getByTestId('experiments-list').getByRole('link').count();
    await page.waitForTimeout(1_500);
    if (rows === 0)
      throw new Error(
        'aucune expérience seedée sur cet environnement : l’acte 6 se raconte, il ne se montre pas',
      );
    return `${rows} expérience(s) listée(s)`;
  });

  // ── Acte 7 : déléguer, puis gouverner ──────────────────────────────────────────────────────
  // 7a : les trois gestes de l'agent par le VRAI serveur MCP (jeton de claire présenté, comme un
  // client MCP configuré avec son jeton). 7b : ce que la console en montre — la cloche s'allume, et
  // elle est VIOLETTE (`bg-agent`) quand la dernière notification non lue vient d'un agent.
  let agentJob = '';
  // Les notifications de l'agent vont au PROPRIÉTAIRE du projet (et à GRAAL_MCP_NOTIFY_TO), pas à qui tient
  // le jeton (web/apps/mcp/src/notify.ts, recipientsFor) : relevé dans la réponse de create_job.
  let notifiedUsers: string[] = [];
  await act('7a', 'Déléguer — MCP : list_projects, create_job, run_job, schedule_job', async () => {
    expect(project).toBeTruthy();
    await page.goto(`${ORIGIN}/${TENANT}/overview`);
    await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible({
      timeout: 20_000,
    });
    const bearer = await token(page);
    const bell = page.getByRole('button', { name: 'Notifications' });
    if (await page.getByTestId('notifications-unread').count()) {
      await bell.click();
      await page.getByRole('button', { name: 'Tout marquer comme lu' }).click();
      await page.keyboard.press('Escape');
    }
    const name = `agregat-grand-est-${Date.now().toString(36)}`;
    const t0 = Date.now();
    const listed = await mcpCall(bearer, 'list_projects', {});
    expect(JSON.stringify(listed)).toContain(PROJECT_NAME);
    const created = await mcpCall(bearer, 'create_job', {
      project_id: project!.id,
      name,
      type: 'bash',
      description: 'répétition J10 — supprimé à la fin',
      lines: ['echo "agrégat Grand Est"'],
    });
    agentJob = String(
      (created['job'] as { id?: string } | undefined)?.id ?? created['id'] ?? created['job_id'] ?? '',
    );
    notifiedUsers = Array.isArray(created['notified_users']) ? created['notified_users'].map(String) : [];
    expect(agentJob, `create_job : ${JSON.stringify(created).slice(0, 200)}`).toBeTruthy();
    const started = await mcpCall(bearer, 'run_job', { job_id: agentJob });
    const run = (started['run'] as { id?: string } | undefined) ?? started;
    expect(JSON.stringify(started)).toMatch(/run/iu);
    const scheduled = await mcpCall(bearer, 'schedule_job', {
      job_id: agentJob,
      cron_expression: '0 7 * * 1',
      timezone: 'Europe/Paris',
    });
    expect(JSON.stringify(scheduled)).toContain('0 7 * * 1');
    const seconds = (Date.now() - t0) / 1000;
    return `list_projects, create_job, run_job (${String(run['id'] ?? '').slice(0, 8)}), schedule_job en ${seconds.toFixed(1)} s`;
  });

  await act('7b', 'Gouverner — la cloche s’allume en direct, violette (badge Agent)', async () => {
    const me = (await (await api(page, 'GET', '/me', 'user')).json()) as { id?: string };
    if (notifiedUsers.length > 0 && !notifiedUsers.includes(String(me.id))) {
      if (agentJob) await api(page, 'DELETE', `/jobs/${agentJob}`, 'job');
      throw new Saute(
        `les notifications de l’agent vont à ${notifiedUsers.join(', ')} (propriétaire du projet), pas à ${USER} : 7b se joue avec le propriétaire (claire)`,
      );
    }
    const bell = page.getByRole('button', { name: 'Notifications' });
    const dot = page.getByTestId('notifications-unread');
    try {
      await expect(dot).toBeVisible({ timeout: 15_000 });
      const violet = ((await dot.getAttribute('class')) ?? '').includes('bg-agent');
      await bell.click();
      await expect(page.getByText(/Un agent MCP a (créé|lancé|planifié)/u).first()).toBeVisible({
        timeout: 10_000,
      });
      await page.waitForTimeout(3_000);
      await page.keyboard.press('Escape');
      expect(
        violet,
        'la cloche s’allume mais n’est PAS violette : la console lit vars.kind / icon, le serveur MCP pose vars.actor_kind (live-agents.ts:56)',
      ).toBe(true);
      return 'cloche allumée, violette, notifications « Un agent MCP a … » listées';
    } finally {
      if (agentJob) await api(page, 'DELETE', `/jobs/${agentJob}`, 'job');
    }
  });

  const report = {
    rep: REP,
    origin: ORIGIN,
    tenant: TENANT,
    at: new Date().toISOString(),
    results,
    consoleErrors,
  };
  writeFileSync(`${REPORTS}/rep${REP}-${Date.now()}.json`, `${JSON.stringify(report, null, 2)}\n`);
  for (const r of results) {
    // La sortie de la liste Playwright suffit : une ligne par acte.
    test.info().annotations.push({
      type: `acte ${r.act}`,
      description: `${r.status} ${(r.ms / 1000).toFixed(1)}s — ${r.proof}`,
    });
  }
  const rouges = results.filter((r) => r.status === 'rouge');
  expect(rouges.map((r) => `${r.act}: ${r.proof}`)).toEqual([]);
  expect(consoleErrors).toEqual([]);
});

/** Compte les `.parquet` sous `curated/` par l'API (même appel que la console, parcours récursif). */
async function listParquet(page: Page, bucketId: string): Promise<number> {
  const walk = async (path: string, depth: number): Promise<number> => {
    if (depth > 4) return 0;
    const response = await page.request.fetch(
      `${ORIGIN}/api/v1/buckets/${bucketId}/data?path=${encodeURIComponent(path)}`,
      {
        headers: {
          Authorization: `Bearer ${await token(page)}`,
          'X-Tenant': TENANT,
          Accept: 'application/*+json',
        },
      },
    );
    if (!response.ok()) return 0;
    const body = (await response.json()) as { name: string; path?: string; directory?: boolean }[];
    let count = 0;
    for (const entry of body) {
      if (entry.directory) count += await walk(entry.path ?? `${path}${entry.name}`, depth + 1);
      else if (entry.name.endsWith('.parquet')) count += 1;
    }
    return count;
  };
  return walk('curated/', 0);
}
