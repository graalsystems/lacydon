// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { engineNames, notebookSnippet, selectStatement, snippet, SNIPPET_KINDS } from './catalog-snippets';

const TABLE = {
  qualified_name: 'iceberg.t_energie_demo.conso_temperature',
  engine: { catalog: 'iceberg', namespace: 't_energie_demo', name: 'conso_temperature' },
};

describe('snippets of a catalog table', () => {
  const names = engineNames(TABLE)!;

  it('a table without an engine reference has no snippet (no invented name)', () => {
    expect(engineNames({ technical_name: 'eco2mix', uri: 's3://energie-demo/raw/eco2mix/' })).toBeUndefined();
    expect(engineNames(undefined)).toBeUndefined();
  });

  it('the Trino name comes from the server, otherwise it is rebuilt and quoted', () => {
    expect(names.qualified).toBe('iceberg.t_energie_demo.conso_temperature');
    expect(engineNames({ engine: { namespace: 't_graal-admin', name: 'Ventes' } })!.qualified).toBe(
      'iceberg."t_graal-admin"."Ventes"',
    );
  });

  it('the prefilled query of the SQL editor', () => {
    expect(selectStatement(names)).toBe('SELECT * FROM iceberg.t_energie_demo.conso_temperature LIMIT 100');
  });

  it('each engine has its snippet, frozen here (the graal module names are centralized)', () => {
    expect(Object.fromEntries(SNIPPET_KINDS.map((kind) => [kind, snippet(kind, names)]))).toEqual({
      trino: 'SELECT * FROM iceberg.t_energie_demo.conso_temperature LIMIT 100;',
      spark: 'df = spark.table("graal.t_energie_demo.conso_temperature")\ndf.show(20)',
      python: 'import graal\n\ndf = graal.read_table("t_energie_demo.conso_temperature")\ndf.head()',
      dask: 'import graal\n\nddf = graal.read_table_dask("t_energie_demo.conso_temperature")\nddf.head()',
      duckdb:
        'import graal\n\ncon = graal.load_table("t_energie_demo.conso_temperature").scan().to_duckdb(table_name="conso_temperature")\n' +
        'con.sql("SELECT * FROM conso_temperature LIMIT 100").show()',
      jdbc:
        'jdbc:trino://<trino-host>:443/iceberg/t_energie_demo?SSL=true\n\n' +
        'SELECT * FROM iceberg.t_energie_demo.conso_temperature LIMIT 100;',
    });
  });

  it('the notebook receives the Python snippet', () => {
    expect(notebookSnippet(names)).toBe(snippet('python', names));
  });
});
