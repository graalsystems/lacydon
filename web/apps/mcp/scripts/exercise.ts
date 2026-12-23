// SPDX-License-Identifier: Apache-2.0
import { spawn } from 'node:child_process';
import { request } from 'node:http';
import { setTimeout as delay } from 'node:timers/promises';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { startFakeApi } from '../src/testing/serve-fake-api.ts';
import { LIVE_TOOLS } from '../test/live-tools.ts';

/**
 * "For real" exercise of the graal MCP server.
 *
 * This script simulates nothing on the MCP side: it launches the **built** server (`dist/graal-mcp.mjs`)
 * in a real process, on a real port, and talks to it with the official SDK client over
 * Streamable HTTP. The 12 original tools (ADR 0012 minus `search`, ADR 0026) are called, plus the failure
 * cases that matter for the demo.
 *
 * What is fake, and remains so: `graal-api` and Keycloak. They have never started on this project.
 *
 *   pnpm -C web/apps/mcp build && pnpm -C web/apps/mcp exercise
 */

const MCP_PORT = Number(process.env['GRAAL_MCP_PORT'] ?? 7332);
const API_PORT = Number(process.env['GRAAL_FAKE_API_PORT'] ?? 7333);

const out = (line: string) => process.stdout.write(`${line}\n`);

/** Raw `POST /mcp`: `fetch` does not let you choose the `Host` header, `node:http` does. */
function rawPost(
  port: number,
  headers: Record<string, string>,
  body: string,
  announced?: number,
): Promise<{ status: number; text: string }> {
  return new Promise((resolve, reject) => {
    const req = request(
      {
        host: '127.0.0.1',
        port,
        path: '/mcp',
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
          'X-Graal-Tenant': 'energie-demo',
          'Content-Length': announced ?? Buffer.byteLength(body),
          ...headers,
        },
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (chunk: Buffer) => chunks.push(chunk));
        res.on('end', () => {
          resolve({ status: res.statusCode ?? 0, text: Buffer.concat(chunks).toString('utf8') });
          if (announced !== undefined) req.destroy();
        });
      },
    );
    req.on('error', reject);
    // ANNOUNCED size without the body: the server refuses on the header and closes. Actually sending 1 MiB
    // raced the write against that close (EPIPE, mcp CI intermittently red).
    if (announced === undefined) req.end(body);
    else req.write(body);
  });
}
let failures = 0;

function check(label: string, condition: boolean, detail = ''): void {
  if (condition) out(`  ok    ${label}${detail ? ` — ${detail}` : ''}`);
  else {
    failures += 1;
    out(`  FAIL ${label}${detail ? ` — ${detail}` : ''}`);
  }
}

async function main(): Promise<void> {
  const api = await startFakeApi(API_PORT);
  out(`fake graal-api + fake Keycloak: ${api.url}`);

  const child = spawn(process.execPath, ['dist/graal-mcp.mjs', '--http'], {
    env: {
      ...process.env,
      GRAAL_API_URL: api.url,
      GRAAL_KEYCLOAK_URL: api.url,
      GRAAL_MCP_PORT: String(MCP_PORT),
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: 'energie-demo',
          realm: 'energie-demo',
          clientId: 'agent-mcp',
          clientSecret: 'not-a-real-test-secret',
          // As in the demo: the agent is limited to one project, and it is the owner of that project
          // who receives the notifications of an upload (no project in that call).
          projectId: 'prj_conso',
        },
      ]),
    },
    stdio: ['ignore', 'inherit', 'inherit'],
  });

  const base = `http://127.0.0.1:${MCP_PORT}`;
  for (let attempt = 0; attempt < 50; attempt += 1) {
    try {
      const response = await fetch(`${base}/healthz`);
      if (response.ok) break;
    } catch {
      await delay(100);
    }
  }

  // `/healthz` no longer says which tenants are served (review of 2026-09-27): it is not authenticated.
  const health = (await (await fetch(`${base}/healthz`)).json()) as Record<string, unknown>;
  check('/healthz does not describe the configuration', !('tenants' in health) && !('auth' in health));
  out(`MCP server: ${base}/mcp — ${String(health['tools'])} tools`);

  const client = new Client({ name: 'exercise', version: '0.1.0' });
  await client.connect(
    new StreamableHTTPClientTransport(new URL(`${base}/mcp`), {
      requestInit: { headers: { 'X-Graal-Tenant': 'energie-demo' } },
    }),
  );

  const call = async (name: string, args: Record<string, unknown> = {}) => {
    const result = await client.callTool({ name, arguments: args });
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    // eslint-disable-next-line @typescript-eslint/no-explicit-any -- arbitrary tool payload, read by hand in the checks below
    let payload: any;
    try {
      payload = JSON.parse(text);
    } catch {
      payload = { raw: text };
    }
    return { payload, isError: result.isError === true };
  };

  const { tools } = await client.listTools();
  out('');
  out(`— discovery: ${tools.length} tools`);
  // `src/tools/` imports `@graal/api` (imports without extension): this script, run by bare `node`,
  // cannot load it. So we check the 12 original ones and the absence of any destructive tool.
  check(
    `the 12 original tools advertised, among ${tools.length}, none destructive`,
    LIVE_TOOLS.every((name) => tools.some((tool) => tool.name === name)) &&
      tools.every((tool) => tool.annotations?.destructiveHint !== true),
    tools.map((tool) => tool.name).join(', '),
  );

  out('');
  out('— 8 read tools');
  const projects = await call('list_projects');
  check('list_projects', !projects.isError, `${projects.payload.projects?.length} projects`);

  const jobs = await call('list_jobs', { project_id: 'prj_conso', page: 0, size: 1 });
  check(
    'list_jobs (paginated)',
    !jobs.isError,
    `page ${jobs.payload.page}/${jobs.payload.pages}, total ${jobs.payload.total}`,
  );

  const job = await call('get_job', { job_id: 'job_1a7e' });
  check('get_job', !job.isError, job.payload.job?.name);

  const run0 = await call('get_run', { job_id: 'job_8f2c' });
  check('get_run (last run)', !run0.isError, `${run0.payload.run?.id} — ${run0.payload.run?.status}`);

  const logs = await call('get_run_logs', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310', limit: 5 });
  check(
    'get_run_logs (cursor)',
    !logs.isError,
    `${logs.payload.returned} lines, cursor ${logs.payload.next_cursor}`,
  );

  const layers = await call('list_catalog');
  const fields = await call('list_catalog', {
    layer: 'bronze',
    database: 'eco2mix',
    table: 'conso_regionale',
  });
  check(
    'list_catalog (4 levels)',
    !layers.isError && !fields.isError,
    `${layers.payload.layers?.length} layers → ${fields.payload.fields?.length} fields`,
  );

  const buckets = await call('list_bucket_files');
  const files = await call('list_bucket_files', { bucket_id: 'bkt_conso', path: '/raw' });
  check(
    'list_bucket_files',
    !buckets.isError && !files.isError,
    `${buckets.payload.buckets?.length} buckets, ${files.payload.files?.length} files`,
  );

  const costs = await call('get_costs');
  check('get_costs', !costs.isError, `${costs.payload.amount} ${costs.payload.currency}`);

  out('');
  out('— 4 write tools (act 7a: create, run, schedule)');
  const uploaded = await call('upload_code', {
    filename: 'aggregate_grand_est.py',
    content: Buffer.from('print("Grand Est")\n').toString('base64'),
  });
  check(
    'upload_code',
    !uploaded.isError && uploaded.payload.notified === true,
    `key ${uploaded.payload.code_key}`,
  );

  const created = await call('create_job', {
    project_id: 'prj_conso',
    name: 'aggregate-grand-est',
    type: 'python',
    module: 'aggregate_grand_est.py',
    code_key: uploaded.payload.code_key,
  });
  check('create_job', !created.isError && created.payload.notified === true, `job ${created.payload.job_id}`);

  const launched = await call('run_job', { job_id: created.payload.job_id });
  check(
    'run_job',
    !launched.isError && launched.payload.notified === true,
    `run ${launched.payload.run_id} (${launched.payload.status})`,
  );

  const planned = await call('schedule_job', {
    job_id: created.payload.job_id,
    cron_expression: '0 7 * * 1',
  });
  check(
    'schedule_job',
    !planned.isError && planned.payload.notified === true,
    `patch ${JSON.stringify(planned.payload.patch)}`,
  );

  check(
    '4 notifications pushed with the actor agent-mcp',
    fake.notifications().length === 4,
    fake
      .notifications()
      .map((n) => (n['vars'] as { action: string }).action)
      .join(' → '),
  );

  out('');
  out('— failure cases');
  const badTool = await call('get_job', { job_id: 'job_missing' });
  check('contract 404 → kind not_found', badTool.isError && badTool.payload.kind === 'not_found');

  const badArgs = await call('schedule_job', { job_id: 'job_1a7e', cron_expression: 'every Monday' });
  check('invalid cron refused before the call', badArgs.isError, badArgs.payload.message);

  fake.disable('getCosts');
  const disabled = await call('get_costs');
  check(
    '501 feature_disabled understood as legitimate',
    disabled.isError && disabled.payload.kind === 'feature_disabled',
    disabled.payload.message,
  );
  fake.enable('getCosts');

  fake.revoke();
  const revoked = await call('run_job', { job_id: 'job_1a7e' });
  check(
    'role revoked (act 7b) → clean 403',
    revoked.isError && revoked.payload.kind === 'forbidden',
    revoked.payload.message,
  );
  fake.restore();

  const unknownTenant = await fetch(`${base}/mcp`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
      'X-Graal-Tenant': 'northern-council',
    },
    body: JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method: 'initialize',
      params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'x', version: '0' } },
    }),
  });
  check('unknown tenant → session refused (HTTP 403)', unknownTenant.status === 403);

  // The transport guards, on the BUILT server (review of 2026-09-27, C2 (c)).
  const listProjectsCall = JSON.stringify({
    jsonrpc: '2.0',
    id: 1,
    method: 'tools/call',
    params: { name: 'list_projects', arguments: {} },
  });
  const rebinding = await rawPost(MCP_PORT, { Host: 'attacker.example' }, listProjectsCall);
  check('DNS rebinding: foreign Host → 403', rebinding.status === 403, rebinding.text.slice(0, 80));
  const foreignOrigin = await rawPost(MCP_PORT, { Origin: 'http://attacker.example' }, listProjectsCall);
  check('DNS rebinding: foreign Origin → 403', foreignOrigin.status === 403);
  const oversized = await rawPost(MCP_PORT, {}, '{', 1_048_577);
  check('body > 1 MiB → 413', oversized.status === 413);

  const bearerClient = new Client({ name: 'exercise-bearer', version: '0.1.0' });
  await bearerClient.connect(
    new StreamableHTTPClientTransport(new URL(`${base}/mcp`), {
      requestInit: {
        headers: { Authorization: `Bearer ${fakeToken(api.url, 'energie-demo', 'agent-mcp')}` },
      },
    }),
  );
  const bearerResult = await bearerClient.callTool({ name: 'list_projects', arguments: {} });
  const bearerPayload = JSON.parse((bearerResult.content as Array<{ text?: string }>)[0]?.text ?? '{}');
  check(
    '“presented token” mode: tenant deduced from the token’s realm',
    bearerPayload.tenant === 'energie-demo',
    `tenant ${bearerPayload.tenant}`,
  );
  await bearerClient.close();

  // Since debt 13 (2026-10-02), a 403 no longer drops the cached token: it has to EXPIRE
  // (401, which drops it) while Keycloak is down for the server to end up without a token.
  fake.expireTokens();
  fake.breakKeycloak();
  await call('list_projects');
  const noToken = await call('list_projects');
  check(
    'token unavailable → readable auth_error',
    noToken.isError && noToken.payload.kind === 'auth_error',
    noToken.payload.message,
  );
  fake.breakKeycloak(false);
  fake.expireTokens(false);

  await client.close();
  child.kill('SIGTERM');
  await api.close();

  out('');
  out(failures === 0 ? 'Everything passed.' : `${failures} check(s) failed.`);
  process.exitCode = failures === 0 ? 0 : 1;
}

await main();
