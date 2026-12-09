// SPDX-License-Identifier: Apache-2.0
import { alertWriteTools } from './alerts.ts';
import { endpointWriteTools } from './endpoints.ts';
import { z } from 'zod';
import { JSON_MEDIA, MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import {
  id,
  NOTIFY_OPERATIONS,
  resolveIdentity,
  resolveInfrastructure,
  resolveInstanceType,
} from './shared.ts';
import { catalogWriteTools } from './catalog.ts';
import { datastoreWriteTools } from './datastores.ts';
import { connectionWriteTools } from './connections.ts';
import { previewWriteTools } from './lineage.ts';
import { destructiveTools, moreWriteTools } from './write-more.ts';
import { socialWriteTools } from './write-social.ts';
import { workflowWriteTools } from './workflows.ts';
import { mlSessionDestructiveTools, mlSessionWriteTools } from './ml-sessions.ts';
import {
  catchUpShape,
  orchestrationDestructiveTools,
  orchestrationWriteTools,
  planCron,
  scheduleOperations,
} from './orchestration.ts';

/**
 * Les outils d'écriture. Ce fichier porte les 4 d'origine (ADR 0012) ; les autres, dont les
 * outils destructifs, vivent dans `write-more.ts` (ADR 0022).
 *
 * Deux invariants, tous deux non négociables :
 * 1. **rien de destructif n'est exposé par défaut** — les outils qui arrêtent ou suppriment
 *    (`destructive: true`) ne sont enregistrés que si l'exploitant pose
 *    `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` ; c'est l'argument qui rend l'acte 7 acceptable par un RSSI ;
 * 2. **chaque écriture réussie pousse une notification** dans la console (`POST /notifications`),
 *    avec l'acteur `agent-mcp`. Le résultat de l'outil porte `notified`, pour que l'agent puisse
 *    dire à l'écran si la trace est partie.
 *
 * Ce que le vrai `graal-api` a imposé le 2026-09-25 (mesuré contre `localhost:8080`, projet créé
 * par un utilisateur, jetons `graal-seed` et `platform-admin`) :
 * - un job sans `options.instance_type` → 400 `MISSING_PARAMETER` « instanceType is mandatory » ;
 * - un job sans `identity_id` → **500** (colonne `NOT NULL`, liaison R2DBC sans `bindNull`) ;
 * - un job ou un run créé par un jeton **machine** sans `owner` → 400 `MISSING_OWNER`
 *   (`JobManager.createJob` / `createRun`) ; avec `owner` = `azp` du jeton → 201 ;
 * - un run sans infrastructure → 500 « Need at least an infrastructure or a device » (c'est le
 *   chantier de l'exécution, pas celui-ci : l'outil rend l'erreur telle quelle).
 */

/**
 * Les runtimes que `create_job` sait créer : les quatre d'origine (périmètre v1), les types JVM, flux et
 * Hadoop du registre §0 (lot L04, 2026-10-10 : prouvés sur k3d par `dev/smoke/types-jvm-flux.sh`), puis ceux
 * prouvés sur k3d par le lot L05 (ADR 0048) — entraînement distribué, KNIME, Airflow, SQL — et `sas` (L12).
 */
/**
 * Les options de connexion présentes sur une ligne Sqoop (`--opt valeur` ou `--opt=valeur`, guillemets
 * retirés comme `SqoopCommand#split`) : avec `connection_id`, graal-api refuse --connect et --username.
 */
export function sqoopConnectionOptionsIn(command: string): string[] {
  const words = command
    .trim()
    .split(/\s+/u)
    .map((word) => word.replace(/^["']+|["']+$/gu, ''));
  return ['--connect', '--username'].filter((option) =>
    words.some((word) => word === option || word.startsWith(`${option}=`)),
  );
}

const JOB_TYPES = [
  'python',
  'spark',
  'bash',
  'lowcode',
  'flink',
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'apachehadoop',
  'apachemapreduce',
  'hive',
  'apachesqoop',
  'docker',
  'tensorflow',
  'pytorch',
  'mxnet',
  'xgboost',
  'knime',
  'airflow',
  'sql',
  // Ray : LOCAL par défaut (une tête `ray start --head` dans l'unique pod du run) ; RÉPARTI dès `number_workers` >= 2
  // (un Job indexé : tête + workers, un pod chacun).
  'ray',
  // L12 (ADR 0052) : un programme SAS exécuté SANS licence SAS (graal-sas).
  'sas',
  // ADR 0105, lot H6 : l'évaluation d'un parc Hadoop, en lecture seule (rapport : get_run_report).
  'hadoop-assess',
  // ADR 0105, lot H3 : copie de répertoires HDFS vers un bucket du projet (distcp), puis vérification.
  'hdfs-copy',
  // ADR 0105, lot H4 : tables Hive du client → tables Iceberg de graal.
  'iceberg-migration',
  // ADR 0105, lot H8 : comparateur de double run, verdict dans les résultats du run.
  'compare',
  // ADR 0105, lot H10 : MirrorMaker 2 d'un flux Kafka vers un autre.
  'kafka-mirror',
  // ADR 0110 : un pipeline dlt tiré d'un dépôt git, dans l'image dlt de la plateforme.
  'dlt',
  // ADR 0118 : les migrations SQL d'un dépôt git appliquées par dbmate, dans l'image dbmate de la plateforme.
  'dbmate',
  // ADR 0118 : un projet dbt tiré d'un dépôt git (mode git) ou livré dans l'image (mode image).
  'dbt',
] as const;

/** Les types JVM dont `code_key` est le jar principal (`main_library`), comme pour Spark. */
const MAIN_LIBRARY_TYPES = new Set<string>([
  'spark',
  'flink',
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'apachehadoop',
  'apachemapreduce',
]);
const LOWCODE_MODES = ['pyspark', 'pandas', 'dask', 'java', 'flink', 'beam'] as const;
/** Job sql vers une table : créer (défaut) ou remplacer. `mode` sert aussi au langage du low-code. */
const SQL_TABLE_MODES = ['create', 'replace'] as const;

/** Entraînement distribué (ADR 0048) : un module Python, N workers, carte GPU possible sauf MXNet. */
const DISTRIBUTED_TYPES = new Set<string>(['tensorflow', 'pytorch', 'mxnet', 'xgboost']);
/** Les seuls runtimes qui ont une image `<type>-gpu` (GpuScheduling.supportsGpu côté backend). */
const GPU_TYPES = new Set<string>(['tensorflow', 'pytorch', 'xgboost']);

const fileLibrary = (key: string) => ({ type: 'file', key });

/** Un chemin DANS le projet SAS : relatif, sans `..`, ni `/` ni `\\` ni `-` en tête (graal-api l'exige aussi). */
const isProjectPath = (value: string) =>
  value.trim() !== '' &&
  !value.startsWith('/') &&
  !value.startsWith('-') &&
  !value.includes('\\') &&
  !value.split('/').includes('..') &&
  // eslint-disable-next-line no-control-regex
  !/[\u0000-\u001f\u007f]/u.test(value);

/** `s3://<bucket>/<préfixe>` : la forme que graal-api accepte pour `output` d'un job sas. */
const SAS_OUTPUT = /^s3:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](\/.*)?$/u;

/**
 * Le dépôt git d'un projet SAS. Objet ouvert (`looseObject`) pour VOIR une clé de mot de passe et la refuser
 * en clair plutôt que de l'écarter en silence : un agent ne transporte pas d'identifiant git, il se pose dans
 * la console (graal-api le scelle à l'écriture).
 */
const sasRepository = z
  .looseObject({
    url: z.string().min(1).describe('https:// URL of the repository (ssh, git:// and file are refused).'),
    revision: z.string().min(1).max(200).optional().describe('Branch, tag or 40-hex commit.'),
    path: z
      .string()
      .min(1)
      .max(500)
      .optional()
      .describe('Sub-folder of the repository that is the project root.'),
    username: z.string().min(1).max(200).optional().describe('Git user for a private repository.'),
  })
  .describe(
    'sas: git repository of the project, cloned by the run. No password through MCP: a private repository ' +
      'gets its password in the console (sealed by graal-api).',
  );

/**
 * Job dlt (ADR 0110) : les MÊMES règles que `DltPrograms.check` côté graal-api, dites avant le réseau. Le dépôt suit
 * la règle de sas : aucun identifiant git par MCP (un dépôt privé reçoit son mot de passe dans la console).
 */
const DLT_PATH = /^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,254}$/u;
const dltJob = z
  .looseObject({
    repository: z
      .looseObject({
        url: z.string().min(1).describe('https:// URL of the repository (ssh, git:// and file are refused).'),
        revision: z
          .string()
          .min(1)
          .max(200)
          .optional()
          .describe('Branch, tag or 40-hex commit (default: HEAD).'),
        username: z.string().min(1).max(200).optional().describe('Git user for a private repository.'),
      })
      .describe('Git repository of the pipeline, cloned by an init container of the platform.'),
    project_dir: z
      .string()
      .regex(DLT_PATH)
      .optional()
      .describe('Working directory in the repository (.dlt/ is read there).'),
    python_path: z
      .string()
      .regex(DLT_PATH)
      .optional()
      .describe('Repository folder added to PYTHONPATH (e.g. extract/src).'),
    module: z
      .string()
      .regex(/^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*){0,30}$/u)
      .optional()
      .describe('Run by python -m (dotted name). Exactly one of module or file.'),
    file: z
      .string()
      .regex(/^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,251}\.py$/u)
      .optional()
      .describe('Run by python, relative to project_dir, ending in .py.'),
    parameters: z
      .array(z.string())
      .max(100)
      .optional()
      .describe('Arguments, before the parameters of the job.'),
    pipeline_name: z
      .string()
      .regex(/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$/u)
      .optional()
      .describe('Only the pipelines of this name count in the results, report and lineage of the run.'),
    connections: z
      .array(z.string().min(1))
      .max(16)
      .optional()
      .describe(
        'http connections of the project (see `list_connections`) to the git host and the APIs read: the network ' +
          'egress of the run is limited to their hosts.',
      ),
  })
  .describe(
    'dlt: a dlt pipeline from a git repository, run in the dlt image of the platform (no client image). ' +
      'Destination credentials are secrets of the job (`secrets`), e.g. DESTINATION__POSTGRES__CREDENTIALS__PASSWORD.',
  );

/**
 * Job dbmate (ADR 0118) : les MÊMES règles que `DbmatePrograms.check` côté graal-api, dites avant le réseau. Même règle
 * de sas que dlt : aucun identifiant git par MCP.
 */
const dbmateJob = z
  .looseObject({
    repository: z
      .looseObject({
        url: z.string().min(1).describe('https:// URL of the repository (ssh, git:// and file are refused).'),
        revision: z
          .string()
          .min(1)
          .max(200)
          .optional()
          .describe('Branch, tag or 40-hex commit (default: HEAD).'),
        username: z.string().min(1).max(200).optional().describe('Git user for a private repository.'),
      })
      .describe('Git repository of the migrations, cloned by an init container of the platform.'),
    migrations_dir: z
      .string()
      .regex(DLT_PATH)
      .optional()
      .describe('Migrations folder in the repository (default db/migrations).'),
    command: z
      .enum(['up', 'migrate', 'status'])
      .optional()
      .describe('dbmate command (default up). Never drop; rollback is console/API only.'),
    no_dump_schema: z
      .boolean()
      .optional()
      .describe('No schema.sql written after the migration (default true).'),
    after: z
      .string()
      .regex(/^(?!.*(?:^|\/)\.\.(?:\/|$))[A-Za-z0-9._][A-Za-z0-9._/-]{0,251}\.py$/u)
      .optional()
      .describe('Python script of the repository run after successful migrations (not with status).'),
    python_path: z
      .string()
      .regex(DLT_PATH)
      .optional()
      .describe('Repository folder added to PYTHONPATH for `after`.'),
  })
  .describe(
    'dbmate: SQL migrations from a git repository, applied in the dbmate image of the platform (no client image). ' +
      'The database is a secret of the job named DATABASE_URL (`secrets`; use it for any DSN with a password), the destination connection binding, or env.DATABASE_URL without password.',
  );

/**
 * Job dbt (ADR 0118, #861) : deux modes. Avec `repository`, le projet est cloné par la plateforme et `project_dir` et
 * `profile` sont RELATIFS au dépôt ; sans, `docker_image` livre le projet et `project_dir` est absolu. Même règle de
 * sas : aucun identifiant git par MCP.
 */
const dbtJob = z
  .looseObject({
    command: z.string().min(1).max(500).optional().describe('dbt command (e.g. `dbt build --select marts`).'),
    adapter: z.enum(['trino', 'postgres', 'duckdb']).optional().describe('dbt adapter of the image.'),
    target: z.string().min(1).max(100).optional().describe('dbt target (default dev).'),
    profile: z
      .string()
      .min(1)
      .max(250)
      .optional()
      .describe('Profile folder (relative to the repository in git mode).'),
    project_dir: z
      .string()
      .min(1)
      .max(250)
      .optional()
      .describe(
        'Git mode: folder in the repository, relative, no "..". Image mode: absolute path in `docker_image`.',
      ),
    docker_image: z
      .string()
      .min(1)
      .max(300)
      .optional()
      .describe('Image mode: image shipping the dbt project.'),
    repository: z
      .looseObject({
        url: z.string().min(1).describe('https:// URL of the repository (ssh, git:// and file are refused).'),
        revision: z
          .string()
          .min(1)
          .max(200)
          .optional()
          .describe('Branch, tag or 40-hex commit (default: HEAD).'),
        username: z.string().min(1).max(200).optional().describe('Git user for a private repository.'),
      })
      .optional()
      .describe('Git mode: repository of the dbt project, cloned by an init container of the platform.'),
  })
  .describe(
    'dbt: git mode (`repository`, relative project_dir/profile) or image mode (`docker_image` with an absolute ' +
      'project_dir). The repository password is never carried by MCP: set it in the console.',
  );

/** Les contrôles d'un job dbt, avant tout appel. */
const checkDbtJob = (dbt: z.infer<typeof dbtJob> | undefined) => {
  if (!dbt) {
    throw new TypeError('Un job dbt demande `dbt` (dépôt git, ou image et project_dir absolu).');
  }
  const relative = (path: string | undefined) =>
    !path || (!path.startsWith('/') && !path.split('/').includes('..'));
  if (!dbt.repository) {
    if (dbt.project_dir && !dbt.project_dir.startsWith('/')) {
      throw new TypeError('`dbt.project_dir` : un chemin absolu dans l’image (sans `dbt.repository`).');
    }
    return;
  }
  const secretKey = Object.keys(dbt.repository).find((key) => /pass|secret|token/iu.test(key));
  if (secretKey) {
    throw new TypeError(
      `\`dbt.repository.${secretKey}\` est refusé par MCP : un agent ne transporte pas d’identifiant git. ` +
        'Poser le mot de passe du dépôt dans la console (graal-api le scelle), puis relancer sans lui.',
    );
  }
  if (!dbt.repository.url.startsWith('https://')) {
    throw new TypeError('`dbt.repository.url` : une URL https:// (ni ssh, ni git://, ni file).');
  }
  if (!relative(dbt.project_dir) || !relative(dbt.profile)) {
    throw new TypeError(
      '`dbt.project_dir` et `dbt.profile` : relatifs au dépôt, sans « .. », avec `dbt.repository`.',
    );
  }
};

/** Les contrôles d'un job dbmate, avant tout appel. */
const checkDbmateJob = (dbmate: z.infer<typeof dbmateJob> | undefined) => {
  if (!dbmate) {
    throw new TypeError('Un job dbmate demande `dbmate` (dépôt, dossier des migrations).');
  }
  const secretKey = Object.keys(dbmate.repository).find((key) => /pass|secret|token/iu.test(key));
  if (secretKey) {
    throw new TypeError(
      `\`dbmate.repository.${secretKey}\` est refusé par MCP : un agent ne transporte pas d’identifiant git. ` +
        'Poser le mot de passe du dépôt dans la console (graal-api le scelle), puis relancer sans lui.',
    );
  }
  if (!dbmate.repository.url.startsWith('https://')) {
    throw new TypeError('`dbmate.repository.url` : une URL https:// (ni ssh, ni git://, ni file).');
  }
};

/** Les contrôles d'un job dlt, avant tout appel. */
const checkDltJob = (dlt: z.infer<typeof dltJob> | undefined) => {
  if (!dlt) {
    throw new TypeError('Un job dlt demande `dlt` (dépôt, et un module ou un fichier).');
  }
  const secretKey = Object.keys(dlt.repository).find((key) => /pass|secret|token/iu.test(key));
  if (secretKey) {
    throw new TypeError(
      `\`dlt.repository.${secretKey}\` est refusé par MCP : un agent ne transporte pas d’identifiant git. ` +
        'Poser le mot de passe du dépôt dans la console (graal-api le scelle), puis relancer sans lui.',
    );
  }
  if (!dlt.repository.url.startsWith('https://')) {
    throw new TypeError('`dlt.repository.url` : une URL https:// (ni ssh, ni git://, ni file).');
  }
  if (Boolean(dlt.module) === Boolean(dlt.file)) {
    throw new TypeError('Un job dlt demande `dlt.module` OU `dlt.file`, un seul des deux.');
  }
};

/** Les contrôles d'un projet SAS (program, archive_key, repository, output), avant tout appel. */
const checkSasProject = (args: {
  lines?: string[] | undefined;
  program?: string | undefined;
  archive_key?: string | undefined;
  repository?: Record<string, unknown> | undefined;
  output?: string | undefined;
}) => {
  const hasLines = Boolean(args.lines && args.lines.some((line) => line.trim() !== ''));
  if (!hasLines && !args.program) {
    throw new TypeError(
      'Un job sas demande `lines` (le programme SAS) ou `program` (le programme principal du projet).',
    );
  }
  if (args.program !== undefined && (!isProjectPath(args.program) || !/\.sas$/iu.test(args.program))) {
    throw new TypeError(
      '`program` : un chemin relatif dans le projet, sans `..` ni `/` initial, qui finit par .sas.',
    );
  }
  if (args.archive_key && args.repository) {
    throw new TypeError(
      '`archive_key` et `repository` s’excluent : un projet vient d’une archive OU d’un dépôt.',
    );
  }
  if (args.repository) {
    const secretKey = Object.keys(args.repository).find((key) => /pass|secret|token/iu.test(key));
    if (secretKey) {
      throw new TypeError(
        `\`repository.${secretKey}\` est refusé par MCP : un agent ne transporte pas d’identifiant git. ` +
          'Poser le mot de passe du dépôt dans la console (graal-api le scelle), puis relancer sans lui.',
      );
    }
    const url = args.repository.url;
    if (typeof url !== 'string' || !url.startsWith('https://')) {
      throw new TypeError('`repository.url` : une URL https:// (ni ssh, ni git://, ni file).');
    }
    const path = args.repository.path;
    if (typeof path === 'string' && !isProjectPath(path)) {
      throw new TypeError('`repository.path` : un sous-dossier relatif, sans `..` ni `/` initial.');
    }
  }
  if (args.output !== undefined && (!SAS_OUTPUT.test(args.output) || args.output.split('/').includes('..'))) {
    throw new TypeError(
      '`output` d’un job sas : s3://<bucket du projet>/<préfixe> (ex. s3://energie-demo/rapports).',
    );
  }
};

/**
 * Les fichiers copiés dans le répertoire du run : `code_key` quand il n'est pas l'artefact principal du type
 * (Spark, JVM, KNIME le portent dans leurs options ; sql n'a pas de pod), puis `files`, sans doublon.
 */
const jobLibraries = (args: {
  type: string;
  code_key?: string | undefined;
  files?: string[] | undefined;
}) => {
  const keys = [
    ...(args.code_key && !MAIN_LIBRARY_TYPES.has(args.type) && args.type !== 'knime' && args.type !== 'sql'
      ? [args.code_key]
      : []),
    ...(args.files ?? []),
  ];
  return [...new Set(keys)].map(fileLibrary);
};

export const uploadCode = defineTool({
  name: 'upload_code',
  title: 'Upload code',
  description:
    'Upload a code file (Python script, archive, jar) to the library store of the tenant and return its key. ' +
    'Pass that key to `create_job` as `code_key`. The content is sent base64-encoded.',
  readOnly: false,
  inputShape: {
    filename: z
      .string()
      .min(1)
      .max(255)
      .regex(/^[^/\\]+$/, 'filename: a file name, not a path')
      .describe('File name, extension included (e.g. agregat_grand_est.py).'),
    content: z.string().min(1).describe('File content, base64-encoded.'),
    description: z.string().max(500).optional().describe('Why this upload — shown in the notification.'),
  },
  operations: [{ method: 'POST', path: '/libraries', operationId: 'uploadLibrary' }, ...NOTIFY_OPERATIONS],
  async run(context, args) {
    let bytes: Uint8Array<ArrayBuffer>;
    try {
      bytes = Uint8Array.from(Buffer.from(args.content, 'base64'));
    } catch {
      throw new TypeError('`content` doit être du base64.');
    }
    if (bytes.length === 0) throw new TypeError('`content` est vide une fois décodé.');

    const data = await context.api.upload<unknown>('/libraries', args.filename, bytes, MEDIA.blobmetadata);
    const blobs = Array.isArray(data) ? data : [data];
    const first = blobs[0] as { key?: string } | undefined;

    const notified = await context.notify({
      icon: 'upload',
      subject: `Code téléversé : ${args.filename}`,
      body: args.description ?? `${args.filename} (${bytes.length} octets) déposé par un agent MCP.`,
      vars: {
        action: 'upload_code',
        filename: args.filename,
        size: String(bytes.length),
        key: first?.key ?? '',
      },
      to: await recipientsFor(context.api, undefined),
    });

    return {
      uploaded: blobs,
      code_key: first?.key ?? null,
      size_bytes: bytes.length,
      notified: notified.delivered,
      notified_users: notified.recipients,
      ...(notified.reason ? { notification_error: notified.reason } : {}),
      next: 'Passer `code_key` à create_job.',
    };
  },
});

export const createJob = defineTool({
  name: 'create_job',
  title: 'Create a job',
  description:
    'Create a job in a project: python, spark, bash, lowcode (mode pyspark, pandas, dask, java, flink or beam), ' +
    'and the JVM, stream and Hadoop runtimes — flink (local, or a standalone cluster for the run with ' +
    '`number_task_managers`), beam (runner direct or flink), spring-batch, spring-cloud-data-flow, ' +
    'akka-data-pipeline (Apache Pekko), pulsar (a standalone Pulsar for the run), apachehadoop and apachemapreduce ' +
    '(`hadoop jar`), hive (HiveQL in `lines`), apachesqoop (`command`; either `connection_id`, a postgresql, mysql, ' +
    'mariadb, sqlserver or oracle connection of the project (see `list_connections`) that provides --connect, ' +
    '--username and the password, or --connect on the line and the password through `password_env`), docker ' +
    '(`image` from an allowed registry, uid imposed). For JVM types `code_key` is the main jar. Distributed ' +
    'training tensorflow, pytorch, mxnet, xgboost (`module` + `number_replicas` workers, `gpu` for a card except ' +
    'mxnet); ray (`module` = a .py file of `code_key` or a dotted module, `package_name`; LOCAL by default: one pod, ' +
    'a Ray head started inside it, sized by `instance_type`; DISTRIBUTED with `number_workers` >= 2: a head pod ' +
    '(runs your program, no task) plus that many worker pods, all billed and counted by the agent policy ' +
    '(compute_limits) as number_workers + 1 pods; no GPU, refused 400; 501 if the platform has no Ray runtime ' +
    'image); ' +
    'knime (`code_key` = workflow archive, `workflow`); airflow (`code_key` = DAG file, `dag_id`); sql ' +
    '(`datawarehouse_id` + a read-only `statement`, result to a `file` or a `table`); sas (a SAS program in `lines`, ' +
    'or a multi-file project: `archive_key` (.zip) or `repository` (https git) with its main `program`, reports ' +
    'published to `output` s3://<project bucket>/<prefix>; ' +
    'run WITHOUT a SAS licence by graal-sas: DATA step, PROC SORT/PRINT/MEANS/FREQ/SQL/TRANSPOSE/FORMAT…, macros, ' +
    'LIBNAME to Iceberg/S3/PostgreSQL; a construct outside the published list fails the run with exit code 3 and a ' +
    'named ERROR, never silently); hadoop-assess (reads a Hadoop estate, never writes to it: `assess_sources` names ' +
    'connections of the project, http for resource_manager, job_history, oozie and ranger, hdfs for hdfs; its ' +
    'report, read with `get_run_report`, classifies the YARN applications and Oozie workflows for the migration); ' +
    'hdfs-copy (`hdfs_copy`: an hdfs connection of the project, absolute directories and an s3a:// target in a ' +
    'bucket of the project; distcp then a files and bytes check, one report step per directory); ' +
    'iceberg-migration (`iceberg_migration`: a hive-metastore connection and database.table names; copy rewrites ' +
    'into the graal warehouse, snapshot/add_files reference files in place, migrate writes into the client ' +
    'metastore and needs allow_migrate); compare (`compare`: left and right are graal:db.table, hive:db.table with ' +
    'a hive-metastore connection, or parquet:|orc:s3a://bucket/prefix; counts, per-column stats and diverging rows, ' +
    'verdict `equal` in the results of the run, readable by a workflow condition); kafka-mirror (`kafka_mirror`: ' +
    'source and target stream ids, topics; SASL passwords are secrets of the job named by *_password_env); dlt ' +
    '(`dlt`: an https git repository cloned by the platform, `module` or `file`, optional project_dir, ' +
    'python_path, pipeline_name, connections; every pipeline.run() is captured without changing the code: rows ' +
    'loaded per table in the results, one report step per table and phase, OpenLineage; not proven in a cluster ' +
    'yet, 501 runtime-image/dlt until the platform sets its image); dbmate (`dbmate`: an https git repository, ' +
    '`migrations_dir`, `command` up|migrate|status, optional `after` python script run after the migrations; ' +
    'the database is a secret named DATABASE_URL in `secrets` (never a DSN with password in env); 501 runtime-image/dbmate until the platform sets its image); ' +
    'dbt (`dbt`: git mode with an https `repository`, relative project_dir/profile, or image mode with docker_image and an absolute project_dir; the repository password is set in the console, never via MCP). ' +
    'Other runtimes are refused ' +
    'before any call. Instance type and identity get defaults when omitted. Schedule it afterwards with ' +
    '`schedule_job`, run it with `run_job`.',
  readOnly: false,
  inputShape: {
    project_id: id('Project id.'),
    name: z.string().min(1).max(200).describe('Job name.'),
    idempotency_key: z
      .string()
      .regex(/^[\x21-\x7E]{1,255}$/u, 'idempotency_key: 1-255 printable ASCII characters, no space')
      .optional()
      .describe(
        'Idempotency key (`Idempotency-Key`): replaying the call with the same key and the same arguments ' +
          'returns the SAME job instead of creating a duplicate; kept 24 h.',
      ),
    type: z.enum(JOB_TYPES),
    description: z.string().max(2000).optional(),
    module: z
      .string()
      .optional()
      .describe(
        'python, tensorflow, pytorch, mxnet, xgboost: entry module or file (e.g. agregat_grand_est.py). ' +
          'ray: a .py file shipped with `code_key` (run as `python3 <file>`) or a dotted module (`python3 -m`); ' +
          '`ray.init()` joins the head of the run by itself (RAY_ADDRESS), no address to give.',
      ),
    package_name: z
      .string()
      .optional()
      .describe(
        'ray: package prefixed to a dotted `module` (pkg + module = pkg.module). Ignored for a .py file.',
      ),
    lines: z
      .array(z.string())
      .optional()
      .describe(
        'bash: script lines. hive: the HiveQL script. sas: the SAS program, one line per item (credentials as "${secret:<name>}").',
      ),
    main_class_name: z
      .string()
      .optional()
      .describe(
        'spark and JVM types: main class (omitted: the jar manifest). apachehadoop: the program name.',
      ),
    mode: z
      .enum([...LOWCODE_MODES, ...SQL_TABLE_MODES])
      .optional()
      .describe(
        'lowcode: the generated language (pyspark by default, or pandas, dask, java, flink, beam). ' +
          'sql, output=table: create (default) or replace.',
      ),
    command: z
      .string()
      .optional()
      .describe(
        'apachesqoop: the Sqoop line without `sqoop` — with `connection_id`, no --connect nor --username ' +
          '(import --table conso --target-dir s3a://<bucket>/sqoop/conso); without it, import --connect jdbc:…. ' +
          'docker: the command to run.',
      ),
    image: z.string().optional().describe('docker: the image, from an allowed registry.'),
    password_env: z
      .string()
      .regex(/^[A-Za-z_][A-Za-z0-9_]*$/u)
      .optional()
      .describe(
        'apachesqoop without `connection_id`: name of the job secret holding the JDBC password. ' +
          'Must be omitted with `connection_id`.',
      ),
    connection_id: id(
      'apachesqoop: a data connection of the project (ADR 0071, a postgresql, mysql, mariadb, sqlserver or ' +
        'oracle database, see `list_connections`). graal builds --connect and --username from it and hands its ' +
        'password to the run through its secret: the line then carries neither --connect nor --username, and ' +
        '`password_env` is omitted.',
    ).optional(),
    runner: z
      .enum(['direct', 'flink'])
      .optional()
      .describe('beam: DirectRunner (default) or FlinkRunner on a cluster of the run.'),
    number_task_managers: z
      .number()
      .int()
      .min(0)
      .max(16)
      .optional()
      .describe(
        'flink: TaskManagers of a standalone cluster for the run (0 or omitted: local). beam (flink): 1 by default.',
      ),
    task_manager_instance_type: z
      .string()
      .optional()
      .describe('flink, beam: instance type of a TaskManager.'),
    job_manager_instance_type: z
      .string()
      .optional()
      .describe('flink, beam: instance type of the JobManager.'),
    properties: z
      .record(z.string(), z.string())
      .optional()
      .describe('JVM types: -D system properties (apachehadoop, apachemapreduce: generic -D options).'),
    conf: z.record(z.string(), z.string()).optional().describe('flink, hive: configuration (-D / --conf).'),
    topics: z.array(z.string()).optional().describe('pulsar: topics created before the program.'),
    task_name: z.string().optional().describe('spring-cloud-data-flow: spring.cloud.task.name.'),
    secrets: z
      .array(z.string())
      .optional()
      .describe('Secret ids exposed to the run as environment variables.'),
    number_replicas: z
      .number()
      .int()
      .min(0)
      .max(32)
      .optional()
      .describe('Distributed training: number of workers (default 2; tensorflow and mxnet need at least 1).'),
    number_workers: z
      .number()
      .int()
      .min(1)
      .max(32)
      .optional()
      .describe(
        'ray ONLY: number of Ray worker pods. 1 or absent: LOCAL mode (one pod, no cluster). 2 to 32: DISTRIBUTED ' +
          'Ray (a Job of number_workers + 1 pods: the head, which holds no CPU for tasks, and the workers, which ' +
          'run them; `ray.init()` joins the cluster by itself). Every pod has the size of `instance_type`; the cost ' +
          'estimate of the agent policy is price x (number_workers + 1).',
      ),
    gpu: z
      .boolean()
      .optional()
      .describe(
        'tensorflow, pytorch, xgboost ONLY (any other type: refused 400): run on a GPU node with the `<type>-gpu` ' +
          'image. `instance_type` must be one with gpus >= 1 (`list_instance_types`, field gpus) and the ' +
          'infrastructure must declare a GPU node (metadata.gpu.enabled), else 400 at launch; 501 if the ' +
          'platform has no `<type>-gpu` image. Nothing else is needed: no resource or node selector to give.',
      ),
    workflow: z
      .string()
      .optional()
      .describe('knime: workflow folder inside the archive given by `code_key`.'),
    dag_id: z
      .string()
      .optional()
      .describe('airflow: id of the DAG to run once, from the file given by `code_key`.'),
    assess_sources: z
      .object({
        resource_manager: z.string().optional(),
        job_history: z.string().optional(),
        oozie: z.string().optional(),
        ranger: z.string().optional(),
        hdfs: z.string().optional(),
      })
      .optional()
      .describe(
        'hadoop-assess: connection ids of the project (see `list_connections`), at least one; http connections ' +
          'without authentication (a Kerberized cluster uses the ticket of the hdfs connection), hdfs for WebHDFS.',
      ),
    kafka_mirror: z
      .object({
        source_stream_id: z.string().min(1),
        target_stream_id: z.string().min(1),
        topics: z.array(z.string().min(1)).min(1).max(50),
        source_password_env: z.string().optional(),
        target_password_env: z.string().optional(),
        duration_seconds: z.number().int().min(60).max(604800).optional(),
      })
      .optional()
      .describe('kafka-mirror: the two Kafka streams and the replicated topics.'),
    dlt: dltJob.optional(),
    dbmate: dbmateJob.optional(),
    dbt: dbtJob.optional(),
    compare: z
      .object({
        left: z.string().min(1),
        right: z.string().min(1),
        keys: z.array(z.string()).optional(),
        columns: z.array(z.string()).optional(),
        tolerance: z.number().min(0).max(1).optional(),
        sample_rows: z.number().int().min(0).max(100).optional(),
        fail_on_difference: z.boolean().optional(),
        metastore_connection_id: z.string().optional(),
        // Le HDFS où vivent les fichiers des tables du côté hive: (egress du namenode et des datanodes).
        hdfs_connection_id: z.string().optional(),
      })
      .optional()
      .describe('compare: the two sides of a double run and how to compare them.'),
    iceberg_migration: z
      .object({
        metastore_connection_id: z.string().min(1),
        hdfs_connection_id: z.string().optional(),
        tables: z
          .array(z.string().regex(/^[A-Za-z0-9_]{1,128}\.[A-Za-z0-9_]{1,128}$/u, 'database.table'))
          .min(1)
          .max(100),
        action: z.enum(['copy', 'snapshot', 'add_files', 'migrate']).optional(),
        allow_migrate: z.boolean().optional(),
      })
      .optional()
      .describe('iceberg-migration: the Hive tables to convert into Iceberg tables of graal.'),
    hdfs_copy: z
      .object({
        connection_id: z.string().min(1),
        sources: z.array(z.string().startsWith('/')).min(1).max(50),
        target: z
          .string()
          .regex(/^s3a:\/\/[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](\/\S*)?$/u, 'target: s3a://<bucket>[/<prefix>]'),
        overwrite: z.boolean().optional(),
        verify: z.boolean().optional(),
      })
      .optional()
      .describe(
        'hdfs-copy: the hdfs connection, the directories copied (each to <target>/<its name>) and the target.',
      ),
    hdfs_paths: z
      .array(z.string().startsWith('/'))
      .max(20)
      .optional()
      .describe('hadoop-assess: absolute HDFS directories to measure (default /).'),
    window_days: z
      .number()
      .int()
      .min(1)
      .max(365)
      .optional()
      .describe('hadoop-assess: days of YARN history (30).'),
    datawarehouse_id: z.string().optional().describe('sql: id of a `trino` data warehouse of the tenant.'),
    statement: z
      .string()
      .max(100_000)
      .optional()
      .describe('sql: one read-only SELECT on the tenant warehouse (writes are refused by the API).'),
    output: z
      .union([z.enum(['file', 'table']), z.string().startsWith('s3://')])
      .optional()
      .describe(
        'sql: where the result goes, file (default) or table. sas: s3://<project bucket>/<prefix> where the run ' +
          'publishes its listing and ODS reports (under <prefix>/<job name>/<run id>).',
      ),
    table: z
      .string()
      .regex(/^[a-z][a-z0-9_]{0,62}$/u, 'table: lower case, digits, underscores')
      .optional()
      .describe('sql, output=table: target Iceberg table of the tenant schema.'),
    format: z.enum(['csv', 'json']).optional().describe('sql, output=file: csv (default) or json lines.'),
    path: z.string().optional().describe('sql, output=file: folder of the result in the tenant data store.'),
    definition: z
      .record(z.string(), z.unknown())
      .optional()
      .describe('lowcode: the DAG exported by the editor (check it first with `verify_lowcode`).'),
    code_key: z.string().optional().describe('Key returned by `upload_code`.'),
    program: z
      .string()
      .max(500)
      .optional()
      .describe(
        'sas: main program INSIDE the project (`archive_key` or `repository`), relative path ending in .sas. ' +
          'With `program`, `lines` is optional and runs first (autoexec: %LET, OPTIONS, LIBNAME).',
      ),
    archive_key: z
      .string()
      .min(1)
      .optional()
      .describe('sas: key of a .zip library (`upload_code` or `list_libraries`) holding the whole project.'),
    repository: sasRepository.optional(),
    files: z
      .array(z.string().min(1))
      .max(50)
      .optional()
      .describe(
        'More project files (keys from `upload_code` or `list_libraries`), copied into the working directory ' +
          'of the run next to `code_key`: SAS programs called by %INCLUDE, .xpt/.sas7bdat/CSV data, extra jars.',
      ),
    instance_type: z
      .string()
      .optional()
      .describe('Sizing: an instance type id (see `list_instance_types`). Omitted: the smallest.'),
    identity_id: z
      .string()
      .optional()
      .describe('Identity the job uses to access data. Omitted: the first one of the tenant.'),
    env: z
      .record(z.string(), z.string())
      .optional()
      .describe('Environment variables. Never put a secret value here: reference secrets by name instead.'),
    parameters: z.array(z.string()).optional(),
    timeout_seconds: z.number().int().min(1).optional(),
    max_retries: z.number().int().min(0).max(10).optional(),
  },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/jobs', operationId: 'createJobForProject' },
    { method: 'GET', path: '/instance-types', operationId: 'findInstanceTypes', when: 'instance_type omis' },
    { method: 'GET', path: '/identities', operationId: 'findIdentities', when: 'identity_id omis' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    if (args.type === 'python' && !args.module && !args.code_key) {
      throw new TypeError('Un job python demande `module` (et généralement `code_key`).');
    }
    if (args.type === 'bash' && (!args.lines || args.lines.length === 0)) {
      throw new TypeError('Un job bash demande `lines`.');
    }
    if (args.type === 'sas') {
      checkSasProject(args);
    } else if (args.program || args.archive_key || args.repository) {
      throw new TypeError('`program`, `archive_key` et `repository` ne valent que pour un job sas.');
    }
    if (
      args.type !== 'sas' &&
      args.output !== undefined &&
      args.output !== 'file' &&
      args.output !== 'table'
    ) {
      throw new TypeError('`output` vaut file ou table (job sql) ; s3://… seulement pour un job sas.');
    }
    if (args.type === 'lowcode' && !args.definition) {
      throw new TypeError('Un job lowcode demande `definition` (le DAG exporté par l’éditeur).');
    }
    if (args.type === 'lowcode' && args.mode && !(LOWCODE_MODES as readonly string[]).includes(args.mode)) {
      throw new TypeError('`mode` d’un job lowcode : pyspark, pandas, dask, java, flink ou beam.');
    }
    if (MAIN_LIBRARY_TYPES.has(args.type) && args.type !== 'spark' && !args.code_key) {
      throw new TypeError(
        `Un job ${args.type} demande \`code_key\` : le jar principal, déposé par \`upload_code\`.`,
      );
    }
    if (args.type === 'hive' && (!args.lines || args.lines.length === 0)) {
      throw new TypeError('Un job hive demande `lines` (le script HiveQL).');
    }
    if (args.type === 'apachesqoop' && !args.command) {
      throw new TypeError('Un job apachesqoop demande `command` (la ligne Sqoop, sans le mot sqoop).');
    }
    if (args.connection_id && args.type !== 'apachesqoop') {
      throw new TypeError('`connection_id` ne vaut que pour un job apachesqoop.');
    }
    if (args.type === 'apachesqoop' && args.command) {
      // Sqoop clé en main (ADR 0071) : les refus de graal-api (400), dits avant le réseau.
      const present = sqoopConnectionOptionsIn(args.command);
      if (args.connection_id && (present.length > 0 || args.password_env)) {
        throw new TypeError(
          'Avec `connection_id`, la connexion fournit --connect, --username et le mot de passe : ' +
            'les retirer de `command` et omettre `password_env`.',
        );
      }
      if (!args.connection_id && !present.includes('--connect')) {
        throw new TypeError(
          'Un job apachesqoop demande `connection_id` (une connexion du projet) ou --connect dans `command`.',
        );
      }
    }
    if (args.type === 'docker' && !args.image) {
      throw new TypeError('Un job docker demande `image` (depuis un registre autorisé).');
    }
    if (DISTRIBUTED_TYPES.has(args.type) && !args.module) {
      throw new TypeError(
        `Un job ${args.type} demande \`module\` (le script d’entraînement, avec \`code_key\`).`,
      );
    }
    if (args.gpu && !GPU_TYPES.has(args.type)) {
      throw new TypeError(
        `\`gpu\` ne vaut que pour tensorflow, pytorch et xgboost (le runtime ${args.type} n’a pas d’image GPU).`,
      );
    }
    if (args.type === 'ray' && !args.module) {
      throw new TypeError(
        'Un job ray demande `module` (un fichier .py livré par `code_key`, ou un module pointé).',
      );
    }
    if (args.package_name && args.type !== 'ray') {
      throw new TypeError('`package_name` ne vaut que pour un job ray.');
    }
    if (args.number_workers !== undefined && args.type !== 'ray') {
      throw new TypeError(
        '`number_workers` ne vaut que pour un job ray (les entraînements distribués prennent `number_replicas`).',
      );
    }
    if (args.type === 'knime' && (!args.code_key || !args.workflow)) {
      throw new TypeError('Un job knime demande `code_key` (l’archive du workflow) et `workflow`.');
    }
    if (args.type === 'airflow' && (!args.code_key || !args.dag_id)) {
      throw new TypeError('Un job airflow demande `code_key` (le fichier du DAG) et `dag_id`.');
    }
    if (args.type === 'kafka-mirror' && !args.kafka_mirror) {
      throw new TypeError('Un job kafka-mirror demande `kafka_mirror` (flux source, flux cible, sujets).');
    }
    if (args.type === 'dlt') {
      checkDltJob(args.dlt);
    } else if (args.dlt) {
      throw new TypeError('`dlt` ne vaut que pour un job dlt.');
    }
    if (args.type === 'dbmate') {
      checkDbmateJob(args.dbmate);
    } else if (args.dbmate) {
      throw new TypeError('`dbmate` ne vaut que pour un job dbmate.');
    }
    if (args.type === 'dbt') {
      checkDbtJob(args.dbt);
    } else if (args.dbt) {
      throw new TypeError('`dbt` ne vaut que pour un job dbt.');
    }
    if (args.type === 'compare' && !args.compare) {
      throw new TypeError('Un job compare demande `compare` (côtés left et right).');
    }
    if (args.type === 'iceberg-migration' && !args.iceberg_migration) {
      throw new TypeError('Un job iceberg-migration demande `iceberg_migration` (métastore et tables).');
    }
    if (args.iceberg_migration?.action === 'migrate' && args.iceberg_migration.allow_migrate !== true) {
      throw new TypeError('`migrate` écrit dans le métastore du client : poser `allow_migrate: true`.');
    }
    if (args.type === 'hdfs-copy' && !args.hdfs_copy) {
      throw new TypeError(
        'Un job hdfs-copy demande `hdfs_copy` (connexion hdfs, répertoires, cible s3a://).',
      );
    }
    if (args.type === 'hadoop-assess' && !Object.values(args.assess_sources ?? {}).some(Boolean)) {
      throw new TypeError('Un job hadoop-assess demande au moins une source dans `assess_sources`.');
    }
    if (args.type === 'sql') {
      if (!args.datawarehouse_id || !args.statement) {
        throw new TypeError('Un job sql demande `datawarehouse_id` et `statement`.');
      }
      if (args.output === 'table' && !args.table) {
        throw new TypeError('Un job sql vers une table demande `table`.');
      }
      if (args.mode && !(SQL_TABLE_MODES as readonly string[]).includes(args.mode)) {
        throw new TypeError('`mode` d’un job sql : create ou replace.');
      }
    }

    const instanceType = await resolveInstanceType(context, args.instance_type);
    const identityId = await resolveIdentity(context, args.identity_id);
    const owner = await context.api.principal();

    const options: Record<string, unknown> = {
      type: args.type,
      instance_type: instanceType,
      ...(args.env ? { env: args.env } : {}),
      ...((args.type === 'python' || DISTRIBUTED_TYPES.has(args.type)) && args.module
        ? { module: args.module }
        : {}),
      ...((args.type === 'bash' || args.type === 'hive' || args.type === 'sas') && args.lines
        ? { lines: args.lines }
        : {}),
      ...(args.type === 'lowcode' && args.definition
        ? { definition: args.definition, mode: args.mode ?? 'pyspark' }
        : {}),
      ...(MAIN_LIBRARY_TYPES.has(args.type) && args.main_class_name
        ? { main_class_name: args.main_class_name }
        : {}),
      // Spark et les types JVM référencent leur jar principal, les autres runtimes passent par `libraries`.
      ...(MAIN_LIBRARY_TYPES.has(args.type) && args.code_key
        ? { main_library: fileLibrary(args.code_key) }
        : {}),
      ...((args.type === 'apachesqoop' || args.type === 'docker') && args.command
        ? { command: args.command }
        : {}),
      ...(args.type === 'docker' && args.image ? { image: args.image } : {}),
      ...(args.type === 'apachesqoop' && args.password_env ? { password_env: args.password_env } : {}),
      ...(args.type === 'apachesqoop' && args.connection_id ? { connection_id: args.connection_id } : {}),
      ...(args.type === 'beam' && args.runner ? { runner: args.runner } : {}),
      ...((args.type === 'flink' || args.type === 'beam') && args.number_task_managers !== undefined
        ? { number_task_managers: args.number_task_managers }
        : {}),
      ...((args.type === 'flink' || args.type === 'beam') && args.task_manager_instance_type
        ? { task_manager_instance_type: args.task_manager_instance_type }
        : {}),
      ...((args.type === 'flink' || args.type === 'beam') && args.job_manager_instance_type
        ? { job_manager_instance_type: args.job_manager_instance_type }
        : {}),
      ...(MAIN_LIBRARY_TYPES.has(args.type) && args.type !== 'spark' && args.properties
        ? { properties: args.properties }
        : {}),
      ...((args.type === 'flink' || args.type === 'hive') && args.conf ? { conf: args.conf } : {}),
      ...(args.type === 'pulsar' && args.topics ? { topics: args.topics } : {}),
      ...(args.type === 'spring-cloud-data-flow' && args.task_name ? { task_name: args.task_name } : {}),
      ...(DISTRIBUTED_TYPES.has(args.type) && args.number_replicas !== undefined
        ? { number_replicas: args.number_replicas }
        : {}),
      // Ray local : un fichier .py part dans `file` (python3 /workspace/<file>), un module pointé dans `module_name`.
      ...(args.type === 'ray' && args.module
        ? args.module.endsWith('.py')
          ? { file: args.module }
          : { module_name: args.module, ...(args.package_name ? { package_name: args.package_name } : {}) }
        : {}),
      // Ray réparti : au moins 2 workers (en dessous, le backend reste en local, un seul pod).
      ...(args.type === 'ray' && args.number_workers !== undefined
        ? { number_workers: args.number_workers }
        : {}),
      ...(args.gpu ? { gpu: true } : {}),
      // KNIME référence son archive dans ses options, comme Spark son artefact principal.
      ...(args.type === 'knime' && args.code_key
        ? { archive: fileLibrary(args.code_key), workflow: args.workflow }
        : {}),
      ...(args.type === 'airflow' && args.dag_id ? { dag_id: args.dag_id } : {}),
      ...(args.type === 'iceberg-migration' && args.iceberg_migration ? { ...args.iceberg_migration } : {}),
      ...(args.type === 'compare' && args.compare ? { ...args.compare } : {}),
      ...(args.type === 'kafka-mirror' && args.kafka_mirror ? { ...args.kafka_mirror } : {}),
      // Pipeline dlt (ADR 0110) : le dépôt sans mot de passe (refusé plus haut), le reste tel que le contrat le nomme.
      ...(args.type === 'dlt' && args.dlt
        ? {
            repository: {
              type: 'git',
              url: args.dlt.repository.url,
              ...(args.dlt.repository.revision ? { revision: args.dlt.repository.revision } : {}),
              ...(args.dlt.repository.username ? { username: args.dlt.repository.username } : {}),
            },
            ...(args.dlt.project_dir ? { project_dir: args.dlt.project_dir } : {}),
            ...(args.dlt.python_path ? { python_path: args.dlt.python_path } : {}),
            ...(args.dlt.module ? { module: args.dlt.module } : {}),
            ...(args.dlt.file ? { file: args.dlt.file } : {}),
            ...(args.dlt.parameters ? { parameters: args.dlt.parameters } : {}),
            ...(args.dlt.pipeline_name ? { pipeline_name: args.dlt.pipeline_name } : {}),
            ...(args.dlt.connections ? { connections: args.dlt.connections } : {}),
          }
        : {}),
      // Migrations dbmate (ADR 0118) : le dépôt sans mot de passe (refusé plus haut).
      ...(args.type === 'dbmate' && args.dbmate
        ? {
            repository: {
              type: 'git',
              url: args.dbmate.repository.url,
              ...(args.dbmate.repository.revision ? { revision: args.dbmate.repository.revision } : {}),
              ...(args.dbmate.repository.username ? { username: args.dbmate.repository.username } : {}),
            },
            ...(args.dbmate.migrations_dir ? { migrations_dir: args.dbmate.migrations_dir } : {}),
            ...(args.dbmate.command ? { command: args.dbmate.command } : {}),
            ...(args.dbmate.no_dump_schema === undefined
              ? {}
              : { no_dump_schema: args.dbmate.no_dump_schema }),
            ...(args.dbmate.after ? { after: args.dbmate.after } : {}),
            ...(args.dbmate.python_path ? { python_path: args.dbmate.python_path } : {}),
          }
        : {}),
      // dbt (ADR 0118) : mode git (repository sans mot de passe, refusé plus haut) ou mode image.
      ...(args.type === 'dbt' && args.dbt
        ? {
            ...(args.dbt.command ? { command: args.dbt.command } : {}),
            ...(args.dbt.adapter ? { adapter: args.dbt.adapter } : {}),
            ...(args.dbt.target ? { target: args.dbt.target } : {}),
            ...(args.dbt.profile ? { profile: args.dbt.profile } : {}),
            ...(args.dbt.project_dir ? { project_dir: args.dbt.project_dir } : {}),
            ...(args.dbt.docker_image ? { docker_image: args.dbt.docker_image } : {}),
            ...(args.dbt.repository
              ? {
                  repository: {
                    type: 'git',
                    url: args.dbt.repository.url,
                    ...(args.dbt.repository.revision ? { revision: args.dbt.repository.revision } : {}),
                    ...(args.dbt.repository.username ? { username: args.dbt.repository.username } : {}),
                  },
                }
              : {}),
          }
        : {}),
      ...(args.type === 'hdfs-copy' && args.hdfs_copy
        ? {
            hdfs_connection_id: args.hdfs_copy.connection_id,
            sources: args.hdfs_copy.sources,
            target: args.hdfs_copy.target,
            ...(args.hdfs_copy.overwrite !== undefined ? { overwrite: args.hdfs_copy.overwrite } : {}),
            ...(args.hdfs_copy.verify !== undefined ? { verify: args.hdfs_copy.verify } : {}),
          }
        : {}),
      ...(args.type === 'hadoop-assess'
        ? {
            ...(args.assess_sources?.resource_manager
              ? { resource_manager_connection_id: args.assess_sources.resource_manager }
              : {}),
            ...(args.assess_sources?.job_history
              ? { job_history_connection_id: args.assess_sources.job_history }
              : {}),
            ...(args.assess_sources?.oozie ? { oozie_connection_id: args.assess_sources.oozie } : {}),
            ...(args.assess_sources?.ranger ? { ranger_connection_id: args.assess_sources.ranger } : {}),
            ...(args.assess_sources?.hdfs ? { hdfs_connection_id: args.assess_sources.hdfs } : {}),
            ...(args.hdfs_paths ? { hdfs_paths: args.hdfs_paths } : {}),
            ...(args.window_days !== undefined ? { window_days: args.window_days } : {}),
          }
        : {}),
      // Un projet SAS : programme principal, archive OU dépôt (sans mot de passe), publication des sorties.
      ...(args.type === 'sas'
        ? {
            ...(args.program ? { program: args.program } : {}),
            ...(args.archive_key ? { archive: fileLibrary(args.archive_key) } : {}),
            ...(args.repository
              ? {
                  repository: {
                    type: 'git',
                    url: args.repository.url,
                    ...(args.repository.revision ? { revision: args.repository.revision } : {}),
                    ...(args.repository.path ? { path: args.repository.path } : {}),
                    ...(args.repository.username ? { username: args.repository.username } : {}),
                  },
                }
              : {}),
            ...(args.output ? { output: args.output } : {}),
          }
        : {}),
      ...(args.type === 'sql'
        ? {
            datawarehouse_id: args.datawarehouse_id,
            statement: args.statement,
            ...(args.output ? { output: args.output } : {}),
            ...(args.table ? { table: args.table } : {}),
            ...(args.mode ? { mode: args.mode } : {}),
            ...(args.format ? { format: args.format } : {}),
            ...(args.path ? { path: args.path } : {}),
          }
        : {}),
    };

    const job = {
      name: args.name,
      project_id: args.project_id,
      identity_id: identityId,
      // Jeton machine : le backend exige un propriétaire explicite (400 MISSING_OWNER sinon).
      ...(owner ? { owner } : {}),
      ...(args.description ? { description: args.description } : {}),
      ...(args.parameters ? { parameters: args.parameters } : {}),
      ...(args.timeout_seconds === undefined ? {} : { timeout_seconds: args.timeout_seconds }),
      ...(args.max_retries === undefined ? {} : { max_retries: args.max_retries }),
      ...(jobLibraries(args).length > 0 ? { libraries: jobLibraries(args) } : {}),
      ...(args.secrets ? { secrets: args.secrets } : {}),
      options,
      // Trace lisible dans la console : c'est ce qui allume le badge « Agent » sur la liste des jobs.
      labels: { 'graal.systems/created-by': 'agent', 'graal.systems/agent': 'agent-mcp' },
    };

    const { data, response } = await context.api.call<{ id?: string; name?: string }>({
      method: 'POST',
      path: `/projects/${encodeURIComponent(args.project_id)}/jobs`,
      contentType: MEDIA.job,
      accept: MEDIA.job,
      idempotencyKey: args.idempotency_key,
      body: job,
    });

    const replayed = response?.headers?.get('Idempotent-Replayed') === 'true';
    const notified = replayed
      ? { delivered: false, recipients: [] as string[], reason: undefined as string | undefined }
      : await context.notify({
          icon: 'plus',
          subject: `Job créé : ${data?.name ?? args.name}`,
          body: `Un agent MCP a créé le job « ${args.name} » (${args.type}) dans le projet ${args.project_id}.`,
          vars: {
            action: 'create_job',
            project_id: args.project_id,
            job_id: data?.id ?? '',
            job_name: args.name,
            job_type: args.type,
          },
          to: await recipientsFor(context.api, args.project_id),
        });

    return {
      job: data,
      job_id: data?.id ?? null,
      ...(replayed ? { idempotent_replay: true } : {}),
      instance_type: instanceType,
      identity_id: identityId,
      notified: notified.delivered,
      notified_users: notified.recipients,
      ...(notified.reason ? { notification_error: notified.reason } : {}),
      next: 'run_job pour lancer, schedule_job pour planifier.',
    };
  },
});

export const runJob = defineTool({
  name: 'run_job',
  title: 'Run a job',
  description:
    'Start an execution of a job and return the created run. Asynchronous: follow it with `get_run_logs` and ' +
    '`wait_seconds: 30`, passing `next_cursor` back, until `ended` (it carries the final `status`). Runs on an ' +
    'infrastructure by default; pass `device_id` (see `list_devices`) to run it on an edge device instead.',
  readOnly: false,
  inputShape: {
    job_id: id('Job id.'),
    parameters: z.array(z.string()).optional().describe('Parameters passed to this execution.'),
    infrastructure_id: z
      .string()
      .optional()
      .describe(
        'Execution infrastructure (see `list_infrastructures`). Omitted (and no `device_id`): the first one exposed.',
      ),
    device_id: id(
      'Edge device to run on (see `list_devices`; ADR 0085), instead of an infrastructure. An `agent` device ' +
        'runs python, docker, bash and notebook jobs only (else 400 DEVICE_JOB_TYPE_UNSUPPORTED); offline, the ' +
        'run waits for the link up to 24 h. Not with `infrastructure_id`.',
    ).optional(),
    name: z
      .string()
      .optional()
      .describe(
        'Run name, as shown in the console. Omitted: "agent-mcp <external_ref | idempotency_key | run>" — ' +
          'deterministic on purpose, so an approved replay keeps the same request body.',
      ),
    idempotency_key: z
      .string()
      .regex(/^[\x21-\x7E]{1,255}$/u, 'idempotency_key: 1-255 printable ASCII characters, no space')
      .optional()
      .describe(
        'Idempotency key (`Idempotency-Key`): replaying the call with the same key and the same job returns the ' +
          'SAME run (`idempotent_replay: true`) instead of starting another; kept 24 h. A key reused with ' +
          'another job or other arguments is refused (409 IDEMPOTENCY_KEY_REUSED). Use it for any computation ' +
          'you may have to resubmit after a timeout.',
      ),
    external_ref: z
      .string()
      .min(1)
      .max(256)
      .optional()
      .describe(
        'Free external reference (<= 256 characters) recorded on the run and in the audit log: returned by ' +
          '`get_run`, filterable with `list_runs`.',
      ),
    instance_type: z
      .string()
      .regex(/^[A-Za-z0-9._-]{1,128}$/u, 'instance_type: an instance type id')
      .optional()
      .describe(
        'Instance type for THIS run only (see `list_instance_types`), overriding the job one; refused by the API ' +
          'when not in the catalogue or without a GPU node for a GPU type. Omitted: the job instance type.',
      ),
  },
  operations: [
    { method: 'POST', path: '/jobs/{jobId}/runs', operationId: 'createRunForJob' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'infrastructure_id et device_id omis',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    // Le backend prend l'infrastructure AVANT le device (`JobManager.createRunForJob`) : les deux
    // ensemble, le device serait ignoré en silence. Refusé avant le réseau.
    if (args.device_id && args.infrastructure_id) {
      throw new TypeError('Pass `infrastructure_id` or `device_id`, not both.');
    }
    const owner = await context.api.principal();
    const deviceId = args.device_id;
    const infrastructureId = deviceId
      ? undefined
      : await resolveInfrastructure(context, args.infrastructure_id);
    const { data, response } = await context.api.call<{
      id?: string;
      status?: string;
      job_id?: string;
      project_id?: string;
    }>({
      method: 'POST',
      path: `/jobs/${encodeURIComponent(args.job_id)}/runs`,
      contentType: MEDIA.jobrun,
      accept: MEDIA.jobrun,
      idempotencyKey: args.idempotency_key,
      body: {
        job_id: args.job_id,
        // `name` est OBLIGATOIRE : mesuré le 2026-09-26, `createRunForJob` le lie sans `bindNull`
        // et le backend répond 500 « Value for parameter name must not be null » quand il manque.
        // C'est aussi ce que la console affiche dans la liste des exécutions.
        // Déterministe (pas d'horodatage) : un rejeu après approbation doit porter le MÊME corps, sinon
        // graal-api compare une autre empreinte (409 APPROVAL_MISMATCH) ; la même clé donne le même nom.
        name: args.name ?? `agent-mcp ${args.external_ref ?? args.idempotency_key ?? 'run'}`.slice(0, 200),
        initiator: 'agent-mcp',
        ...(deviceId ? { device_id: deviceId } : { infrastructure_id: infrastructureId }),
        ...(owner ? { owner } : {}),
        ...(args.parameters ? { parameters: args.parameters } : {}),
        ...(args.instance_type ? { instance_type: args.instance_type } : {}),
        ...(args.external_ref ? { external_ref: args.external_ref } : {}),
      },
    });

    // Rejeu d'une clé déjà servie : le run existe, personne n'a rien lancé — pas de notification.
    const replayed = response?.headers?.get('Idempotent-Replayed') === 'true';
    const notified = replayed
      ? { delivered: false, recipients: [] as string[], reason: undefined as string | undefined }
      : await context.notify({
          icon: 'play',
          subject: `Exécution lancée : ${args.job_id}`,
          body: `Un agent MCP a lancé le job ${args.job_id} (run ${data?.id ?? '?'}).`,
          vars: {
            action: 'run_job',
            job_id: args.job_id,
            run_id: data?.id ?? '',
            status: data?.status ?? '',
          },
          to: await recipientsFor(context.api, data?.project_id),
        });

    return {
      run: data,
      run_id: data?.id ?? null,
      status: data?.status ?? null,
      ...(replayed ? { idempotent_replay: true } : {}),
      ...(deviceId ? { device_id: deviceId } : { infrastructure_id: infrastructureId }),
      notified: notified.delivered,
      notified_users: notified.recipients,
      ...(notified.reason ? { notification_error: notified.reason } : {}),
      next: 'get_run_logs avec wait_seconds: 30 et next_cursor, jusqu’à ended (statut final compris).',
    };
  },
});

export const scheduleJob = defineTool({
  name: 'schedule_job',
  title: 'Schedule a job',
  description:
    'Set (or replace) the cron schedule of a job, as an RFC 6902 JSON Patch. An omitted time zone, catch-up ' +
    'policy or infrastructure keeps the value of the current cron schedule. There is no tool to remove a ' +
    'schedule: that stays a human action in the console.',
  readOnly: false,
  inputShape: {
    job_id: id('Job id.'),
    cron_expression: z
      .string()
      .min(1)
      .describe('5-field cron expression (e.g. "0 7 * * 1" = Mondays at 07:00).'),
    timezone: z
      .string()
      .optional()
      .describe('IANA time zone (e.g. Europe/Paris). Omitted: kept, or the platform default.'),
    infrastructure_id: z
      .string()
      .optional()
      .describe('Infrastructure of the scheduled runs. Omitted: kept, or the first one exposed.'),
    catch_up: catchUpShape,
  },
  operations: scheduleOperations('job'),
  async run(context, args) {
    // Le cœur (lecture, garde de projet, champs gardés, `add`/`replace`, refus « rien à changer »)
    // est partagé avec `schedule_workflow` : `planCron` (`orchestration.ts`).
    const planned = await planCron(context, 'job', args.job_id, args);

    const notified = await context.notify({
      icon: 'calendar',
      subject: `Job planifié : ${planned.data?.name ?? planned.before.name ?? args.job_id}`,
      body: `Un agent MCP a planifié le job ${args.job_id} sur « ${planned.schedule.cron_expression} ».`,
      vars: {
        action: 'schedule_job',
        job_id: args.job_id,
        cron_expression: planned.schedule.cron_expression,
        timezone: planned.schedule.timezone ?? '',
        catch_up: planned.schedule.catch_up ?? '',
      },
      to: await recipientsFor(context.api, planned.before.project_id),
    });

    return {
      job: planned.data,
      patch: planned.patch,
      schedule: planned.schedule,
      kept_from_current: planned.kept,
      notified: notified.delivered,
      notified_users: notified.recipients,
      ...(notified.reason ? { notification_error: notified.reason } : {}),
    };
  },
});

/**
 * ADR 0105, lot H5 : importer une application Oozie (workflow, coordinateur, job.properties) dans un projet. Essai à
 * blanc par défaut ; le rapport nomme ce qui n'est pas traduit, avec sa raison.
 */
export const importOozie = defineTool({
  name: 'import_oozie',
  title: 'Import an Oozie application',
  description:
    'Translate an Oozie workflow (and its coordinator) into graal jobs and a workflow: spark, hive, sqoop, java and ' +
    'shell actions become jobs, fork/join and ok transitions become dependencies, a time coordinator becomes the ' +
    'cron of the workflow. Everything else (pig, fs, ssh, distcp, email, sub-workflow, decision branches, dataset ' +
    'coordinators) is listed in `untranslated` with a reason. `dry_run` defaults to true (nothing written); with ' +
    '`dry_run: false` and an `instance_type`, jobs then the workflow are applied by name (a re-import updates them). ' +
    'Hive and shell scripts go in `files` (name → content); jars of lib/ must already be libraries, named in ' +
    '`libraries` (file name → library key). `path_rewrites` maps hdfs:// prefixes to s3a:// ones.',
  readOnly: false,
  inputShape: {
    project_id: id('Project id.'),
    workflow_xml: z
      .string()
      .min(1)
      .max(512 * 1024)
      .describe('The workflow.xml of the Oozie application.'),
    coordinator_xml: z
      .string()
      .max(512 * 1024)
      .optional()
      .describe('Its coordinator.xml, optional.'),
    properties: z
      .record(z.string(), z.string())
      .optional()
      .describe('job.properties: the values of the ${...}.'),
    files: z.record(z.string(), z.string()).optional().describe('Scripts named by hive and shell actions.'),
    libraries: z
      .record(z.string(), z.string())
      .optional()
      .describe('Jars of lib/: file name → key of an uploaded library.'),
    path_rewrites: z
      .record(z.string(), z.string())
      .optional()
      .describe('Path prefix rewrites (hdfs:// → s3a://).'),
    name_prefix: z
      .string()
      .optional()
      .describe('Prefix of the created names; default the Oozie workflow name.'),
    instance_type: z.string().optional().describe('Instance type of the created jobs (required to apply).'),
    identity_id: z
      .string()
      .optional()
      .describe('Identity the jobs run as; default the one create_job would pick.'),
    infrastructure_id: id(
      'Target of the scheduled runs when a coordinator is imported; default the first one exposed.',
    ).optional(),
    dry_run: z.boolean().optional().describe('false applies; default true.'),
  },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/imports/oozie', operationId: 'importOozie' },
    {
      method: 'GET',
      path: '/identities',
      operationId: 'findIdentities',
      when: 'dry_run: false sans identity_id',
    },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'dry_run: false avec un coordinateur, sans infrastructure_id',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    if (args.dry_run === false && !args.instance_type) {
      throw new TypeError(
        'Appliquer un import Oozie demande `instance_type` (le type d’instance des jobs créés).',
      );
    }
    assertProjectAllowed(context.tenant, args.project_id);
    const { project_id: projectId, ...body } = args;
    if (args.dry_run === false) {
      body.identity_id = await resolveIdentity(context, args.identity_id);
      // Un workflow planifié nomme où tournent ses runs : graal-api refuse un cron sans cible (2026-11-05).
      if (args.coordinator_xml)
        body.infrastructure_id = await resolveInfrastructure(context, args.infrastructure_id);
    }
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'POST',
      path: `/projects/${encodeURIComponent(projectId)}/imports/oozie`,
      contentType: JSON_MEDIA,
      accept: MEDIA.oozieimport,
      body: { ...body, dry_run: args.dry_run !== false },
    });
    const applied = args.dry_run === false;
    const notified = applied
      ? await context.notify({
          icon: 'workflow',
          subject: `Import Oozie appliqué : ${String((data?.['workflow'] as { name?: string } | undefined)?.name ?? '')}`,
          body: `Un agent MCP a importé une application Oozie dans le projet ${projectId}.`,
          vars: { action: 'import_oozie', project_id: projectId },
          to: await recipientsFor(context.api, projectId),
        })
      : undefined;
    return {
      report: data,
      ...(notified ? { notified: notified.delivered, notified_users: notified.recipients } : {}),
      next:
        args.dry_run === false
          ? 'Le workflow importé se lance avec run_workflow ; relire le rapport « untranslated » avec l’équipe.'
          : 'Relire « untranslated », puis rappeler avec dry_run: false et instance_type pour appliquer.',
    };
  },
});

/** Les 4 outils d'écriture d'origine (ADR 0012), dans leur ordre historique. */
export const coreWriteTools = [uploadCode, createJob, runJob, scheduleJob];

/** Toutes les écritures, destructives comprises (celles-ci ne sont enregistrées que sur option). */
export const writeTools = [
  ...coreWriteTools,
  // ADR 0105, lot H5 : import d'une application Oozie (essai à blanc par défaut).
  importOozie,
  ...moreWriteTools,
  ...socialWriteTools,
  ...endpointWriteTools,
  ...mlSessionWriteTools,
  ...orchestrationWriteTools,
  // Lot L07 (2026-10-10) : déclarer une connexion de données, prévisualiser une étape low-code.
  ...connectionWriteTools,
  ...previewWriteTools,
  // Chantier P2 « alertes produit » (2026-10-19, ADR 0081 amendée) : les alertes d'un job.
  ...alertWriteTools,
  // Couche de gouvernance du catalogue (2026-10-19) : propriétaire, tags, classification, certification, synchronisation.
  ...catalogWriteTools,
  // ADR 0102 (2026-11-03) : créer, appliquer par nom, décider d'une étape d'approbation.
  ...workflowWriteTools,
  // ADR 0120 (lot 5, 2026-11-14) : créer, mettre à l'échelle, démarrer, arrêter un magasin géré (volumes gardés).
  ...datastoreWriteTools,
  ...destructiveTools,
  ...mlSessionDestructiveTools,
  ...orchestrationDestructiveTools,
];
