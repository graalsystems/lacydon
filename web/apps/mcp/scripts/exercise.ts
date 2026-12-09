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
 * Exercice « en vrai » du serveur MCP graal.
 *
 * Ce script ne simule rien du côté MCP : il lance le serveur **construit** (`dist/graal-mcp.mjs`)
 * dans un vrai processus, sur un vrai port, et lui parle avec le client officiel du SDK en
 * Streamable HTTP. Les 12 outils d'origine (ADR 0012 moins `search`, ADR 0026) sont appelés, plus les cas d'échec qui comptent pour la démo.
 *
 * Ce qui est faux, et le reste : `graal-api` et Keycloak. Ils n'ont jamais démarré sur ce projet.
 *
 *   pnpm -C web/apps/mcp build && pnpm -C web/apps/mcp exercise
 */

const MCP_PORT = Number(process.env['GRAAL_MCP_PORT'] ?? 7332);
const API_PORT = Number(process.env['GRAAL_FAKE_API_PORT'] ?? 7333);

const out = (line: string) => process.stdout.write(`${line}\n`);

/** `POST /mcp` brut : `fetch` ne laisse pas choisir l'en-tête `Host`, `node:http` si. */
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
    // Taille ANNONCÉE sans le corps : le serveur refuse sur l'en-tête et ferme. Envoyer 1 Mio pour de
    // vrai faisait courir l'écriture contre cette fermeture (EPIPE, CI mcp rouge par intermittence).
    if (announced === undefined) req.end(body);
    else req.write(body);
  });
}
let failures = 0;

function check(label: string, condition: boolean, detail = ''): void {
  if (condition) out(`  ok    ${label}${detail ? ` — ${detail}` : ''}`);
  else {
    failures += 1;
    out(`  ÉCHEC ${label}${detail ? ` — ${detail}` : ''}`);
  }
}

async function main(): Promise<void> {
  const api = await startFakeApi(API_PORT);
  out(`faux graal-api + faux Keycloak : ${api.url}`);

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
          clientSecret: 'secret-de-test-non-reel',
          // Comme en démo : l'agent est limité à un projet, et c'est le propriétaire de ce projet
          // qui reçoit les notifications d'un téléversement (aucun projet dans cet appel-là).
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

  // `/healthz` ne dit plus quels tenants sont servis (revue du 2026-09-27) : il n'est pas authentifié.
  const health = (await (await fetch(`${base}/healthz`)).json()) as Record<string, unknown>;
  check('/healthz ne décrit pas la configuration', !('tenants' in health) && !('auth' in health));
  out(`serveur MCP : ${base}/mcp — ${String(health['tools'])} outils`);

  const client = new Client({ name: 'exercice', version: '0.1.0' });
  await client.connect(
    new StreamableHTTPClientTransport(new URL(`${base}/mcp`), {
      requestInit: { headers: { 'X-Graal-Tenant': 'energie-demo' } },
    }),
  );

  const call = async (name: string, args: Record<string, unknown> = {}) => {
    const result = await client.callTool({ name, arguments: args });
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    // eslint-disable-next-line @typescript-eslint/no-explicit-any -- charge utile d'outil arbitraire, lue à la main dans les contrôles ci-dessous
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
  out(`— découverte : ${tools.length} outils`);
  // `src/tools/` importe `@graal/api` (imports sans extension) : ce script, lancé par `node` nu, ne
  // peut pas le charger. On vérifie donc les 12 d'origine et l'absence de tout outil destructif.
  check(
    `les 12 outils d'origine annoncés, parmi ${tools.length}, aucun destructif`,
    LIVE_TOOLS.every((name) => tools.some((tool) => tool.name === name)) &&
      tools.every((tool) => tool.annotations?.destructiveHint !== true),
    tools.map((tool) => tool.name).join(', '),
  );

  out('');
  out('— 8 outils de lecture');
  const projects = await call('list_projects');
  check('list_projects', !projects.isError, `${projects.payload.projects?.length} projets`);

  const jobs = await call('list_jobs', { project_id: 'prj_conso', page: 0, size: 1 });
  check(
    'list_jobs (paginé)',
    !jobs.isError,
    `page ${jobs.payload.page}/${jobs.payload.pages}, total ${jobs.payload.total}`,
  );

  const job = await call('get_job', { job_id: 'job_1a7e' });
  check('get_job', !job.isError, job.payload.job?.name);

  const run0 = await call('get_run', { job_id: 'job_8f2c' });
  check('get_run (dernier run)', !run0.isError, `${run0.payload.run?.id} — ${run0.payload.run?.status}`);

  const logs = await call('get_run_logs', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310', limit: 5 });
  check(
    'get_run_logs (curseur)',
    !logs.isError,
    `${logs.payload.returned} lignes, curseur ${logs.payload.next_cursor}`,
  );

  const layers = await call('list_catalog');
  const fields = await call('list_catalog', {
    layer: 'bronze',
    database: 'eco2mix',
    table: 'conso_regionale',
  });
  check(
    'list_catalog (4 niveaux)',
    !layers.isError && !fields.isError,
    `${layers.payload.layers?.length} couches → ${fields.payload.fields?.length} champs`,
  );

  const buckets = await call('list_bucket_files');
  const files = await call('list_bucket_files', { bucket_id: 'bkt_conso', path: '/raw' });
  check(
    'list_bucket_files',
    !buckets.isError && !files.isError,
    `${buckets.payload.buckets?.length} buckets, ${files.payload.files?.length} fichiers`,
  );

  const costs = await call('get_costs');
  check('get_costs', !costs.isError, `${costs.payload.amount} ${costs.payload.currency}`);

  out('');
  out('— 4 outils d’écriture (acte 7a : créer, lancer, planifier)');
  const uploaded = await call('upload_code', {
    filename: 'agregat_grand_est.py',
    content: Buffer.from('print("Grand Est")\n').toString('base64'),
  });
  check(
    'upload_code',
    !uploaded.isError && uploaded.payload.notified === true,
    `clé ${uploaded.payload.code_key}`,
  );

  const created = await call('create_job', {
    project_id: 'prj_conso',
    name: 'agregat-grand-est',
    type: 'python',
    module: 'agregat_grand_est.py',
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
    '4 notifications poussées avec l’acteur agent-mcp',
    fake.notifications().length === 4,
    fake
      .notifications()
      .map((n) => (n['vars'] as { action: string }).action)
      .join(' → '),
  );

  out('');
  out('— cas d’échec');
  const badTool = await call('get_job', { job_id: 'job_inexistant' });
  check('404 du contrat → kind not_found', badTool.isError && badTool.payload.kind === 'not_found');

  const badArgs = await call('schedule_job', { job_id: 'job_1a7e', cron_expression: 'tous les lundis' });
  check('cron invalide refusé avant appel', badArgs.isError, badArgs.payload.message);

  fake.disable('getCosts');
  const disabled = await call('get_costs');
  check(
    '501 feature_disabled compris comme légitime',
    disabled.isError && disabled.payload.kind === 'feature_disabled',
    disabled.payload.message,
  );
  fake.enable('getCosts');

  fake.revoke();
  const revoked = await call('run_job', { job_id: 'job_1a7e' });
  check(
    'rôle révoqué (acte 7b) → 403 propre',
    revoked.isError && revoked.payload.kind === 'forbidden',
    revoked.payload.message,
  );
  fake.restore();

  const unknownTenant = await fetch(`${base}/mcp`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
      'X-Graal-Tenant': 'collectivite-nord',
    },
    body: JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method: 'initialize',
      params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'x', version: '0' } },
    }),
  });
  check('tenant inconnu → session refusée (HTTP 403)', unknownTenant.status === 403);

  // Les gardes du transport, sur le serveur CONSTRUIT (revue du 2026-09-27, C2 (c)).
  const listProjectsCall = JSON.stringify({
    jsonrpc: '2.0',
    id: 1,
    method: 'tools/call',
    params: { name: 'list_projects', arguments: {} },
  });
  const rebinding = await rawPost(MCP_PORT, { Host: 'attaquant.example' }, listProjectsCall);
  check('DNS rebinding : Host étranger → 403', rebinding.status === 403, rebinding.text.slice(0, 80));
  const foreignOrigin = await rawPost(MCP_PORT, { Origin: 'http://attaquant.example' }, listProjectsCall);
  check('DNS rebinding : Origin étrangère → 403', foreignOrigin.status === 403);
  const oversized = await rawPost(MCP_PORT, {}, '{', 1_048_577);
  check('corps > 1 Mio → 413', oversized.status === 413);

  const bearerClient = new Client({ name: 'exercice-bearer', version: '0.1.0' });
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
    'mode « jeton présenté » : tenant déduit du realm du jeton',
    bearerPayload.tenant === 'energie-demo',
    `tenant ${bearerPayload.tenant}`,
  );
  await bearerClient.close();

  // Depuis la dette 13 (2026-10-02), un 403 ne jette plus le jeton en cache : il faut qu'il EXPIRE
  // (401, qui le jette) pendant que Keycloak est en panne pour que le serveur se retrouve sans jeton.
  fake.expireTokens();
  fake.breakKeycloak();
  await call('list_projects');
  const noToken = await call('list_projects');
  check(
    'jeton indisponible → auth_error lisible',
    noToken.isError && noToken.payload.kind === 'auth_error',
    noToken.payload.message,
  );
  fake.breakKeycloak(false);
  fake.expireTokens(false);

  await client.close();
  child.kill('SIGTERM');
  await api.close();

  out('');
  out(failures === 0 ? 'Tout est passé.' : `${failures} contrôle(s) en échec.`);
  process.exitCode = failures === 0 ? 0 : 1;
}

await main();
