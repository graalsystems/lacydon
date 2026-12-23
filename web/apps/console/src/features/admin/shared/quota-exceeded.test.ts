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
 * F8.12: creating or starting a workspace beyond a resource quota → 400
 * QUOTA_EXCEEDED. The console reads from it the key, the ceiling, the usage and the request, and states it
 * translated.
 */
const t = i18n.getFixedT('fr');
const RESOURCE =
  'Operation results in exceeding quota runs.cpu.max (vCPU). Maximum allowed: 12, Current in use: 6, Additional requested: 8.';

const refusal = (message: string) => new ApiError(400, { code: 'QUOTA_EXCEEDED', message });

describe('quota refusal — reading the backend message', () => {
  it('resource quota: key, unit, cap, usage, request', () => {
    expect(parseQuotaExceeded(refusal(RESOURCE))).toEqual({
      key: 'runs.cpu.max',
      unit: 'vCPU',
      max: '12',
      current: '6',
      requested: '8',
    });
  });

  it('count quota (historical form) and unknown message that names a key', () => {
    expect(
      parseQuotaExceeded(
        refusal(
          'Operation results in exceeding quota limits of workspaces.\n   Maximum allowed: 5, Current in use: 5, Additional requested: 1.\n   Please delete',
        ),
      ),
    ).toMatchObject({ key: 'workspaces', max: '5', current: '5', requested: '1' });
    expect(parseQuotaExceeded(refusal('job.memory.max refused'))).toMatchObject({ key: 'job.memory.max' });
  });

  it('what is not a quota refusal is not one', () => {
    expect(
      parseQuotaExceeded(new ApiError(400, { code: 'WORKSPACE_INVALID', message: RESOURCE })),
    ).toBeUndefined();
    expect(parseQuotaExceeded(new Error('x'))).toBeUndefined();
  });

  it('the translated sentence names the quota (label AND key) and the values', () => {
    const text = quotaExceededText(t, parseQuotaExceeded(refusal(RESOURCE))!);
    expect(text).toContain('runs.cpu.max');
    expect(text).toContain('vCPU en cours dans l’organisation');
    expect(text).toContain('12 vCPU');
    expect(text).toContain('6 vCPU');
    expect(text).toContain('8 vCPU');
  });

  it('withQuotaReason: the form banner (errorDetail) shows the translated sentence', () => {
    const wrapped = withQuotaReason(t, refusal(RESOURCE));
    expect(wrapped).toBeInstanceOf(ApiError);
    expect((wrapped as ApiError).code).toBe('QUOTA_EXCEEDED');
    expect(errorDetail(wrapped)).toContain('Quota dépassé');
    const other = new ApiError(404, { code: 'X' });
    expect(withQuotaReason(t, other)).toBe(other);
  });
});

describe('quota refusal: mock (ResourceQuotaRules)', () => {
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
    name: 'trial',
    type: 'jupyter',
    instance_type: instanceType,
    infrastructure_id: 'inf_graal_run',
  });

  it('an E8 beyond runs.cpu.max, a GPU beyond job.memory.max; a D2 passes', async () => {
    const e8 = await call('/workspaces', workspace('Standard_Memory_E8_v1'));
    expect(e8.status).toBe(400);
    expect(e8.body).toMatchObject({ code: 'QUOTA_EXCEEDED' });
    expect(parseQuotaExceeded(new ApiError(400, e8.body))?.key).toBe('runs.cpu.max');
    const gpu = await call('/workspaces', workspace('Standard_GPU_N8_v1'));
    expect(parseQuotaExceeded(new ApiError(400, gpu.body))?.key).toBe('job.memory.max');
    expect((await call('/workspaces', workspace('Standard_Development_D2_v1'))).status).toBe(201);
  });

  it('starting a stopped workspace beyond the sum is refused; below, 202', async () => {
    expect((await call('/workspaces/wks-vscode-pipelines/start')).status).toBe(202);
    // 6 + 2 = 8 vCPU running: one more D4 passes (12), an E8 would not.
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
