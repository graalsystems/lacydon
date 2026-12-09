// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { ConfigError } from '../src/config.ts';
import { fake } from '../src/testing/fake-api.ts';
import { startFakeApi } from '../src/testing/serve-fake-api.ts';
import {
  DURATION_BUCKETS,
  formatTraceparent,
  newTraceContext,
  parseTraceparent,
  startMetricsServer,
  ToolMetrics,
  toolMetrics,
} from '../src/telemetry.ts';
import { startHttp } from '../src/transport/http.ts';
import { connect, FAKE_PROJECT, FAKE_TENANT, msw, testConfig, type Harness } from './harness.ts';

/**
 * Télémétrie des appels d'outils (`src/telemetry.ts`) : journal stderr sans arguments ni résultat,
 * métriques Prometheus sur un listener séparé, `traceparent` W3C constant pendant un appel.
 */

const TRACEPARENT = /^00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]$/;

let harness: Harness;
let stderr: string[];

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());

beforeEach(async () => {
  fake.reset();
  stderr = [];
  vi.spyOn(process.stderr, 'write').mockImplementation((chunk: string | Uint8Array) => {
    stderr.push(typeof chunk === 'string' ? chunk : Buffer.from(chunk).toString('utf8'));
    return true;
  });
  harness = await connect();
});
afterEach(async () => {
  await harness.close();
  vi.restoreAllMocks();
});

/** Les lignes de journal d'appel d'outil (JSON portant `tool`) écrites sur stderr. */
const toolLines = () =>
  stderr
    .join('')
    .split('\n')
    .filter((line) => line.startsWith('{'))
    .map((line) => JSON.parse(line) as Record<string, unknown>)
    .filter((entry) => 'tool' in entry);

describe('journal des appels d’outils (stderr)', () => {
  it('une ligne par appel, six clés exactement, ni argument ni résultat', async () => {
    const marker = 'marqueur-argument-7f3a';
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: marker,
      type: 'bash',
      lines: [`echo ${marker}-ligne`],
    });
    expect(isError).toBe(false);

    const lines = toolLines();
    expect(lines).toHaveLength(1);
    const [line] = lines;
    expect(Object.keys(line ?? {}).sort()).toEqual(
      ['durationMs', 'outcome', 'readOnly', 'tenant', 'tool', 'traceId'].sort(),
    );
    expect(line).toMatchObject({ tool: 'create_job', readOnly: false, outcome: 'ok', tenant: FAKE_TENANT });
    expect(line?.['traceId']).toMatch(/^[0-9a-f]{32}$/);
    expect(typeof line?.['durationMs']).toBe('number');

    // Rien de l'appel ne sort : ni les arguments, ni le résultat (identifiant du job créé, projet).
    const all = stderr.join('');
    expect(all).not.toContain(marker);
    expect(all).not.toContain(FAKE_PROJECT);
    expect(all).not.toContain(String(payload.job_id));
  });

  it('une erreur rendue par l’outil est `tool_error`, pas `ok`', async () => {
    const { isError } = await harness.call('get_project', { project_id: 'prj_inexistant' });
    expect(isError).toBe(true);
    expect(toolLines()).toEqual([expect.objectContaining({ tool: 'get_project', outcome: 'tool_error' })]);
    expect(stderr.join('')).not.toContain('prj_inexistant');
  });
});

describe('traceparent W3C', () => {
  it('le même sur toutes les requêtes d’un appel, un autre à l’appel suivant, traceId = journal', async () => {
    const seen: Array<string | null> = [];
    msw.events.on('request:start', ({ request }) => {
      // Les jetons Keycloak ne passent pas par `#headers` : seules les requêtes à graal-api comptent.
      if (!request.url.includes('/protocol/openid-connect/')) seen.push(request.headers.get('traceparent'));
    });

    await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'trace-un',
      type: 'bash',
      lines: ['echo un'],
    });
    const first = [...seen];
    // create_job lit (identités, types d'instance), écrit, puis notifie : plusieurs requêtes.
    expect(first.length).toBeGreaterThan(1);
    expect(new Set(first).size).toBe(1);
    expect(first[0]).toMatch(TRACEPARENT);
    expect(first[0]?.split('-')[1]).toBe(toolLines()[0]?.['traceId']);

    seen.length = 0;
    await harness.call('list_projects', {});
    expect(seen.length).toBeGreaterThan(0);
    expect(new Set(seen).size).toBe(1);
    expect(seen[0]).toMatch(TRACEPARENT);
    expect(seen[0]?.split('-')[1]).not.toBe(first[0]?.split('-')[1]);
    msw.events.removeAllListeners();
  });

  it('drapeau d’échantillonnage selon le ratio, identifiants jamais nuls', () => {
    expect(formatTraceparent(newTraceContext(0.1, () => 0.05))).toMatch(/-01$/);
    expect(formatTraceparent(newTraceContext(0.1, () => 0.5))).toMatch(/-00$/);
    expect(formatTraceparent(newTraceContext(0, () => 0))).toMatch(/-00$/);
    const trace = newTraceContext(1);
    expect(trace.sampled).toBe(true);
    expect(trace.traceId).not.toMatch(/^0+$/);
    expect(formatTraceparent(trace)).toMatch(TRACEPARENT);
  });

  it('parseTraceparent : reprend un en-tête W3C valide, refuse le reste', () => {
    const id = '4bf92f3577b34da6a3ce929d0e0e4736';
    const span = '00f067aa0ba902b7';
    expect(parseTraceparent(`00-${id}-${span}-01`)).toEqual({
      traceId: id,
      spanId: span,
      sampled: true,
      flags: '01',
    });
    expect(parseTraceparent(`00-${id}-${span}-00`)?.sampled).toBe(false);
    // Les bits inconnus des drapeaux sont conservés (W3C §3.3).
    expect(formatTraceparent(parseTraceparent(`00-${id}-${span}-09`)!)).toBe(`00-${id}-${span}-09`);
    // Version supérieure : lue sur ses quatre premiers champs, renvoyée en version 00.
    expect(parseTraceparent(`01-${id}-${span}-01-extra`)?.traceId).toBe(id);
    expect(parseTraceparent(undefined)).toBeUndefined();
    for (const bad of [
      '',
      'n-importe-quoi',
      `00-${id.toUpperCase()}-${span}-01`,
      `00-${'0'.repeat(32)}-${span}-01`,
      `00-${id}-${'0'.repeat(16)}-01`,
      `ff-${id}-${span}-01`,
      `00-${id}-${span}-01-extra`,
      `00-${id.slice(1)}-${span}-01`,
      `00-${id}-${span}-1`,
      `00-${id}-${span}-01, 00-${id}-${span}-01`,
    ]) {
      expect(parseTraceparent(bad), bad).toBeUndefined();
    }
  });

  it('GRAAL_MCP_TRACE_SAMPLE_RATIO : défaut 0.1, hors [0, 1] refusé', () => {
    expect(testConfig().traceSampleRatio).toBe(0.1);
    expect(testConfig({ GRAAL_MCP_TRACE_SAMPLE_RATIO: '1' }).traceSampleRatio).toBe(1);
    expect(() => testConfig({ GRAAL_MCP_TRACE_SAMPLE_RATIO: '1.5' })).toThrow(ConfigError);
    expect(() => testConfig({ GRAAL_MCP_TRACE_SAMPLE_RATIO: 'abc' })).toThrow(ConfigError);
  });
});

/** Analyse simple du format d'exposition texte : chaque ligne est un commentaire ou un échantillon. */
function parseExposition(text: string) {
  expect(text.endsWith('\n')).toBe(true);
  const samples: Array<{ name: string; labels: Record<string, string>; value: number }> = [];
  const types = new Map<string, string>();
  for (const line of text.trimEnd().split('\n')) {
    const type = /^# TYPE (\w+) (counter|histogram|gauge|summary|untyped)$/.exec(line);
    if (type?.[1] && type[2]) {
      types.set(type[1], type[2]);
      continue;
    }
    if (line.startsWith('# HELP ')) continue;
    const sample = /^([a-zA-Z_:][a-zA-Z0-9_:]*)\{([^}]*)\} (\S+)$/.exec(line);
    expect(sample, `ligne illisible : ${line}`).not.toBeNull();
    const labels: Record<string, string> = {};
    for (const pair of sample?.[2]?.split(',') ?? []) {
      const match = /^(\w+)="((?:[^"\\]|\\.)*)"$/.exec(pair);
      expect(match, `étiquette illisible : ${pair}`).not.toBeNull();
      if (match?.[1]) labels[match[1]] = match[2] ?? '';
    }
    const value = Number(sample?.[3]);
    expect(Number.isFinite(value)).toBe(true);
    samples.push({ name: sample?.[1] ?? '', labels, value });
  }
  return { samples, types };
}

describe('métriques Prometheus', () => {
  it('format d’exposition valide : compteur par issue, histogramme cumulatif cohérent', () => {
    const metrics = new ToolMetrics();
    metrics.observe('list_projects', 'ok', 0.03);
    metrics.observe('list_projects', 'ok', 0.7);
    metrics.observe('list_projects', 'tool_error', 120);
    metrics.observe('run_job', 'exception', 2);

    const { samples, types } = parseExposition(metrics.render());
    expect(types.get('graal_mcp_tool_calls_total')).toBe('counter');
    expect(types.get('graal_mcp_tool_duration_seconds')).toBe('histogram');

    const calls = samples.filter((s) => s.name === 'graal_mcp_tool_calls_total');
    expect(calls).toEqual(
      expect.arrayContaining([
        { name: 'graal_mcp_tool_calls_total', labels: { tool: 'list_projects', outcome: 'ok' }, value: 2 },
        {
          name: 'graal_mcp_tool_calls_total',
          labels: { tool: 'list_projects', outcome: 'tool_error' },
          value: 1,
        },
        { name: 'graal_mcp_tool_calls_total', labels: { tool: 'run_job', outcome: 'exception' }, value: 1 },
      ]),
    );

    const buckets = samples.filter(
      (s) => s.name === 'graal_mcp_tool_duration_seconds_bucket' && s.labels['tool'] === 'list_projects',
    );
    expect(buckets.map((b) => b.labels['le'])).toEqual([...DURATION_BUCKETS.map(String), '+Inf']);
    const values = buckets.map((b) => b.value);
    expect(values).toEqual([...values].sort((a, b) => a - b)); // cumulatif : jamais décroissant
    expect(values[0]).toBe(1); // 0.03 ≤ 0.05
    expect(values.at(-2)).toBe(2); // 120 s dépasse 60 : seul +Inf le compte
    expect(values.at(-1)).toBe(3);
    const count = samples.find(
      (s) => s.name === 'graal_mcp_tool_duration_seconds_count' && s.labels['tool'] === 'list_projects',
    );
    const sum = samples.find(
      (s) => s.name === 'graal_mcp_tool_duration_seconds_sum' && s.labels['tool'] === 'list_projects',
    );
    expect(count?.value).toBe(3);
    expect(sum?.value).toBeCloseTo(120.73);
  });

  it('un appel d’outil réel incrémente le registre du processus', async () => {
    const before = parseExposition(toolMetrics.render()).samples.find(
      (s) =>
        s.name === 'graal_mcp_tool_calls_total' &&
        s.labels['tool'] === 'list_projects' &&
        s.labels['outcome'] === 'ok',
    );
    await harness.call('list_projects', {});
    const after = parseExposition(toolMetrics.render()).samples.find(
      (s) =>
        s.name === 'graal_mcp_tool_calls_total' &&
        s.labels['tool'] === 'list_projects' &&
        s.labels['outcome'] === 'ok',
    );
    expect(after?.value).toBe((before?.value ?? 0) + 1);
  });
});

describe('listener des métriques, séparé du port principal', () => {
  it('/metrics répond sur son port, et PAS sur le port principal (que l’ingress route en entier)', async () => {
    msw.close(); // vrais serveurs Node sur des ports réels : MSW ne doit rien intercepter
    const api = await startFakeApi(0);
    const config = testConfig({
      GRAAL_API_URL: api.url,
      GRAAL_KEYCLOAK_URL: api.url,
      GRAAL_MCP_PORT: '0',
      GRAAL_MCP_METRICS_PORT: '0',
    });
    const mcp = await startHttp(config);
    const metrics = await startMetricsServer(0, config.httpHost);
    try {
      const base = mcp.url.replace('/mcp', '');
      for (const path of ['/metrics', '/metrics/']) {
        const response = await fetch(`${base}${path}`);
        expect(response.status).toBe(404);
        expect(await response.text()).not.toContain('graal_mcp_');
      }

      const served = await fetch(`http://${config.httpHost}:${metrics.port}/metrics`);
      expect(served.status).toBe(200);
      expect(served.headers.get('content-type')).toBe('text/plain; version=0.0.4; charset=utf-8');
      expect(await served.text()).toContain('# TYPE graal_mcp_tool_calls_total counter');
      expect((await fetch(`http://${config.httpHost}:${metrics.port}/mcp`)).status).toBe(404);
    } finally {
      await metrics.close();
      await mcp.close();
      await api.close();
      msw.listen({ onUnhandledRequest: 'error' });
    }
  });

  it('GRAAL_MCP_METRICS_PORT : vide = aucun listener, égal au port principal = refusé', () => {
    expect(testConfig().metricsPort).toBeUndefined();
    expect(testConfig({ GRAAL_MCP_METRICS_PORT: '' }).metricsPort).toBeUndefined();
    expect(testConfig({ GRAAL_MCP_METRICS_PORT: '9464' }).metricsPort).toBe(9464);
    expect(() => testConfig({ GRAAL_MCP_PORT: '7332', GRAAL_MCP_METRICS_PORT: '7332' })).toThrow(ConfigError);
    expect(() => testConfig({ GRAAL_MCP_METRICS_PORT: 'neuf' })).toThrow(ConfigError);
  });
});
