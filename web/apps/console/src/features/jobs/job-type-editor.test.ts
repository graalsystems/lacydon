// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { en } from '@/i18n/locales/en';
import { fr } from '@/i18n/locales/fr';
import { maskSecrets, SECRET_MASK } from './job-type-options';
import {
  BINDINGS_KEY,
  EMPTY_CATALOGS,
  JOB_TYPE_REGISTRY,
  JOB_TYPES,
  jobDefaults,
  NO_CHOICE,
  toJobPayload,
} from './job-types';

/**
 * The editor of the options of an EXISTING job (Summary and Definition tabs, 2026-11-04): same fields
 * as the wizard, and a PATCH that ONLY touches what the user changed.
 */
const identity = ((key: string) => key) as never;

const DOCKER = {
  type: 'docker',
  image: 'harbor.example.com/energie/policies:2.3.1',
  command: 'python -m policies.control',
  instance_type: 'standard-4',
  env: { LOG_LEVEL: 'info' },
  init_steps: [{ name: 'migrations', image: 'harbor.example.com/energie/migrations:1.0.0', command: 'true' }],
  credentials: 'enc:v1:registry',
};
const DBT = {
  type: 'dbt',
  command: 'dbt build --select marts',
  adapter: 'trino',
  target: 'prod',
  docker_image: 'harbor.example.com/energie/dbt-energie:1.8.4',
  project_dir: '/opt/dbt/energie',
  instance_type: 'standard-4',
};

describe('editor of the options of an existing job', () => {
  it.each(JOB_TYPES)('%s: reopened and sent back without changes, the options are identical', (type) => {
    const options = toJobPayload('prj', { ...jobDefaults(type), name: 'trial' })['options'] as Record<
      string,
      unknown
    >;
    const editor = JOB_TYPE_REGISTRY[type].editor(options);
    expect(editor.toOptions(editor.values)).toEqual(options);
    expect(editor.changed(editor.values)).toBe(false);
    expect(editor.schema.safeParse(editor.values).success).toBe(true);
  });

  it('docker: image, command and instance type read; init_steps and credentials kept, read only', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor(DOCKER);
    expect(editor.values).toMatchObject({
      image: DOCKER.image,
      command: DOCKER.command,
      instanceType: 'standard-4',
      env: { LOG_LEVEL: 'info' },
    });
    expect(editor.unedited.sort()).toEqual(['credentials', 'init_steps']);
    // The image of a docker job IS `options.image`: no extra `docker_image` field.
    expect(editor.fields(identity, EMPTY_CATALOGS).map((field) => field.name)).not.toContain('dockerImage');
  });

  it('docker: changing the image only sends the image replacement', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor(DOCKER);
    const after = editor.toOptions({
      ...editor.values,
      image: 'harbor.example.com/energie/policies:2.4.0',
    });
    expect(toJsonPatch({ options: DOCKER }, { options: after })).toEqual([
      { op: 'replace', path: '/options/image', value: 'harbor.example.com/energie/policies:2.4.0' },
    ]);
  });

  it('docker: an invalid image is refused only if typed', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor({ ...DOCKER, port: 'http' });
    // `port: http` comes from the server: untouched, it passes; the image typed with a space does not.
    expect(editor.schema.safeParse(editor.values).success).toBe(true);
    const result = editor.schema.safeParse({ ...editor.values, image: 'bad image' });
    expect(result.success).toBe(false);
    expect(result.error?.issues.map((issue) => issue.path[0])).toEqual(['image']);
  });

  it('dbt: command, target, profile, image and project folder are fields', () => {
    const editor = JOB_TYPE_REGISTRY.dbt.editor(DBT);
    const names = editor.fields(identity, EMPTY_CATALOGS).map((field) => field.name);
    expect(names).toEqual(
      expect.arrayContaining(['command', 'adapter', 'target', 'profile', 'dockerImage', 'projectDir']),
    );
    expect(names.filter((name) => name === 'dockerImage')).toHaveLength(1);
    expect(editor.unedited).toEqual([]);
    const after = editor.toOptions({ ...editor.values, target: 'revenue', projectDir: '/opt/dbt/v2' });
    expect(toJsonPatch(DBT, after)).toEqual([
      { op: 'replace', path: '/target', value: 'revenue' },
      { op: 'replace', path: '/project_dir', value: '/opt/dbt/v2' },
    ]);
  });

  it('any type other than docker can override its image (`docker_image`)', () => {
    const editor = JOB_TYPE_REGISTRY.python.editor({ type: 'python', module: 'main' });
    const after = editor.toOptions({ ...editor.values, dockerImage: 'harbor.example.com/p/python:3.13' });
    expect(after).toEqual({
      type: 'python',
      module: 'main',
      docker_image: 'harbor.example.com/p/python:3.13',
    });
  });

  it('a value absent from the catalog remains offered by the selector', () => {
    const editor = JOB_TYPE_REGISTRY.dbt.editor({ ...DBT, adapter: 'postgres', instance_type: 'retire-8' });
    const fields = editor.fields(identity, EMPTY_CATALOGS);
    const values = (name: string) =>
      fields.find((field) => field.name === name)?.options?.map((option) => option.value);
    // `postgres` is in the adapter catalog (trino, postgres, duckdb): no duplicate.
    expect(values('adapter')).toEqual(['trino', 'postgres', 'duckdb']);
    expect(values('instanceType')).toContain('retire-8');
  });

  it('environment variables: emptied, they leave the options', () => {
    const editor = JOB_TYPE_REGISTRY.docker.editor(DOCKER);
    expect(editor.toOptions({ ...editor.values, env: {} })).not.toHaveProperty('env');
    expect(editor.toOptions({ ...editor.values, env: { LOG_LEVEL: 'debug' } })['env']).toEqual({
      LOG_LEVEL: 'debug',
    });
  });

  it('sas: the sealed repository password is never read back, nor erased by a field left empty', () => {
    const sas = {
      type: 'sas',
      program: 'programs/report.sas',
      repository: {
        type: 'git',
        url: 'https://git.example.com/sas.git',
        revision: 'main',
        password: 'enc:v1:x',
      },
      instance_type: 'standard-4',
    };
    const editor = JOB_TYPE_REGISTRY.sas.editor(sas);
    expect(editor.values['repositoryPassword']).toBeUndefined();
    expect(editor.values['sasArchive']).toBe(NO_CHOICE);
    const after = editor.toOptions({ ...editor.values, repositoryRevision: 'v2' });
    expect(toJsonPatch(sas, after)).toEqual([{ op: 'replace', path: '/repository/revision', value: 'v2' }]);
    // Typed again, it is sent (graal-api seals it); the field help says that a value is kept.
    expect(
      (
        editor.toOptions({ ...editor.values, repositoryPassword: 'new' })['repository'] as Record<
          string,
          unknown
        >
      )['password'],
    ).toBe('new');
    const password = editor
      .fields(identity, EMPTY_CATALOGS)
      .find((field) => field.name === 'repositoryPassword');
    expect(password?.description).toBe('jobs.fields.secretKept');
  });

  it('low-code: the DAG is not a field, it is kept as is', () => {
    const options = { type: 'lowcode', mode: 'pandas', definition: { tasks: [{ id: 'a' }] } };
    const editor = JOB_TYPE_REGISTRY.lowcode.editor(options);
    expect(editor.fields(identity, EMPTY_CATALOGS).map((field) => field.name)).not.toContain('definition');
    expect(editor.unedited).toEqual(['definition']);
    expect(editor.toOptions({ ...editor.values, mode: 'polars' })).toEqual({ ...options, mode: 'polars' });
  });

  it('a secret read back is masked, at any depth; the NAME of a secret (`password_env`) is not', () => {
    expect(
      maskSecrets({
        credentials: 'enc:v1:a',
        password_env: 'PG_PASSWORD',
        steps: [{ token: 't', name: 'n' }],
      }),
    ).toEqual({
      credentials: SECRET_MASK,
      password_env: 'PG_PASSWORD',
      steps: [{ token: SECRET_MASK, name: 'n' }],
    });
  });

  it('the new labels exist in fr and en', () => {
    for (const locale of [fr, en]) {
      const fields = locale.jobs.fields as Record<string, string>;
      for (const key of ['dockerImage', 'dockerImageHelp', 'projectDir', 'projectDirHelp', 'secretKept'])
        expect(fields[key], key).toBeTruthy();
      expect(locale.jobs.summary.title).toContain('{{type}}');
    }
  });
});

describe('network connections of a job (`options.connections`, feedback of 2026-11-06)', () => {
  const PROJECT = {
    ...EMPTY_CATALOGS,
    projectConnections: [
      { value: 'cnx_api_odre', label: 'api-odre · http' },
      { value: 'cnx_s3_energie', label: 's3-energie · s3' },
    ],
  };

  it('a list field to choose among the project’s connections, for every type, plus a key read as JSON', () => {
    const editor = JOB_TYPE_REGISTRY.python.editor({
      type: 'python',
      module: 'main',
      instance_type: 'standard-4',
      connections: ['cnx_api_odre'],
    });
    const field = editor.fields(identity, PROJECT).find((item) => item.name === 'networkConnections');
    expect(field).toMatchObject({ kind: 'list', options: PROJECT.projectConnections });
    expect(editor.values['networkConnections']).toEqual(['cnx_api_odre']);
    expect(editor.unedited).not.toContain('connections');
    expect(editor.networkField).toBe('networkConnections');
    expect(editor.connectionFields).toContain('networkConnections');
  });

  it('dlt: its own field carries `connections` (no duplicate), chosen among the project’s connections', () => {
    const editor = JOB_TYPE_REGISTRY.dlt.editor({ type: 'dlt', module: 'm', connections: ['cnx_api_odre'] });
    const names = editor.fields(identity, PROJECT).map((item) => item.name);
    expect(names).toContain('dltConnections');
    expect(names).not.toContain('networkConnections');
    expect(editor.networkField).toBe('dltConnections');
    const field = editor.fields(identity, PROJECT).find((item) => item.name === 'dltConnections');
    expect(field?.options).toEqual(PROJECT.projectConnections);
  });

  it('untouched, no operation; a connection added, a single operation on `connections`', () => {
    const job = { options: { type: 'python', module: 'main', connections: ['cnx_api_odre'] } };
    const editor = JOB_TYPE_REGISTRY.python.editor(job.options);
    expect(toJsonPatch(job, { options: editor.toOptions(editor.values) })).toEqual([]);
    const patch = toJsonPatch(job, {
      options: editor.toOptions({ ...editor.values, networkConnections: ['cnx_api_odre', 'cnx_s3_energie'] }),
    });
    expect(patch.map((operation) => operation.path)).toEqual(['/options/connections']);
  });

  it('the “Connexions réseau” label exists in fr and en', () => {
    for (const locale of [fr, en]) {
      const fields = locale.jobs.fields as Record<string, string>;
      expect(fields['networkConnections']).toBeTruthy();
      expect(fields['networkConnectionsHelp']).toBeTruthy();
      expect(locale.jobs.summary.platformImage).toContain('{{type}}');
    }
  });
});

describe('bound connections of a job (ADR 0109): a field common to all types', () => {
  const BOUND = {
    type: 'python',
    module: 'main',
    instance_type: 'standard-4',
    connection_bindings: [
      { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'SOURCE_PG' },
      { connection_id: 'cnx_s3_energie', role: 'destination', prefix: 'LAKE' },
    ],
  };

  it('untouched, no PATCH operation; modified, a single operation on the binding', () => {
    const editor = JOB_TYPE_REGISTRY.python.editor(BOUND);
    expect(editor.unedited).not.toContain('connection_bindings');
    expect(toJsonPatch(BOUND, editor.toOptions(editor.values))).toEqual([]);
    const rows = editor.values[BINDINGS_KEY] as Record<string, string>[];
    const values = {
      ...editor.values,
      [BINDINGS_KEY]: [rows[0], { ...rows[1], prefix: 'DESTINATION__S3' }],
    };
    expect(editor.bindingsChanged(values)).toBe(true);
    // `toJsonPatch` replaces a whole list: one operation, on the bindings only.
    expect(toJsonPatch(BOUND, editor.toOptions(values))).toEqual([
      {
        op: 'replace',
        path: '/connection_bindings',
        value: [BOUND.connection_bindings[0], { ...BOUND.connection_bindings[1], prefix: 'DESTINATION__S3' }],
      },
    ]);
  });

  it('added to a job that had none: `add`, and an empty line is never emitted', () => {
    const options = { type: 'bash', lines: ['echo ok'] };
    const editor = JOB_TYPE_REGISTRY.bash.editor(options);
    expect(editor.values[BINDINGS_KEY]).toEqual([]);
    const values = {
      ...editor.values,
      [BINDINGS_KEY]: [
        { connection_id: 'cnx_api_odre', role: 'source', prefix: ' ODRE ' },
        { connection_id: '', role: 'source', prefix: '' },
      ],
    };
    expect(toJsonPatch(options, editor.toOptions(values))).toEqual([
      {
        op: 'add',
        path: '/connection_bindings',
        value: [{ connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' }],
      },
    ]);
    // All removed: `remove`, not an empty list.
    const bound = JOB_TYPE_REGISTRY.python.editor(BOUND);
    expect(toJsonPatch(BOUND, bound.toOptions({ ...bound.values, [BINDINGS_KEY]: [] }))).toEqual([
      { op: 'remove', path: '/connection_bindings' },
    ]);
  });

  it('the wizard emits them in `options`, and “Dupliquer” carries them over', () => {
    const payload = toJobPayload('prj', {
      ...jobDefaults('spark'),
      name: 'trial',
      [BINDINGS_KEY]: [{ connection_id: 'cnx_pg_conso', role: 'source', prefix: 'PG' }],
    });
    expect((payload['options'] as Record<string, unknown>)['connection_bindings']).toEqual([
      { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'PG' },
    ]);
    expect(toJobPayload('prj', { ...jobDefaults('spark'), name: 'trial' })['options']).not.toHaveProperty(
      'connection_bindings',
    );
  });
});

describe('editor of a beam job: Java or Python (§3.22)', () => {
  const JAVA = {
    type: 'beam',
    main_library: { type: 'file', key: 'libs/pipeline.jar' },
    main_class_name: 'com.example.Count',
    properties: { 'beam.debug': 'true' },
    runner: 'direct',
    instance_type: 'standard-4',
    // Written by an earlier console: hidden under the DirectRunner, but kept as is.
    job_manager_instance_type: 'standard-4',
  };
  const PYTHON = {
    type: 'beam',
    language: 'python',
    module: 'pipelines.count',
    runner: 'flink',
    instance_type: 'standard-4',
    job_manager_instance_type: 'standard-4',
    task_manager_instance_type: 'standard-4',
    number_task_managers: 2,
  };
  const shownFields = (options: Record<string, unknown>, values?: Record<string, unknown>) => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(options);
    const current = values ?? editor.values;
    return editor
      .fields(identity, EMPTY_CATALOGS)
      .filter((field) => !field.visibleWhen || field.visibleWhen(current))
      .map((field) => field.name);
  };

  it('an older Java job (without `language`) reads back as Java, and goes back with no operation', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(JAVA);
    expect(editor.values).toMatchObject({ beamLanguage: 'java', mainLibrary: 'libs/pipeline.jar' });
    const shown = shownFields(JAVA);
    expect(shown).toEqual(expect.arrayContaining(['beamLanguage', 'mainLibrary', 'mainClassName']));
    expect(shown).not.toContain('beamFile');
    expect(shown).not.toContain('jobManagerInstanceType');
    expect(toJsonPatch({ options: JAVA }, { options: editor.toOptions(editor.values) })).toEqual([]);
    expect(editor.unedited).toEqual([]);
  });

  it('a Python job reads back with its language and entry point (Summary)', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(PYTHON);
    expect(editor.values).toMatchObject({
      beamLanguage: 'python',
      beamEntryPoint: 'module',
      beamModule: 'pipelines.count',
    });
    const shown = shownFields(PYTHON);
    expect(shown).toEqual(
      expect.arrayContaining(['beamLanguage', 'beamEntryPoint', 'beamModule', 'jobManagerInstanceType']),
    );
    for (const name of ['mainLibrary', 'mainClassName', 'properties', 'beamFile'])
      expect(shown).not.toContain(name);
    expect(toJsonPatch({ options: PYTHON }, { options: editor.toOptions(editor.values) })).toEqual([]);
  });

  it('going from Java to Python removes the jar, class and -D, and adds `language` and `file`', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(JAVA);
    const values = {
      ...editor.values,
      beamLanguage: 'python',
      beamEntryPoint: 'file',
      beamFile: 'count.py',
    };
    expect(editor.schema.safeParse(values).success).toBe(true);
    const patch = toJsonPatch({ options: JAVA }, { options: editor.toOptions(values) });
    expect(patch).toEqual(
      expect.arrayContaining([
        { op: 'remove', path: '/options/main_library' },
        { op: 'remove', path: '/options/main_class_name' },
        { op: 'remove', path: '/options/properties' },
        { op: 'add', path: '/options/language', value: 'python' },
        { op: 'add', path: '/options/file', value: 'count.py' },
      ]),
    );
    // The JobManager written by an earlier console, hidden before as after, does not move.
    expect(patch.map((op) => op.path)).not.toContain('/options/job_manager_instance_type');
    expect(patch).toHaveLength(5);
  });

  it('going from Python to Java removes `language` and `module` and emits the chosen jar', () => {
    const editor = JOB_TYPE_REGISTRY.beam.editor(PYTHON);
    const after = editor.toOptions({
      ...editor.values,
      beamLanguage: 'java',
      mainLibrary: 'libs/pipeline.jar',
    });
    expect(after).not.toHaveProperty('language');
    expect(after).not.toHaveProperty('module');
    expect(after).toMatchObject({
      main_library: { type: 'file', key: 'libs/pipeline.jar' },
      runner: 'flink',
    });
  });
});
