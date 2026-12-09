// SPDX-License-Identifier: Apache-2.0
import type { RunStatus } from '@/components/patterns/status-badge';

/**
 * Les types de job du registre (26 + le job SQL du lot L05) — source unique : `docs/porting/registre-types-de-job.md` §0
 * (décision du 27/09 : **tous les types sont à terminer**, aucun n'est retiré par choix de produit).
 * L'ordre est celui de la roue de sélection : les quatre historiques d'abord.
 *
 * Ce fichier n'importe rien de l'API ni des patterns : il peut donc être lu des deux côtés
 * (`src/api/contract.ts`, les mocks, le registre des descripteurs).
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
  // Lot L02 (ADR 0042 §4) : un .ipynb exécuté de bout en bout (nbclient), sorties dans MLflow.
  'notebook',
  // ADR 0105, lot H6 : l'évaluation d'un parc Hadoop, en lecture seule (image de la plateforme).
  'hadoop-assess',
  // ADR 0105, lot H3 : copie de répertoires HDFS vers un bucket du projet (distcp, image de la plateforme).
  'hdfs-copy',
  // ADR 0105, lot H4 : tables Hive du client converties en tables Iceberg de graal (script Spark de la plateforme).
  'iceberg-migration',
  // ADR 0105, lot H8 : comparateur de double run (script Spark de la plateforme), verdict aux résultats du run.
  'compare',
  // ADR 0105, lot H10 : MirrorMaker 2 d'un flux Kafka vers un autre (image kafka de la plateforme).
  'kafka-mirror',
  // ADR 0110 : un pipeline dlt tiré d'un dépôt git, dans l'image dlt de la plateforme (aucune image du client).
  'dlt',
  // ADR 0118 : les migrations SQL d'un dépôt git appliquées par dbmate, dans l'image dbmate de la plateforme.
  'dbmate',
] as const;

export type JobType = (typeof JOB_TYPES)[number];

export const isJobType = (value: unknown): value is JobType =>
  typeof value === 'string' && (JOB_TYPES as readonly string[]).includes(value);

/**
 * Types **prouvés** de bout en bout (registre §0, colonne « Prouvé au 27/09 » : run `complete`
 * sur k3d). Les autres restent sélectionnables, avec le badge « bientôt » : l'API répond
 * `501 feature_disabled` à leur création tant que leur preuve n'est pas faite (revue, C10).
 * Passer un type ici = une preuve de plus au registre, pas un choix de console.
 */
export const PROVEN_JOB_TYPES: readonly JobType[] = [
  'python',
  'bash',
  // Lot L05 (2026-10-11) : runs réels `complete` sur k3d, dev/smoke/runtimes-ml.sh et dev/smoke/job-sql.sh.
  'tensorflow',
  'pytorch',
  'mxnet',
  'xgboost',
  'knime',
  'airflow',
  'sql',
  // 2026-10-23, sur dev : `sas` (projet énergie multi-fichiers, run complete, 62 étapes, 0 ERROR — ADR 0052) et
  // `apachemapreduce` (hadoop-demo.sh --scenario regions, complete ; WordCount réparti par le pont YARN) ;
  // `apachesqoop` : import par connexion de données puis MapReduce s3a, run réel complete sur k3d (#180).
  'sas',
  'apachemapreduce',
  'apachesqoop',
  // 2026-11-04 : types déjà prouvés en cluster (registre §0, docs/porting/registre-types-de-job.md) mais restés
  // « bientôt » ici : spark (local f856cf44, distribué c758e9c0, k3d) · lowcode (k3d, lot L07) · docker (k3d
  // b96a34e6) · dbt, dask, ray (k3d ce0dfcf5) · flink (k3d d2a21f85, b493089f) · database-migration (k3d ca5e85f7) ·
  // hive (k3d 068a8a3d) · apachehadoop (dev, 01/11, par l'API et l'ordonnanceur). Le même jour, l'exemple public de
  // chacun a tourné dans son image de runtime avec le run.sh rendu par les gabarits (dev/smoke/exemples-banc.sh) ;
  // hive et spark ont aussi tourné en cluster le soir (k3s, 0a4ae6ea et 524ad309, dev/smoke/exemples-k3s.sh).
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
  // 2026-11-04, soir : premiers runs en cluster, PAR L'API, des types qui n'en avaient aucun — k3s sur la machine,
  // namespace graal-run en PSA restricted, chaque exemple public déployé par deploy.sh + graalctl
  // (dev/smoke/exemples-k3s.sh), RBAC identique avant et après : spring-batch f041be7d, spring-cloud-data-flow
  // b356267c, akka-data-pipeline 874948b8, beam b67aea5c, pulsar b278d3ea, notebook 8600229f, tous `complete`.
  'beam',
  'spring-batch',
  'spring-cloud-data-flow',
  'akka-data-pipeline',
  'pulsar',
  'notebook',
  // 2026-11-05 : les cinq types de plateforme de l'ADR 0105, sur un banc de VRAIS services (Hadoop 3.4.1, métastore
  // Hive 3.1.3, deux Kafka 4.3.1, S3) : modèle calculé par *Sources.build comme au lancement, run.sh rendu par le
  // gabarit de production, exécuté dans l'image de runtime en conditions de pod (dev/smoke/types-plateforme-banc.sh,
  // 6 verts). Le même jour, en cluster PAR L'API (k3s, graal-run, façade Iceberg réelle, types-plateforme-k3s.sh) :
  // d5166962, ed169877, d5750429, 58ec0b5e, f98daa73, tous `complete`. hadoop-assess reste en 501
  // runtime-image/hadoop-assess en prod tant que son image n'est pas reportée dans le chart.
  'hadoop-assess',
  'hdfs-copy',
  'iceberg-migration',
  'compare',
  'kafka-mirror',
  // 2026-11-09 : run réel `complete` PAR L'API sur DEV (ef417a78, dev/smoke/balayage_cve_dev.py --types dlt : dépôt git
  // public, sortie par FQDN, 122 lignes, mesures et rapport), après k3d (backend/tools/native/dlt-natif.sh, 12/12).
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
