// SPDX-License-Identifier: Apache-2.0
import { spawn } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { fake, handleApi, type FakeResponse } from '../src/testing/fake-api.ts';
import { startFakeApi, type FakeApiHandle } from '../src/testing/serve-fake-api.ts';
import { LIVE_TOOLS } from './live-tools.ts';

/**
 * La suite live ne ment plus : preuve par l'échec.
 *
 * Revue du 2026-09-27 (C15, constat CW-09) : `test/live.test.ts` comptait comme verts `search` →
 * 501, `list_bucket_files` → 400, `get_costs` → 0 €, `upload_code` → 500, `run_job` → 500 et un
 * `schedule_job` sans effet. Ce fichier LANCE la vraie suite live (`GRAAL_MCP_LIVE=1`, dans un
 * processus vitest enfant) contre le faux `graal-api` servi sur un port libre, et vérifie :
 *
 * - témoin : faux sain → la suite passe, 12/12 outils verts. Sans ce témoin, une suite qui
 *   échouerait toujours « prouverait » tout ;
 * - pour chaque faux vert de la revue, une seule panne injectée → la suite ÉCHOUE (code de sortie
 *   1), et c'est le test de l'outil fautif qui échoue, avec le code HTTP dans le message.
 *
 * Le faux API tourne dans CE processus (son état est un singleton) : les cas sont donc joués l'un
 * après l'autre, chacun sur un faux remis à neuf.
 */

const here = dirname(fileURLToPath(import.meta.url));
const appDir = resolve(here, '..');
const vitestCli = join(dirname(createRequire(import.meta.url).resolve('vitest/package.json')), 'vitest.mjs');

type AssertionResult = { title: string; fullName: string; status: string; failureMessages: string[] };
type Report = {
  success: boolean;
  numFailedTests: number;
  numPassedTests: number;
  testResults: Array<{ message?: string; assertionResults: AssertionResult[] }>;
};
type SuiteRun = { code: number | null; stdout: string; report: Report; tests: AssertionResult[] };

let api: FakeApiHandle;
let work: string;

beforeAll(async () => {
  api = await startFakeApi(0);
  work = mkdtempSync(join(tmpdir(), 'graal-mcp-live-strict-'));
});

afterAll(async () => {
  await api.close();
  rmSync(work, { recursive: true, force: true });
});

beforeEach(() => {
  fake.reset();
  // Un run aboutit en 150 ms, et une planification cron se déclenche à la lecture suivante.
  fake.setRunTimings(50, 100);
  fake.simulateScheduler(true);
});

let runs = 0;

/** Lance `test/live.test.ts` contre le faux, dans un vitest enfant, et rend son rapport JSON. */
async function runLiveSuite(): Promise<SuiteRun> {
  runs += 1;
  const outputFile = join(work, `rapport-${runs}.json`);
  // Rien du shell ne doit fuiter dans l'enfant : ni un `dev/.env` exporté (GRAAL_*), ni l'état
  // du vitest parent (VITEST_*).
  const inherited = Object.fromEntries(
    Object.entries(process.env).filter(([key]) => !/^(GRAAL_|VITEST)/.test(key)),
  );
  const child = spawn(
    process.execPath,
    [vitestCli, 'run', 'test/live.test.ts', '--reporter=json', `--outputFile=${outputFile}`],
    {
      cwd: appDir,
      env: {
        ...inherited,
        GRAAL_MCP_LIVE: '1',
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_TENANT: 'energie-demo',
        GRAAL_MCP_REALM: 'energie-demo',
        GRAAL_MCP_CLIENT_ID: 'agent-mcp',
        GRAAL_MCP_CLIENT_SECRET: 'secret-de-test-non-reel',
        GRAAL_MCP_LIVE_PROJECT_ID: 'prj_conso',
        GRAAL_MCP_LIVE_POLL_MS: '50',
        GRAAL_MCP_LIVE_RUN_TIMEOUT_S: '5',
        GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S: '1',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    },
  );
  let stdout = '';
  child.stdout.on('data', (chunk: Buffer) => {
    stdout += chunk.toString('utf8');
  });
  child.stderr.resume();
  const code = await new Promise<number | null>((done) => child.on('close', done));
  const report = JSON.parse(readFileSync(outputFile, 'utf8')) as Report;
  return { code, stdout, report, tests: report.testResults.flatMap((file) => file.assertionResults) };
}

const failed = (run: SuiteRun) => run.tests.filter((test) => test.status === 'failed');

/** Le test qui porte ce nom d'outil dans son titre, et son statut. */
function testOf(run: SuiteRun, prefix: string): AssertionResult {
  const test = run.tests.find((item) => item.title.startsWith(prefix));
  if (!test) throw new Error(`aucun test « ${prefix}… » dans le rapport`);
  return test;
}

const error = (status: number, code: string, message: string): FakeResponse => ({
  status,
  headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
  body: { code, message },
});

describe('la suite live échoue sur chaque faux vert relevé par la revue', () => {
  it('témoin : contre un faux sain, la suite passe et les 12 outils sont verts', async () => {
    const run = await runLiveSuite();
    expect(failed(run).map((test) => `${test.title} : ${test.failureMessages.join(' ')}`)).toEqual([]);
    expect(run.code).toBe(0);
    expect(run.report.success).toBe(true);
    expect(run.stdout).toContain(
      `${LIVE_TOOLS.length}/${LIVE_TOOLS.length} outils verts avec résultat métier`,
    );
    for (const tool of LIVE_TOOLS)
      expect(run.stdout, tool).toMatch(new RegExp(`^  ${tool} +Application +vert`, 'm'));
  }, 60_000);

  // Le cas historique était `search` → 501 ; l'outil est retiré (ADR 0026). La propriété reste
  // prouvée sur un outil qui existe : un 501 n'est jamais un vert.
  it('list_jobs → 501 feature_disabled : la suite échoue, sur le test list_jobs', async () => {
    fake.disable('findJobs');
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'list_jobs');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/HTTP 501 feature_disabled/);
    expect(run.stdout).toContain('manquent : list_jobs');
  }, 60_000);

  it('list_bucket_files → 403 UNAUTHORIZED (agent sans Bucket Reader) : la suite échoue', async () => {
    fake.respond(
      'getDataFiles',
      error(403, 'UNAUTHORIZED', 'Missing permission /bucket/read on bucket bkt_conso'),
    );
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'list_bucket_files');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/HTTP 403 forbidden UNAUTHORIZED/);
  }, 60_000);

  it('get_costs → 200 à 0 € (aucun prix seedé) : la suite échoue', async () => {
    fake.respond('getCosts', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.costs+json' },
      body: { amount: 0, currency: 'EUR', cumulative: [], by_type: {} },
    });
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'get_costs');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/coût nul/);
  }, 60_000);

  it('schedule_job → PATCH 200 mais aucun run ne se déclenche : la suite échoue', async () => {
    fake.simulateScheduler(false);
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'schedule_job');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/échéance dépassée/);
  }, 60_000);

  it('run_job → 500 (« Need at least an infrastructure ») : la suite échoue', async () => {
    fake.respond('createRunForJob', error(500, 'UNKNOWN', 'Unknown error'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    expect(testOf(run, 'run_job').failureMessages.join(' ')).toMatch(/HTTP 500 api_error UNKNOWN/);
  }, 60_000);

  it('upload_code → 500 (locataire sans stockage) : la suite échoue', async () => {
    fake.respond('uploadLibrary', error(500, 'TENANT_CONFIGURATION_ERROR', 'no blob storage'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    expect(testOf(run, 'upload_code').failureMessages.join(' ')).toMatch(/HTTP 500/);
  }, 60_000);

  it('un identifiant inconnu rendu en 400 là où aucune dette n’est déclarée : la suite échoue', async () => {
    // `get_job` n'a pas de dette : son 404 est mesuré sur le vrai graal-api. Un 400 y reste rouge.
    fake.respond('findJobByJobId', error(400, 'JOB_NOT_FOUND', 'Job inexistant-suite-live not found'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    expect(testOf(run, 'identifiants inconnus').failureMessages.join(' ')).toMatch(
      /refus attendu en HTTP 404, obtenu HTTP 400/,
    );
  }, 60_000);

  it('la dette déclarée (get_run → 400 JOB_NOT_FOUND) passe son test, et s’affiche au tableau de fin', async () => {
    // R2.5b (f) : écart connu et daté, déclaré plutôt que rouge silencieux. (Le faux rend ce 400 à
    // TOUS les `GET /jobs/{id}/runs` : d'autres tests échouent, seul celui de la dette est lu ici.)
    fake.respond('findRunsByJobId', error(400, 'JOB_NOT_FOUND', 'Job inexistant-suite-live not found'));
    const run = await runLiveSuite();
    expect(testOf(run, 'get_run sur un job inconnu').status).toBe('passed');
    expect(run.stdout).toMatch(/dettes déclarées[\s\S]*get_run : contrat 404, obtenu 400 JOB_NOT_FOUND/);
  }, 60_000);

  it('une dette déclarée ne couvre que son code exact : 400 d’un autre code → la suite échoue', async () => {
    fake.respond('findRunsByJobId', error(400, 'BAD_REQUEST', 'autre chose'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'get_run sur un job inconnu');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/obtenu HTTP 400 api_error BAD_REQUEST/);
  }, 60_000);
});

// --- les réponses du faux ajoutées pour ces cas sont conformes au contrat ----------------------

type Schema = {
  type?: string;
  properties?: Record<string, Schema>;
  items?: Schema;
  allOf?: Schema[];
  $ref?: string;
  additionalProperties?: boolean | Schema;
  discriminator?: { propertyName: string; mapping?: Record<string, string> };
};

/** Schémas du contrat : `merged.yaml`, plus `common-v100.yaml` où il renvoie pour `Error`. */
const protocol = resolve(appDir, '../../../backend/protocol/src/main/resources');
const schemas: Record<string, Schema> = Object.assign(
  {},
  ...['common-v100.yaml', 'merged.yaml'].map(
    (file) =>
      (
        parse(readFileSync(join(protocol, file), 'utf8')) as {
          components: { schemas: Record<string, Schema> };
        }
      ).components.schemas,
  ),
);

/** Fusionne `$ref` et `allOf` en une liste de propriétés typées. */
function flatten(schema: Schema): Schema {
  if (schema.$ref) {
    const name = schema.$ref.split('/').pop() ?? '';
    const target = schemas[name];
    if (!target) throw new Error(`schéma ${schema.$ref} introuvable dans le contrat`);
    return flatten(target);
  }
  if (!schema.allOf) return schema;
  const parts = schema.allOf.map(flatten);
  return {
    type: 'object',
    properties: Object.assign({}, ...parts.map((part) => part.properties ?? {}), schema.properties ?? {}),
  };
}

/** Écarts entre une valeur et un schéma du contrat : propriété inconnue ou type faux. */
function violations(value: unknown, schema: Schema, path = '$'): string[] {
  const base = flatten(schema);
  // Union discriminée (`Options` par `type`, `Schedule`…) : la valeur suit la variante qu'elle nomme.
  const variant =
    base.discriminator && value && typeof value === 'object'
      ? base.discriminator.mapping?.[
          String((value as Record<string, unknown>)[base.discriminator.propertyName])
        ]
      : undefined;
  const flat = variant ? flatten({ $ref: variant }) : base;
  const typeOf = (v: unknown) => (Array.isArray(v) ? 'array' : v === null ? 'null' : typeof v);
  const expected = flat.type ?? (flat.properties ? 'object' : undefined);
  if (!expected) return [];
  const actual = typeOf(value);
  if (expected === 'integer' || expected === 'number') {
    return actual === 'number' ? [] : [`${path} : ${actual} au lieu de ${expected}`];
  }
  if (actual !== expected) return [`${path} : ${actual} au lieu de ${expected}`];
  if (expected === 'array') {
    return (value as unknown[]).flatMap((item, index) =>
      violations(item, flat.items ?? {}, `${path}[${index}]`),
    );
  }
  if (expected === 'object' && flat.properties) {
    return Object.entries(value as Record<string, unknown>).flatMap(([key, item]) =>
      flat.properties?.[key]
        ? violations(item, flat.properties[key], `${path}.${key}`)
        : flat.additionalProperties
          ? []
          : [`${path}.${key} : propriété absente du schéma`],
    );
  }
  return [];
}

const schema = (name: string): Schema => ({ $ref: `#/components/schemas/${name}` });

describe('conformité au contrat des réponses ajoutées au faux', () => {
  const call = (method: string, path: string, body?: unknown) =>
    handleApi({
      method,
      path,
      query: new URLSearchParams(),
      headers: { 'x-tenant': 'energie-demo', authorization: 'Bearer x' },
      body,
    });

  it('le run déclenché par le faux ordonnanceur est un JobRun du contrat', () => {
    const patched = call('PATCH', '/jobs/job_1a7e', [
      {
        op: 'replace',
        path: '/schedule',
        value: { type: 'cron', cron_expression: '0 7 * * *', infrastructure_id: 'inf_k3d' },
      },
    ]);
    expect(patched.status).toBe(200);
    const runs = call('GET', '/jobs/job_1a7e/runs').body as Array<Record<string, unknown>>;
    const fired = runs.find((run) => run['initiator'] === 'scheduler');
    expect(fired).toBeTruthy();
    expect(violations(runs, { type: 'array', items: schema('JobRun') })).toEqual([]);
  });

  it('les journaux (sortie de script comprise) sont des LogEntry, et le job bash reste un Job', () => {
    fake.setRunTimings(0, 0);
    const job = call('POST', '/projects/prj_conso/jobs', {
      name: 'conforme',
      owner: 'agent-mcp',
      identity_id: 'idn_conso',
      options: { type: 'bash', instance_type: 'standard-2', lines: ['echo "marqueur"'] },
    }).body as { id: string };
    expect(violations(job, schema('Job'))).toEqual([]);
    const run = call('POST', `/jobs/${job.id}/runs`, {
      name: 'r',
      owner: 'agent-mcp',
      infrastructure_id: 'inf_k3d',
    }).body as { id: string };
    const logs = call('GET', `/jobs/${job.id}/runs/${run.id}/logs`).body as Array<{ message: string }>;
    expect(logs.some((entry) => entry.message === 'marqueur')).toBe(true);
    expect(violations(logs, { type: 'array', items: schema('LogEntry') })).toEqual([]);
  });

  it('les réponses ajoutées le 2026-10-10 suivent AuditAction, ProjectCost et IdentityProvider', () => {
    const actions = call('GET', '/audit/actions').body;
    expect(violations(actions, { type: 'array', items: schema('AuditAction') })).toEqual([]);
    const exported = call('GET', '/audit/actions/export').body;
    expect(violations(exported, { type: 'array', items: schema('AuditAction') })).toEqual([]);
    const costs = call('GET', '/costs/projects').body;
    expect(violations(costs, { type: 'array', items: schema('ProjectCost') })).toEqual([]);
    const providers = call('GET', '/identity-providers').body;
    expect(violations(providers, { type: 'array', items: schema('IdentityProvider') })).toEqual([]);
  });

  it('les réponses injectées (coûts à 0 €, refus 400) suivent CostStats et Error', () => {
    expect(violations({ total: 0, type: 'EUR', cumulative: [], by_type: {} }, schema('CostStats'))).toEqual(
      [],
    );
    expect(violations(error(400, 'UNAUTHORIZED', 'x').body, schema('Error'))).toEqual([]);
  });
});
