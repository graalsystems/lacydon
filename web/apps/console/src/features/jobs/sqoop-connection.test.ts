// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { sqoopConnectionOptionsIn, sqoopConnectionProblems } from './sqoop-connection';

/** Mêmes règles que `JobManager#checkOptions` côté graal-api (Sqoop clé en main, ADR 0071). */
describe('sqoop-connection', () => {
  it('repère --connect et --username, formes séparée et `=`, guillemets retirés', () => {
    expect(sqoopConnectionOptionsIn('import --connect jdbc:postgresql://h/d --username lecteur')).toEqual([
      '--connect',
      '--username',
    ]);
    expect(sqoopConnectionOptionsIn('import --connect=jdbc:mysql://h/d --table t')).toEqual(['--connect']);
    expect(sqoopConnectionOptionsIn(`import "--username" lecteur`)).toEqual(['--username']);
    // Un mot qui CONTIENT l'option n'est pas l'option.
    expect(sqoopConnectionOptionsIn('import --table conso --where "x=\'--connect\'"')).toEqual([]);
    expect(sqoopConnectionOptionsIn('import --connection-param-file p.properties --table t')).toEqual([]);
    expect(sqoopConnectionOptionsIn(undefined)).toEqual([]);
  });

  it('avec connection_id : refuse --connect, --username et password_env', () => {
    const base = { command: 'import --table conso --target-dir s3a://b/sqoop/conso', connection_id: 'cnx_1' };
    expect(sqoopConnectionProblems(base)).toEqual([]);
    expect(sqoopConnectionProblems({ ...base, command: `${base.command} --connect jdbc:x` })).toEqual([
      'lineHasConnection',
    ]);
    expect(sqoopConnectionProblems({ ...base, password_env: 'PG_PASSWORD' })).toEqual([
      'passwordEnvWithConnection',
    ]);
    expect(sqoopConnectionProblems({ ...base, password_env: '  ' })).toEqual([]);
  });

  it('sans connection_id : --connect requis ; une ligne vide n’est pas jugée ici', () => {
    expect(sqoopConnectionProblems({ command: 'import --table conso' })).toEqual(['missingConnect']);
    expect(sqoopConnectionProblems({ command: 'import --connect jdbc:x --table conso' })).toEqual([]);
    expect(sqoopConnectionProblems({ command: '', connection_id: 'cnx_1', password_env: 'X' })).toEqual([]);
  });
});
