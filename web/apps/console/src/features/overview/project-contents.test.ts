// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  attachedByLabel,
  byRecent,
  jobTypeCounts,
  lastRunByJob,
  projectStreams,
  projectWarehouses,
  projectWorkspaces,
} from './project-contents';

const PROJECT = 'prj_conso';
const label = (project: string) => ({ 'graal.systems/project': project });

describe('contenu d’un projet — règles de rattachement', () => {
  it('un label graal.systems/project rattache, un autre projet ou aucun label non', () => {
    expect(attachedByLabel(PROJECT, { labels: label(PROJECT) })).toBe(true);
    expect(attachedByLabel(PROJECT, { labels: label('prj_meteo') })).toBe(false);
    expect(attachedByLabel(PROJECT, { labels: { domaine: 'energie' } })).toBe(false);
    expect(attachedByLabel(PROJECT, {})).toBe(false);
  });

  it('entrepôts : par label, ou désignés par une connexion du projet (ADR 0108)', () => {
    const warehouses = [
      { id: 'dwh_label', labels: label(PROJECT) },
      { id: 'dwh_connexion' },
      { id: 'dwh_autre', labels: label('prj_meteo') },
      { id: 'dwh_libre' },
    ];
    const connections = [{ data_warehouse_id: 'dwh_connexion' }, { stream_id: 'str_x' }, {}];
    expect(projectWarehouses(PROJECT, warehouses, connections).map((item) => item.id)).toEqual([
      'dwh_label',
      'dwh_connexion',
    ]);
  });

  it('flux : par label, ou désignés par une connexion du projet', () => {
    const streams = [{ id: 'str_label', labels: label(PROJECT) }, { id: 'str_x' }, { id: 'str_libre' }];
    expect(projectStreams(PROJECT, streams, [{ stream_id: 'str_x' }]).map((item) => item.id)).toEqual([
      'str_label',
      'str_x',
    ]);
  });

  it('espaces de travail : par project_id seulement', () => {
    const workspaces = [{ id: 'a', project_id: PROJECT }, { id: 'b', project_id: 'prj_meteo' }, { id: 'c' }];
    expect(projectWorkspaces(PROJECT, workspaces).map((item) => item.id)).toEqual(['a']);
  });

  it('le dernier run de chaque job est le plus récent, quel que soit l’ordre reçu', () => {
    const latest = lastRunByJob([
      { id: 'r1', job_id: 'job_a', created: '2026-11-01T10:00:00Z', status: 'failed' },
      { id: 'r3', job_id: 'job_a', created: '2026-11-03T10:00:00Z', status: 'succeeded' },
      { id: 'r2', job_id: 'job_a', created: '2026-11-02T10:00:00Z', status: 'running' },
      { id: 'r4', job_id: 'job_b', created: '2026-10-01T10:00:00Z', status: 'queued' },
      { id: 'r5', created: '2026-11-05T10:00:00Z' },
    ]);
    expect(latest.get('job_a')?.id).toBe('r3');
    expect(latest.get('job_b')?.id).toBe('r4');
    expect(latest.size).toBe(2);
  });

  it('les types de job sont comptés, le plus fréquent d’abord ; un job sans type est un job Python', () => {
    expect(
      jobTypeCounts([
        { options: { type: 'spark' } },
        { options: { type: 'python' } },
        { options: { type: 'spark' } },
        {},
        { options: { type: 'dbt' } },
      ]),
    ).toEqual([
      ['python', 2],
      ['spark', 2],
      ['dbt', 1],
    ]);
  });

  it('le tri « récent d’abord » range une date absente en dernier', () => {
    const items = [{ at: '2026-11-01' }, { at: undefined }, { at: '2026-11-03' }];
    expect(items.sort(byRecent((item) => item.at)).map((item) => item.at)).toEqual([
      '2026-11-03',
      '2026-11-01',
      undefined,
    ]);
  });
});
