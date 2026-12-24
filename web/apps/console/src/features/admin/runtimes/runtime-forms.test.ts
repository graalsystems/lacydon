// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  IMAGE_NAME,
  parseDependencies,
  runtimeDefaults,
  runtimeSchema,
  toRuntimePayload,
  toVersionPayload,
  versionDefaults,
  versionSchema,
} from './runtime-forms';

describe('runtime', () => {
  const schema = runtimeSchema(t);

  it('technical name: lowercase letters and digits separated by . _ -', () => {
    for (const valid of ['python', 'spark-py', 'python3.11', 'lowcode_v2'])
      expect(IMAGE_NAME.test(valid), valid).toBe(true);
    for (const invalid of ['Python', 'spark py', '-python', 'python-', 'a..b'])
      expect(IMAGE_NAME.test(invalid), invalid).toBe(false);
  });

  it('name, technical name, base and project required (ADR 0097: no Dockerfile)', () => {
    expect(issues(schema.safeParse({ ...runtimeDefaults(), base: '' }))).toEqual({
      name: 'required',
      technicalName: 'required',
      base: 'required',
      projectId: 'required',
    });
    const valid = { ...runtimeDefaults('p-1'), name: 'Pandas 2', technicalName: 'pandas-2' };
    expect(schema.safeParse(valid).success).toBe(true);
    expect(issues(schema.safeParse({ ...valid, technicalName: 'Pandas 2' }))).toEqual({
      technicalName: 'admin.runtimes.errors.imageName',
    });
  });

  it('the `Runtime` body: base and project, never a Dockerfile', () => {
    expect(
      toRuntimePayload({
        ...runtimeDefaults('p-1'),
        name: ' Pandas 2 ',
        technicalName: 'pandas-2',
        dockerfile: 'FROM x',
      }),
    ).toEqual({ name: 'Pandas 2', technical_name: 'pandas-2', base: 'python', project_id: 'p-1' });
  });

  it('labels: sent if present, omitted otherwise; invalid key refused', () => {
    const valid = { ...runtimeDefaults('p-1'), name: 'Pandas 2', technicalName: 'pandas-2' };
    expect(toRuntimePayload({ ...valid, labels: { team: 'data' } })).toMatchObject({
      labels: { team: 'data' },
    });
    expect(toRuntimePayload(valid)).not.toHaveProperty('labels');
    expect(issues(schema.safeParse({ ...valid, labels: { '/x': 'y' } }))).toEqual({
      labels: 'invalidLabels',
    });
  });
});

describe('version', () => {
  const schema = versionSchema(t);

  it('one line per pinned package; comments and empty lines ignored', () => {
    expect(
      parseDependencies('pandas==2.2.3\n\n# arrow\n pyarrow == 17.0.0 \napache-beam[gcp]==2.60.0'),
    ).toEqual([
      { reference: 'pandas', version: '2.2.3' },
      { reference: 'pyarrow', version: '17.0.0' },
      { reference: 'apache-beam[gcp]', version: '2.60.0' },
    ]);
  });

  it('refuses a range, an option, a URL, a duplicate, an empty list', () => {
    for (const invalid of [
      '',
      'pandas>=2',
      'pandas',
      '--index-url https://evil/simple',
      'git+https://x/y==1',
      'pandas==2.2.3==1',
      'pandas==latest',
      'Typing_Extensions==4.12.2\ntyping-extensions==4.12.2',
    ])
      expect(parseDependencies(invalid), invalid).toBeUndefined();
  });

  it('the `RuntimeVersion` schema and body: dependencies sent as objects', () => {
    expect(issues(schema.safeParse(versionDefaults()))).toEqual({
      name: 'required',
      technicalName: 'required',
      dependencies: 'required',
    });
    const values = {
      ...versionDefaults(),
      name: '1.0',
      technicalName: 'v1',
      dependencies: 'tabulate==0.9.0',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(issues(schema.safeParse({ ...values, dependencies: 'tabulate>=0.9' }))).toEqual({
      dependencies: 'admin.runtimes.errors.dependencies',
    });
    expect(toVersionPayload(values)).toEqual({
      name: '1.0',
      technical_name: 'v1',
      dependencies: [{ reference: 'tabulate', version: '0.9.0' }],
    });
  });
});
