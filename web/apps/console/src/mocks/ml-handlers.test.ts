// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { MOCK_EXPERIMENT_ID, MOCK_MODEL_ID, resetMlDb } from './ml-db';
import { mlHandlers } from './ml-handlers';

/**
 * Le mock ML se comporte comme le contrat le décrit (la validation des FORMES est dans
 * `handlers.contract.test.ts`) : un changement d'étape persiste, une suppression emporte ce qui en
 * dépend, une création sans nom ou sans le bon média type est refusée, un tenant neuf est vide.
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
  if (!response) throw new Error(`aucun handler pour ${path}`);
  const text = await response.text();
  return { status: response.status, body: text ? (JSON.parse(text) as unknown) : undefined };
};

type Page = { content: { id: string; name: string; metadata?: Record<string, unknown> }[] };

describe('mocks ML — comportement', () => {
  beforeEach(() => resetMlDb());

  it('l’expérience de la démo a trois runs, du plus récent au plus ancien', async () => {
    const { body } = await call(`${EXPERIMENT}/runs?page=0&size=100`);
    expect((body as Page).content.map((run) => run.name)).toEqual([
      'random-forest',
      'gradient-boosting',
      'regression-lineaire',
    ]);
  });

  it('les métriques de la graine : gradient-boosting finit à rmse 358,2 et r2 0,86 (la graine de la démo)', async () => {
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

  it('une création sans nom → 400 ; sans le média type de la ressource → 404 (le routeur ne la trouve pas)', async () => {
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

  it('supprimer une expérience emporte ses runs', async () => {
    expect((await call(EXPERIMENT, { method: 'DELETE' })).status).toBe(202);
    expect((await call(EXPERIMENT)).status).toBe(404);
    expect((await call(`${EXPERIMENT}/runs/run_gbr/metrics`)).status).toBe(404);
  });

  it('un changement d’étape persiste : le JSON Patch est appliqué à metadata', async () => {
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

  it('une version créée apparaît en tête, avec son run d’origine', async () => {
    const created = await call(`${MODEL}/versions`, {
      method: 'POST',
      headers: { 'Content-Type': vnd('modelversion') },
      body: JSON.stringify({ name: '3', metadata: { stage: 'None', run_id: 'run_rf' } }),
    });
    expect(created.status).toBe(201);
    const { body } = await call(`${MODEL}/versions?page=0&size=100`);
    expect((body as Page).content[0]).toMatchObject({ name: '3', metadata: { run_id: 'run_rf' } });
  });

  it('le binaire d’une version se télécharge, avec son nom de fichier', async () => {
    const response = await getResponse(
      mlHandlers(),
      new Request(`${ORIGIN}/api/v1${MODEL}/versions/mv_conso_2`, {
        headers: { Accept: 'application/octet-stream' },
      }),
    );
    expect(response?.headers.get('Content-Type')).toBe('application/octet-stream');
    expect(response?.headers.get('Content-Disposition')).toContain('model.pkl');
  });

  it('un tenant neuf n’a aucun modèle', async () => {
    const { body } = await call('/models?page=0&size=20', { tenant: 'collectivite-nord' });
    expect((body as Page).content).toEqual([]);
  });
});
