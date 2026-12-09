// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { otherLabels, projectsOf, secretDestinations, secretProject, usageIndex } from './secret-usage';

describe('rattachement d’un secret', () => {
  it('le projet vient du label graal.systems/project ; vide ou absent, aucun', () => {
    expect(secretProject({ labels: { 'graal.systems/project': 'prj_conso' } })).toBe('prj_conso');
    expect(secretProject({ labels: { 'graal.systems/project': '  ' } })).toBeUndefined();
    expect(secretProject({ labels: { domaine: 'energie' } })).toBeUndefined();
    expect(secretProject({})).toBeUndefined();
  });

  it('les destinations sont lowcode-host puis lowcode-api-host, sans doublon', () => {
    expect(
      secretDestinations({
        labels: { 'lowcode-host': 'auth.exemple.fr:443', 'lowcode-api-host': 'api.exemple.fr:443' },
      }),
    ).toEqual(['auth.exemple.fr:443', 'api.exemple.fr:443']);
    expect(secretDestinations({ labels: { 'lowcode-host': 'h:1', 'lowcode-api-host': 'h:1' } })).toEqual([
      'h:1',
    ]);
    expect(secretDestinations({ labels: { bucket: 'bkt' } })).toEqual([]);
  });

  it('les étiquettes brutes ne répètent pas projet et destination', () => {
    expect(
      otherLabels({ 'graal.systems/project': 'prj', 'lowcode-host': 'h:1', domaine: 'energie' }),
    ).toEqual({ domaine: 'energie' });
    expect(otherLabels({ 'graal.systems/project': 'prj' })).toBeUndefined();
    expect(otherLabels(undefined)).toBeUndefined();
  });

  it('un projet nommé par plusieurs secrets n’est lu qu’une fois', () => {
    expect(
      projectsOf([
        { labels: { 'graal.systems/project': 'prj_b' } },
        { labels: { 'graal.systems/project': 'prj_a' } },
        { labels: { 'graal.systems/project': 'prj_b' } },
        {},
      ]),
    ).toEqual(['prj_a', 'prj_b']);
  });

  it('« utilisé par » : les jobs dont `secrets` contient l’id, les connexions dont `secret_id` le vise', () => {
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
