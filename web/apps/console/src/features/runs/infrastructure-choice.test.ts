// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  decideInfrastructure,
  infrastructureChoiceSchema,
  usableInfrastructures,
} from './infrastructure-choice';

const graalRun = { id: 'inf_graal_run', name: 'graal-run', type: 'kubernetes', location: 'fr-par' };
const gpu = { id: 'inf_gpu', name: 'graal-run-gpu', type: 'kubernetes' };

describe('choosing the infrastructure of a run', () => {
  it('a single usable infrastructure is implicit: no dialog', () => {
    expect(decideInfrastructure([graalRun])).toEqual({ kind: 'implicit', infrastructureId: 'inf_graal_run' });
  });

  it('several infrastructures: the user chooses, in the server order', () => {
    const decision = decideInfrastructure([graalRun, gpu]);
    expect(decision.kind).toBe('choose');
    expect(decision.kind === 'choose' && decision.options.map((option) => option.id)).toEqual([
      'inf_graal_run',
      'inf_gpu',
    ]);
  });

  it('no infrastructure: the start is refused BEFORE the request (otherwise 400 MISSING_PARAMETER)', () => {
    expect(decideInfrastructure([])).toEqual({ kind: 'none' });
    expect(decideInfrastructure(undefined)).toEqual({ kind: 'none' });
  });

  it('a locked infrastructure or one without an id is never offered', () => {
    expect(decideInfrastructure([{ ...gpu, locked: true }, graalRun, { name: 'no-id' }])).toEqual({
      kind: 'implicit',
      infrastructureId: 'inf_graal_run',
    });
  });

  it('the label falls back to the id, the detail assembles type and region', () => {
    expect(usableInfrastructures([{ id: 'inf_x' }, graalRun])).toEqual([
      { id: 'inf_x', name: 'inf_x', detail: '' },
      { id: 'inf_graal_run', name: 'graal-run', detail: 'kubernetes · fr-par' },
    ]);
  });

  it('the dialog schema only accepts an offered infrastructure', () => {
    const schema = infrastructureChoiceSchema(usableInfrastructures([graalRun, gpu]));
    expect(schema.safeParse({ infrastructureId: 'inf_gpu' }).success).toBe(true);
    expect(schema.safeParse({ infrastructureId: 'inf_unknown' }).success).toBe(false);
    expect(schema.safeParse({ infrastructureId: '' }).success).toBe(false);
    expect(schema.safeParse({}).success).toBe(false);
  });
});
