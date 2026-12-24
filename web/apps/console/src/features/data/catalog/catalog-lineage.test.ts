// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { lineageSearchText, lineageTarget } from './catalog-lineage';

const DATASETS = [
  { namespace: 's3://energie-demo', name: 'curated/conso_temperature' },
  { namespace: 's3://energie-demo', name: 'raw/eco2mix' },
  { namespace: 'trino://trino:8080', name: 'iceberg.t_energie_demo.ventes' },
  { namespace: 's3://graal-lake', name: 't_energie_demo/meteo' },
];

describe('the OpenLineage dataset of a catalog table', () => {
  it('the lineage layer declares its namespace', () => {
    expect(
      lineageTarget(
        { technical_name: 'curated/conso_temperature', metadata: { lineage_namespace: 's3://energie-demo' } },
        undefined,
      ),
    ).toEqual({ namespace: 's3://energie-demo', name: 'curated/conso_temperature' });
  });

  it('a file-based table is found by its location', () => {
    expect(
      lineageTarget({ technical_name: 'eco2mix', uri: 's3://energie-demo/raw/eco2mix/' }, DATASETS),
    ).toEqual({ namespace: 's3://energie-demo', name: 'raw/eco2mix' });
  });

  it('an Iceberg table is found by its engine name', () => {
    const table = { technical_name: 'ventes', engine: { namespace: 't_energie_demo', name: 'ventes' } };
    expect(lineageTarget(table, DATASETS)).toEqual({
      namespace: 'trino://trino:8080',
      name: 'iceberg.t_energie_demo.ventes',
    });
    expect(lineageSearchText(table)).toBe('ventes');
    expect(
      lineageTarget(
        { technical_name: 'meteo', engine: { namespace: 't_energie_demo', name: 'meteo' } },
        DATASETS,
      ),
    ).toEqual({ namespace: 's3://graal-lake', name: 't_energie_demo/meteo' });
  });

  it('no match: nothing, no graph with a 404 — never by the bare name', () => {
    expect(lineageTarget({ technical_name: 'unknown' }, DATASETS)).toBeUndefined();
    // `curated/conso_temperature` (S3) is not the Iceberg table `t_energie_demo.conso_temperature`.
    expect(
      lineageTarget(
        {
          technical_name: 'conso_temperature',
          engine: { namespace: 't_energie_demo', name: 'conso_temperature' },
        },
        DATASETS,
      ),
    ).toBeUndefined();
    expect(lineageTarget(undefined, DATASETS)).toBeUndefined();
  });
});
