// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { otherLabels, projectsOf, secretDestinations, secretProject, usageIndex } from './secret-usage';

describe('attaching a secret', () => {
  it('the project comes from the graal.systems/project label; empty or absent, none', () => {
    expect(secretProject({ labels: { 'graal.systems/project': 'prj_conso' } })).toBe('prj_conso');
    expect(secretProject({ labels: { 'graal.systems/project': '  ' } })).toBeUndefined();
    expect(secretProject({ labels: { domain: 'energie' } })).toBeUndefined();
    expect(secretProject({})).toBeUndefined();
  });

  it('the destinations are lowcode-host then lowcode-api-host, without duplicates', () => {
    expect(
      secretDestinations({
        labels: { 'lowcode-host': 'auth.example.com:443', 'lowcode-api-host': 'api.example.com:443' },
      }),
    ).toEqual(['auth.example.com:443', 'api.example.com:443']);
    expect(secretDestinations({ labels: { 'lowcode-host': 'h:1', 'lowcode-api-host': 'h:1' } })).toEqual([
      'h:1',
    ]);
    expect(secretDestinations({ labels: { bucket: 'bkt' } })).toEqual([]);
  });

  it('raw labels do not repeat project and destination', () => {
    expect(otherLabels({ 'graal.systems/project': 'prj', 'lowcode-host': 'h:1', domain: 'energie' })).toEqual(
      { domain: 'energie' },
    );
    expect(otherLabels({ 'graal.systems/project': 'prj' })).toBeUndefined();
    expect(otherLabels(undefined)).toBeUndefined();
  });

  it('a project named by several secrets is read only once', () => {
    expect(
      projectsOf([
        { labels: { 'graal.systems/project': 'prj_b' } },
        { labels: { 'graal.systems/project': 'prj_a' } },
        { labels: { 'graal.systems/project': 'prj_b' } },
        {},
      ]),
    ).toEqual(['prj_a', 'prj_b']);
  });

  it('“used by”: the jobs whose `secrets` contains the id, the connections whose `secret_id` targets it', () => {
    const index = usageIndex(
      [
        { id: 'job_a', name: 'a', secrets: ['sec_1', 'sec_2', 'sec_1'] },
        { id: 'job_b', name: 'b', secrets: ['sec_2'] },
        { id: 'job_c', name: 'c' },
      ],
      [
        { id: 'cnx_1', name: 'pg', secret_id: 'sec_2' },
        { id: 'cnx_2', name: 's3' },
      ],
    );
    expect(index.get('sec_1')?.jobs.map((job) => job.id)).toEqual(['job_a']);
    expect(index.get('sec_2')?.jobs.map((job) => job.id)).toEqual(['job_a', 'job_b']);
    expect(index.get('sec_2')?.connections.map((connection) => connection.id)).toEqual(['cnx_1']);
    expect(index.has('sec_3')).toBe(false);
  });
});
