// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { getResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { resetAuditDb } from '@/mocks/audit-db';
import { auditHandlers } from '@/mocks/audit-handlers';
import {
  actorOf,
  auditParams,
  EMPTY_FILTERS,
  exportAuditActions,
  exportParams,
  filenameFromDisposition,
  isAgentAction,
  kindOf,
  periodStart,
  toServerFilters,
  type ContractAuditAction,
} from './audit-actions-api';

/**
 * Le journal d'audit des actions côté console : ce qui part dans la requête (filtres SERVEUR,
 * curseur), et le comportement du mock (pagination par `X-Cursor`, position indépendante des
 * filtres, comme `AuditActionHandler`).
 */
const ORIGIN = 'http://localhost:3000';

async function page(
  query: string,
): Promise<{ status: number; rows: ContractAuditAction[]; cursor: string | null }> {
  const response = await getResponse(
    auditHandlers(),
    new Request(`${ORIGIN}/api/v1/audit/actions?${query}`, {
      headers: { 'X-Tenant': 'energie-demo', Accept: 'application/vnd.graal.systems.v1.auditaction+json' },
    }),
  );
  if (!response) throw new Error('aucun handler pour /audit/actions');
  const text = await response.text();
  return {
    status: response.status,
    rows: response.ok ? (JSON.parse(text) as ContractAuditAction[]) : [],
    cursor: response.headers.get('X-Cursor'),
  };
}

describe('journal d’audit — requête', () => {
  it('les filtres vides ne partent pas ; la taille de page et le curseur, si', () => {
    expect(auditParams(toServerFilters(EMPTY_FILTERS), undefined)).toEqual({ limit: 50 });
    expect(
      auditParams(
        toServerFilters({
          ...EMPTY_FILTERS,
          actor: 'AGENT',
          kind: 'WRITE',
          result: 'DENIED',
          action: ' /job/create ',
          project: 'prj_conso',
        }),
        'c-1',
      ),
    ).toEqual({
      limit: 50,
      actor: 'AGENT',
      kind: 'WRITE',
      result: 'DENIED',
      action: '/job/create',
      project_id: 'prj_conso',
      cursor: 'c-1',
    });
  });

  it('la période devient un instant de début ; « toute la période » n’en pose aucun', () => {
    const now = new Date('2026-09-30T12:00:00Z');
    expect(periodStart('24h', now)).toBe('2026-09-29T12:00:00.000Z');
    expect(periodStart('7d', now)).toBe('2026-09-23T12:00:00.000Z');
    expect(periodStart('all', now)).toBeUndefined();
  });

  it('un agent est un principal CLIENT ; un humain, un USER', () => {
    expect(isAgentAction({ principal_type: 'CLIENT' })).toBe(true);
    expect(isAgentAction({ principal_type: 'USER' })).toBe(false);
  });

  it('l’acteur et la sorte d’accès viennent du backend (F8.10), à défaut du principal et de la méthode', () => {
    expect(actorOf({ actor: 'AGENT', principal_type: 'USER' })).toBe('AGENT');
    expect(actorOf({ principal_type: 'DEVICE' })).toBe('DEVICE');
    expect(actorOf({ principal_type: 'CLIENT' })).toBe('AGENT');
    // ADR 0121 : l'annuaire du locataire écrivant par son serveur SCIM n'est ni un humain ni un agent.
    expect(actorOf({ actor: 'SCIM', principal_type: 'SCIM' })).toBe('SCIM');
    expect(actorOf({ principal_type: 'SCIM' })).toBe('SCIM');
    expect(actorOf({})).toBe('HUMAN');
    expect(kindOf({ kind: 'WRITE', method: 'GET' })).toBe('WRITE');
    expect(kindOf({ method: 'HEAD' })).toBe('READ');
    expect(kindOf({ method: 'delete' })).toBe('WRITE');
  });

  it('l’export reprend les filtres de la liste, sans curseur ni taille, et nomme son format', () => {
    const filters = toServerFilters({ ...EMPTY_FILTERS, actor: 'HUMAN', kind: 'READ', project: ' prj ' });
    expect(exportParams(filters, 'csv')).toEqual({
      actor: 'HUMAN',
      kind: 'READ',
      project_id: 'prj',
      format: 'csv',
    });
  });

  it('le nom du fichier vient de Content-Disposition, jamais un chemin', () => {
    expect(filenameFromDisposition('attachment; filename="audit-energie-demo-2026-10-10.csv"', 'x')).toBe(
      'audit-energie-demo-2026-10-10.csv',
    );
    expect(filenameFromDisposition("attachment; filename*=UTF-8''audit%20%C3%A9t%C3%A9.json", 'x')).toBe(
      'audit été.json',
    );
    expect(filenameFromDisposition('attachment; filename="../../etc/passwd"', 'x')).toBe('passwd');
    expect(filenameFromDisposition(null, 'audit.json')).toBe('audit.json');
    expect(filenameFromDisposition('attachment', 'audit.json')).toBe('audit.json');
  });
});

describe('journal d’audit — mock', () => {
  beforeEach(() => resetAuditDb());

  it('pagine par curseur, du plus récent au plus ancien, sans doublon ni trou', async () => {
    const seen: string[] = [];
    let cursor: string | null = null;
    let pages = 0;
    do {
      const result = await page(`limit=25${cursor ? `&cursor=${cursor}` : ''}`);
      expect(result.status).toBe(200);
      seen.push(...result.rows.map((row) => row.id ?? ''));
      cursor = result.cursor;
      pages++;
    } while (cursor && pages < 10);
    expect(pages).toBe(3);
    expect(new Set(seen).size).toBe(60);
    expect(seen[0]).toBe('aud_000');
  });

  it('distingue humains et agents, et filtre côté serveur', async () => {
    const agents = await page('principal_type=CLIENT&limit=200');
    expect(agents.rows.length).toBeGreaterThan(0);
    expect(agents.rows.every((row) => row.principal_type === 'CLIENT' && row.azp === 'agent-mcp')).toBe(true);
    const humans = await page('principal_type=USER&limit=200');
    expect(humans.rows.every((row) => row.principal_type === 'USER')).toBe(true);
    expect(agents.rows.length + humans.rows.length).toBe(60);
    const denied = await page('result=DENIED&limit=200');
    expect(denied.rows.every((row) => row.result === 'DENIED')).toBe(true);
  });

  it('F8.10 : chaque ligne dit son acteur et sa sorte d’accès ; les lectures sont journalisées', async () => {
    const all = await page('limit=200');
    expect(all.rows.every((row) => row.actor && row.kind)).toBe(true);
    const reads = await page('kind=READ&limit=200');
    expect(reads.rows.length).toBeGreaterThan(0);
    expect(reads.rows.every((row) => row.method === 'GET')).toBe(true);
    const agentReads = await page('actor=AGENT&kind=READ&limit=200');
    expect(agentReads.rows.length).toBeGreaterThan(0);
    expect(agentReads.rows.every((row) => row.principal_type === 'CLIENT')).toBe(true);
    expect((await page('kind=DELETE')).status).toBe(400);
  });

  it('le curseur est une position, indépendante des filtres ; un curseur illisible est un 400', async () => {
    const filtered = await page('principal_type=CLIENT&result=DENIED&cursor=aud_000');
    expect(filtered.status).toBe(200);
    expect(filtered.rows.every((row) => row.id !== 'aud_000')).toBe(true);
    expect((await page('cursor=inconnu')).status).toBe(400);
    expect((await page('limit=0')).status).toBe(400);
  });
});

describe('journal d’audit — export par la vraie API (mutator)', () => {
  beforeEach(() => {
    resetAuditDb();
    sessionStorage.removeItem('graal.mock.sans-admin');
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(new URL(String(input), ORIGIN), init);
        return (await getResponse(auditHandlers(), request)) ?? new Response('{}', { status: 404 });
      }),
    );
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    sessionStorage.removeItem('graal.mock.sans-admin');
  });

  const lastUrl = () => {
    const calls = (fetch as unknown as { mock: { calls: [RequestInfo | URL, RequestInit | undefined][] } })
      .mock.calls;
    const call = calls[calls.length - 1];
    return { url: new URL(String(call?.[0]), ORIGIN), headers: new Headers(call?.[1]?.headers) };
  };

  it('JSON : les filtres partent dans la query, le jeton jamais dans l’URL', async () => {
    const { blob, filename } = await exportAuditActions({ actor: 'AGENT', kind: 'READ' }, 'json');
    const { url, headers } = lastUrl();
    expect(url.pathname).toBe('/api/v1/audit/actions/export');
    expect(Object.fromEntries(url.searchParams)).toEqual({ actor: 'AGENT', kind: 'READ', format: 'json' });
    expect(url.search).not.toMatch(/token|bearer/iu);
    expect(headers.get('Accept')).toBe('application/json');
    expect(filename).toMatch(/^audit-.*\.json$/u);
    const rows = JSON.parse(await blob.text()) as ContractAuditAction[];
    expect(rows.length).toBeGreaterThan(0);
    expect(rows.every((row) => row.actor === 'AGENT' && row.kind === 'READ')).toBe(true);
  });

  it('CSV : une ligne d’en-tête, et une cellule qui commence par « / » n’est pas préfixée', async () => {
    const { blob, filename } = await exportAuditActions({ result: 'DENIED' }, 'csv');
    expect(filename).toMatch(/\.csv$/u);
    const lines = (await blob.text()).trim().split('\r\n');
    expect(lines[0]).toMatch(/^id,created,actor,kind,/u);
    expect(lines.length).toBeGreaterThan(1);
    expect(lines.slice(1).every((line) => line.includes(',DENIED,'))).toBe(true);
  });

  it('un refus garde son statut et son code (le corps Blob est relu)', async () => {
    sessionStorage.setItem('graal.mock.sans-admin', '1');
    const failure = await exportAuditActions({}, 'csv').catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(ApiError);
    expect((failure as ApiError).status).toBe(403);
    expect((failure as ApiError).code).toBe('UNAUTHORIZED');
  });
});
