// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { errorDetail } from '@/components/patterns';
import { resetWorkloadsDb } from '@/mocks/workloads-db';
import { workloadsHandlers } from '@/mocks/workloads-handlers';
import { parseQuotaExceeded, quotaExceededText, withQuotaReason } from './quota-exceeded';

/**
 * F8.12 : créer ou démarrer un espace de travail au-delà d'un quota de ressources → 400
 * QUOTA_EXCEEDED. La console en lit la clé, le plafond, l'usage et la demande, et le dit traduit.
 */
const t = i18n.getFixedT('fr');
const RESOURCE =
  'Operation results in exceeding quota runs.cpu.max (vCPU). Maximum allowed: 12, Current in use: 6, Additional requested: 8.';

const refusal = (message: string) => new ApiError(400, { code: 'QUOTA_EXCEEDED', message });

describe('refus de quota — lecture du message du backend', () => {
  it('quota de ressources : clé, unité, plafond, usage, demande', () => {
    expect(parseQuotaExceeded(refusal(RESOURCE))).toEqual({
      key: 'runs.cpu.max',
      unit: 'vCPU',
      max: '12',
      current: '6',
      requested: '8',
    });
  });

  it('quota de nombre (forme historique) et message inconnu qui nomme une clé', () => {
    expect(
      parseQuotaExceeded(
        refusal(
          'Operation results in exceeding quota limits of workspaces.\n   Maximum allowed: 5, Current in use: 5, Additional requested: 1.\n   Please delete',
        ),
      ),
    ).toMatchObject({ key: 'workspaces', max: '5', current: '5', requested: '1' });
    expect(parseQuotaExceeded(refusal('job.memory.max refused'))).toMatchObject({ key: 'job.memory.max' });
  });

  it('ce qui n’est pas un refus de quota n’en est pas un', () => {
    expect(
      parseQuotaExceeded(new ApiError(400, { code: 'WORKSPACE_INVALID', message: RESOURCE })),
    ).toBeUndefined();
    expect(parseQuotaExceeded(new Error('x'))).toBeUndefined();
  });

  it('la phrase traduite nomme le quota (libellé ET clé) et les valeurs', () => {
    const text = quotaExceededText(t, parseQuotaExceeded(refusal(RESOURCE))!);
    expect(text).toContain('runs.cpu.max');
    expect(text).toContain('vCPU en cours dans l’organisation');
    expect(text).toContain('12 vCPU');
    expect(text).toContain('6 vCPU');
    expect(text).toContain('8 vCPU');
  });

  it('withQuotaReason : le bandeau du formulaire (errorDetail) montre la phrase traduite', () => {
    const wrapped = withQuotaReason(t, refusal(RESOURCE));
    expect(wrapped).toBeInstanceOf(ApiError);
    expect((wrapped as ApiError).code).toBe('QUOTA_EXCEEDED');
    expect(errorDetail(wrapped)).toContain('Quota dépassé');
    const other = new ApiError(404, { code: 'X' });
    expect(withQuotaReason(t, other)).toBe(other);
  });
});

describe('refus de quota — mock (ResourceQuotaRules)', () => {
  beforeEach(() => resetWorkloadsDb());
  const call = async (path: string, body?: unknown) => {
    const response = await getResponse(
      workloadsHandlers(),
      new Request(`http://localhost:3000/api/v1${path}`, {
        method: 'POST',
        headers: {
          'X-Tenant': 'energie-demo',
          'Content-Type': 'application/vnd.graal.systems.v1.workspace+json',
        },
        ...(body ? { body: JSON.stringify(body) } : {}),
      }),
    );
    return { status: response!.status, body: response!.status === 202 ? undefined : await response!.json() };
  };
  const workspace = (instanceType: string) => ({
    name: 'essai',
    type: 'jupyter',
    instance_type: instanceType,
    infrastructure_id: 'inf_graal_run',
  });

  it('un E8 au-delà de runs.cpu.max, un GPU au-delà de job.memory.max ; un D2 passe', async () => {
    const e8 = await call('/workspaces', workspace('Standard_Memory_E8_v1'));
    expect(e8.status).toBe(400);
    expect(e8.body).toMatchObject({ code: 'QUOTA_EXCEEDED' });
    expect(parseQuotaExceeded(new ApiError(400, e8.body))?.key).toBe('runs.cpu.max');
    const gpu = await call('/workspaces', workspace('Standard_GPU_N8_v1'));
    expect(parseQuotaExceeded(new ApiError(400, gpu.body))?.key).toBe('job.memory.max');
    expect((await call('/workspaces', workspace('Standard_Development_D2_v1'))).status).toBe(201);
  });

  it('démarrer un espace arrêté au-delà de la somme est refusé ; en dessous, 202', async () => {
    expect((await call('/workspaces/wks-vscode-pipelines/start')).status).toBe(202);
    // 6 + 2 = 8 vCPU en marche : un D4 de plus passe (12), un E8 ne passerait pas.
    expect((await call('/workspaces', workspace('Standard_General_D4_v1'))).status).toBe(201);
    const refused = await call('/workspaces', workspace('Standard_Development_D2_v1'));
    expect(refused.status).toBe(400);
    expect(parseQuotaExceeded(new ApiError(400, refused.body))).toMatchObject({
      key: 'runs.cpu.max',
      current: '12',
      requested: '2',
    });
  });
});
