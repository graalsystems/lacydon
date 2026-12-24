// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { sqoopConnectionOptionsIn, sqoopConnectionProblems } from './sqoop-connection';

/** Same rules as `JobManager#checkOptions` on the graal-api side (turnkey Sqoop, ADR 0071). */
describe('sqoop-connection', () => {
  it('spots --connect and --username, separate and `=` forms, quotes removed', () => {
    expect(sqoopConnectionOptionsIn('import --connect jdbc:postgresql://h/d --username reader')).toEqual([
      '--connect',
      '--username',
    ]);
    expect(sqoopConnectionOptionsIn('import --connect=jdbc:mysql://h/d --table t')).toEqual(['--connect']);
    expect(sqoopConnectionOptionsIn(`import "--username" reader`)).toEqual(['--username']);
    // A word that CONTAINS the option is not the option.
    expect(sqoopConnectionOptionsIn('import --table conso --where "x=\'--connect\'"')).toEqual([]);
    expect(sqoopConnectionOptionsIn('import --connection-param-file p.properties --table t')).toEqual([]);
    expect(sqoopConnectionOptionsIn(undefined)).toEqual([]);
  });

  it('with connection_id: refuses --connect, --username and password_env', () => {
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

  it('without connection_id: --connect required; an empty line is not judged here', () => {
    expect(sqoopConnectionProblems({ command: 'import --table conso' })).toEqual(['missingConnect']);
    expect(sqoopConnectionProblems({ command: 'import --connect jdbc:x --table conso' })).toEqual([]);
    expect(sqoopConnectionProblems({ command: '', connection_id: 'cnx_1', password_env: 'X' })).toEqual([]);
  });
});
