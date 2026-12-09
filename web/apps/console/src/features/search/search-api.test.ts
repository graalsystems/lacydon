// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { hrefOf, toRows } from './search-api';

describe('recherche globale (ADR 0043)', () => {
  it('ne garde que les résultats typés et identifiés', () => {
    const rows = toRows([
      { type: 'project', result: { id: 'p1', name: 'Prévisions' } },
      { type: 'secret', result: { id: 's1', name: 'jamais' } },
      { type: 'job' },
      { type: 'job', result: { id: 'j1', name: 'train', project_id: 'p1' } },
    ]);
    expect(rows.map((row) => `${row.type}:${row.id}`)).toEqual(['project:p1', 'job:j1']);
  });

  it('construit le lien de chaque type, et rien quand il manque un parent', () => {
    expect(hrefOf('acme', { type: 'job', id: 'j1', project_id: 'p1' })).toBe('/acme/projects/p1/jobs/j1');
    expect(hrefOf('acme', { type: 'job', id: 'j1' })).toBeUndefined();
    expect(hrefOf('acme', { type: 'table', id: 't', layer_id: 'l', database_id: 'd' })).toBe(
      '/acme/catalog/l/d/t',
    );
    expect(hrefOf('acme', { type: 'infrastructure', id: 'i/1' })).toBe(
      '/acme/resources/infrastructures/i%2F1',
    );
    expect(hrefOf('acme', { type: 'endpoint', id: 'e', project_id: 'p' })).toBe(
      '/acme/projects/p/endpoints/e',
    );
  });
});
