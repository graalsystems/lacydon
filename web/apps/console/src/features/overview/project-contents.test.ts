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

describe('content of a project — attachment rules', () => {
  it('a graal.systems/project label attaches, another project or no label does not', () => {
    expect(attachedByLabel(PROJECT, { labels: label(PROJECT) })).toBe(true);
    expect(attachedByLabel(PROJECT, { labels: label('prj_meteo') })).toBe(false);
    expect(attachedByLabel(PROJECT, { labels: { domain: 'energie' } })).toBe(false);
    expect(attachedByLabel(PROJECT, {})).toBe(false);
  });

  it('warehouses: by label, or designated by a connection of the project (ADR 0108)', () => {
    const warehouses = [
      { id: 'dwh_label', labels: label(PROJECT) },
      { id: 'dwh_connection' },
      { id: 'dwh_other', labels: label('prj_meteo') },
      { id: 'dwh_free' },
    ];
    const connections = [{ data_warehouse_id: 'dwh_connection' }, { stream_id: 'str_x' }, {}];
    expect(projectWarehouses(PROJECT, warehouses, connections).map((item) => item.id)).toEqual([
      'dwh_label',
      'dwh_connection',
    ]);
  });

  it('streams: by label, or designated by a connection of the project', () => {
    const streams = [{ id: 'str_label', labels: label(PROJECT) }, { id: 'str_x' }, { id: 'str_free' }];
    expect(projectStreams(PROJECT, streams, [{ stream_id: 'str_x' }]).map((item) => item.id)).toEqual([
      'str_label',
      'str_x',
    ]);
  });

  it('workspaces: by project_id only', () => {
    const workspaces = [{ id: 'a', project_id: PROJECT }, { id: 'b', project_id: 'prj_meteo' }, { id: 'c' }];
    expect(projectWorkspaces(PROJECT, workspaces).map((item) => item.id)).toEqual(['a']);
  });

  it('the last run of each job is the most recent, whatever the order received', () => {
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

  it('job types are counted, most frequent first; a job without a type is a Python job', () => {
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

  it('the “recent first” sort puts a missing date last', () => {
    const items = [{ at: '2026-11-01' }, { at: undefined }, { at: '2026-11-03' }];
    expect(items.sort(byRecent((item) => item.at)).map((item) => item.at)).toEqual([
      '2026-11-03',
      '2026-11-01',
      undefined,
    ]);
  });
});
