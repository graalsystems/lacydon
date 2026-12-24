// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
// The MCP tool source is authoritative: we read its declared arguments, we do not copy them.
import mcpReadTools from '../../../../mcp/src/tools/read.ts?raw';
import { findOperation } from '@/test/openapi';
import { absoluteApiBase, curlSnippet, mcpArguments, mcpSnippet } from './copy-as';

const target = {
  apiBase: absoluteApiBase('/api/v1', 'https://console.graal.example'),
  tenantId: 'northern-council',
  jobId: 'job_8f2c',
  runId: 'run_01J8Z6K4Q2',
};

/** `inputShape` keys of the `get_run_logs` tool, and those that are required (without `.optional()`). */
function mcpToolShape(): { keys: string[]; required: string[] } {
  const start = mcpReadTools.indexOf("name: 'get_run_logs'");
  const block = mcpReadTools.slice(
    mcpReadTools.indexOf('inputShape: {', start),
    mcpReadTools.indexOf('operations:', start),
  );
  // A field is written `z.…` or through the MCP server's `id(…)` helper (job_id, run_id since the 50-tool
  // catalog).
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

describe('“Copier en tant que…”', () => {
  it('the curl targets GET /jobs/{jobId}/runs/{runId}/logs under /api/v1, on the real host', () => {
    const snippet = curlSnippet(target);
    expect(snippet).toContain(
      '"https://console.graal.example/api/v1/jobs/job_8f2c/runs/run_01J8Z6K4Q2/logs"',
    );
    const path = /\/api\/v1(\/[^"]+)"/u.exec(snippet)?.[1] ?? '';
    expect(findOperation('GET', path)?.operation.operationId).toBe('getLogs');
  });

  it('the curl carries the CURRENT tenant, the token as a variable and the log media type', () => {
    const snippet = curlSnippet(target);
    expect(snippet).toContain('-H "X-Tenant: northern-council"');
    expect(snippet).not.toContain('energie-demo');
    expect(snippet).toContain('Bearer $GRAAL_TOKEN');
    expect(snippet).toContain('Accept: application/vnd.graal.systems.v1.log+json');
    expect(snippet).not.toContain('api.graal.systems');
  });

  it('an absolute apiUrl is kept as is', () => {
    expect(absoluteApiBase('https://app.dev.graal.systems/api/v1/', 'http://localhost:5173')).toBe(
      'https://app.dev.graal.systems/api/v1',
    );
  });

  it('the MCP call is accepted by get_run_logs: its required arguments, and no other', () => {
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
