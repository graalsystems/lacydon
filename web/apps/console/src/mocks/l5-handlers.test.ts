// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { EDGE_ARRIVAL_MS, resetAdminDb } from './admin-db';
import { adminHandlers } from './admin-handlers';
import { resetWorkloadsDb, WORKSPACE_START_MS } from './workloads-db';
import { workloadsHandlers } from './workloads-handlers';

/**
 * Comportements des mocks du lot L5 que la forme seule (test de contrat) ne prouve pas : dimensions
 * des coûts, vérification d'une adresse, kubeconfig et droits d'une infrastructure, démarrage d'un espace de travail,
 * types non livrés en 501, réponse d'inférence.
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
  if (!response) throw new Error(`aucun handler pour ${path}`);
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

  it('quotas (D6) : vraies clés, plafond effectif et sa portée ; vCPU et mémoire en cours = l’usage des espaces en marche', async () => {
    const quotas = (await call('/quotas')).body as unknown as Array<Record<string, unknown>>;
    const byKey = Object.fromEntries(quotas.map((quota) => [quota['key'], quota]));
    expect(byKey['runs.cpu.max']).toMatchObject({ scope: 'tenant', limit: 12, current: 6 });
    expect(byKey['runs.memory.max']).toMatchObject({ scope: 'tenant', limit: 64 });
    expect(byKey['run.max.parallel']).toMatchObject({ scope: 'default', limit: 100 });
    // Le refus d'un espace et la jauge disent le même plafond (une seule source).
    const refused = await post('/workspaces', 'workspace', {
      name: 'essai',
      type: 'jupyter',
      instance_type: 'Standard_Memory_E8_v1',
      infrastructure_id: 'inf_graal_run',
    });
    expect(refused.body?.['message']).toContain(
      'runs.cpu.max (vCPU). Maximum allowed: 12, Current in use: 6',
    );
  });

  it('usage et coûts : `for=<dimension>` exige son identifiant ; une dimension inconnue est un 400 NOMMÉ', async () => {
    expect((await call('/usages?for=project')).status).toBe(400);
    expect((await call('/usages?for=job')).status).toBe(400);
    expect((await call('/usages?for=workflow')).body).toMatchObject({ code: 'WRONG_TYPE_PARAMETER' });
    expect((await call('/costs?for=project')).status).toBe(400);
  });

  it('coûts : `for=job&job=<id>` comme le backend (`for=job:<id>` est un 400) ; le total = la somme des périodes', async () => {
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
    // La ventilation par type retombe sur le total (arrondis faits à la fin, pas à chaque ajout).
    const byType = Object.values((tenant as unknown as { by_type: Record<string, number> }).by_type);
    expect(Math.abs(byType.reduce((total, value) => total + value, 0) - tenant.total)).toBeLessThan(0.02);
    expect(project.total).toBeGreaterThan(0);
    expect(project.total).toBeLessThan(tenant.total);
  });

  it('stream sans identité : 400 MISSING_PARAMETER sur `identity_id`, géré comme externe (comme le backend, mesuré sur dev)', async () => {
    const managed = {
      name: 'releves',
      type: 'managed',
      infrastructure_id: 'inf_graal_run',
      options: { type: 'kafka', broker_instance_type: 'Standard_Development_D2_v1', number_brokers: 1 },
    };
    for (const body of [managed, { name: 'amont', type: 'external' }]) {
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

  it('pare-feu : une règle ENTRANTE dont la source contient l’adresse l’autorise', async () => {
    expect((await call('/firewall/rules/check/10.12.4.2')).body).toEqual({ granted: true });
    expect((await call('/firewall/rules/check/81.250.12.40')).body).toEqual({ granted: true });
    // La destination d'une règle SORTANTE n'autorise rien en entrée.
    expect((await call('/firewall/rules/check/193.51.24.9')).body).toEqual({ granted: false });
    expect((await call('/firewall/rules/check/0.0.0.0')).body).toEqual({ granted: true });
  });

  it('infrastructure : kubeconfig accepté mais jamais rendu ; namespace, droits et apiserver refusés nommément', async () => {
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
    // Le serveur ne rend jamais le kubeconfig ; écrite par la plateforme, la cible est fiable.
    expect(
      JSON.stringify((await call(`/infrastructures/${String(created.body?.['id'])}`)).body),
    ).not.toContain('server: https');
    expect(created.body).toMatchObject({ trusted: true });

    const refused = async (target: Record<string, unknown>) =>
      (await post('/infrastructures', 'infrastructure', { name: 'refus', target })).body?.['code'];
    expect(await refused({ type: 'kubernetes', mode: 'in-cluster', namespace: 'Graal_Run' })).toBe(
      'INFRASTRUCTURE_NAMESPACE_INVALID',
    );
    expect(await refused({ type: 'kubernetes', mode: 'kubeconfig' })).toBe('INVALID_KUBECONFIG');
    expect(await refused({ type: 'kubernetes', mode: 'kubeconfig', kubeconfig: 'apiVersion: v1' })).toBe(
      'KUBECONFIG_UNREACHABLE',
    );
    expect(
      await refused({ type: 'kubernetes', mode: 'kubeconfig', kubeconfig, namespace: 'graal-lecture' }),
    ).toBe('KUBECONFIG_INSUFFICIENT_RIGHTS');
    expect(await refused({ type: 'kubernetes', mode: 'in-cluster', kubeconfig })).toBe('INVALID_PARAMETER');
  });

  it('infrastructure : un admin de LOCATAIRE qui pose un namespace rend la cible non fiable', async () => {
    sessionStorage.setItem('graal.mock.tenants', 'forbidden');
    try {
      const created = await post('/infrastructures', 'infrastructure', {
        name: 'graal-batch',
        target: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-batch' },
      });
      expect(created.body).toMatchObject({ trusted: false });
      // Espace de travail sur ce cluster du locataire : 400 nommé.
      const workspace = await post('/workspaces', 'workspace', {
        name: 'jupyter-locataire',
        type: 'jupyter',
        instance_type: 'Standard_Development_D2_v1',
        infrastructure_id: created.body?.['id'],
      });
      expect(workspace.body).toMatchObject({ code: 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED' });
    } finally {
      sessionStorage.removeItem('graal.mock.tenants');
    }
  });

  it('infrastructure : PATCH sans nouveau kubeconfig garde l’enregistré ; namespace invalide refusé', async () => {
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

  it('infrastructure : un admin de locataire qui change seul le namespace d’identifiants de la plateforme : KUBECONFIG_REQUIRED', async () => {
    const kubeconfig = 'apiVersion: v1\nclusters:\n- cluster:\n    server: https://api.client.fr:6443\n';
    const created = await post('/infrastructures', 'infrastructure', {
      name: 'cluster-plateforme',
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

  it('infrastructure : vérification des droits — prête pour graal-run, incomplète pour graal-run-gpu', async () => {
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
    expect((await call('/infrastructures/inf_inconnue/check', { method: 'POST' })).status).toBe(404);
  });

  it('espace de travail : créé « starting », « running » après le démarrage à froid ; URL de la passerelle', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-09-28T09:00:00Z'));
    const created = await post('/workspaces', 'workspace', {
      name: 'jupyter-essai',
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
    // ADR 0028 : servi par graal-api sur l’hôte de l’espace.
    expect(created.body?.['public_url']).toBe(`https://${id}.ws.graal.test/`);
    vi.setSystemTime(new Date(Date.now() + WORKSPACE_START_MS));
    expect((await call(`/workspaces/${id}`)).body).toMatchObject({ status: 'running' });
  });

  it('types non livrés en 501 (SAS Studio, livecoding) ; le type d’un espace ne change pas', async () => {
    for (const type of ['sas-studio', 'livecoding']) {
      const response = await post('/workspaces', 'workspace', {
        name: `${type}-essai`,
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

  it('inférence : une prévision par ligne d’entrée (forme MLflow) ; un corps sans lignes est refusé', async () => {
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

  it('enrôlement : un magasin PKCS#12 (base64) émis, l’enrôlement listé en attente, puis révocable', async () => {
    const created = await post('/enrollments', 'enrollment', { description: 'Poste source de Cholet' });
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

  it('`online` filtre la liste ; un appareil kubeconfig n’a pas de présence', async () => {
    const all = (await call('/devices?page=0&size=200')).body as Page;
    const online = (await call('/devices?page=0&size=200&online=true')).body as Page;
    const offline = (await call('/devices?page=0&size=200&online=false')).body as Page;
    expect(online.content.map((device) => device.id)).toEqual(['dev_poste_source_nantes']);
    expect(offline.content.map((device) => device.id)).toEqual(['dev_poste_source_angers']);
    expect(all.content.find((device) => device.id === 'dev_passerelle_laval')).not.toHaveProperty('online');
  });

  it('le code et la commande sont rendus UNE fois, jamais relus ; le site arrive en ligne, enrôlement consommé', async () => {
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
    const relu = (await call(`/enrollments/${id}`)).body ?? {};
    expect(relu).not.toHaveProperty('code');
    expect(relu).not.toHaveProperty('install_command');
    // Avant le délai : rien de neuf en ligne.
    expect(((await call('/devices?page=0&size=200&online=true')).body as Page).content).toHaveLength(1);
    vi.setSystemTime(new Date(Date.now() + EDGE_ARRIVAL_MS));
    const online = ((await call('/devices?page=0&size=200&online=true')).body as Page).content;
    expect(online).toHaveLength(2);
    expect(online.at(-1)).toMatchObject({ name: 'Poste source de Saumur', location: 'Saumur', online: true });
    expect((await call(`/enrollments/${id}`)).status).toBe(404);
  });

  it('`trusted` : administrateur de la plateforme seulement ; la présence ne se patche pas', async () => {
    const patch = (operations: unknown) =>
      call('/devices/dev_poste_source_nantes', {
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
