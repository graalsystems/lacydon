// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { C360_CONNECTIONS, C360_JOBS, C360_STEPS } from './c360-fixture.test-data';
import {
  commonNamePrefix,
  ioRowsOf,
  pairLabel,
  rowLabels,
  shortConnectionName,
  stepUses,
  visiblePills,
  workflowIo,
} from './step-io';
import { toDefinition, type EditorStep } from './workflow-graph';

describe('entrées et sorties des cartes (pastilles)', () => {
  const io = workflowIo(C360_STEPS, C360_JOBS, C360_CONNECTIONS);

  it('chaque extraction lit SA source et écrit la base de dlt ; la transformation lit la base de dbt', () => {
    const boond = io.byStep.get('step-1')!;
    expect(boond.sources.map((pill) => pill.connectionId)).toEqual(['cnx_boond']);
    expect(boond.destinations).toEqual([
      {
        connectionId: 'cnx_base_dlt',
        role: 'destination',
        prefixes: ['DESTINATION__POSTGRES'],
        name: 'c360-base-dlt',
        type: 'postgresql',
      },
    ]);
    expect(io.byStep.get('step-10')!.sources.map((pill) => pill.name)).toEqual(['c360-base']);
    // Condition et politiques : aucune liaison, aucune rangée.
    expect(io.byStep.has('step-9')).toBe(false);
    expect(ioRowsOf(io.byStep.get('step-11'))).toBe(0);
    expect(ioRowsOf(boond)).toBe(2);
    expect(ioRowsOf(io.byStep.get('step-10'))).toBe(1);
  });

  it('le panneau « Données » : une ligne par connexion, ses lecteurs et ses écrivains', () => {
    const byId = new Map(io.connections.map((item) => [item.connectionId, item]));
    expect(io.connections).toHaveLength(9);
    expect(byId.get('cnx_base_dlt')).toMatchObject({
      readers: [],
      writers: C360_STEPS.slice(0, 8).map((s) => s.id),
    });
    expect(byId.get('cnx_boond')).toMatchObject({ readers: ['step-1', 'step-8'], writers: [] });
    expect(byId.get('cnx_base')).toMatchObject({ readers: ['step-10'], writers: [] });
    expect(io.commonPrefix).toBe('c360-');
    // La mise en évidence suit la même connexion d'une carte à l'autre.
    const users = C360_STEPS.filter((step) => stepUses(io.byStep.get(step.id), 'cnx_boond')).map(
      (step) => step.task.name,
    );
    expect(users).toEqual(['extract-boondmanager', 'extract-contrats']);
  });

  it('au plus deux pastilles par rangée, puis « +N »', () => {
    expect(visiblePills(['a'])).toEqual({ shown: ['a'], more: [] });
    expect(visiblePills(['a', 'b'])).toEqual({ shown: ['a', 'b'], more: [] });
    expect(visiblePills(['a', 'b', 'c'])).toEqual({ shown: ['a', 'b'], more: ['c'] });
    expect(visiblePills(['a', 'b', 'c', 'd', 'e']).more).toHaveLength(3);
  });

  it('une même connexion liée deux fois par un job : UNE pastille, ses deux préfixes', () => {
    const steps: EditorStep[] = [{ id: 's-1', task: { name: 'x', type: 'job', ref: 'job_x' } }];
    const jobs = [
      {
        id: 'job_x',
        options: {
          connection_bindings: [
            { connection_id: 'cnx_a', role: 'source', prefix: 'A' },
            { connection_id: 'cnx_a', role: 'source', prefix: 'A2' },
            { connection_id: 'cnx_b', role: 'source', prefix: 'B' },
            { connection_id: 'cnx_c', role: 'source', prefix: 'C' },
          ],
        },
      },
    ];
    const result = workflowIo(steps, jobs);
    const sources = result.byStep.get('s-1')!.sources;
    expect(sources.map((pill) => pill.prefixes)).toEqual([['A', 'A2'], ['B'], ['C']]);
    expect(visiblePills(sources).more.map((pill) => pill.connectionId)).toEqual(['cnx_c']);
    // Noms inconnus (liste des connexions non chargée) : pas de nom, la carte montre l'identifiant court.
    expect(sources[0]!.name).toBeUndefined();
  });

  it('une étape script qui porte ses liaisons les montre ; la définition n’en gagne aucune', () => {
    const steps: EditorStep[] = [
      {
        id: 's-1',
        task: {
          name: 'sql',
          type: 'script',
          script: 'select 1',
          connection_bindings: [{ connection_id: 'cnx_a', role: 'destination', prefix: 'OUT' }],
        },
      },
      { id: 's-2', task: { name: 'run', type: 'job', ref: 'job_inconnu' } },
    ];
    const result = workflowIo(steps, []);
    expect(result.byStep.get('s-1')!.destinations.map((pill) => pill.connectionId)).toEqual(['cnx_a']);
    expect(result.byStep.has('s-2')).toBe(false);
    expect(JSON.stringify(toDefinition({ name: 'w' }, C360_STEPS))).not.toMatch(/cnx_|connection_bindings/u);
  });
});

describe('nom court d’une connexion', () => {
  it.each([
    ['c360-ui-boondmanager-com', 'boondmanager'],
    ['c360-app-pennylane-com-france', 'pennylane-france'],
    ['c360-login-microsoftonline-com', 'microsoftonline'],
    ['c360-analyticsdata-googleapis-com', 'googleapis'],
    ['c360-api-webflow-com', 'webflow'],
    ['c360-base-dlt', 'base-dlt'],
    ['c360-iris', 'iris'],
    ['pg-conso', 'pg-conso'],
  ])('%s → %s', (name, short) => {
    expect(shortConnectionName(name, 'c360-')).toBe(short);
  });

  it.each([
    ['pennylanemock-lyon', 'penny…lyon'],
    ['pennylanemock-paris', 'penn…paris'],
    ['pennylane-france', 'pen…france'],
    ['boondmock', 'boondmock'],
    ['microsoftonline', 'micro…line'],
  ])('deux pastilles sur une rangée : %s → %s (coupé au milieu)', (label, expected) => {
    expect(pairLabel(label)).toBe(expected);
    expect(pairLabel(label).length).toBeLessThanOrEqual(10);
  });

  it('une rangée garde ses libellés s’ils tiennent ensemble, sinon coupe au milieu', () => {
    expect(rowLabels(['referentiel-pg', 'iris'])).toEqual(['referentiel-pg', 'iris']);
    expect(rowLabels(['pennylanemock-lyon', 'pennylanemock-paris'])).toEqual(['penny…lyon', 'penn…paris']);
    expect(rowLabels(['pennylanemock-lyon'])).toEqual(['pennylanemock-lyon']);
    expect(rowLabels(['boondmanager', 'pennylanemock-lyon'])).toEqual(['boond…ager', 'penny…lyon']);
  });

  it('le préfixe commun est retiré seulement s’il est partagé et laisse un nom', () => {
    expect(commonNamePrefix(['c360-a', 'c360-base'])).toBe('c360-');
    expect(commonNamePrefix(['pg-conso'])).toBe('');
    expect(commonNamePrefix(['pg-conso', 'referentiel-pg'])).toBe('');
    expect(commonNamePrefix(['c360-', 'c360-base'])).toBe('');
  });
});
