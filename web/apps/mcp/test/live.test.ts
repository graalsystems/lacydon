// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { PresentedToken, TokenProvider, type TokenSource } from '../src/auth/token.ts';
import { MEDIA } from '../src/api/media.ts';
import { loadConfig, type ServerConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';
import { LIVE_TOOLS } from './live-tools.ts';

/**
 * Suite **en direct** : les 12 outils d'origine (ADR 0012 moins `search`, retiré par l'ADR 0026 ; `live-tools.ts`) contre le VRAI `graal-api` et le
 * VRAI Keycloak. Les outils ajoutés par l'ADR 0022 ne sont éprouvés que contre le faux
 * (`test/tools-more.test.ts`) : c'est écrit dans le README, § Ce qui n'est pas vérifié.
 *
 * Ignorée sans `GRAAL_MCP_LIVE=1`. Elle ne simule rien : jeton `client_credentials` émis par
 * Keycloak, requêtes sur `GRAAL_API_URL`, écritures réelles (un job bash est créé, lancé,
 * planifié, puis supprimé à la fin par un `DELETE` hors outil — le serveur MCP n'en a aucun).
 * **Elle écrit : ne pas la lancer contre une pile partagée sans l'accord de son propriétaire.**
 *
 * Elle est STRICTE (revue du 2026-09-27, C15, constat CW-09). Jusqu'au 27/09, elle comptait comme
 * verts `search` → 501, `list_bucket_files` → 400, `get_costs` → 0 €, `upload_code` → 400/500,
 * `run_job` → 500 et un `schedule_job` sans effet. Désormais :
 * - toute erreur d'outil non attendue fait échouer le test, quel que soit son code (501 compris) ;
 * - chaque outil doit rendre un **résultat métier** : le projet est visible, le run va jusqu'au succès, son journal porte la sortie du script, la planification
 *   DÉCLENCHE un run, les coûts sont non nuls, au moins un bucket a du contenu ;
 * - un refus n'est admis que là où il est le résultat attendu (identifiant inconnu), et avec le
 *   code exact du contrat (404, pas 400) ;
 * - à la fin, les 12 outils doivent avoir chacun au moins un test vert, et le nettoyage doit avoir
 *   réussi : sinon la suite échoue.
 *
 * Que la suite échoue vraiment est prouvé par `test/live-strict.test.ts`, qui la lance contre le
 * faux `graal-api` rendu défaillant (un 501, un 400, 0 €, une planification muette…).
 *
 * Variables :
 * - `GRAAL_API_URL` (défaut `http://localhost:8080/api/v1`), `GRAAL_KEYCLOAK_URL` (`http://localhost:8089`) ;
 * - `GRAAL_MCP_TENANT` (`graal-admin`), `GRAAL_MCP_REALM` (`admin`), `GRAAL_MCP_CLIENT_ID` (`graal-seed`),
 *   `GRAAL_MCP_CLIENT_SECRET` (**obligatoire**, jamais dans git : `GRAAL_SEED_CLIENT_SECRET` de `dev/.env`) ;
 * - `GRAAL_MCP_LIVE_PROJECT_ID` (**obligatoire**) : un projet créé par un **utilisateur** (un jeton
 *   machine ne peut pas en créer : `MISSING_OWNER`). Sans lui, la suite refuse de démarrer — une
 *   écriture sautée n'est pas une écriture verte ;
 * - `GRAAL_MCP_LIVE_USER` / `GRAAL_MCP_LIVE_PASSWORD` (facultatif) : un utilisateur du realm, pour
 *   rejouer en mode « jeton présenté » et lire `GET /notifications` sous son identité ;
 * - `GRAAL_MCP_LIVE_KEEP=1` : ne pas supprimer ce que la suite a créé (le job garde alors une
 *   planification quotidienne) ;
 * - `GRAAL_MCP_LIVE_RUN_TIMEOUT_S` (300) : attente maximale du succès d'un run ;
 * - `GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S` : attente maximale du run déclenché par la planification
 *   (défaut : jusqu'à l'heure planifiée, entre 90 et 150 s, plus 120 s) ;
 * - `GRAAL_MCP_LIVE_POLL_MS` (5000) : intervalle entre deux lectures.
 */
const LIVE = process.env['GRAAL_MCP_LIVE'] === '1';
const env = process.env;
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8080/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'graal-admin';
const REALM = env['GRAAL_MCP_REALM'] ?? 'admin';
const PROJECT = env['GRAAL_MCP_LIVE_PROJECT_ID'] ?? '';
const LIVE_USER = env['GRAAL_MCP_LIVE_USER'];
const LIVE_PASSWORD = env['GRAAL_MCP_LIVE_PASSWORD'];

/** Nombre positif lu dans l'environnement, sinon la valeur par défaut. */
const positive = (name: string, fallback: number) => {
  const value = Number(env[name] ?? fallback);
  return Number.isFinite(value) && value > 0 ? value : fallback;
};
const RUN_TIMEOUT_MS = positive('GRAAL_MCP_LIVE_RUN_TIMEOUT_S', 300) * 1000;
const SCHEDULE_TIMEOUT_MS = env['GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S']
  ? positive('GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S', 270) * 1000
  : undefined;
const POLL_MS = positive('GRAAL_MCP_LIVE_POLL_MS', 5000);
/** Marge de vitest au-delà des attentes ci-dessus. */
const MARGIN_MS = 30_000;

/** Statuts terminaux d'un run : `complete` sur le vrai backend (EventWatcher), `succeeded` dans les mocks. */
const RUN_SUCCESS = new Set(['complete', 'completed', 'succeeded', 'success']);
const RUN_FAILURE = new Set(['failed', 'error', 'cancelled', 'canceled', 'killed', 'aborted']);

type Outcome = { tool: string; mode: string; detail: string };
const outcomes: Outcome[] = [];
/** Un outil n'est inscrit « vert » qu'APRÈS toutes ses assertions : jamais sur un refus toléré. */
const green = (tool: string, mode: string, detail = '') => outcomes.push({ tool, mode, detail });

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- charges utiles d'outils : JSON libre, lu dans les assertions
type Payload = any;
type Result = { payload: Payload; isError: boolean };
type Session = {
  call: (name: string, args?: Record<string, unknown>) => Promise<Result>;
  close: () => Promise<void>;
};

async function open(config: ServerConfig, tokens: TokenSource): Promise<Session> {
  const server = openSession(config, tokens, TENANT);
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  const client = new Client({ name: 'suite-live', version: '0.0.0' });
  await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
  return {
    async call(name, args = {}) {
      const result = await client.callTool({ name, arguments: args });
      const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
      return { payload: text ? JSON.parse(text) : undefined, isError: result.isError === true };
    },
    async close() {
      await client.close();
      await server.close();
    },
  };
}

/**
 * Un appel qui DOIT réussir. Toute erreur d'outil fait échouer le test, avec ce qui permet de la
 * comprendre sans relancer : code HTTP, `kind`, `code` et message du contrat.
 */
function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool} : erreur non attendue — HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''} : ${p.message ?? JSON.stringify(p)}`,
    );
  }
  return result.payload;
}

/** Un refus ATTENDU : erreur d'outil, et code HTTP exactement parmi `statuses`. */
function refused(tool: string, result: Result, statuses: number[]): Payload {
  if (!result.isError) throw new Error(`${tool} : un refus était attendu, l'outil a réussi.`);
  const p = result.payload ?? {};
  if (!statuses.includes(p.status)) {
    throw new Error(
      `${tool} : refus attendu en HTTP ${statuses.join(' ou ')}, obtenu HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''} : ${p.message ?? ''}`,
    );
  }
  return p;
}

/**
 * Écarts CONNUS entre le code rendu et le contrat, déclarés en dette plutôt que laissés en rouge
 * silencieux (R2.5b, 2026-09-29). Chacun est affiché dans le tableau de fin et porté par un
 * `it.todo` qui nomme la correction attendue.
 */
type Debt = { tool: string; contract: number[]; got: string; ref: string };
const debts: Debt[] = [];

/**
 * Un refus attendu dont le code HTTP peut s'écarter du contrat d'une façon CONNUE : le code du
 * contrat passe ; le code de la dette (statut ET `code` exacts) passe aussi, mais s'inscrit en dette ;
 * tout autre résultat échoue. Le jour où la dette est corrigée, le test reste vert et la ligne de
 * dette disparaît du tableau : c'est le signal pour retirer la dette et son `it.todo`.
 */
function refusedOrDebt(
  tool: string,
  result: Result,
  contract: number[],
  debt: { status: number; code: string; ref: string },
): Payload {
  if (!result.isError) throw new Error(`${tool} : un refus était attendu, l'outil a réussi.`);
  const p = result.payload ?? {};
  if (contract.includes(p.status)) return p;
  if (p.status === debt.status && p.code === debt.code) {
    debts.push({ tool, contract, got: `${p.status} ${p.code}`, ref: debt.ref });
    return p;
  }
  throw new Error(
    `${tool} : refus attendu en HTTP ${contract.join(' ou ')} (ou la dette connue ${debt.status} ${debt.code}), ` +
      `obtenu HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''} : ${p.message ?? ''}`,
  );
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

/** Relit jusqu'à ce que `done` rende une valeur, ou échoue à l'échéance en disant ce qu'on a vu. */
async function poll<T>(
  what: string,
  deadline: number,
  read: () => Promise<{ done: T | undefined; seen: string }>,
): Promise<T> {
  let seen = '(rien lu)';
  for (;;) {
    const step = await read();
    seen = step.seen;
    if (step.done !== undefined) return step.done;
    if (Date.now() >= deadline) throw new Error(`${what} : échéance dépassée — dernière lecture : ${seen}`);
    await sleep(POLL_MS);
  }
}

/**
 * Planification qui se déclenche une fois par jour, à la prochaine minute pleine située à plus de
 * 90 s (UTC) : assez loin pour que le PATCH soit pris en compte, assez près pour être attendue.
 * Quotidienne plutôt que « chaque minute » : si le nettoyage échoue, le job ne s'emballe pas.
 */
function nextDailyCron(now = new Date()): { expression: string; fireAt: Date } {
  const fireAt = new Date(now.getTime() + 90_000);
  fireAt.setUTCSeconds(0, 0);
  fireAt.setUTCMinutes(fireAt.getUTCMinutes() + 1);
  return { expression: `${fireAt.getUTCMinutes()} ${fireAt.getUTCHours()} * * *`, fireAt };
}

/** Appel brut à l'API, hors serveur MCP : vérification indépendante et nettoyage. */
async function raw(
  token: string,
  method: string,
  path: string,
  accept: string,
  body?: unknown,
  contentType?: string,
) {
  const response = await fetch(`${API}${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      'X-Tenant': TENANT,
      Accept: accept,
      ...(contentType ? { 'Content-Type': contentType } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  const text = await response.text();
  let payload: unknown = text;
  try {
    payload = text ? JSON.parse(text) : undefined;
  } catch {
    /* corps non JSON : rendu tel quel */
  }
  return { status: response.status, payload };
}

async function userToken(): Promise<string> {
  const response = await fetch(`${KEYCLOAK}/realms/${REALM}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'graal-ui',
      username: LIVE_USER ?? '',
      password: LIVE_PASSWORD ?? '',
    }),
  });
  if (!response.ok) throw new Error(`jeton utilisateur refusé (HTTP ${response.status})`);
  return ((await response.json()) as { access_token: string }).access_token;
}

describe.skipIf(!LIVE)('les 12 outils d’origine contre le vrai graal-api', () => {
  let config: ServerConfig;
  let tokens: TokenProvider;
  let app: Session;
  const created: { jobs: string[] } = { jobs: [] };
  /** Ce que les tests se transmettent, dans l'ordre du fichier. */
  const state: { projectName?: string; jobId?: string; runId?: string; marker: string } = {
    marker: `suite-live-${Date.now()}`,
  };
  const need = <T>(value: T | undefined, what: string): T => {
    if (value === undefined) throw new Error(`prérequis manquant : ${what} (un test précédent a échoué)`);
    return value;
  };

  beforeAll(async () => {
    const missing = ['GRAAL_MCP_CLIENT_SECRET', 'GRAAL_MCP_LIVE_PROJECT_ID'].filter((name) => !env[name]);
    if (missing.length > 0) {
      throw new Error(
        `${missing.join(' et ')} manquant(s) : GRAAL_MCP_CLIENT_SECRET = GRAAL_SEED_CLIENT_SECRET de dev/.env, ` +
          'GRAAL_MCP_LIVE_PROJECT_ID = un projet créé par un utilisateur. La suite ne saute aucune écriture.',
      );
    }
    config = loadConfig({
      GRAAL_API_URL: API,
      GRAAL_KEYCLOAK_URL: KEYCLOAK,
      GRAAL_MCP_TENANT: TENANT,
      GRAAL_MCP_REALM: REALM,
      GRAAL_MCP_CLIENT_ID: env['GRAAL_MCP_CLIENT_ID'] ?? 'graal-seed',
      GRAAL_MCP_CLIENT_SECRET: env['GRAAL_MCP_CLIENT_SECRET'],
      ...(env['GRAAL_MCP_IDENTITY_ID'] ? { GRAAL_MCP_IDENTITY_ID: env['GRAAL_MCP_IDENTITY_ID'] } : {}),
      ...(env['GRAAL_MCP_NOTIFY_TO'] ? { GRAAL_MCP_NOTIFY_TO: env['GRAAL_MCP_NOTIFY_TO'] } : {}),
    } as NodeJS.ProcessEnv);
    tokens = new TokenProvider(config);
    app = await open(config, tokens);
  });

  afterAll(async () => {
    await app?.close();
    const cleanup: string[] = [];
    if (config && env['GRAAL_MCP_LIVE_KEEP'] !== '1') {
      const token = await tokens.accessToken(config.tenants.get(TENANT)!);
      // Balayage par NOM, pas seulement par identifiant mémorisé : un test qui échoue après la
      // création (mesuré le 2026-09-25 : un `suite-live-utilisateur-…` est resté en base) ne doit
      // pas laisser de ligne derrière lui. `DELETE` est volontairement hors serveur MCP, qui n'a
      // aucun outil de suppression.
      const ids = new Set(created.jobs);
      const { payload } = await raw(token, 'GET', `/projects/${PROJECT}/jobs?page=0&size=200`, MEDIA.job);
      const listed = (payload as { content?: Array<{ id?: string; name?: string }> }).content ?? [];
      for (const job of listed) {
        if (job.id && job.name?.startsWith('suite-live-')) ids.add(job.id);
      }
      for (const jobId of ids) {
        const { status } = await raw(token, 'DELETE', `/jobs/${jobId}`, MEDIA.error);
        if (status >= 300) cleanup.push(`${jobId} → HTTP ${status}`);
      }
    }

    const names = [...LIVE_TOOLS];
    const verts = new Set(outcomes.map((outcome) => outcome.tool));
    const missingTools = names.filter((name) => !verts.has(name));
    const width = Math.max(18, ...outcomes.map((o) => o.tool.length));
    const lines = outcomes.map((o) => `  ${o.tool.padEnd(width)}  ${o.mode.padEnd(16)}  vert  ${o.detail}`);
    process.stdout.write(
      `\nsuite live — ${API} (tenant ${TENANT})\n${lines.join('\n')}\n` +
        `  ${names.length - missingTools.length}/${names.length} outils verts avec résultat métier` +
        `${missingTools.length ? ` — manquent : ${missingTools.join(', ')}` : ''}\n` +
        (debts.length
          ? `  dettes déclarées (écart au contrat, connu) :\n${debts
              .map((d) => `    ${d.tool} : contrat ${d.contract.join('/')}, obtenu ${d.got} — ${d.ref}`)
              .join('\n')}\n`
          : '') +
        '\n',
    );

    // Deux conditions de fin, qui font échouer la suite même si chaque test pris seul est passé.
    if (cleanup.length > 0) throw new Error(`nettoyage incomplet : ${cleanup.join(' ; ')}`);
    if (missingTools.length > 0) {
      throw new Error(
        `outils sans résultat métier vert : ${missingTools.join(', ')} (${names.length}/${names.length} exigés)`,
      );
    }
  });

  it('la suite couvre les 12 outils d’origine (ADR 0026 : search retiré)', () => {
    expect(LIVE_TOOLS).toHaveLength(12);
    expect(LIVE_TOOLS as readonly string[]).not.toContain('search');
  });

  // --- lecture : ce que le tenant contient ------------------------------------------------------

  it('list_projects → le projet de la suite est visible', async () => {
    // Piège mesuré : `set -a; . dev/.env` exporte GRAAL_MCP_TENANT/REALM/CLIENT_ID d'un autre
    // tenant, et la suite les lit — surcharger explicitement pour viser graal-admin.
    const payload = ok('list_projects', await app.call('list_projects'));
    expect(payload.tenant).toBe(TENANT);
    const project = (payload.projects as Array<{ id?: string; name?: string }>).find((p) => p.id === PROJECT);
    expect(project, `le projet ${PROJECT} doit figurer dans list_projects`).toBeTruthy();
    state.projectName = project?.name ?? PROJECT;
    green('list_projects', 'Application', `${payload.total} projet(s), dont ${state.projectName}`);
  });

  it('list_jobs (tenant entier, paginé) → une page lisible', async () => {
    const payload = ok('list_jobs', await app.call('list_jobs', { page: 0, size: 5 }));
    expect(typeof payload.total).toBe('number');
    expect(Array.isArray(payload.jobs)).toBe(true);
    expect(payload.jobs.length).toBeLessThanOrEqual(5);
    green('list_jobs', 'Application', `${payload.total} job(s), page ${payload.page}/${payload.pages}`);
  });

  it('list_catalog → au moins une couche, et ses bases se lisent', async () => {
    const layers = ok('list_catalog', await app.call('list_catalog'));
    expect(layers.level).toBe('layers');
    expect(layers.total, 'catalogue vide : aucune couche').toBeGreaterThan(0);
    // L'`id`, pas le `name` affiché : mesuré le 2026-09-28, `GET /layers/Raw/databases` → 404
    // (la couche « Raw » a pour technical_name « raw »).
    const first = (layers.layers as Array<{ id?: string; name?: string }>)[0];
    const layer = first?.id;
    expect(layer, `la couche ${JSON.stringify(first)} n'a pas d'id`).toBeTruthy();
    const databases = ok('list_catalog', await app.call('list_catalog', { layer }));
    expect(databases.level).toBe('databases');
    green(
      'list_catalog',
      'Application',
      `${layers.total} couche(s) ; ${first?.name ?? layer} → ${databases.total} base(s)`,
    );
  });

  it('list_bucket_files → chaque bucket se lit, et l’un d’eux a du contenu', async () => {
    const buckets = ok('list_bucket_files', await app.call('list_bucket_files'));
    expect(buckets.total, 'aucun bucket visible').toBeGreaterThan(0);
    const contents: string[] = [];
    for (const bucket of buckets.buckets as Array<{ id: string; name?: string }>) {
      // Un refus ici n'est PAS toléré : c'est exactement le refus UNAUTHORIZED de la revue (403 depuis la dette 13, 400 avant) (l'agent
      // sans `Bucket Reader`), que l'ancienne suite comptait comme vert.
      const files = ok(
        `list_bucket_files(${bucket.id})`,
        await app.call('list_bucket_files', { bucket_id: bucket.id }),
      );
      contents.push(`${bucket.name ?? bucket.id}:${files.total}`);
    }
    expect(
      contents.some((entry) => !entry.endsWith(':0')),
      `tous les buckets sont vides (${contents.join(', ')})`,
    ).toBe(true);
    green('list_bucket_files', 'Application', contents.join(', '));
  });

  it('get_costs → un montant non nul', async () => {
    const payload = ok('get_costs', await app.call('get_costs'));
    expect(payload.scope).toBe(TENANT);
    // `amount` + `currency` : la forme que rend le vrai graal-api (CostStats), pas un `total`.
    const amount = payload.amount;
    expect(typeof amount, `amount absent : ${JSON.stringify(payload.costs)}`).toBe('number');
    expect(payload.currency, `currency absente : ${JSON.stringify(payload.costs)}`).toBeTruthy();
    expect(amount, 'coût nul : aucun prix n’est seedé, ou aucun run n’est compté').toBeGreaterThan(0);
    green('get_costs', 'Application', `${amount} ${payload.currency}`);
  });

  // --- écriture : téléverser, créer, lancer, suivre, planifier ----------------------------------

  it('upload_code → une clé de stockage', async () => {
    const payload = ok(
      'upload_code',
      await app.call('upload_code', {
        filename: 'suite-live.py',
        content: Buffer.from(`print("${state.marker}")\n`).toString('base64'),
      }),
    );
    expect(payload.code_key).toBeTruthy();
    green('upload_code', 'Application', `clé ${payload.code_key}`);
  });

  it('create_job (bash) → job créé, puis relu par get_job et par list_jobs du projet', async () => {
    const name = state.marker;
    const payload = ok(
      'create_job',
      await app.call('create_job', {
        project_id: PROJECT,
        name,
        type: 'bash',
        lines: [`echo "${state.marker}"`],
        description: 'créé par la suite live du serveur MCP',
      }),
    );
    expect(payload.job_id).toBeTruthy();
    created.jobs.push(payload.job_id);
    state.jobId = payload.job_id;
    expect(payload.instance_type).toBeTruthy();
    expect(payload.identity_id).toBeTruthy();
    green(
      'create_job',
      'Application',
      `job ${payload.job_id}, instance ${payload.instance_type}, notifié ${payload.notified} → ${payload.notified_users.join(',') || '(personne)'}`,
    );

    const job = ok('get_job', await app.call('get_job', { job_id: payload.job_id }));
    expect(job.job?.id).toBe(payload.job_id);
    expect(job.job?.name).toBe(name);
    green('get_job', 'Application', `relu : ${job.job?.name}`);

    const listed = ok('list_jobs', await app.call('list_jobs', { project_id: PROJECT, size: 200 }));
    expect(listed.jobs.some((item: { id: string }) => item.id === payload.job_id)).toBe(true);
  });

  it(
    'run_job → le run va jusqu’au succès (get_run), et son journal porte la sortie du script (get_run_logs)',
    async () => {
      const jobId = need(state.jobId, 'job créé');
      const launched = ok('run_job', await app.call('run_job', { job_id: jobId }));
      expect(launched.run_id).toBeTruthy();
      state.runId = launched.run_id;
      green('run_job', 'Application', `run ${launched.run_id} (${launched.status})`);

      const deadline = Date.now() + RUN_TIMEOUT_MS;
      const final = await poll(`run ${launched.run_id}`, deadline, async () => {
        const read = ok('get_run', await app.call('get_run', { job_id: jobId, run_id: launched.run_id }));
        const status = String(read.run?.status ?? '').toLowerCase();
        if (RUN_FAILURE.has(status))
          throw new Error(`run ${launched.run_id} en échec : statut « ${status} »`);
        return { done: RUN_SUCCESS.has(status) ? status : undefined, seen: `statut « ${status} »` };
      });
      green('get_run', 'Application', `run ${launched.run_id} → ${final}`);

      const logs = ok(
        'get_run_logs',
        await app.call('get_run_logs', { job_id: jobId, run_id: launched.run_id, limit: 2000 }),
      );
      expect(logs.returned, 'journal vide').toBeGreaterThan(0);
      expect(
        JSON.stringify(logs.entries).includes(state.marker),
        `le journal ne porte pas « ${state.marker} » : le script n'a pas tourné`,
      ).toBe(true);
      green('get_run_logs', 'Application', `${logs.returned} ligne(s), sortie du script présente`);
    },
    RUN_TIMEOUT_MS + MARGIN_MS,
  );

  it(
    'schedule_job → le job porte le cron, et la planification DÉCLENCHE un run',
    async () => {
      const jobId = need(state.jobId, 'job créé');
      const before = ok('get_run', await app.call('get_run', { job_id: jobId }));
      const known = new Set<string>([state.runId, before.run?.id].filter(Boolean));
      const cron = nextDailyCron();

      const payload = ok(
        'schedule_job',
        await app.call('schedule_job', { job_id: jobId, cron_expression: cron.expression, timezone: 'UTC' }),
      );
      expect(payload.job.schedule).toMatchObject({ type: 'cron', cron_expression: cron.expression });
      const after = ok('get_job', await app.call('get_job', { job_id: jobId }));
      expect(after.job.schedule.cron_expression).toBe(cron.expression);

      // Le résultat métier d'une planification, c'est un run que personne n'a lancé à la main.
      // Mesuré par la revue : le PATCH était enregistré, et rien ne se déclenchait jamais.
      const deadline = Date.now() + (SCHEDULE_TIMEOUT_MS ?? cron.fireAt.getTime() - Date.now() + 120_000);
      const fired = await poll(`planification « ${cron.expression} » (UTC)`, deadline, async () => {
        const read = ok('get_run', await app.call('get_run', { job_id: jobId }));
        const id: string | undefined = read.run?.id;
        return {
          done: id && !known.has(id) ? read.run : undefined,
          seen: `${read.total_runs} run(s), dernier ${id ?? '(aucun)'}`,
        };
      });
      green(
        'schedule_job',
        'Application',
        `« ${cron.expression} » UTC → run ${fired.id} déclenché (initiateur ${fired.initiator ?? '?'})`,
      );
    },
    (SCHEDULE_TIMEOUT_MS ?? 270_000) + MARGIN_MS,
  );

  // --- refus attendus : le code exact du contrat, rien d'autre ----------------------------------

  it('identifiants inconnus → 404 du contrat (get_job, get_run_logs)', async () => {
    refused('get_job', await app.call('get_job', { job_id: 'inexistant-suite-live' }), [404]);
    refused(
      'get_run_logs',
      await app.call('get_run_logs', { job_id: 'inexistant-suite-live', run_id: 'r' }),
      [404],
    );
  });

  it('get_run sur un job inconnu → 404 du contrat, ou la dette déclarée 400 JOB_NOT_FOUND', async () => {
    // Écart relevé le 2026-09-25, remesuré le 2026-09-29 : `GET /jobs/{id}/runs` rend
    // 400 JOB_NOT_FOUND quand `GET /jobs/{id}` rend 404. Déclaré en dette (R2.5b (f)), pas corrigé.
    refusedOrDebt('get_run', await app.call('get_run', { job_id: 'inexistant-suite-live' }), [404], {
      status: 400,
      code: 'JOB_NOT_FOUND',
      ref: 'GET /jobs/{id}/runs rend 400 au lieu de 404',
    });
  });

  it('bucket inconnu → 403 ou 404 ; jamais une liste vide', async () => {
    // L'autorisation est évaluée avant l'existence : 403 depuis la dette 13 du backend (fermée le
    // 2026-10-02 ; c'était un 400 UNAUTHORIZED). Une liste vide ferait croire à un bucket vide.
    const result = await app.call('list_bucket_files', { bucket_id: 'inexistant-suite-live' });
    expect(result.isError).toBe(true);
    const payload = result.payload ?? {};
    expect([403, 404]).toContain(payload.status);
    expect(JSON.stringify(payload)).toMatch(/bucket/i);
  });

  it.todo('dette : get_run sur un job inconnu doit rendre 404 (rend 400 JOB_NOT_FOUND au 2026-09-29)');

  // --- mode « jeton présenté » : un utilisateur ---------------------------------------------

  it.skipIf(!LIVE_USER)(
    'en jeton présenté (utilisateur), create_job n’envoie pas de owner et le backend l’accepte',
    async () => {
      const user = await open(config, new PresentedToken(await userToken(), KEYCLOAK));
      try {
        const payload = ok(
          'create_job',
          await user.call('create_job', {
            project_id: PROJECT,
            name: `suite-live-utilisateur-${Date.now()}`,
            type: 'bash',
            lines: ['echo "suite live"'],
          }),
        );
        created.jobs.push(payload.job_id);
        green(
          'create_job',
          'jeton présenté',
          `job ${payload.job_id}, notifié → ${payload.notified_users.join(',')}`,
        );
      } finally {
        await user.close();
      }
    },
  );

  it.skipIf(!LIVE_USER)(
    'les notifications « Agent » sont lisibles par leur destinataire (GET /notifications)',
    async (context) => {
      const token = await userToken();
      const me = await raw(token, 'GET', '/me', 'application/vnd.graal.systems.v1.user+json');
      expect(me.status).toBe(200);
      const myId = (me.payload as { id: string }).id;
      const project = await raw(token, 'GET', `/projects/${PROJECT}`, MEDIA.project);
      // Sauté, pas vert : on ne peut rien conclure si l'utilisateur n'est pas le destinataire.
      if ((project.payload as { owner?: string }).owner !== myId) {
        context.skip(`${LIVE_USER} n'est pas le propriétaire de ${PROJECT}`);
      }
      const list = await raw(token, 'GET', '/notifications', MEDIA.notification);
      expect(list.status).toBe(200);
      const mine = (
        list.payload as Array<{ to?: string; vars?: { actor?: string; action?: string } }>
      ).filter((n) => n.vars?.actor === 'agent-mcp');
      expect(mine.length).toBeGreaterThan(0);
      green(
        '(notifications)',
        'GET /notifications',
        `${mine.length} notification(s) agent-mcp pour ${LIVE_USER}`,
      );
    },
  );
});
