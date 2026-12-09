// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import acte3 from '@/features/editor/fixtures/acte3.dag.json';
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
 * Ce que le legacy n'avait pas : une validation par type. Les `Validators.required` y étaient
 * dispersés dans 994 lignes de TypeScript et ne couvraient pas tous les types.
 *
 * Un bloc `describe` PAR DESCRIPTEUR (registre §7 : « un test unitaire par descripteur de type ») :
 * son schéma zod refuse le vide et chaque champ requis manquant, accepte un job complet, et le
 * `Job` qu'il produit est conforme au contrat du backend — écarts déclarés mis à part, et chacun
 * de ces écarts vérifié comme réel.
 */
const CATALOGS: JobTypeCatalogs = {
  instanceTypes: [{ value: 'Standard_General_D4_v1', label: 'Standard_General_D4_v1' }],
  graphs: [{ value: 'gph_conso', label: 'conso-regionale' }],
  connections: [{ value: 'cnx_pg_conso', label: 'pg-conso · postgresql · conso' }],
};
const identity = ((key: string) => key) as never;

/** Une valeur plausible par champ requis : ce qu'un utilisateur aurait saisi. */
const SAMPLES: Record<string, unknown> = {
  module: 'ingest',
  lines: ['echo ok'],
  mainLibrary: 'libs/app.jar',
  definition: 'gph_conso',
  mode: 'pyspark',
  image: 'harbor.exemple.fr/projet/traitement:1.0.0',
  command: 'dbt build',
  adapter: 'trino',
  moduleName: 'pipeline.main',
  workflow: 'conso',
  archive: 'libs/conso.knwf',
  datawarehouseId: 'dwh_conso',
  repositoryUrl: 'https://git.exemple.fr/data/migrations.git',
  dagId: 'conso_quotidienne',
  statement: 'SELECT region, count(*) FROM conso GROUP BY region',
  runner: 'direct',
  // Champs facultatifs, renseignés aussi : le contrat doit tenir avec TOUT ce qui peut partir.
  mainClassName: 'fr.exemple.Main',
  pyFiles: ['libs/extra.py'],
  conf: { 'spark.executor.memory': '2g' },
  packageName: 'pipeline',
  functionName: 'run',
  target: 'prod',
  profile: '/workspace/profiles',
  port: '8080',
  preferences: ['/instance/org.knime.workbench/logging=INFO'],
  repositoryPath: 'changelog.yaml',
  // Job notebook (ADR 0042 §4) : le chemin d'un .ipynb, des paramètres JSON.
  notebook: 'analyse.ipynb',
  notebookParameters: '{"n": 7}',
  experiment: 'notebooks-conso',
  // Évaluation Hadoop (ADR 0105, H6) : au moins une source, ici deux.
  resourceManagerConnectionId: 'cnx-rm',
  hdfsConnectionId: 'cnx-nn',
  hdfsPaths: ['/data'],
  // Copie HDFS → S3 (ADR 0105, H3).
  copyHdfsConnectionId: 'cnx-nn',
  copySources: ['/data/raw'],
  copyTarget: 's3a://lac-projet/hdfs',
  // Conversion Hive → Iceberg (ADR 0105, H4).
  migrationMetastoreConnectionId: 'cnx-hms',
  migrationTables: ['ventes.commandes'],
  compareLeft: 'graal:lac.commandes',
  compareRight: 'graal:lac.commandes_copie',
  // Réplication Kafka (ADR 0105, H10).
  mirrorSourceStreamId: 'str-source',
  mirrorTargetStreamId: 'str-cible',
  mirrorTopics: ['ventes'],
  // Pipeline dlt tiré de git (ADR 0110) : un module, et tout le reste renseigné.
  dltProjectDir: 'extract',
  dltPythonPath: 'extract/src',
  dltModule: 'pipelines.entra',
  dltPipelineName: 'entra',
  dltConnections: ['cnx-git'],
};

function complete(type: JobType) {
  const descriptor = JOB_TYPE_REGISTRY[type];
  const values: Record<string, unknown> = { ...jobDefaults(type), name: `essai-${type}` };
  for (const field of descriptor.fields(identity, CATALOGS))
    if (field.name in SAMPLES) values[field.name] = SAMPLES[field.name];
  if (type === 'lowcode') values[LOWCODE_DAG_KEY] = acte3;
  return values;
}

const optionsSchema = contract.components?.schemas?.['Options'] as Schema & {
  discriminator: { mapping: Record<string, string> };
};
const jobRequest = requestSchema(
  findOperation('POST', '/projects/prj/jobs')!.operation,
  'application/vnd.graal.systems.v1.job+json',
)!;

/** Clés propres d'un schéma `*Options` du contrat (branche `allOf` hors `Options`). */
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

describe('registre des types de job', () => {
  it('couvre les 35 types : les 26 du registre §0, notebook (ADR 0042 §4), le job SQL (F3.3), hadoop-assess, hdfs-copy, iceberg-migration, compare et kafka-mirror (ADR 0105, H6, H3, H4, H8 et H10), dlt (ADR 0110), dbmate (ADR 0118), chacun avec son descripteur', () => {
    expect(JOB_TYPES).toHaveLength(35);
    expect(Object.keys(JOB_TYPE_REGISTRY).sort()).toEqual([...JOB_TYPES].sort());
    for (const type of JOB_TYPES) expect(JOB_TYPE_REGISTRY[type].type).toBe(type);
  });

  it('les types prouvés en cluster (registre §0) sont créables ; les autres portent « bientôt » (aucun depuis le 2026-11-04)', () => {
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
      // 2026-11-05 : banc des types de plateforme de l'ADR 0105 (dev/smoke/types-plateforme-banc.sh).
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

  it('chaque type appartient à un groupe de la roue, et chaque groupe a au moins un type', () => {
    for (const group of JOB_TYPE_GROUPS)
      expect(JOB_TYPES.some((type) => JOB_TYPE_REGISTRY[type].group === group)).toBe(true);
  });

  it('une clé partagée entre types a la même valeur initiale partout (changer de type ne perd rien)', () => {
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

  it('les types sans schéma au contrat sont exactement ceux que le discriminant `Options` ignore', () => {
    const mapped = Object.keys(optionsSchema.discriminator.mapping);
    expect(JOB_TYPES.filter((type) => JOB_TYPE_REGISTRY[type].contract === null)).toEqual(
      JOB_TYPES.filter((type) => !mapped.includes(type)),
    );
  });

  it('chaque libellé, aide, type et description de type existe en fr ET en en', () => {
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

describe.each(JOB_TYPES)('descripteur « %s »', (type) => {
  const descriptor = JOB_TYPE_REGISTRY[type];
  const fields = descriptor.fields(identity, CATALOGS);
  // Un champ conditionnel masqué (fichier d'un pipeline Beam Python pour un job Java) n'est pas requis.
  const required = fields
    .filter((field) => field.required && (!field.visibleWhen || field.visibleWhen(complete(type))))
    .map((field) => field.name);

  it('expose au moins un champ requis, et son schéma refuse un payload vide', () => {
    expect(required.length).toBeGreaterThan(0);
    expect(descriptor.schema.safeParse({}).success).toBe(false);
  });

  it('accepte un job complet', () => {
    const result = descriptor.schema.safeParse(complete(type));
    expect(result.success, JSON.stringify(result.error?.issues)).toBe(true);
  });

  it.each(required)('refuse le job quand « %s » manque', (name) => {
    const values = complete(type);
    values[name] = Array.isArray(values[name]) ? [] : typeof values[name] === 'number' ? 0 : '';
    const result = descriptor.schema.safeParse(values);
    expect(result.success).toBe(false);
    expect(result.error?.issues.map((issue) => issue.path[0])).toContain(name);
  });

  it('produit un Job conforme au contrat (hors écarts déclarés), discriminant compris', () => {
    const payload = toJobPayload('prj_1', complete(type));
    expect((payload['options'] as { type: string }).type).toBe(type);
    const problems = validate(withoutGaps(payload, descriptor.contractGaps), jobRequest, '$job');
    expect(problems.join('\n')).toBe('');
  });

  it('chaque écart déclaré est un vrai écart du contrat, et il est bien émis', () => {
    const options = toJobPayload('prj_1', complete(type))['options'] as Record<string, unknown>;
    const known = descriptor.contract ? contractKeys(descriptor.contract) : [];
    for (const gap of descriptor.contractGaps) {
      expect(known, `${gap} est au contrat : retirer l'écart`).not.toContain(gap);
      expect(options, `${gap} déclaré mais jamais émis`).toHaveProperty(gap);
    }
    if (descriptor.contract) {
      expect(optionsSchema.discriminator.mapping[type]).toBe(`#/components/schemas/${descriptor.contract}`);
    } else {
      expect(
        optionsSchema.discriminator.mapping[type],
        `${type} est au contrat : le déclarer`,
      ).toBeUndefined();
    }
  });

  it('se duplique : Job → valeurs → Job à l’identique (le nom mis à part)', () => {
    const payload = toJobPayload('prj_1', complete(type));
    const again = toJobPayload('prj_1', {
      ...allJobDefaults(),
      ...fromJob(payload),
      name: `essai-${type}`,
      ...(type === 'lowcode' ? { definition: 'gph_conso', [LOWCODE_DAG_KEY]: acte3 } : {}),
    });
    expect(again).toEqual(payload);
  });
});

describe('règles propres à un type', () => {
  it('dask et ray refusent un maximum de workers inférieur au minimum', () => {
    for (const type of ['dask', 'ray'] as const) {
      const values = { ...complete(type), numberWorkers: 4, numberWorkersMax: 2 };
      const result = JOB_TYPE_REGISTRY[type].schema.safeParse(values);
      expect(result.error?.issues.map((issue) => issue.path[0])).toEqual(['numberWorkersMax']);
    }
  });

  it('spark exige un nombre d’exécuteurs entier et positif', () => {
    const base = complete('spark');
    expect(JOB_TYPE_REGISTRY.spark.schema.safeParse({ ...base, numberExecutors: 0 }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.spark.schema.safeParse({ ...base, numberExecutors: 1.5 }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.spark.schema.safeParse({ ...base, numberExecutors: 4 }).success).toBe(true);
  });

  it('bash refuse un script entièrement vide', () => {
    expect(JOB_TYPE_REGISTRY.bash.schema.safeParse({ ...complete('bash'), lines: ['', '  '] }).success).toBe(
      false,
    );
  });

  it('docker refuse une référence d’image avec espace, et un port non numérique', () => {
    const base = complete('docker');
    expect(JOB_TYPE_REGISTRY.docker.schema.safeParse({ ...base, image: 'mon image' }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.docker.schema.safeParse({ ...base, port: 'http' }).success).toBe(false);
    expect(JOB_TYPE_REGISTRY.docker.schema.safeParse({ ...base, port: '8080' }).success).toBe(true);
  });

  it('une migration exige un dépôt Git joignable (https, ssh ou git@)', () => {
    const base = complete('database-migration');
    const schema = JOB_TYPE_REGISTRY['database-migration'].schema;
    expect(schema.safeParse({ ...base, repositoryUrl: 'ftp://x' }).success).toBe(false);
    expect(schema.safeParse({ ...base, repositoryUrl: 'git@git.exemple.fr:data/m.git' }).success).toBe(true);
    const options = toJobPayload('prj_1', base)['options'];
    expect(options).toMatchObject({
      repository: {
        type: 'git',
        url: 'https://git.exemple.fr/data/migrations.git',
        revision: 'main',
      },
    });
  });

  it('un job low-code porte le DAG (un objet), jamais l’identifiant du graphe', () => {
    const options = toJobPayload('prj_1', complete('lowcode'))['options'] as Record<string, unknown>;
    expect(options['definition']).toEqual(acte3);
    expect(JSON.stringify(options)).not.toContain('gph_conso');
  });

  it('spark émet ses bibliothèques en `FileLibrary`, comme le contrat', () => {
    const options = toJobPayload('prj_1', { ...complete('spark'), pyFiles: ['libs/a.py'] })['options'];
    expect(options).toMatchObject({
      main_library: { type: 'file', key: 'libs/app.jar' },
      py_files: [{ type: 'file', key: 'libs/a.py' }],
    });
  });
});

describe('descripteur « hadoop-assess » : au moins une source (ADR 0105, H6)', () => {
  it('refuse un job sans aucune source, et « non lue » ne compte pas', () => {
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

  it('émet les *_connection_id du contrat, jamais une source « non lue »', () => {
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

describe('descripteur « apachesqoop » : connexion du projet (ADR 0071) ou --connect sur la ligne', () => {
  const sqoop = (values: Record<string, unknown>) => ({ ...complete('apachesqoop'), ...values });
  const options = (values: Record<string, unknown>) =>
    toJobPayload('prj_1', sqoop(values))['options'] as Record<string, unknown>;
  const WITH_CONNECTION = 'import --table conso --target-dir s3a://<bucket>/sqoop/conso';

  it('propose « aucune » puis les connexions du catalogue ; « aucune » par défaut', () => {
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

  it('l’exemple de ligne est traduit (placeholder i18n), sans --connect', () => {
    const field = JOB_TYPE_REGISTRY.apachesqoop.fields(identity, CATALOGS).find((f) => f.name === 'command');
    expect(field?.placeholder).toBe('jobs.fields.sqoopCommandPlaceholder');
    expect(fr.jobs.fields.sqoopCommandPlaceholder).toBe(WITH_CONNECTION);
    expect(en.jobs.fields.sqoopCommandPlaceholder).toBe(WITH_CONNECTION);
  });

  it('une connexion choisie part en `connection_id` ; « aucune » ne part jamais', () => {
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

  it('avec connexion : ni --connect, ni --username sur la ligne, ni password_env', () => {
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
        sqoop({ command: 'import --username=lecteur --table conso', connectionId: 'cnx_pg_conso' }),
      ),
    ).toEqual([{ path: 'command', problem: 'lineHasConnection' }]);
  });

  it('sans connexion : --connect est requis sur la ligne', () => {
    expect(sqoopFormProblems(sqoop({ command: WITH_CONNECTION, connectionId: NO_CHOICE }))).toEqual([
      { path: 'command', problem: 'missingConnect' },
    ]);
    expect(
      sqoopFormProblems(
        sqoop({ command: 'import --connect jdbc:postgresql://h/d --table conso', connectionId: NO_CHOICE }),
      ),
    ).toEqual([]);
  });

  it('chaque refus a son message en fr ET en en', () => {
    for (const problem of ['lineHasConnection', 'passwordEnvWithConnection', 'missingConnect'] as const) {
      expect(typeof fr.jobs.wizard.sqoop[problem]).toBe('string');
      expect(typeof en.jobs.wizard.sqoop[problem]).toBe('string');
    }
    expect(fr.jobs.wizard.sqoop.connectionNotice).toContain('{{name}}');
    expect(en.jobs.wizard.sqoop.connectionNotice).toContain('{{name}}');
  });
});

describe('champs communs', () => {
  it('impose un nom utilisable comme identifiant', () => {
    expect(jobBasicsSchema.safeParse({ name: 'conso-daily' }).success).toBe(true);
    expect(jobBasicsSchema.safeParse({ name: 'Conso Daily' }).success).toBe(false);
    expect(jobBasicsSchema.safeParse({ name: '-conso' }).success).toBe(false);
  });

  it('n’exige un cron et une infrastructure que si la planification est « cron », et valide le cron', () => {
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

  it('refuse un délai nul et un nombre de tentatives négatif', () => {
    expect(jobAdvancedSchema.safeParse({ timeoutSeconds: 0, maxRetries: 0 }).success).toBe(false);
    expect(jobAdvancedSchema.safeParse({ timeoutSeconds: 60, maxRetries: -1 }).success).toBe(false);
    expect(jobAdvancedSchema.safeParse({ timeoutSeconds: 60, maxRetries: 0 }).success).toBe(true);
  });
});

describe('bibliothèques d’un job (fichiers du projet SAS, jar Hadoop)', () => {
  const t = ((key: string) => key) as unknown as Parameters<typeof jobAdvancedFields>[0];
  const libraries = (options?: { value: string; label: string }[]) =>
    jobAdvancedFields(t, [], options).find((field) => field.name === 'libraries');

  it('propose les fichiers déposés, par leur nom, quand il y en a', () => {
    const options = [
      { value: 'k-cdc', label: 'cdc-source-code.sas' },
      { value: 'k-demo', label: 'DEMO_J.xpt' },
    ];
    expect(libraries(options)).toMatchObject({ kind: 'list', options });
    expect(libraries()).not.toHaveProperty('options');
  });

  it('envoie les clés choisies en FileLibrary, et les relit depuis un job', () => {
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
  it('produit la forme du contrat pour un job python planifié', () => {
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

  it('n’écrit jamais `continuous`', () => {
    expect(toJobPayload('prj_1', complete('bash'))).not.toHaveProperty('continuous');
  });

  it('retombe sur `once` quand la planification n’est pas cron', () => {
    const payload = toJobPayload('prj_1', complete('spark'));
    expect(payload['schedule']).toEqual({ type: 'once' });
    expect(payload['options']).toMatchObject({ type: 'spark', number_executors: 2 });
  });
});

describe('descripteur « notebook » : chemin OU contenu, paramètres en objet JSON', () => {
  const descriptor = JOB_TYPE_REGISTRY['notebook'];
  const base = { ...jobDefaults('notebook'), name: 'essai-notebook', instanceType: 'Standard_General_D4_v1' };
  it('exige exactement l’un du chemin et du contenu', () => {
    expect(descriptor.schema.safeParse({ ...base, notebook: 'a.ipynb' }).success).toBe(true);
    expect(descriptor.schema.safeParse({ ...base, notebookSource: '{"cells":[]}' }).success).toBe(true);
    expect(descriptor.schema.safeParse({ ...base }).success).toBe(false);
    expect(descriptor.schema.safeParse({ ...base, notebook: 'a.ipynb', notebookSource: '{}' }).success).toBe(
      false,
    );
  });
  it('refuse des paramètres qui ne sont pas un objet JSON, et les envoie en objet', () => {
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

describe('job dbmate : les migrations SQL d’un dépôt git (ADR 0118)', () => {
  const descriptor = JOB_TYPE_REGISTRY.dbmate;
  const base = {
    ...jobDefaults('dbmate'),
    name: 'migrations-c360',
    instanceType: 'Standard_General_D4_v1',
    repositoryUrl: 'https://git.exemple.fr/data/client360.git',
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('émet repository, migrations_dir, command et le script after', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      dbmateMigrationsDir: 'database/migrations',
      dbmateAfter: 'database/scripts/apply_role_passwords.py',
    });
    expect(payload['options']).toMatchObject({
      type: 'dbmate',
      repository: { type: 'git', url: 'https://git.exemple.fr/data/client360.git' },
      migrations_dir: 'database/migrations',
      command: 'up',
      after: 'database/scripts/apply_role_passwords.py',
    });
  });

  it('refuse un chemin qui sort du dépôt, et after avec status ou rollback', () => {
    expect(issues({ ...base, dbmateMigrationsDir: '../x' })).toContain('dbmateMigrationsDir');
    expect(issues({ ...base, dbmateAfter: 'a.sh' })).toContain('dbmateAfter');
    expect(issues({ ...base, dbmateCommand: 'status', dbmateAfter: 'a.py' })).toContain('dbmateAfter');
    expect(issues({ ...base, dbmateAfter: 'a.py' })).toEqual([]);
  });
});

describe('job dbt : projet tiré d’un dépôt git (ADR 0118, #861)', () => {
  const descriptor = JOB_TYPE_REGISTRY.dbt;
  const base = {
    ...jobDefaults('dbt'),
    command: 'dbt build',
    name: 'dbt-git',
    instanceType: 'Standard_General_D4_v1',
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('émet repository (avec mot de passe saisi) et des chemins relatifs', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      repositoryUrl: 'https://git.exemple.fr/data/dbt.git',
      repositoryPassword: 'jeton',
      projectDir: 'projet',
      profile: 'profiles',
    });
    expect(payload['options']).toMatchObject({
      type: 'dbt',
      repository: {
        type: 'git',
        url: 'https://git.exemple.fr/data/dbt.git',
        revision: 'main',
        password: 'jeton',
      },
      project_dir: 'projet',
      profile: 'profiles',
    });
  });

  it('sans dépôt : pas de repository, project_dir absolu', () => {
    const payload = toJobPayload('prj_1', { ...base, projectDir: '/opt/dbt/projet' });
    expect((payload['options'] as Record<string, unknown>)['repository']).toBeUndefined();
    expect(issues({ ...base, projectDir: 'relatif' })).toContain('projectDir');
    expect(issues({ ...base, projectDir: '/opt/dbt/projet' })).toEqual([]);
  });

  it('en mode git : relatif sans « .. », url https', () => {
    const git = { ...base, repositoryUrl: 'https://git.exemple.fr/data/dbt.git' };
    expect(issues({ ...git, projectDir: '/abs' })).toContain('projectDir');
    expect(issues({ ...git, projectDir: '../x' })).toContain('projectDir');
    expect(issues({ ...git, projectDir: 'projet' })).toEqual([]);
    expect(issues({ ...base, repositoryUrl: 'ssh://x/y.git' })).toContain('repositoryUrl');
  });

  it('relit le dépôt à l’édition, mot de passe à ressaisir', () => {
    expect(
      fromJob({
        options: { type: 'dbt', repository: { type: 'git', url: 'https://g/x.git', password: 'seal' } },
      }),
    ).toMatchObject({ repositoryUrl: 'https://g/x.git', repositoryPasswordToReenter: true });
  });
});

describe('job dlt : un pipeline tiré d’un dépôt git (ADR 0110)', () => {
  const descriptor = JOB_TYPE_REGISTRY.dlt;
  const base = {
    ...jobDefaults('dlt'),
    name: 'entra-users',
    instanceType: 'Standard_General_D4_v1',
    repositoryUrl: 'https://git.exemple.fr/data/client360.git',
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('est prouvé (run réel sur dev, 2026-11-09) : créable, sans badge « bientôt »', () => {
    expect(descriptor.proven).toBe(true);
    expect(PROVEN_JOB_TYPES).toContain('dlt');
    expect(descriptor.group).toBe('data');
  });

  it('un point d’entrée, et un seul : module OU fichier', () => {
    expect(issues(base)).toContain('dltModule');
    expect(issues({ ...base, dltModule: 'pipelines.entra', dltFile: 'main.py' })).toContain('dltModule');
    expect(issues({ ...base, dltModule: 'pipelines.entra' })).toEqual([]);
    expect(issues({ ...base, dltFile: 'pipelines/entra_pipeline.py' })).toEqual([]);
  });

  it('les règles de DltPrograms : https, chemins relatifs sans .., module pointé, fichier .py, nom de pipeline', () => {
    const ok = { ...base, dltModule: 'pipelines.entra' };
    expect(issues({ ...ok, repositoryUrl: 'git@git.exemple.fr:data/p.git' })).toContain('repositoryUrl');
    for (const path of ['/etc', '../autre', 'a/../../b', '-x', 'a b'])
      expect(issues({ ...ok, dltProjectDir: path, dltPythonPath: path }), path).toEqual(
        expect.arrayContaining(['dltProjectDir', 'dltPythonPath']),
      );
    expect(issues({ ...ok, dltModule: 'pipelines.entra; rm -rf /' })).toContain('dltModule');
    expect(issues({ ...base, dltFile: 'main.sh' })).toContain('dltFile');
    expect(issues({ ...base, dltFile: '../main.py' })).toContain('dltFile');
    expect(issues({ ...ok, dltPipelineName: 'a b' })).toContain('dltPipelineName');
  });

  it('émet repository (GitLibrary, mot de passe saisi), project_dir, python_path, module, pipeline_name, connections', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      repositoryRevision: 'v2',
      repositoryUsername: 'graal-ci',
      repositoryPassword: 'jeton-saisi',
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
        url: 'https://git.exemple.fr/data/client360.git',
        revision: 'v2',
        username: 'graal-ci',
        password: 'jeton-saisi',
      },
      project_dir: 'extract',
      python_path: 'extract/src',
      module: 'pipelines.entra',
      pipeline_name: 'entra',
      connections: ['cnx-git'],
    });
    expect(validate(payload, jobRequest, '$job').join('\n')).toBe('');
  });

  it('dupliquer ne reprend jamais le mot de passe scellé de l’original (comme sas)', () => {
    const job = {
      name: 'entra',
      options: {
        type: 'dlt',
        instance_type: 'Standard_General_D4_v1',
        module: 'pipelines.entra',
        repository: { type: 'git', url: 'https://git.exemple.fr/p.git', password: 'enc:v1:Zm9v' },
      },
    };
    const values: Record<string, unknown> = { ...allJobDefaults(), ...fromJob(job), name: 'copie' };
    expect(values['repositoryPassword']).toBe('');
    expect(values[SAS_PASSWORD_TO_REENTER]).toBe(true);
    const copied = toJobPayload('prj_1', values)['options'] as { repository: Record<string, unknown> };
    expect(copied.repository).toEqual({ type: 'git', url: 'https://git.exemple.fr/p.git', revision: 'main' });
    expect(JSON.stringify(copied)).not.toContain('enc:v1');
  });

  it('le mot de passe est un champ secret ; les liaisons de connexions ont leur champ, intactes elles repartent telles quelles', () => {
    expect(
      descriptor.fields(identity, CATALOGS).find((item) => item.name === 'repositoryPassword')?.kind,
    ).toBe('secret');
    const editor = descriptor.editor({
      type: 'dlt',
      instance_type: 'Standard_General_D4_v1',
      module: 'pipelines.entra',
      repository: {
        type: 'git',
        url: 'https://git.exemple.fr/p.git',
        revision: 'main',
        password: 'enc:v1:Zm9v',
      },
      connection_bindings: [{ connection_id: 'cnx-pg', role: 'destination', prefix: 'DWH' }],
    });
    // ADR 0109 : un champ à elles (`BINDINGS_KEY`), plus une clé lue en JSON.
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

describe('job sas : un vrai projet (archive ou dépôt), publication des sorties', () => {
  const descriptor = JOB_TYPE_REGISTRY.sas;
  const base = {
    ...jobDefaults('sas'),
    name: 'rapport-energie',
    instanceType: 'Standard_General_D4_v1',
    lines: [''],
  };
  const issues = (values: Record<string, unknown>) =>
    descriptor.schema.safeParse(values).error?.issues.map((issue) => issue.path[0]) ?? [];

  it('lines OU programme principal ; un programme principal sans projet est valide (/workspace)', () => {
    expect(issues(base)).toContain('lines');
    // Sans archive ni dépôt, graal-sas le cherche dans /workspace (les Bibliothèques du job).
    expect(issues({ ...base, sasMainProgram: 'main.sas' })).toEqual([]);
    expect(issues({ ...base, sasMainProgram: 'main.sas', sasArchive: 'k-zip' })).toEqual([]);
    expect(issues({ ...base, lines: ['%let x = 1;'] })).toEqual([]);
  });

  it('refuse un chemin hors du projet, une URL non https et une publication hors s3://', () => {
    const project = { ...base, sasArchive: 'k-zip' };
    for (const program of ['/etc/passwd.sas', '../x.sas', 'a/../../x.sas', '-x.sas', 'main.py'])
      expect(issues({ ...project, sasMainProgram: program }), program).toContain('sasMainProgram');
    expect(issues({ ...base, lines: ['x;'], repositoryUrl: 'git@git.exemple.fr:a/b.git' })).toContain(
      'repositoryUrl',
    );
    expect(issues({ ...base, lines: ['x;'], sasOutput: 'https://bucket/rapports' })).toContain('sasOutput');
    expect(issues({ ...base, lines: ['x;'], sasOutput: 's3://Majuscules/r' })).toContain('sasOutput');
    expect(issues({ ...base, lines: ['x;'], sasOutput: 's3://energie-demo/rapports' })).toEqual([]);
  });

  it('archive et dépôt s’excluent ; « aucune » archive n’émet rien', () => {
    expect(
      issues({ ...base, lines: ['x;'], sasArchive: 'k-zip', repositoryUrl: 'https://git.exemple.fr/p.git' }),
    ).toContain('sasArchive');
    const options = toJobPayload('prj_1', { ...base, lines: ['x;'], sasArchive: NO_CHOICE })['options'];
    expect(options).not.toHaveProperty('archive');
  });

  it('envoie programme, archive (FileLibrary) et publication, sans lines vides', () => {
    const payload = toJobPayload('prj_1', {
      ...base,
      sasMainProgram: 'programmes/rapport.sas',
      sasArchive: 'k-zip',
      sasOutput: 's3://energie-demo/rapports',
      env: { REGION: 'Bretagne' },
    });
    expect(payload['options']).toEqual({
      type: 'sas',
      instance_type: 'Standard_General_D4_v1',
      program: 'programmes/rapport.sas',
      archive: { type: 'file', key: 'k-zip' },
      output: 's3://energie-demo/rapports',
      env: { REGION: 'Bretagne' },
    });
    const problems = validate(payload, jobRequest, '$job');
    expect(problems.join('\n')).toBe('');
  });

  it('dépôt : url, révision, sous-dossier, utilisateur et mot de passe saisi', () => {
    const options = toJobPayload('prj_1', {
      ...base,
      sasMainProgram: 'main.sas',
      repositoryUrl: 'https://git.exemple.fr/equipe/sas.git',
      repositoryRevision: 'v1.2',
      repositoryPath: 'sas',
      repositoryUsername: 'lecteur',
      repositoryPassword: 'jeton-saisi',
    })['options'];
    expect(options).toMatchObject({
      program: 'main.sas',
      repository: {
        type: 'git',
        url: 'https://git.exemple.fr/equipe/sas.git',
        revision: 'v1.2',
        path: 'sas',
        username: 'lecteur',
        password: 'jeton-saisi',
      },
    });
    expect(options).not.toHaveProperty('archive');
  });

  it('dupliquer ne reprend jamais le mot de passe scellé de l’original : champ vide, à ressaisir', () => {
    const job = {
      name: 'rapport',
      options: {
        type: 'sas',
        instance_type: 'Standard_General_D4_v1',
        program: 'main.sas',
        repository: { type: 'git', url: 'https://git.exemple.fr/p.git', password: 'enc:v1:Zm9v' },
      },
    };
    const values: Record<string, unknown> = { ...allJobDefaults(), ...fromJob(job), name: 'copie' };
    expect(values['repositoryPassword']).toBe('');
    expect(values[SAS_PASSWORD_TO_REENTER]).toBe(true);
    expect(JSON.stringify(values)).not.toContain('enc:v1');
    const copied = toJobPayload('prj_1', values)['options'] as { repository: { password?: string } };
    expect(copied.repository).not.toHaveProperty('password');
    expect(JSON.stringify(copied)).not.toContain('enc:v1');
    const reentered = toJobPayload('prj_1', { ...values, repositoryPassword: 'nouveau' })['options'] as {
      repository: { password?: string };
    };
    expect(reentered.repository.password).toBe('nouveau');
    // Un original sans mot de passe : rien à ressaisir.
    const plain = fromJob({
      ...job,
      options: { ...job.options, repository: { type: 'git', url: 'https://g/p.git' } },
    });
    expect(plain).not.toHaveProperty(SAS_PASSWORD_TO_REENTER);
  });

  it('archives : les .zip de Bibliothèques par leur nom, plus la clé déjà choisie absente de la liste', () => {
    const libraries = [
      { value: 'k-zip', label: 'projet-energie.zip' },
      { value: 'k-xpt', label: 'DEMO_J.xpt' },
    ];
    expect(archiveOptions(libraries, '')).toEqual([{ value: 'k-zip', label: 'projet-energie.zip' }]);
    expect(archiveOptions(libraries, 'k-ancien')).toEqual([
      { value: 'k-zip', label: 'projet-energie.zip' },
      { value: 'k-ancien', label: 'k-ancien' },
    ]);
    const field = descriptor
      .fields(identity, { ...CATALOGS, archives: archiveOptions(libraries, '') })
      .find((item) => item.name === 'sasArchive');
    expect(field?.options?.map((option) => option.value)).toEqual([NO_CHOICE, 'k-zip']);
  });

  it('le mot de passe est un champ secret', () => {
    const field = descriptor.fields(identity, CATALOGS).find((item) => item.name === 'repositoryPassword');
    expect(field?.kind).toBe('secret');
  });
});

describe('descripteur « beam » : pipeline Java ou Python (§3.22)', () => {
  const beam = (values: Record<string, unknown>) => ({ ...complete('beam'), ...values });
  const options = (values: Record<string, unknown>) =>
    toJobPayload('prj_1', beam(values))['options'] as Record<string, unknown>;
  const visible = (values: Record<string, unknown>) =>
    JOB_TYPE_REGISTRY.beam
      .fields(identity, CATALOGS)
      .filter((field) => !field.visibleWhen || field.visibleWhen(beam(values)))
      .map((field) => field.name);
  const PYTHON_FILE = { beamLanguage: 'python', beamEntryPoint: 'file', beamFile: 'pipelines/comptage.py' };
  const PYTHON_MODULE = {
    beamLanguage: 'python',
    beamEntryPoint: 'module',
    beamModule: 'pipelines.comptage',
  };

  it('Java par défaut : les champs du jar ; Python : le point d’entrée, sans jar, classe ni -D', () => {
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

  it('le langage se choisit par libellé traduit ; les messages de refus existent en fr et en en', () => {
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

  it('Java : la charge d’avant, sans `language`, `file` ni `module`', () => {
    const java = options({ beamFile: 'oublie.py', beamModule: 'oublie' });
    expect(java).toMatchObject({
      type: 'beam',
      main_library: { type: 'file', key: 'libs/app.jar' },
      runner: 'direct',
    });
    for (const key of ['language', 'file', 'module']) expect(java).not.toHaveProperty(key);
  });

  it('Python par fichier : `language: python` et `file`, jamais le jar, la classe ni les -D', () => {
    const python = options({ ...PYTHON_FILE, beamModule: 'oublie', properties: { a: 'b' } });
    expect(python).toMatchObject({ type: 'beam', language: 'python', file: 'pipelines/comptage.py' });
    for (const key of ['main_library', 'main_class_name', 'properties', 'module'])
      expect(python).not.toHaveProperty(key);
    expect(validate(toJobPayload('prj_1', beam(PYTHON_FILE)), jobRequest, '$job').join('\n')).toBe('');
  });

  it('Python par module : `module`, pas `file` ; se duplique à l’identique', () => {
    const payload = toJobPayload('prj_1', beam({ ...PYTHON_MODULE, beamFile: 'oublie.py' }));
    const python = payload['options'] as Record<string, unknown>;
    expect(python).toMatchObject({ language: 'python', module: 'pipelines.comptage' });
    expect(python).not.toHaveProperty('file');
    const again = toJobPayload('prj_1', { ...allJobDefaults(), ...fromJob(payload), name: 'essai-beam' });
    expect(again).toEqual(payload);
  });

  it('le cluster Flink ne part qu’avec le FlinkRunner', () => {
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

  it('le schéma n’exige le jar qu’en Java, et le fichier ou le module qu’en Python', () => {
    const paths = (values: Record<string, unknown>) =>
      JOB_TYPE_REGISTRY.beam.schema.safeParse(beam(values)).error?.issues.map((issue) => issue.path[0]) ?? [];
    expect(paths({ ...PYTHON_FILE, mainLibrary: '' })).toEqual([]);
    expect(paths({ ...PYTHON_FILE, beamFile: '' })).toEqual(['beamFile']);
    expect(paths({ ...PYTHON_MODULE, beamModule: ' ' })).toEqual(['beamModule']);
    expect(paths({ mainLibrary: '' })).toEqual(['mainLibrary']);
  });

  it('mêmes refus que JobManager.checkBeamLanguage : jar, fichier relatif sans « .. », module pointé', () => {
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
    for (const module of ['pipelines.', '1pipeline', 'pipelines.comptage; echo', 'a..b', 'a-b'])
      expect(problems({ ...PYTHON_MODULE, beamModule: module }), module).toEqual([
        { path: 'beamModule', problem: 'moduleInvalid' },
      ]);
    expect(problems({ ...PYTHON_MODULE, beamModule: '_prive.Module_2' })).toEqual([]);
  });
});

describe('port d’un job docker : aucune URL publique (décision B du 2026-11-26)', () => {
  it('le champ dit où le service est joignable, sans promettre d’exposition', () => {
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
