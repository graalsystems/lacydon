// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { MOCK_EXPERIMENT_ID, MOCK_MODEL_ID, resetMlDb } from './ml-db';
import { mlHandlers } from './ml-handlers';

/**
 * The ML mock behaves as the contract describes it (validation of the SHAPES is in
 * `handlers.contract.test.ts`): a stage change persists, a deletion takes along what depends on
 * it, a creation without a name or without the right media type is refused, a new tenant is empty.
 */
const ORIGIN = 'http://localhost:3000';
const EXPERIMENT = `/projects/prj_conso/experiments/${MOCK_EXPERIMENT_ID}`;
const MODEL = `/models/${MOCK_MODEL_ID}`;
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

const call = async (path: string, init: RequestInit & { tenant?: string } = {}) => {
  const { tenant = 'energie-demo', ...rest } = init;
  const response = await getResponse(
    mlHandlers(),
    new Request(`${ORIGIN}/api/v1${path}`, {
      ...rest,
      headers: { 'X-Tenant': tenant, Accept: 'application/*+json', ...rest.headers },
    }),
  );
  if (!response) throw new Error(`none handler pour ${path}`);
  const text = await response.text();
  return { status: response.status, body: text ? (JSON.parse(text) as unknown) : undefined };
};

type Page = { content: { id: string; name: string; metadata?: Record<string, unknown> }[] };

describe('mocks ML — comportement', () => {
  beforeEach(() => resetMlDb());

  it('the demo experiment has three runs, from newest to oldest', async () => {
    const { body } = await call(`${EXPERIMENT}/runs?page=0&size=100`);
    expect((body as Page).content.map((run) => run.name)).toEqual([
      'random-forest',
      'gradient-boosting',
      'regression-lineaire',
    ]);
  });

  it('seed metrics: gradient-boosting ends at rmse 358.2 and r2 0.86 (the demo seed)', async () => {
    const { body } = await call(`${EXPERIMENT}/runs/run_gbr/metrics`);
    const points = body as { key: string; value: number; step: number }[];
    const last = (key: string) =>
      points.filter((point) => point.key === key).sort((a, b) => b.step - a.step)[0]?.value;
    expect(last('rmse')).toBe(358.2);
    expect(last('r2')).toBe(0.86);
    const reglin = (await call(`${EXPERIMENT}/runs/run_reglin/metrics`)).body as {
      key: string;
      value: number;
    }[];
    expect(reglin.find((point) => point.key === 'rmse')?.value).toBe(412.7);
  });

  it('a creation without a name → 400; without the resource’s media type → 404 (the router does not find it)', async () => {
    const empty = await call('/projects/prj_conso/experiments', {
      method: 'POST',
      headers: { 'Content-Type': vnd('experiment') },
      body: JSON.stringify({ name: ' ' }),
    });
    expect(empty.status).toBe(400);
    const wrongMedia = await call('/models', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'x' }),
    });
    expect(wrongMedia.status).toBe(404);
  });

  it('deleting an experiment takes its runs with it', async () => {
    expect((await call(EXPERIMENT, { method: 'DELETE' })).status).toBe(202);
    expect((await call(EXPERIMENT)).status).toBe(404);
    expect((await call(`${EXPERIMENT}/runs/run_gbr/metrics`)).status).toBe(404);
  });

  it('a stage change persists: the JSON Patch is applied to metadata', async () => {
    const patched = await call(`${MODEL}/versions/mv_conso_1`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json-patch+json' },
      body: JSON.stringify([{ op: 'replace', path: '/metadata/stage', value: 'Staging' }]),
    });
    expect(patched.status).toBe(200);
    const { body } = await call(`${MODEL}/versions?page=0&size=100`);
    const stages = Object.fromEntries(
      (body as Page).content.map((version) => [version.id, version.metadata?.['stage']]),
    );
    expect(stages).toEqual({ mv_conso_1: 'Staging', mv_conso_2: 'Production' });
  });

  it('a created version appears at the top, with its source run', async () => {
    const created = await call(`${MODEL}/versions`, {
      method: 'POST',
      headers: { 'Content-Type': vnd('modelversion') },
      body: JSON.stringify({ name: '3', metadata: { stage: 'None', run_id: 'run_rf' } }),
    });
    expect(created.status).toBe(201);
    const { body } = await call(`${MODEL}/versions?page=0&size=100`);
    expect((body as Page).content[0]).toMatchObject({ name: '3', metadata: { run_id: 'run_rf' } });
  });

  it('the binary of a version downloads, with its file name', async () => {
    const response = await getResponse(
      mlHandlers(),
      new Request(`${ORIGIN}/api/v1${MODEL}/versions/mv_conso_2`, {
        headers: { Accept: 'application/octet-stream' },
      }),
    );
    expect(response?.headers.get('Content-Type')).toBe('application/octet-stream');
    expect(response?.headers.get('Content-Disposition')).toContain('model.pkl');
  });

  it('a new tenant has no models', async () => {
    const { body } = await call('/models?page=0&size=20', { tenant: 'northern-council' });
    expect((body as Page).content).toEqual([]);
  });
});
