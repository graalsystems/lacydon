// SPDX-License-Identifier: Apache-2.0
import type { RunStatus } from '@/components/patterns/status-badge';

/**
 * The job types of the registry (26 + the SQL job of lot L05) — single source:
 * `docs/porting/job-type-register.md` §0
 * (decision of 27/09: **all types are to be finished**, none is withdrawn by product choice).
 * The order is that of the selection wheel: the four historical ones first.
 *
 * This file imports nothing from the API or the patterns: it can therefore be read from both sides
 * (`src/api/contract.ts`, the mocks, the descriptor registry).
 */
export const JOB_TYPES = [
  'python',
  'bash',
  'spark',
  'lowcode',
  'docker',
  'dbt',
  'dask',
  'ray',
  'flink',
  'tensorflow',
  'pytorch',
  'mxnet',
  'xgboost',
  'knime',
  'database-migration',
  'hive',
  'apachesqoop',
  'apachehadoop',
  'apachemapreduce',
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'airflow',
  'sql',
  'sas',
  // Lot L02 (ADR 0042 §4): a .ipynb executed end to end (nbclient), outputs in MLflow.
  'notebook',
  // ADR 0105, lot H6: the assessment of a Hadoop fleet, read-only (platform image).
  'hadoop-assess',
  // ADR 0105, lot H3: copy of HDFS directories to a project bucket (distcp, platform image).
  'hdfs-copy',
  // ADR 0105, lot H4: the customer's Hive tables converted into graal Iceberg tables (platform Spark script).
  'iceberg-migration',
  // ADR 0105, lot H8: double-run comparator (platform Spark script), verdict in the run's results.
  'compare',
  // ADR 0105, lot H10: MirrorMaker 2 from one Kafka stream to another (platform kafka image).
  'kafka-mirror',
  // ADR 0110: a dlt pipeline pulled from a git repository, in the platform's dlt image (no customer image).
  'dlt',
  // ADR 0118: the SQL migrations of a git repository applied by dbmate, in the platform's dbmate image.
  'dbmate',
] as const;

export type JobType = (typeof JOB_TYPES)[number];

export const isJobType = (value: unknown): value is JobType =>
  typeof value === 'string' && (JOB_TYPES as readonly string[]).includes(value);

/**
 * Types **proven** end to end (registry §0, column "Proven as of 27/09": `complete` run
 * on k3d). The others stay selectable, with the "coming soon" badge: the API answers
 * `501 feature_disabled` at their creation as long as their proof is not done (review, C10).
 * Moving a type here = one more proof in the registry, not a console choice.
 */
export const PROVEN_JOB_TYPES: readonly JobType[] = [
  'python',
  'bash',
  // Lot L05 (2026-10-11): real `complete` runs on k3d, dev/smoke/runtimes-ml.sh and dev/smoke/job-sql.sh.
  'tensorflow',
  'pytorch',
  'mxnet',
  'xgboost',
  'knime',
  'airflow',
  'sql',
  // 2026-10-23, on dev: `sas` (multi-file energy project, complete run, 62 steps, 0 ERROR — ADR 0052) and
  // `apachemapreduce` (hadoop-demo.sh --scenario regions, complete; WordCount distributed through the YARN bridge);
  // `apachesqoop`: import through a data connection then s3a MapReduce, real complete run on k3d (#180).
  'sas',
  'apachemapreduce',
  'apachesqoop',
  // 2026-11-04: types already proven in a cluster (registry §0, docs/porting/job-type-register.md) but left
  // "coming soon" here: spark (local f856cf44, distributed c758e9c0, k3d) · lowcode (k3d, lot L07) · docker (k3d
  // b96a34e6) · dbt, dask, ray (k3d ce0dfcf5) · flink (k3d d2a21f85, b493089f) · database-migration (k3d
  // ca5e85f7) ·
  // hive (k3d 068a8a3d) · apachehadoop (dev, 01/11, through the API and the scheduler). The same day, the public
  // example of
  // each ran in its runtime image with the run.sh rendered by the templates (dev/smoke/exemples-banc.sh);
  // hive and spark also ran in a cluster that evening (k3s, 0a4ae6ea and 524ad309, dev/smoke/exemples-k3s.sh).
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
  // 2026-11-04, evening: first cluster runs, THROUGH THE API, of the types that had none — k3s on the machine,
  // graal-run namespace in PSA restricted, each public example deployed by deploy.sh + graalctl
  // (dev/smoke/exemples-k3s.sh), identical RBAC before and after: spring-batch f041be7d, spring-cloud-data-flow
  // b356267c, akka-data-pipeline 874948b8, beam b67aea5c, pulsar b278d3ea, notebook 8600229f, all `complete`.
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'notebook',
  // 2026-11-05: the five platform types of ADR 0105, on a test bench of REAL services (Hadoop 3.4.1, Hive
  // metastore 3.1.3, two Kafka 4.3.1, S3): model computed by *Sources.build as at launch, run.sh rendered by the
  // production template, executed in the runtime image under pod conditions (dev/smoke/types-plateforme-banc.sh,
  // 6 green). The same day, in a cluster THROUGH THE API (k3s, graal-run, real Iceberg facade,
  // types-plateforme-k3s.sh):
  // d5166962, ed169877, d5750429, 58ec0b5e, f98daa73, all `complete`. hadoop-assess stays at 501
  // runtime-image/hadoop-assess in prod as long as its image is not carried over into the chart.
  'hadoop-assess',
  'hdfs-copy',
  'iceberg-migration',
  'compare',
  'kafka-mirror',
  // 2026-11-09: real `complete` run THROUGH THE API on DEV (ef417a78, dev/smoke/balayage_cve_dev.py --types dlt:
  // public
  // git repository, egress by FQDN, 122 rows, measures and report), after k3d
  // (backend/tools/native/dlt-native.sh, 12/12).
  'dlt',
];

export type Owner =
  | { kind: 'user'; name: string; initials: string }
  | { kind: 'agent'; name: string; client: string; onBehalfOf: string };

export type Job = {
  id: string;
  name: string;
  type: JobType;
  status: RunStatus;
  lastRunNumber: number;
  lastRunAt: string;
  durationSec: number | null;
  schedule: string | null;
  owner: Owner;
};

export type Run = {
  id: string;
  number: number;
  jobName: string;
  project: string;
  status: RunStatus;
  startedAt: string;
  elapsedSec: number;
  image: string;
  resources: string;
  instanceType: string;
  attempt: string;
  schedule: string | null;
  triggeredBy: Owner;
};
