// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { hrefOf, toRows } from './search-api';

describe('global search (ADR 0043)', () => {
  it('keeps only typed and identified results', () => {
    const rows = toRows([
      { type: 'project', result: { id: 'p1', name: 'Prévisions' } },
      { type: 'secret', result: { id: 's1', name: 'never' } },
      { type: 'job' },
      { type: 'job', result: { id: 'j1', name: 'train', project_id: 'p1' } },
    ]);
    expect(rows.map((row) => `${row.type}:${row.id}`)).toEqual(['project:p1', 'job:j1']);
  });

  it('builds the link of each type, and nothing when a parent is missing', () => {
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
