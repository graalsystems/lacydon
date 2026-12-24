// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import act3 from '@/features/editor/fixtures/acte3.dag.json';
import { en } from '@/i18n/locales/en';
import { fr } from '@/i18n/locales/fr';
import { contract, findOperation, requestSchema, validate, type Schema } from '@/test/openapi';
import {
  allJobDefaults,
  archiveOptions,
  beamFormProblems,
  BINDINGS_KEY,
  DEFAULT_INSTANCE_TYPE,
  fromJob,
  jobAdvancedFields,
  jobAdvancedSchema,
  jobBasicsSchema,
  jobDefaults,
  jobScheduleSchema,
  JOB_TYPE_GROUPS,
  JOB_TYPE_REGISTRY,
  JOB_TYPES,
  LOWCODE_DAG_KEY,
  NO_CHOICE,
  SAS_PASSWORD_TO_REENTER,
  sqoopFormProblems,
  toJobPayload,
  type JobTypeCatalogs,
} from './job-types';
import { PROVEN_JOB_TYPES, type JobType } from './types';

/**
 * What the legacy did not have: validation per type. The `Validators.required` there were
 * scattered in 994 lines of TypeScript and did not cover all types.
 *
 * One `describe` block PER DESCRIPTOR (registry §7: "one unit test per type descriptor"):
 * its zod schema rejects emptiness and each missing required field, accepts a complete job, and the
 * `Job` it produces conforms to the backend contract — declared gaps set aside, and each
 * of these gaps checked as real.
 */
const CATALOGS: JobTypeCatalogs = {
  instanceTypes: [{ value: 'Standard_General_D4_v1', label: 'Standard_General_D4_v1' }],
  graphs: [{ value: 'gph_conso', label: 'conso-regionale' }],
  connections: [{ value: 'cnx_pg_conso', label: 'pg-conso · postgresql · conso' }],
};
const identity = ((key: string) => key) as never;

/** A plausible value per required field: what a user would have typed. */
const SAMPLES: Record<string, unknown> = {
  module: 'ingest',
  lines: ['echo ok'],
  mainLibrary: 'libs/app.jar',
  definition: 'gph_conso',
  mode: 'pyspark',
  image: 'harbor.example.com/project/processing:1.0.0',
  command: 'dbt build',
  adapter: 'trino',
  moduleName: 'pipeline.main',
  workflow: 'conso',
  archive: 'libs/conso.knwf',
  datawarehouseId: 'dwh_conso',
  repositoryUrl: 'https://git.example.com/data/migrations.git',
  dagId: 'conso_daily',
  statement: 'SELECT region, count(*) FROM conso GROUP BY region',
  runner: 'direct',
  // Optional fields, filled too: the contract must hold with EVERYTHING that can be sent.
  mainClassName: 'com.example.Main',
  pyFiles: ['libs/extra.py'],
  conf: { 'spark.executor.memory': '2g' },
  packageName: 'pipeline',
  functionName: 'run',
  target: 'prod',
  profile: '/workspace/profiles',
  port: '8080',
  preferences: ['/instance/org.knime.workbench/logging=INFO'],
  repositoryPath: 'changelog.yaml',
  // Notebook job (ADR 0042 §4): the path of a .ipynb, JSON parameters.
  notebook: 'analysis.ipynb',
  notebookParameters: '{"n": 7}',
  experiment: 'notebooks-conso',
  // Hadoop assessment (ADR 0105, H6): at least one source, here two.
  resourceManagerConnectionId: 'cnx-rm',
  hdfsConnectionId: 'cnx-nn',
  hdfsPaths: ['/data'],
  // Copy HDFS → S3 (ADR 0105, H3).
  copyHdfsConnectionId: 'cnx-nn',
  copySources: ['/data/raw'],
  copyTarget: 's3a://lake-project/hdfs',
  // Conversion Hive → Iceberg (ADR 0105, H4).
  migrationMetastoreConnectionId: 'cnx-hms',
  migrationTables: ['ventes.orders'],
  compareLeft: 'graal:lac.orders',
  compareRight: 'graal:lac.orders_copy',
  // Kafka replication (ADR 0105, H10).
  mirrorSourceStreamId: 'str-source',
  mirrorTargetStreamId: 'str-target',
  mirrorTopics: ['ventes'],
  // dlt pipeline pulled from git (ADR 0110): a module, and everything else filled in.
  dltProjectDir: 'extract',
  dltPythonPath: 'extract/src',
  dltModule: 'pipelines.entra',
  dltPipelineName: 'entra',
  dltConnections: ['cnx-git'],
};

function complete(type: JobType) {
  const descriptor = JOB_TYPE_REGISTRY[type];
  const values: Record<string, unknown> = { ...jobDefaults(type), name: `trial-${type}` };
  for (const field of descriptor.fields(identity, CATALOGS))
    if (field.name in SAMPLES) values[field.name] = SAMPLES[field.name];
  if (type === 'lowcode') values[LOWCODE_DAG_KEY] = act3;
  return values;
}

const optionsSchema = contract.components?.schemas?.['Options'] as Schema & {
  discriminator: { mapping: Record<string, string> };
};
const jobRequest = requestSchema(
  findOperation('POST', '/projects/prj/jobs')!.operation,
  'application/vnd.graal.systems.v1.job+json',
)!;

/** Own keys of a `*Options` schema of the contract (`allOf` branch other than `Options`). */
function contractKeys(schemaName: string): string[] {
  const schema = contract.components?.schemas?.[schemaName] as Schema | undefined;
  return (schema?.allOf ?? []).flatMap((part) => Object.keys(part.properties ?? {}));
}

const withoutGaps = (payload: Record<string, unknown>, gaps: readonly string[]) => ({
  ...payload,
  options: Object.fromEntries(
    Object.entries(payload['options'] as Record<string, unknown>).filter(([key]) => !gaps.includes(key)),
  ),
});

describe('job type registry', () => {
  it('covers the 35 types: the 26 of the §0 registry, notebook (ADR 0042 §4), the SQL job (F3.3), hadoop-assess, hdfs-copy, iceberg-migration, compare and kafka-mirror (ADR 0105, H6, H3, H4, H8 and H10), dlt (ADR 0110), dbmate (ADR 0118), each with its descriptor', () => {
    expect(JOB_TYPES).toHaveLength(35);
    expect(Object.keys(JOB_TYPE_REGISTRY).sort()).toEqual([...JOB_TYPES].sort());
    for (const type of JOB_TYPES) expect(JOB_TYPE_REGISTRY[type].type).toBe(type);
  });

  it('types proven in a cluster (§0 registry) can be created; the others carry “bientôt” (none since 2026-11-04)', () => {
    const proven = [
      'python',
      'bash',
      'tensorflow',
      'pytorch',
      'mxnet',
      'xgboost',
      'knime',
      'airflow',
      'sql',
      'sas',
      'apachemapreduce',
      'apachesqoop',
      'spark',
      'lowcode',
      'docker',
      'dbt',
      'dask',
      'ray',
      'flink',
      'database-migration',
      'hive',
      'apachehadoop',
      'beam',
      'spring-batch',
      'spring-cloud-data-flow',
      'akka-data-pipeline',
      'pulsar',
      'notebook',
      // 2026-11-05: test bench of the platform types of ADR 0105 (dev/smoke/types-plateforme-banc.sh).
      'hadoop-assess',
      'hdfs-copy',
      'iceberg-migration',
      'compare',
      'kafka-mirror',
      'dlt',
    ];
    expect(PROVEN_JOB_TYPES).toEqual(proven);
    expect(JOB_TYPES.filter((type) => JOB_TYPE_REGISTRY[type].proven).sort()).toEqual([...proven].sort());
  });

  it('each type belongs to a group of the wheel, and each group has at least one type', () => {
    for (const group of JOB_TYPE_GROUPS)
      expect(JOB_TYPES.some((type) => JOB_TYPE_REGISTRY[type].group === group)).toBe(true);
  });

  it('a key shared between types has the same initial value everywhere (changing type loses nothing)', () => {
    const seen = new Map<string, string>();
    for (const type of JOB_TYPES) {
      for (const [key, value] of Object.entries(JOB_TYPE_REGISTRY[type].defaults)) {
        const serialized = JSON.stringify(value);
        expect(seen.get(key) ?? serialized, `${type}.${key}`).toBe(serialized);
        seen.set(key, serialized);
      }
    }
    expect(Object.keys(allJobDefaults())).toEqual(expect.arrayContaining([...seen.keys()]));
  });

  it('types without a schema in the contract are exactly those the `Options` discriminator ignores', () => {
    const mapped = Object.keys(optionsSchema.discriminator.mapping);
    expect(JOB_TYPES.filter((type) => JOB_TYPE_REGISTRY[type].contract === null)).toEqual(
      JOB_TYPES.filter((type) => !mapped.includes(type)),
    );
  });

  it('each label, help, type and type description exists in fr AND in en', () => {
    const lookup = (tree: object, path: string) =>
      path.split('.').reduce<unknown>((node, key) => (node as Record<string, unknown>)?.[key], tree);
    const keys = new Set<string>();
    const record = ((key: string) => {
      keys.add(key);
      return key;
    }) as never;
    for (const type of JOB_TYPES) {
      JOB_TYPE_REGISTRY[type].fields(record, CATALOGS);
      keys.add(`jobTypes.${type}`);
      keys.add(`jobs.typeHelp.${type}`);
    }
    for (const group of JOB_TYPE_GROUPS) keys.add(`jobs.wizard.groups.${group}`);
    const missing = [...keys].filter(
      (key) => typeof lookup(fr, key) !== 'string' || typeof lookup(en, key) !== 'string',
    );
    expect(missing).toEqual([]);
  });
});

describe.each(JOB_TYPES)("descriptor '%s'", (type) => {
  const descriptor = JOB_TYPE_REGISTRY[type];
  const fields = descriptor.fields(identity, CATALOGS);
  // A hidden conditional field (file of a Python Beam pipeline for a Java job) is not required.
  const required = fields
    .filter((field) => field.required && (!field.visibleWhen || field.visibleWhen(complete(type))))
    .map((field) => field.name);

  it('exposes at least one required field, and its schema refuses an empty payload', () => {
    expect(required.length).toBeGreaterThan(0);
    expect(descriptor.schema.safeParse({}).success).toBe(false);
  });

  it('accepts a complete job', () => {
    const result = descriptor.schema.safeParse(complete(type));
    expect(result.success, JSON.stringify(result.error?.issues)).toBe(true);
  });

  it.each(required)('refuses the job when “%s” is missing', (name) => {
    const values = complete(type);
    values[name] = Array.isArray(values[name]) ? [] : typeof values[name] === 'number' ? 0 : '';
    const result = descriptor.schema.safeParse(values);
    expect(result.success).toBe(false);
    expect(result.error?.issues.map((issue) => issue.path[0])).toContain(name);
  });

  it('produces a Job conforming to the contract (apart from declared gaps), discriminator included', () => {
    const payload = toJobPayload('prj_1', complete(type));
    expect((payload['options'] as { type: string }).type).toBe(type);
    const problems = validate(withoutGaps(payload, descriptor.contractGaps), jobRequest, '$job');
    expect(problems.join('\n')).toBe('');
  });

  it('each declared gap is a real gap in the contract, and it is indeed emitted', () => {
    const options = toJobPayload('prj_1', complete(type))['options'] as Record<string, unknown>;
    const known = descriptor.contract ? contractKeys(descriptor.contract) : [];
    for (const gap of descriptor.contractGaps) {
      expect(known, `${gap} is in the contract: remove the gap`).not.toContain(gap);
      expect(options, `${gap} declared but never emitted`).toHaveProperty(gap);
    }
    if (descriptor.contract) {
      expect(optionsSchema.discriminator.mapping[type]).toBe(`#/components/schemas/${descriptor.contract}`);
    } else {
      expect(
        optionsSchema.discriminator.mapping[type],
        `${type} is in the contract: declare it`,
      ).toBeUndefined();
    }
  });

  it('duplicates: Job → values → identical Job (name apart)', () => {
    const payload = toJobPayload('prj_1', complete(type));
    const again = toJobPayload('prj_1', {
      ...allJobDefaults(),
      ...fromJob(payload),
      name: `trial-${type}`,
      ...(type === 'lowcode' ? { definition: 'gph_conso', [LOWCODE_DAG_KEY]: act3 } : {}),
    });
    expect(again).toEqual(payload);
  });
});

describe('type-specific rules', () => {
  it('dask and ray refuse a maximum of workers lower than the minimum', () => {
    for (const type of ['dask', 'ray'] as const) {
      const values = { ...complete(type), numberWorkers: 4, numberWorkersMax: 2 };
      const result = JOB_TYPE_REGISTRY[type].schema.safeParse(values);
      expect(result.error?.issues.map((issue) => issue.path[0])).toEqual(['numberWorkersMax']);
    }
  });

  it('spark requires a positive integer number of executors', () => {
    const base = complete('spark');
    expect(JOB_TYPE_REGISTRY.spark.schema.safeParse({ ...base, numberExecutors: 0 }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.spark.schema.safeParse({ ...base, numberExecutors: 1.5 }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.spark.schema.safeParse({ ...base, numberExecutors: 4 }).success).toBe(true);
  });

  it('bash refuses an entirely empty script', () => {
    expect(JOB_TYPE_REGISTRY.bash.schema.safeParse({ ...complete('bash'), lines: ['', '  '] }).success).toBe(
      false,
    );
  });

  it('docker refuses an image reference with a space, and a non-numeric port', () => {
    const base = complete('docker');
    expect(JOB_TYPE_REGISTRY.docker.schema.safeParse({ ...base, image: 'mon image' }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.docker.schema.safeParse({ ...base, port: 'http' }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.docker.schema.safeParse({ ...base, port: '8080' }).success).toBe(true);
  });

  it('a migration requires a reachable Git repository (https, ssh or git@)', () => {
    const base = complete('database-migration');
    const schema = JOB_TYPE_REGISTRY['database-migration'].schema;
    expect(schema.safeParse({ ...base, repositoryUrl: 'ftp://x' }).success).toBe(false);
    expect(schema.safeParse({ ...base, repositoryUrl: 'git@git.example.com:data/m.git' }).success).toBe(true);
    const options = toJobPayload('prj_1', base)['options'];
    expect(options).toMatchObject({
      repository: {
        type: 'git',
        url: 'https://git.example.com/data/migrations.git',
        revision: 'main',
      },
    });
  });

  it('a low-code job carries the DAG (an object), never the graph id', () => {
    const options = toJobPayload('prj_1', complete('lowcode'))['options'] as Record<string, unknown>;
    expect(options['definition']).toEqual(act3);
    expect(JSON.stringify(options)).not.toContain('gph_conso');
  });

  it('spark emits its libraries as `FileLibrary`, like the contract', () => {
    const options = toJobPayload('prj_1', { ...complete('spark'), pyFiles: ['libs/a.py'] })['options'];
    expect(options).toMatchObject({
      main_library: { type: 'file', key: 'libs/app.jar' },
      py_files: [{ type: 'file', key: 'libs/a.py' }],
    });
  });
});

describe('“hadoop-assess” descriptor: at least one source (ADR 0105, H6)', () => {
  it('refuses a job without any source, and “non read” does not count', () => {
    const values = {
      ...complete('hadoop-assess'),
      resourceManagerConnectionId: NO_CHOICE,
      hdfsConnectionId: NO_CHOICE,
    };
    const result = JOB_TYPE_REGISTRY['hadoop-assess'].schema.safeParse(values);
    expect(result.success).toBe(false);
    expect(
      JOB_TYPE_REGISTRY['hadoop-assess'].schema.safeParse({ ...values, oozieConnectionId: 'cnx-oozie' })
        .success,
    ).toBe(true);
  });

  it('emits the *_connection_id of the contract, never a “non read” source', () => {
    const options = JOB_TYPE_REGISTRY['hadoop-assess'].toOptions(complete('hadoop-assess'));
    expect(options).toMatchObject({
      type: 'hadoop-assess',
      resource_manager_connection_id: 'cnx-rm',
      hdfs_connection_id: 'cnx-nn',
      hdfs_paths: ['/data'],
      window_days: 30,
      max_applications: 1000,
    });
    expect(options).not.toHaveProperty('oozie_connection_id');
  });
});

describe('“apachesqoop” descriptor: project connection (ADR 0071) or --connect on the line', () => {
  const sqoop = (values: Record<string, unknown>) => ({ ...complete('apachesqoop'), ...values });
  const options = (values: Record<string, unknown>) =>
    toJobPayload('prj_1', sqoop(values))['options'] as Record<string, unknown>;
  const WITH_CONNECTION = 'import --table conso --target-dir s3a://<bucket>/sqoop/conso';

  it('offers “none” then the connections of the catalog; “none” by default', () => {
    const field = JOB_TYPE_REGISTRY.apachesqoop
      .fields(identity, CATALOGS)
      .find((f) => f.name === 'connectionId');
    expect(field?.kind).toBe('select');
    expect(field?.options).toEqual([
      { value: NO_CHOICE, label: 'jobs.fields.sqoopNoConnection' },
      { value: 'cnx_pg_conso', label: 'pg-conso · postgresql · conso' },
    ]);
    expect(jobDefaults('apachesqoop')['connectionId']).toBe(NO_CHOICE);
  });

  it('the example line is translated (i18n placeholder), without --connect', () => {
    const field = JOB_TYPE_REGISTRY.apachesqoop.fields(identity, CATALOGS).find((f) => f.name === 'command');
    expect(field?.placeholder).toBe('jobs.fields.sqoopCommandPlaceholder');
    expect(fr.jobs.fields.sqoopCommandPlaceholder).toBe(WITH_CONNECTION);
    expect(en.jobs.fields.sqoopCommandPlaceholder).toBe(WITH_CONNECTION);
  });

  it('a chosen connection is sent as `connection_id`; “none” is never sent', () => {
    expect(options({ command: WITH_CONNECTION, connectionId: 'cnx_pg_conso' })).toMatchObject({
      type: 'apachesqoop',
      command: WITH_CONNECTION,
      connection_id: 'cnx_pg_conso',
    });
    expect(options({ command: WITH_CONNECTION, connectionId: 'cnx_pg_conso' })).not.toHaveProperty(
      'password_env',
    );
    const legacy = options({
      command: 'import --connect jdbc:postgresql://h/d --table conso',
      passwordEnv: 'PG_PASSWORD',
      connectionId: NO_CHOICE,
    });
    expect(legacy).not.toHaveProperty('connection_id');
    expect(legacy).toMatchObject({ password_env: 'PG_PASSWORD' });
    expect(JSON.stringify(legacy)).not.toContain(NO_CHOICE);
  });

  it('with a connection: neither --connect nor --username on the line, nor password_env', () => {
    expect(sqoopFormProblems(sqoop({ command: WITH_CONNECTION, connectionId: 'cnx_pg_conso' }))).toEqual([]);
    expect(
      sqoopFormProblems(
        sqoop({
          command: 'import --table conso --hive-import --hive-table demo.conso',
          connectionId: 'cnx_pg_conso',
        }),
      ),
    ).toEqual([]);
    expect(
      sqoopFormProblems(
        sqoop({
          command: 'import --connect jdbc:postgresql://h/d --table conso',
          connectionId: 'cnx_pg_conso',
          passwordEnv: 'PG_PASSWORD',
        }),
      ),
    ).toEqual([
      { path: 'command', problem: 'lineHasConnection' },
      { path: 'passwordEnv', problem: 'passwordEnvWithConnection' },
    ]);
    expect(
      sqoopFormProblems(
        sqoop({ command: 'import --username=reader --table conso', connectionId: 'cnx_pg_conso' }),
      ),
    ).toEqual([{ path: 'command', problem: 'lineHasConnection' }]);
  });

  it('without a connection: --connect is required on the line', () => {
    expect(sqoopFormProblems(sqoop({ command: WITH_CONNECTION, connectionId: NO_CHOICE }))).toEqual([
      { path: 'command', problem: 'missingConnect' },
    ]);
    expect(
      sqoopFormProblems(
        sqoop({ command: 'import --connect jdbc:postgresql://h/d --table conso', connectionId: NO_CHOICE }),
      ),
    ).toEqual([]);
  });

  it('each refusal has its message in fr AND in en', () => {
    for (const problem of ['lineHasConnection', 'passwordEnvWithConnection', 'missingConnect'] as const) {
      expect(typeof fr.jobs.wizard.sqoop[problem]).toBe('string');
      expect(typeof en.jobs.wizard.sqoop[problem]).toBe('string');
    }
    expect(fr.jobs.wizard.sqoop.connectionNotice).toContain('{{name}}');
    expect(en.jobs.wizard.sqoop.connectionNotice).toContain('{{name}}');
  });
});

describe('champs communs', () => {
  it('imposes a name usable as an identifier', () => {
    expect(jobBasicsSchema.safeParse({ name: 'conso-daily' }).success).toBe(true);
    expect(jobBasicsSchema.safeParse({ name: 'Conso Daily' }).success).toBe(false);
    expect(jobBasicsSchema.safeParse({ name: '-conso' }).success).toBe(false);
  });

  it('requires a cron and an infrastructure only if the schedule is “cron”, and validates the cron', () => {
    expect(jobScheduleSchema.safeParse({ scheduleType: 'once' }).success).toBe(true);
    const cron = { scheduleType: 'cron', infrastructureId: 'inf_graal_run' };
    expect(jobScheduleSchema.safeParse({ ...cron, cronExpression: '' }).success).toBe(false);
    expect(jobScheduleSchema.safeParse({ ...cron, cronExpression: '99 * * * *' }).success).toBe(false);
    expect(jobScheduleSchema.safeParse({ ...cron, cronExpression: '0 6 * * *' }).success).toBe(true);
    const noInfrastructure = jobScheduleSchema.safeParse({
      scheduleType: 'cron',
      cronExpression: '0 6 * * *',
    });
    expect(noInfrastructure.error?.issues.map((issue) => issue.path[0])).toEqual(['infrastructureId']);
  });

  it('refuses a zero delay and a negative number of attempts', () => {
    expect(jobAdvancedSchema.safeParse({ timeoutSeconds: 0, maxRetries: 0 }).success).toBe(false);
    expect(jobAdvancedSchema.safeParse({ timeoutSeconds: 60, maxRetries: -1 }).success).toBe(false);
    expect(jobAdvancedSchema.safeParse({ timeoutSeconds: 60, maxRetries: 0 }).success).toBe(true);
  });
});

describe('libraries of a job (SAS project files, Hadoop jar)', () => {
  const t = ((key: string) => key) as unknown as Parameters<typeof jobAdvancedFields>[0];
  const libraries = (options?: { value: string; label: string }[]) =>
    jobAdvancedFields(t, [], options).find((field) => field.name === 'libraries');

  it('offers the uploaded files, by name, when there are any', () => {
    const options = [
      { value: 'k-cdc', label: 'cdc-source-code.sas' },
      { value: 'k-demo', label: 'DEMO_J.xpt' },
    ];
    expect(libraries(options)).toMatchObject({ kind: 'list', options });
    expect(libraries()).not.toHaveProperty('options');
  });

  it('sends the chosen keys as FileLibrary, and reads them back from a job', () => {
    const values = { ...complete('sas'), libraries: ['k-cdc', 'k-demo'] };
    const payload = toJobPayload('prj_1', values);
    expect(payload['libraries']).toEqual([
      { type: 'file', key: 'k-cdc' },
      { type: 'file', key: 'k-demo' },
    ]);
    expect(fromJob(payload)['libraries']).toEqual(['k-cdc', 'k-demo']);
  });
});

describe('toJobPayload', () => {
  it('produces the contract shape for a scheduled python job', () => {
    const values = {
      ...jobDefaults('python'),
      name: 'conso-daily',
      module: 'ingest',
      env: { REGION: 'idf' },
      parameters: ['--dry-run'],
      scheduleType: 'cron',
      cronExpression: '0 6 * * *',
      infrastructureId: 'inf_graal_run',
      identityId: 'idt_runner',
    };
    expect(toJobPayload('prj_1', values)).toEqual({
      name: 'conso-daily',
      project_id: 'prj_1',
      identity_id: 'idt_runner',
      parameters: ['--dry-run'],
      timeout_seconds: 3600,
      max_retries: 0,
      options: {
        type: 'python',
        module: 'ingest',
        instance_type: 'Standard_Development_D2_v1',
        env: { REGION: 'idf' },
      },
      schedule: {
        type: 'cron',
        cron_expression: '0 6 * * *',
        timezone: 'Europe/Paris',
        infrastructure_id: 'inf_graal_run',
      },
    });
  });

  it('never writes `continuous`', () => {
    expect(toJobPayload('prj_1', complete('bash'))).not.toHaveProperty('continuous');
  });

  it('falls back to `once` when the schedule is not cron', () => {
    const payload = toJobPayload('prj_1', complete('spark'));
    expect(payload['schedule']).toEqual({ type: 'once' });
    expect(payload['options']).toMatchObject({ type: 'spark', number_executors: 2 });
  });
});

describe('“notebook” descriptor: path OR content, parameters as a JSON object', () => {
  const descriptor = JOB_TYPE_REGISTRY['notebook'];
  const base = { ...jobDefaults('notebook'), name: 'trial-notebook', instanceType: 'Standard_General_D4_v1' };
  it('requires exactly one of path and content', () => {
    expect(descriptor.schema.safeParse({ ...base, notebook: 'a.ipynb' }).success).toBe(true);
    expect(descriptor.schema.safeParse({ ...base, notebookSource: '{"cells":[]}' }).success).toBe(true);
    expect(descriptor.schema.safeParse({ ...base }).success).toBe(false);
    expect(descriptor.schema.safeParse({ ...base, notebook: 'a.ipynb', notebookSource: '{}' }).success).toBe(
      false,
    );
  });
  it('refuses parameters that are not a JSON object, and sends them as an object', () => {
    expect(
      descriptor.schema.safeParse({ ...base, notebook: 'a.ipynb', notebookParameters: '[1]' }).success,
    ).toBe(false);
    expect(
      descriptor.schema.safeParse({ ...base, notebook: 'a.ipynb', notebookParameters: 'n=7' }).success,
    ).toBe(false);
    const payload = toJobPayload('prj_1', { ...base, notebook: 'a.ipynb', notebookParameters: '{"n": 7}' });
    expect(payload['options']).toMatchObject({ type: 'notebook', notebook: 'a.ipynb', parameters: { n: 7 } });
  });
});

describe('dbmate job: the SQL migrations of a git repository (ADR 0118)', () => {
  const descriptor = JOB_TYPE_REGISTRY.dbmate;
  const base = {
    ...jobDefaults('dbmate'),
    name: 'migrations-c360',
    instanceType: 'Standard_General_D4_v1',
    repositoryUrl: 'https://git.example.com/data/client360.git',
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('emits repository, migrations_dir, command and the after script', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      dbmateMigrationsDir: 'database/migrations',
      dbmateAfter: 'database/scripts/apply_role_passwords.py',
    });
    expect(payload['options']).toMatchObject({
      type: 'dbmate',
      repository: { type: 'git', url: 'https://git.example.com/data/client360.git' },
      migrations_dir: 'database/migrations',
      command: 'up',
      after: 'database/scripts/apply_role_passwords.py',
    });
  });

  it('refuses a path leaving the repository, and after with status or rollback', () => {
    expect(issues({ ...base, dbmateMigrationsDir: '../x' })).toContain('dbmateMigrationsDir');
    expect(issues({ ...base, dbmateAfter: 'a.sh' })).toContain('dbmateAfter');
    expect(issues({ ...base, dbmateCommand: 'status', dbmateAfter: 'a.py' })).toContain('dbmateAfter');
    expect(issues({ ...base, dbmateAfter: 'a.py' })).toEqual([]);
  });
});

describe('dbt job: project pulled from a git repository (ADR 0118, #861)', () => {
  const descriptor = JOB_TYPE_REGISTRY.dbt;
  const base = {
    ...jobDefaults('dbt'),
    command: 'dbt build',
    name: 'dbt-git',
    instanceType: 'Standard_General_D4_v1',
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('emits repository (with typed password) and relative paths', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      repositoryUrl: 'https://git.example.com/data/dbt.git',
      repositoryPassword: 'token',
      projectDir: 'project',
      profile: 'profiles',
    });
    expect(payload['options']).toMatchObject({
      type: 'dbt',
      repository: {
        type: 'git',
        url: 'https://git.example.com/data/dbt.git',
        revision: 'main',
        password: 'token',
      },
      project_dir: 'project',
      profile: 'profiles',
    });
  });

  it('without a repository: no repository, absolute project_dir', () => {
    const payload = toJobPayload('prj_1', { ...base, projectDir: '/opt/dbt/project' });
    expect((payload['options'] as Record<string, unknown>)['repository']).toBeUndefined();
    expect(issues({ ...base, projectDir: 'relative' })).toContain('projectDir');
    expect(issues({ ...base, projectDir: '/opt/dbt/project' })).toEqual([]);
  });

  it('in git mode: relative without “..”, https url', () => {
    const git = { ...base, repositoryUrl: 'https://git.example.com/data/dbt.git' };
    expect(issues({ ...git, projectDir: '/abs' })).toContain('projectDir');
    expect(issues({ ...git, projectDir: '../x' })).toContain('projectDir');
    expect(issues({ ...git, projectDir: 'project' })).toEqual([]);
    expect(issues({ ...base, repositoryUrl: 'ssh://x/y.git' })).toContain('repositoryUrl');
  });

  it('reads the repository back on edit, password to be typed again', () => {
    expect(
      fromJob({
        options: { type: 'dbt', repository: { type: 'git', url: 'https://g/x.git', password: 'seal' } },
      }),
    ).toMatchObject({ repositoryUrl: 'https://g/x.git', repositoryPasswordToReenter: true });
  });
});

describe('dlt job: a pipeline pulled from a git repository (ADR 0110)', () => {
  const descriptor = JOB_TYPE_REGISTRY.dlt;
  const base = {
    ...jobDefaults('dlt'),
    name: 'entra-users',
    instanceType: 'Standard_General_D4_v1',
    repositoryUrl: 'https://git.example.com/data/client360.git',
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('is proven (real run on dev, 2026-11-09): can be created, without a “bientôt” badge', () => {
    expect(descriptor.proven).toBe(true);
    expect(PROVEN_JOB_TYPES).toContain('dlt');
    expect(descriptor.group).toBe('data');
  });

  it('one entry point, and only one: module OR file', () => {
    expect(issues(base)).toContain('dltModule');
    expect(issues({ ...base, dltModule: 'pipelines.entra', dltFile: 'main.py' })).toContain('dltModule');
    expect(issues({ ...base, dltModule: 'pipelines.entra' })).toEqual([]);
    expect(issues({ ...base, dltFile: 'pipelines/entra_pipeline.py' })).toEqual([]);
  });

  it('the DltPrograms rules: https, relative paths without .., dotted module, .py file, pipeline name', () => {
    const ok = { ...base, dltModule: 'pipelines.entra' };
    expect(issues({ ...ok, repositoryUrl: 'git@git.example.com:data/p.git' })).toContain('repositoryUrl');
    for (const path of ['/etc', '../other', 'a/../../b', '-x', 'a b'])
      expect(issues({ ...ok, dltProjectDir: path, dltPythonPath: path }), path).toEqual(
        expect.arrayContaining(['dltProjectDir', 'dltPythonPath']),
      );
    expect(issues({ ...ok, dltModule: 'pipelines.entra; rm -rf /' })).toContain('dltModule');
    expect(issues({ ...base, dltFile: 'main.sh' })).toContain('dltFile');
    expect(issues({ ...base, dltFile: '../main.py' })).toContain('dltFile');
    expect(issues({ ...ok, dltPipelineName: 'a b' })).toContain('dltPipelineName');
  });

  it('emits repository (GitLibrary, typed password), project_dir, python_path, module, pipeline_name, connections', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      repositoryRevision: 'v2',
      repositoryUsername: 'graal-ci',
      repositoryPassword: 'typed-token',
      dltProjectDir: 'extract',
      dltPythonPath: 'extract/src',
      dltModule: 'pipelines.entra',
      dltPipelineName: 'entra',
      dltConnections: ['cnx-git'],
    });
    expect(payload['options']).toEqual({
      type: 'dlt',
      instance_type: 'Standard_General_D4_v1',
      repository: {
        type: 'git',
        url: 'https://git.example.com/data/client360.git',
        revision: 'v2',
        username: 'graal-ci',
        password: 'typed-token',
      },
      project_dir: 'extract',
      python_path: 'extract/src',
      module: 'pipelines.entra',
      pipeline_name: 'entra',
      connections: ['cnx-git'],
    });
    expect(validate(payload, jobRequest, '$job').join('\n')).toBe('');
  });

  it('duplicating never takes the original’s sealed password (like sas)', () => {
    const job = {
      name: 'entra',
      options: {
        type: 'dlt',
        instance_type: 'Standard_General_D4_v1',
        module: 'pipelines.entra',
        repository: { type: 'git', url: 'https://git.example.com/p.git', password: 'enc:v1:Zm9v' },
      },
    };
    const values: Record<string, unknown> = { ...allJobDefaults(), ...fromJob(job), name: 'copy' };
    expect(values['repositoryPassword']).toBe('');
    expect(values[SAS_PASSWORD_TO_REENTER]).toBe(true);
    const copied = toJobPayload('prj_1', values)['options'] as { repository: Record<string, unknown> };
    expect(copied.repository).toEqual({
      type: 'git',
      url: 'https://git.example.com/p.git',
      revision: 'main',
    });
    expect(JSON.stringify(copied)).not.toContain('enc:v1');
  });

  it('the password is a secret field; connection bindings have their field, untouched they are sent back as is', () => {
    expect(
      descriptor.fields(identity, CATALOGS).find((item) => item.name === 'repositoryPassword')?.kind,
    ).toBe('secret');
    const editor = descriptor.editor({
      type: 'dlt',
      instance_type: 'Standard_General_D4_v1',
      module: 'pipelines.entra',
      repository: {
        type: 'git',
        url: 'https://git.example.com/p.git',
        revision: 'main',
        password: 'enc:v1:Zm9v',
      },
      connection_bindings: [{ connection_id: 'cnx-pg', role: 'destination', prefix: 'DWH' }],
    });
    // ADR 0109: a field of their own (`BINDINGS_KEY`), plus a key read as JSON.
    expect(editor.unedited).not.toContain('connection_bindings');
    expect(editor.values[BINDINGS_KEY]).toEqual([
      { connection_id: 'cnx-pg', role: 'destination', prefix: 'DWH' },
    ]);
    expect(editor.bindingsChanged(editor.values)).toBe(false);
    expect(JSON.stringify(editor.values)).not.toContain('enc:v1');
    expect(editor.toOptions(editor.values)).toMatchObject({
      connection_bindings: [{ connection_id: 'cnx-pg', role: 'destination', prefix: 'DWH' }],
      repository: { password: 'enc:v1:Zm9v' },
    });
  });
});

describe('sas job: a real project (archive or repository), publication of outputs', () => {
  const descriptor = JOB_TYPE_REGISTRY.sas;
  const base = {
    ...jobDefaults('sas'),
    name: 'energy-report',
    instanceType: 'Standard_General_D4_v1',
    lines: [''],
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('lines OR main program; a main program without a project is valid (/workspace)', () => {
    expect(issues(base)).toContain('lines');
    // Without archive or repository, graal-sas looks for it in /workspace (the job's Libraries).
    expect(issues({ ...base, sasMainProgram: 'main.sas' })).toEqual([]);
    expect(issues({ ...base, sasMainProgram: 'main.sas', sasArchive: 'k-zip' })).toEqual([]);
    expect(issues({ ...base, lines: ['%let x = 1;'] })).toEqual([]);
  });

  it('refuses a path outside the project, a non-https URL and a publication outside s3://', () => {
    const project = { ...base, sasArchive: 'k-zip' };
    for (const program of ['/etc/passwd.sas', '../x.sas', 'a/../../x.sas', '-x.sas', 'main.py'])
      expect(issues({ ...project, sasMainProgram: program }), program).toContain('sasMainProgram');
    expect(issues({ ...base, lines: ['x;'], repositoryUrl: 'git@git.example.com:a/b.git' })).toContain(
      'repositoryUrl',
    );
    expect(issues({ ...base, lines: ['x;'], sasOutput: 'https://bucket/reports' })).toContain('sasOutput');
    expect(issues({ ...base, lines: ['x;'], sasOutput: 's3://Majuscules/r' })).toContain('sasOutput');
    expect(issues({ ...base, lines: ['x;'], sasOutput: 's3://energie-demo/reports' })).toEqual([]);
  });

  it('archive and repository are exclusive; a “none” archive emits nothing', () => {
    expect(
      issues({ ...base, lines: ['x;'], sasArchive: 'k-zip', repositoryUrl: 'https://git.example.com/p.git' }),
    ).toContain('sasArchive');
    const options = toJobPayload('prj_1', { ...base, lines: ['x;'], sasArchive: NO_CHOICE })['options'];
    expect(options).not.toHaveProperty('archive');
  });

  it('sends program, archive (FileLibrary) and publication, without empty lines', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      sasMainProgram: 'programs/report.sas',
      sasArchive: 'k-zip',
      sasOutput: 's3://energie-demo/reports',
      env: { REGION: 'Bretagne' },
    });
    expect(payload['options']).toEqual({
      type: 'sas',
      instance_type: 'Standard_General_D4_v1',
      program: 'programs/report.sas',
      archive: { type: 'file', key: 'k-zip' },
      output: 's3://energie-demo/reports',
      env: { REGION: 'Bretagne' },
    });
    const problems = validate(payload, jobRequest, '$job');
    expect(problems.join('\n')).toBe('');
  });

  it('repository: url, revision, subfolder, user and typed password', () => {
    const options = toJobPayload('prj_1', {
      ...base,
      sasMainProgram: 'main.sas',
      repositoryUrl: 'https://git.example.com/team/sas.git',
      repositoryRevision: 'v1.2',
      repositoryPath: 'sas',
      repositoryUsername: 'reader',
      repositoryPassword: 'typed-token',
    })['options'];
    expect(options).toMatchObject({
      program: 'main.sas',
      repository: {
        type: 'git',
        url: 'https://git.example.com/team/sas.git',
        revision: 'v1.2',
        path: 'sas',
        username: 'reader',
        password: 'typed-token',
      },
    });
    expect(options).not.toHaveProperty('archive');
  });

  it('duplicating never takes the original’s sealed password: empty field, to be typed again', () => {
    const job = {
      name: 'report',
      options: {
        type: 'sas',
        instance_type: 'Standard_General_D4_v1',
        program: 'main.sas',
        repository: { type: 'git', url: 'https://git.example.com/p.git', password: 'enc:v1:Zm9v' },
      },
    };
    const values: Record<string, unknown> = { ...allJobDefaults(), ...fromJob(job), name: 'copy' };
    expect(values['repositoryPassword']).toBe('');
    expect(values[SAS_PASSWORD_TO_REENTER]).toBe(true);
    expect(JSON.stringify(values)).not.toContain('enc:v1');
    const copied = toJobPayload('prj_1', values)['options'] as { repository: { password?: string } };
    expect(copied.repository).not.toHaveProperty('password');
    expect(JSON.stringify(copied)).not.toContain('enc:v1');
    const reentered = toJobPayload('prj_1', { ...values, repositoryPassword: 'new' })['options'] as {
      repository: { password?: string };
    };
    expect(reentered.repository.password).toBe('new');
    // An original without a password: nothing to type again.
    const plain = fromJob({
      ...job,
      options: { ...job.options, repository: { type: 'git', url: 'https://g/p.git' } },
    });
    expect(plain).not.toHaveProperty(SAS_PASSWORD_TO_REENTER);
  });

  it('archives: the .zip files of Libraries by name, plus the already chosen key absent from the list', () => {
    const libraries = [
      { value: 'k-zip', label: 'energy-project.zip' },
      { value: 'k-xpt', label: 'DEMO_J.xpt' },
    ];
    expect(archiveOptions(libraries, '')).toEqual([{ value: 'k-zip', label: 'energy-project.zip' }]);
    expect(archiveOptions(libraries, 'k-old')).toEqual([
      { value: 'k-zip', label: 'energy-project.zip' },
      { value: 'k-old', label: 'k-old' },
    ]);
    const field = descriptor
      .fields(identity, { ...CATALOGS, archives: archiveOptions(libraries, '') })
      .find((item) => item.name === 'sasArchive');
    expect(field?.options?.map((option) => option.value)).toEqual([NO_CHOICE, 'k-zip']);
  });

  it('the password is a secret field', () => {
    const field = descriptor.fields(identity, CATALOGS).find((item) => item.name === 'repositoryPassword');
    expect(field?.kind).toBe('secret');
  });
});

describe("descriptor 'beam': Java or Python pipeline (§3.22)", () => {
  const beam = (values: Record<string, unknown>) => ({ ...complete('beam'), ...values });
  const options = (values: Record<string, unknown>) =>
    toJobPayload('prj_1', beam(values))['options'] as Record<string, unknown>;
  const visible = (values: Record<string, unknown>) =>
    JOB_TYPE_REGISTRY.beam
      .fields(identity, CATALOGS)
      .filter((field) => !field.visibleWhen || field.visibleWhen(beam(values)))
      .map((field) => field.name);
  const PYTHON_FILE = { beamLanguage: 'python', beamEntryPoint: 'file', beamFile: 'pipelines/count.py' };
  const PYTHON_MODULE = {
    beamLanguage: 'python',
    beamEntryPoint: 'module',
    beamModule: 'pipelines.count',
  };

  it('Java by default: the jar fields; Python: the entry point, without jar, class or -D', () => {
    expect(jobDefaults('beam')['beamLanguage']).toBe('java');
    const java = visible({});
    expect(java).toEqual(expect.arrayContaining(['mainLibrary', 'mainClassName', 'properties']));
    for (const name of ['beamEntryPoint', 'beamFile', 'beamModule']) expect(java).not.toContain(name);
    const python = visible(PYTHON_FILE);
    expect(python).toEqual(expect.arrayContaining(['beamLanguage', 'beamEntryPoint', 'beamFile', 'runner']));
    expect(python).not.toContain('beamModule');
    for (const name of ['mainLibrary', 'mainClassName', 'properties']) expect(python).not.toContain(name);
    expect(visible(PYTHON_MODULE)).toContain('beamModule');
    expect(visible(PYTHON_MODULE)).not.toContain('beamFile');
  });

  it('the language is chosen by translated label; refusal messages exist in fr and en', () => {
    const field = JOB_TYPE_REGISTRY.beam.fields(identity, CATALOGS).find((f) => f.name === 'beamLanguage');
    expect(field?.options).toEqual([
      { value: 'java', label: 'jobs.fields.beamLanguageJava' },
      { value: 'python', label: 'jobs.fields.beamLanguagePython' },
    ]);
    const problems = [
      'mainLibraryRequired',
      'fileRequired',
      'fileInvalid',
      'moduleRequired',
      'moduleInvalid',
    ];
    for (const locale of [fr, en])
      for (const problem of problems)
        expect(typeof (locale.jobs.wizard.beam as Record<string, unknown>)[problem]).toBe('string');
  });

  it('Java: the previous payload, without `language`, `file` or `module`', () => {
    const java = options({ beamFile: 'forgotten.py', beamModule: 'oublie' });
    expect(java).toMatchObject({
      type: 'beam',
      main_library: { type: 'file', key: 'libs/app.jar' },
      runner: 'direct',
    });
    for (const key of ['language', 'file', 'module']) expect(java).not.toHaveProperty(key);
  });

  it('Python by file: `language: python` and `file`, never the jar, class or -D', () => {
    const python = options({ ...PYTHON_FILE, beamModule: 'oublie', properties: { a: 'b' } });
    expect(python).toMatchObject({ type: 'beam', language: 'python', file: 'pipelines/count.py' });
    for (const key of ['main_library', 'main_class_name', 'properties', 'module'])
      expect(python).not.toHaveProperty(key);
    expect(validate(toJobPayload('prj_1', beam(PYTHON_FILE)), jobRequest, '$job').join('\n')).toBe('');
  });

  it('Python by module: `module`, not `file`; duplicates identically', () => {
    const payload = toJobPayload('prj_1', beam({ ...PYTHON_MODULE, beamFile: 'forgotten.py' }));
    const python = payload['options'] as Record<string, unknown>;
    expect(python).toMatchObject({ language: 'python', module: 'pipelines.count' });
    expect(python).not.toHaveProperty('file');
    const again = toJobPayload('prj_1', { ...allJobDefaults(), ...fromJob(payload), name: 'trial-beam' });
    expect(again).toEqual(payload);
  });

  it('the Flink cluster is only sent with the FlinkRunner', () => {
    const direct = options({ jobManagerInstanceType: 'Standard_General_D4_v1' });
    expect(direct).not.toHaveProperty('job_manager_instance_type');
    expect(direct).not.toHaveProperty('number_task_managers');
    expect(options({ ...PYTHON_MODULE, runner: 'flink', numberTaskManagers: 2 })).toMatchObject({
      runner: 'flink',
      job_manager_instance_type: DEFAULT_INSTANCE_TYPE,
      task_manager_instance_type: DEFAULT_INSTANCE_TYPE,
      number_task_managers: 2,
    });
  });

  it('the schema requires the jar only in Java, and the file or module only in Python', () => {
    const paths = (values: Record<string, unknown>) =>
      JOB_TYPE_REGISTRY.beam.schema.safeParse(beam(values)).error?.issues.map((issue) => issue.path[0]) ?? [];
    expect(paths({ ...PYTHON_FILE, mainLibrary: '' })).toEqual([]);
    expect(paths({ ...PYTHON_FILE, beamFile: '' })).toEqual(['beamFile']);
    expect(paths({ ...PYTHON_MODULE, beamModule: ' ' })).toEqual(['beamModule']);
    expect(paths({ mainLibrary: '' })).toEqual(['mainLibrary']);
  });

  it('same refusals as JobManager.checkBeamLanguage: jar, relative file without “..”, dotted module', () => {
    const problems = (values: Record<string, unknown>) => beamFormProblems(beam(values));
    expect(problems({})).toEqual([]);
    expect(problems({ mainLibrary: '' })).toEqual([{ path: 'mainLibrary', problem: 'mainLibraryRequired' }]);
    expect(problems(PYTHON_FILE)).toEqual([]);
    expect(problems({ ...PYTHON_FILE, mainLibrary: '' })).toEqual([]);
    expect(problems({ ...PYTHON_FILE, beamFile: '' })).toEqual([
      { path: 'beamFile', problem: 'fileRequired' },
    ]);
    for (const file of ['/workspace/p.py', '../p.py', 'a/../p.py', 'a/..'])
      expect(problems({ ...PYTHON_FILE, beamFile: file }), file).toEqual([
        { path: 'beamFile', problem: 'fileInvalid' },
      ]);
    expect(problems({ ...PYTHON_FILE, beamFile: 'a/..b/p.py' })).toEqual([]);
    expect(problems(PYTHON_MODULE)).toEqual([]);
    expect(problems({ ...PYTHON_MODULE, beamModule: '' })).toEqual([
      { path: 'beamModule', problem: 'moduleRequired' },
    ]);
    for (const module of ['pipelines.', '1pipeline', 'pipelines.count; echo', 'a..b', 'a-b'])
      expect(problems({ ...PYTHON_MODULE, beamModule: module }), module).toEqual([
        { path: 'beamModule', problem: 'moduleInvalid' },
      ]);
    expect(problems({ ...PYTHON_MODULE, beamModule: '_prive.Module_2' })).toEqual([]);
  });
});

describe('port of a docker job: no public URL (decision B of 2026-11-26)', () => {
  it('the field says where the service is reachable, without promising exposure', () => {
    const field = JOB_TYPE_REGISTRY.docker.fields(identity, CATALOGS).find((f) => f.name === 'port');
    expect(field?.label).toBe('jobs.fields.port');
    expect(field?.description).toBe('jobs.fields.dockerPortHelp');
    for (const locale of [fr, en]) {
      const fields = locale.jobs.fields as Record<string, string>;
      expect(fields['port']).not.toMatch(/expos/iu);
      expect(fields['dockerPortHelp']).toContain('continuous-job-');
      expect(fields['dockerPortHelp']).toContain('8080');
    }
    expect(fr.jobs.fields.dockerPortHelp).toContain('Aucune URL publique');
    expect(en.jobs.fields.dockerPortHelp).toContain('No public URL');
  });
});
