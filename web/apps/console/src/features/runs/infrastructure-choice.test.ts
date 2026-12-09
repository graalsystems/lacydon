// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  decideInfrastructure,
  infrastructureChoiceSchema,
  usableInfrastructures,
} from './infrastructure-choice';

const graalRun = { id: 'inf_graal_run', name: 'graal-run', type: 'kubernetes', location: 'fr-par' };
const gpu = { id: 'inf_gpu', name: 'graal-run-gpu', type: 'kubernetes' };

describe('choix de l’infrastructure d’un run', () => {
  it('une seule infrastructure utilisable est implicite : aucun dialogue', () => {
    expect(decideInfrastructure([graalRun])).toEqual({ kind: 'implicit', infrastructureId: 'inf_graal_run' });
  });

  it('plusieurs infrastructures : l’utilisateur choisit, dans l’ordre du serveur', () => {
    const decision = decideInfrastructure([graalRun, gpu]);
    expect(decision.kind).toBe('choose');
    expect(decision.kind === 'choose' && decision.options.map((option) => option.id)).toEqual([
      'inf_graal_run',
      'inf_gpu',
    ]);
  });

  it('aucune infrastructure : le lancement est refusé AVANT la requête (sinon 400 MISSING_PARAMETER)', () => {
    expect(decideInfrastructure([])).toEqual({ kind: 'none' });
    expect(decideInfrastructure(undefined)).toEqual({ kind: 'none' });
  });

  it('une infrastructure verrouillée ou sans id n’est jamais proposée', () => {
    expect(decideInfrastructure([{ ...gpu, locked: true }, graalRun, { name: 'sans-id' }])).toEqual({
      kind: 'implicit',
      infrastructureId: 'inf_graal_run',
    });
  });

  it('le libellé retombe sur l’id, le détail assemble type et région', () => {
    expect(usableInfrastructures([{ id: 'inf_x' }, graalRun])).toEqual([
      { id: 'inf_x', name: 'inf_x', detail: '' },
      { id: 'inf_graal_run', name: 'graal-run', detail: 'kubernetes · fr-par' },
    ]);
  });

  it('le schéma du dialogue n’accepte qu’une infrastructure proposée', () => {
    const schema = infrastructureChoiceSchema(usableInfrastructures([graalRun, gpu]));
    expect(schema.safeParse({ infrastructureId: 'inf_gpu' }).success).toBe(true);
    expect(schema.safeParse({ infrastructureId: 'inf_inconnue' }).success).toBe(false);
    expect(schema.safeParse({ infrastructureId: '' }).success).toBe(false);
    expect(schema.safeParse({}).success).toBe(false);
  });
});
