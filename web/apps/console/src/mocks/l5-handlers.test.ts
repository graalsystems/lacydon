// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { EDGE_ARRIVAL_MS, resetAdminDb } from './admin-db';
import { adminHandlers } from './admin-handlers';
import { resetWorkloadsDb, WORKSPACE_START_MS } from './workloads-db';
import { workloadsHandlers } from './workloads-handlers';

/**
 * Behaviors of the lot L5 mocks that the shape alone (contract test) does not prove: cost
 * dimensions, address check, kubeconfig and permissions of an infrastructure, start of a workspace,
 * undelivered types as 501, inference response.
 */
const ORIGIN = 'http://localhost:3000';
const handlers = () => [...adminHandlers(), ...workloadsHandlers()];
const json = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const request = (path: string, init: RequestInit = {}) =>
  new Request(`${ORIGIN}/api/v1${path}`, {
    ...init,
    headers: { 'X-Tenant': 'energie-demo', Accept: 'application/*+json', ...init.headers },
  });
const call = async (path: string, init: RequestInit = {}) => {
  const response = await getResponse(handlers(), request(path, init));
  if (!response) throw new Error(`none handler pour ${path}`);
  const text = await response.text();
  return { status: response.status, body: text ? (JSON.parse(text) as Record<string, unknown>) : undefined };
};
const post = (path: string, resource: string, body: unknown) =>
  call(path, { method: 'POST', body: JSON.stringify(body), headers: { 'Content-Type': json(resource) } });

describe('mocks L5 — comportements', () => {
  beforeEach(() => {
    resetAdminDb();
    resetWorkloadsDb();
  });
  afterEach(() => vi.useRealTimers());

  it('quotas (D6): real keys, effective limit and its scope; running vCPU and memory = usage of running workspaces', async () => {
    const quotas = (await call('/quotas')).body as unknown as Array<Record<string, unknown>>;
    const byKey = Object.fromEntries(quotas.map((quota) => [quota['key'], quota]));
    expect(byKey['runs.cpu.max']).toMatchObject({ scope: 'tenant', limit: 12, current: 6 });
    expect(byKey['runs.memory.max']).toMatchObject({ scope: 'tenant', limit: 64 });
    expect(byKey['run.max.parallel']).toMatchObject({ scope: 'default', limit: 100 });
    // The refusal of a workspace and the gauge say the same cap (a single source).
    const refused = await post('/workspaces', 'workspace', {
      name: 'trial',
      type: 'jupyter',
      instance_type: 'Standard_Memory_E8_v1',
      infrastructure_id: 'inf_graal_run',
    });
    expect(refused.body?.['message']).toContain(
      'runs.cpu.max (vCPU). Maximum allowed: 12, Current in use: 6',
    );
  });

  it('usage and costs: `for=<dimension>` requires its identifier; an unknown dimension is an EXPLICIT 400', async () => {
    expect((await call('/usages?for=project')).status).toBe(400);
    expect((await call('/usages?for=job')).status).toBe(400);
    expect((await call('/usages?for=workflow')).body).toMatchObject({ code: 'WRONG_TYPE_PARAMETER' });
    expect((await call('/costs?for=project')).status).toBe(400);
  });

  it('costs: `for=job&job=<id>` like the backend (`for=job:<id>` is a 400); total = sum of the periods', async () => {
    expect((await call('/costs?for=job:job_8f2c')).body).toMatchObject({ code: 'WRONG_TYPE_PARAMETER' });
    expect((await call('/costs?for=job&job=job_8f2c')).status).toBe(200);
    const tenant = (await call('/costs?for=tenant')).body as {
      total: number;
      budget: number[];
      cumulative: number[];
    };
    const project = (await call('/costs?for=project&project=prj_meteo')).body as { total: number };
    const sum = tenant.budget.reduce((total, value) => total + value, 0);
    expect(Math.abs(sum - tenant.total)).toBeLessThan(0.05);
    expect(tenant.cumulative.at(-1)).toBeCloseTo(tenant.total, 1);
    // The breakdown by type adds up to the total (rounding done at the end, not at each addition).
    const byType = Object.values((tenant as unknown as { by_type: Record<string, number> }).by_type);
    expect(Math.abs(byType.reduce((total, value) => total + value, 0) - tenant.total)).toBeLessThan(0.02);
    expect(project.total).toBeGreaterThan(0);
    expect(project.total).toBeLessThan(tenant.total);
  });

  it('stream without identity: 400 MISSING_PARAMETER on `identity_id`, managed or external (like the backend, measured on dev)', async () => {
    const managed = {
      name: 'readings',
      type: 'managed',
      infrastructure_id: 'inf_graal_run',
      options: { type: 'kafka', broker_instance_type: 'Standard_Development_D2_v1', number_brokers: 1 },
    };
    for (const body of [managed, { name: 'upstream', type: 'external' }]) {
      const refused = await post('/streams', 'stream', body);
      expect(refused.status).toBe(400);
      expect(refused.body).toMatchObject({
        code: 'MISSING_PARAMETER',
        errors: [{ field: 'identity_id', code: 'MISSING_PARAMETER' }],
      });
    }
    const created = await post('/streams', 'stream', { ...managed, identity_id: 'idn_agent_mcp' });
    expect(created.status).toBe(201);
    expect(created.body).toMatchObject({ identity_id: 'idn_agent_mcp', status: 'starting' });
  });

  it('firewall: an INBOUND rule whose source contains the address allows it', async () => {
    expect((await call('/firewall/rules/check/10.12.4.2')).body).toEqual({ granted: true });
    expect((await call('/firewall/rules/check/81.250.12.40')).body).toEqual({ granted: true });
    // The destination of an OUTBOUND rule allows nothing inbound.
    expect((await call('/firewall/rules/check/193.51.24.9')).body).toEqual({ granted: false });
    expect((await call('/firewall/rules/check/0.0.0.0')).body).toEqual({ granted: true });
  });

  it('infrastructure: kubeconfig accepted but never returned; namespace, permissions and apiserver explicitly refused', async () => {
    const kubeconfig = 'apiVersion: v1\nclusters:\n- cluster:\n    server: https://api.client.fr:6443\n';
    const created = await post('/infrastructures', 'infrastructure', {
      name: 'cluster-client',
      type: 'kubernetes',
      allowed_instance_types: ['Standard_Development_D2_v1'],
      target: {
        type: 'kubernetes',
        mode: 'kubeconfig',
        kubeconfig,
        context: 'prod',
        namespace: 'graal-runs',
      },
    });
    expect(created.status).toBe(201);
    expect(created.body?.['target']).toEqual({
      type: 'kubernetes',
      mode: 'kubeconfig',
      namespace: 'graal-runs',
      context: 'prod',
    });
    // The server never returns the kubeconfig; written by the platform, the target is trusted.
    expect(
      JSON.stringify((await call(`/infrastructures/${String(created.body?.['id'])}`)).body),
    ).not.toContain('server: https');
    expect(created.body).toMatchObject({ trusted: true });

    const refused = async (target: Record<string, unknown>) =>
      (await post('/infrastructures', 'infrastructure', { name: 'refusal', target })).body?.['code'];
    expect(await refused({ type: 'kubernetes', mode: 'in-cluster', namespace: 'Graal_Run' })).toBe(
      'INFRASTRUCTURE_NAMESPACE_INVALID',
    );
    expect(await refused({ type: 'kubernetes', mode: 'kubeconfig' })).toBe('INVALID_KUBECONFIG');
    expect(await refused({ type: 'kubernetes', mode: 'kubeconfig', kubeconfig: 'apiVersion: v1' })).toBe(
      'KUBECONFIG_UNREACHABLE',
    );
    expect(
      await refused({ type: 'kubernetes', mode: 'kubeconfig', kubeconfig, namespace: 'graal-read' }),
    ).toBe('KUBECONFIG_INSUFFICIENT_RIGHTS');
    expect(await refused({ type: 'kubernetes', mode: 'in-cluster', kubeconfig })).toBe('INVALID_PARAMETER');
  });

  it('infrastructure: a TENANT admin who sets a namespace makes the target untrusted', async () => {
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    try {
      const created = await post('/infrastructures', 'infrastructure', {
        name: 'graal-batch',
        target: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-batch' },
      });
      expect(created.body).toMatchObject({ trusted: false });
      // Workspace on this tenant cluster: explicit 400.
      const workspace = await post('/workspaces', 'workspace', {
        name: 'jupyter-tenant',
        type: 'jupyter',
        instance_type: 'Standard_Development_D2_v1',
        infrastructure_id: created.body?.['id'],
      });
      expect(workspace.body).toMatchObject({ code: 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED' });
    } finally {
      sessionStorage.removeItem('graal.mock.tenants');
    }
  });

  it('infrastructure: PATCH without a new kubeconfig keeps the stored one; invalid namespace refused', async () => {
    const id = 'inf_graal_run';
    const patch = (operations: unknown) =>
      call(`/infrastructures/${id}`, {
        method: 'PATCH',
        body: JSON.stringify(operations),
        headers: { 'Content-Type': 'application/json-patch+json' },
      });
    expect(
      (
        await patch([
          { op: 'add', path: '/target', value: { type: 'kubernetes', mode: 'in-cluster', namespace: 'X' } },
        ])
      ).body,
    ).toMatchObject({ code: 'INFRASTRUCTURE_NAMESPACE_INVALID' });
    const ok = await patch([
      {
        op: 'add',
        path: '/target',
        value: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-batch' },
      },
    ]);
    expect(ok.status).toBe(200);
    expect(ok.body?.['target']).toEqual({ type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-batch' });
  });

  it('infrastructure: tenant admin changing only the namespace of platform credentials: KUBECONFIG_REQUIRED', async () => {
    const kubeconfig = 'apiVersion: v1\nclusters:\n- cluster:\n    server: https://api.client.fr:6443\n';
    const created = await post('/infrastructures', 'infrastructure', {
      name: 'cluster-platform',
      type: 'kubernetes',
      target: { type: 'kubernetes', mode: 'kubeconfig', kubeconfig },
    });
    expect(created.body).toMatchObject({ trusted: true });
    const id = String(created.body?.['id']);
    const patch = (operations: unknown) =>
      call(`/infrastructures/${id}`, {
        method: 'PATCH',
        body: JSON.stringify(operations),
        headers: { 'Content-Type': 'application/json-patch+json' },
      });
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    try {
      expect(
        (await patch([{ op: 'add', path: '/target/namespace', value: 'graal-batch' }])).body,
      ).toMatchObject({
        code: 'KUBECONFIG_REQUIRED',
      });
      const own = await patch([
        { op: 'add', path: '/target/namespace', value: 'graal-batch' },
        { op: 'add', path: '/target/kubeconfig', value: kubeconfig },
      ]);
      expect(own.status).toBe(200);
      expect(own.body).toMatchObject({ trusted: false });
    } finally {
      sessionStorage.removeItem('graal.mock.tenants');
    }
  });

  it('infrastructure: permission check — ready for graal-run, incomplete for graal-run-gpu', async () => {
    const ready = (await call('/infrastructures/inf_graal_run/check', { method: 'POST' })).body as {
      ready: boolean;
      namespace: string;
      checks: { allowed: boolean; required: boolean }[];
    };
    expect(ready.ready).toBe(true);
    expect(ready.namespace).toBe('graal-run');
    expect(ready.checks.filter((check) => check.required).every((check) => check.allowed)).toBe(true);
    const incomplete = (
      await call('/infrastructures/inf_graal_run_gpu/check', {
        method: 'POST',
        headers: { 'X-Tenant': 'graal-admin' },
      })
    ).body as { ready: boolean; checks: { allowed: boolean; required: boolean; reason?: string }[] };
    expect(incomplete.ready).toBe(false);
    expect(
      incomplete.checks.some((check) => check.required && !check.allowed && check.reason === 'absent'),
    ).toBe(true);
    expect((await call('/infrastructures/inf_unknown/check', { method: 'POST' })).status).toBe(404);
  });

  it('workspace: created "starting", "running" after the cold start; gateway URL', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-09-28T09:00:00Z'));
    const created = await post('/workspaces', 'workspace', {
      name: 'jupyter-trial',
      type: 'jupyter',
      instance_type: 'Standard_Development_D2_v1',
      infrastructure_id: 'inf_graal_run',
    });
    expect(created.status).toBe(201);
    expect(created.body).toMatchObject({
      status: 'starting',
      owner: 'usr_camille',
      version: '3.1.1-release-1',
    });
    const id = String(created.body?.['id']);
    // ADR 0028: served by graal-api on the workspace host.
    expect(created.body?.['public_url']).toBe(`https://${id}.ws.graal.test/`);
    vi.setSystemTime(new Date(Date.now() + WORKSPACE_START_MS));
    expect((await call(`/workspaces/${id}`)).body).toMatchObject({ status: 'running' });
  });

  it('undelivered types return 501 (SAS Studio, livecoding); the type of a workspace does not change', async () => {
    for (const type of ['sas-studio', 'livecoding']) {
      const response = await post('/workspaces', 'workspace', {
        name: `${type}-trial`,
        type,
        instance_type: 'Standard_Development_D2_v1',
        infrastructure_id: 'inf_graal_run',
      });
      expect(response.status, type).toBe(501);
      expect(response.body).toMatchObject({ code: 'feature_disabled' });
    }
    const patched = await call('/workspaces/wks-jupyter-conso', {
      method: 'PATCH',
      body: JSON.stringify([{ op: 'replace', path: '/type', value: 'vscode' }]),
      headers: { 'Content-Type': 'application/json-patch+json' },
    });
    expect(patched.status).toBe(400);
  });

  it('inference: one prediction per input row (MLflow shape); a body without rows is refused', async () => {
    const path = '/projects/prj_conso/endpoints/ept_prevision_conso/proxy/infer';
    const ok = await call(path, {
      method: 'POST',
      body: JSON.stringify({
        inputs: [{ temperature: 12.5, consommation_veille: 5120 }, { a: 1, b: 3 }, [10, 20]],
      }),
      headers: { 'Content-Type': 'application/json' },
    });
    expect(ok.body).toMatchObject({ predictions: [5274, 2, 15] });
    const split = await call(path, {
      method: 'POST',
      body: JSON.stringify({
        dataframe_split: { columns: ['temperature', 'consommation_veille'], data: [[12.5, 5120]] },
      }),
      headers: { 'Content-Type': 'application/json' },
    });
    expect(split.body).toMatchObject({ predictions: [5274] });
    const refused = await call(path, {
      method: 'POST',
      body: JSON.stringify({ data: [1] }),
      headers: { 'Content-Type': 'application/json' },
    });
    expect(refused.status).toBe(400);
  });

  it('enrollment: a PKCS#12 store (base64) issued, the enrollment listed as pending, then revocable', async () => {
    const created = await post('/enrollments', 'enrollment', { description: 'Desk source de Cholet' });
    expect(created.status).toBe(201);
    expect(String(created.body?.['device_certificate'])).toMatch(/^[A-Za-z0-9+/]+=*$/u);
    const id = String(created.body?.['id']);
    const pending = (await call('/enrollments?page=0&size=100')).body as { content: { id: string }[] };
    expect(pending.content.map((enrollment) => enrollment.id)).toContain(id);
    expect((await call(`/enrollments/${id}`, { method: 'DELETE' })).status).toBe(202);
    expect((await call(`/enrollments/${id}`)).status).toBe(404);
  });
});

describe('mocks L5 — sites edge (ADR 0085, lot E4)', () => {
  beforeEach(() => {
    resetAdminDb();
    sessionStorage.removeItem('graal.mock.tenants');
  });
  afterEach(() => {
    vi.useRealTimers();
    sessionStorage.removeItem('graal.mock.tenants');
  });

  type Page = { content: { id: string; name: string; online?: boolean; location?: string }[] };

  it('`online` filters the list; a kubeconfig device has no presence', async () => {
    const all = (await call('/devices?page=0&size=200')).body as Page;
    const online = (await call('/devices?page=0&size=200&online=true')).body as Page;
    const offline = (await call('/devices?page=0&size=200&online=false')).body as Page;
    expect(online.content.map((device) => device.id)).toEqual(['dev_substation_nantes']);
    expect(offline.content.map((device) => device.id)).toEqual(['dev_desk_source_angers']);
    expect(all.content.find((device) => device.id === 'dev_gateway_laval')).not.toHaveProperty('online');
  });

  it('code and command are returned ONCE, never read back; the site comes online, enrollment consumed', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-10-19T10:00:00Z'));
    const created = await post('/enrollments', 'enrollment', {
      description: 'Poste source de Saumur',
      metadata: { location: 'Saumur' },
    });
    expect(created.status).toBe(201);
    const code = String(created.body?.['code']);
    expect(code).toMatch(/^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$/u);
    expect(String(created.body?.['install_command'])).toBe(
      `curl -fsSL ${ORIGIN}/api/v1/edge/install.sh | sudo sh -s -- --code ${code}`,
    );
    const id = String(created.body?.['id']);
    const reread = (await call(`/enrollments/${id}`)).body ?? {};
    expect(reread).not.toHaveProperty('code');
    expect(reread).not.toHaveProperty('install_command');
    // Before the delay: nothing new online.
    expect(((await call('/devices?page=0&size=200&online=true')).body as Page).content).toHaveLength(1);
    vi.setSystemTime(new Date(Date.now() + EDGE_ARRIVAL_MS));
    const online = ((await call('/devices?page=0&size=200&online=true')).body as Page).content;
    expect(online).toHaveLength(2);
    expect(online.at(-1)).toMatchObject({ name: 'Poste source de Saumur', location: 'Saumur', online: true });
    expect((await call(`/enrollments/${id}`)).status).toBe(404);
  });

  it('`trusted`: platform administrator only; presence cannot be patched', async () => {
    const patch = (operations: unknown) =>
      call('/devices/dev_substation_nantes', {
        method: 'PATCH',
        body: JSON.stringify(operations),
        headers: { 'Content-Type': 'application/json-patch+json' },
      });
    expect((await patch([{ op: 'replace', path: '/trusted', value: true }])).body).toMatchObject({
      trusted: true,
    });
    expect((await patch([{ op: 'replace', path: '/online', value: false }])).body).toMatchObject({
      online: true,
    });
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    expect((await patch([{ op: 'replace', path: '/trusted', value: false }])).status).toBe(403);
  });
});
