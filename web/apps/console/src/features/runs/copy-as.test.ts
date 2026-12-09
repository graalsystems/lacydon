// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
// La source de l'outil MCP fait foi : on lit ses arguments déclarés, on ne les recopie pas.
import mcpReadTools from '../../../../mcp/src/tools/read.ts?raw';
import { findOperation } from '@/test/openapi';
import { absoluteApiBase, curlSnippet, mcpArguments, mcpSnippet } from './copy-as';

const target = {
  apiBase: absoluteApiBase('/api/v1', 'https://console.graal.example'),
  tenantId: 'collectivite-nord',
  jobId: 'job_8f2c',
  runId: 'run_01J8Z6K4Q2',
};

/** Clés de `inputShape` de l'outil `get_run_logs`, et celles qui sont requises (sans `.optional()`). */
function mcpToolShape(): { keys: string[]; required: string[] } {
  const start = mcpReadTools.indexOf("name: 'get_run_logs'");
  const block = mcpReadTools.slice(
    mcpReadTools.indexOf('inputShape: {', start),
    mcpReadTools.indexOf('operations:', start),
  );
  // Un champ s'écrit `z.…` ou via l'aide `id(…)` du serveur MCP (job_id, run_id depuis le catalogue à 50 outils).
  const entries = [
    ...block.matchAll(/^\s{4}(\w+): ((?:z\b|id\()[\s\S]*?),\n(?=\s{4}\w+: (?:z\b|id\()|\s{2}\},)/gmu),
  ];
  return {
    keys: entries.map((entry) => entry[1] ?? ''),
    required: entries
      .filter((entry) => !(entry[2] ?? '').includes('.optional()'))
      .map((entry) => entry[1] ?? ''),
  };
}

describe('Copier en tant que…', () => {
  it('le curl vise GET /jobs/{jobId}/runs/{runId}/logs sous /api/v1, sur l’hôte réel', () => {
    const snippet = curlSnippet(target);
    expect(snippet).toContain(
      '"https://console.graal.example/api/v1/jobs/job_8f2c/runs/run_01J8Z6K4Q2/logs"',
    );
    const path = /\/api\/v1(\/[^"]+)"/u.exec(snippet)?.[1] ?? '';
    expect(findOperation('GET', path)?.operation.operationId).toBe('getLogs');
  });

  it('le curl porte le tenant COURANT, le jeton en variable et le média type du journal', () => {
    const snippet = curlSnippet(target);
    expect(snippet).toContain('-H "X-Tenant: collectivite-nord"');
    expect(snippet).not.toContain('energie-demo');
    expect(snippet).toContain('Bearer $GRAAL_TOKEN');
    expect(snippet).toContain('Accept: application/vnd.graal.systems.v1.log+json');
    expect(snippet).not.toContain('api.graal.systems');
  });

  it('une apiUrl absolue est gardée telle quelle', () => {
    expect(absoluteApiBase('https://app.dev.graal.systems/api/v1/', 'http://localhost:5173')).toBe(
      'https://app.dev.graal.systems/api/v1',
    );
  });

  it('l’appel MCP est accepté par get_run_logs : ses arguments requis, et aucun autre', () => {
    const shape = mcpToolShape();
    expect(shape.keys).toEqual(['job_id', 'run_id', 'cursor', 'limit', 'wait_seconds']);
    expect(shape.required.sort()).toEqual(['job_id', 'run_id']);
    const args = Object.keys(mcpArguments(target));
    expect(args.every((key) => shape.keys.includes(key))).toBe(true);
    expect(shape.required.every((key) => args.includes(key))).toBe(true);
    expect(mcpSnippet(target)).toBe('get_run_logs({"job_id":"job_8f2c","run_id":"run_01J8Z6K4Q2"})');
    expect(mcpSnippet(target)).not.toContain('follow');
  });
});
