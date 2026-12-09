// SPDX-License-Identifier: Apache-2.0
/**
 * Données fictives du design-lab (tenant `energie-demo`, projet `conso-energie`).
 * Personnes, domaines et jetons sont inventés ; aucun identifiant réel.
 * Horloge figée (NOW) pour des captures déterministes.
 */
import type { LogLine } from '@/components/patterns/log-viewer/log-viewer';
import type { PaletteRecent } from '@/components/shell/command-palette';
import type {
  AgentConnection,
  AgentEvent,
  AppNotification,
  CurrentUser,
  Tenant,
} from '@/components/shell/types';
import type { Job, Run } from '@/features/jobs/types';

export const NOW = new Date('2026-09-24T14:32:00+02:00');
const ago = (seconds: number) => new Date(NOW.getTime() - seconds * 1000).toISOString();

export const PROJECT = 'conso-energie';
export const MCP_URL = 'https://mcp.graal.systems/mcp';

export const TENANTS: Tenant[] = [
  { id: 'energie-demo', name: 'energie-demo', realm: 'energie-demo' },
  { id: 'collectivite-nord', name: 'collectivite-nord', realm: 'collectivite-nord' },
  // Realm `admin` = tenant `graal-admin` en base (dev/keycloak/README.md §1).
  { id: 'graal-admin', name: 'graal-admin', realm: 'admin' },
];

export const USER: CurrentUser = {
  name: 'Camille Martin',
  email: 'camille.martin@energie-demo.example',
  initials: 'CM',
};

const camille = { kind: 'user', name: 'Camille Martin', initials: 'CM' } as const;
const hugo = { kind: 'user', name: 'Hugo Bernard', initials: 'HB' } as const;
const ines = { kind: 'user', name: 'Inès Moreau', initials: 'IM' } as const;
const claude = {
  kind: 'agent',
  name: 'Claude Code',
  client: 'claude-code',
  onBehalfOf: 'Camille Martin',
} as const;
const pipelineBot = {
  kind: 'agent',
  name: 'Pipeline bot',
  client: 'mcp-client',
  onBehalfOf: 'Hugo Bernard',
} as const;

export const JOBS: Job[] = [
  {
    id: 'job_8f2c',
    name: 'conso-regionale-daily',
    type: 'spark',
    status: 'running',
    lastRunNumber: 1284,
    lastRunAt: ago(252),
    durationSec: 252,
    schedule: '0 6 * * *',
    owner: claude,
  },
  {
    id: 'job_1a7e',
    name: 'eco2mix-ingest',
    type: 'python',
    status: 'succeeded',
    lastRunNumber: 3310,
    lastRunAt: ago(540),
    durationSec: 94,
    schedule: '*/15 * * * *',
    owner: camille,
  },
  {
    id: 'job_4b91',
    name: 'temperatures-regionales',
    type: 'python',
    status: 'running',
    lastRunNumber: 1127,
    lastRunAt: ago(75),
    durationSec: 75,
    schedule: '0 * * * *',
    owner: ines,
  },
  {
    id: 'job_77d0',
    name: 'regression-conso-temperature',
    type: 'python',
    status: 'failed',
    lastRunNumber: 58,
    lastRunAt: ago(1_980),
    durationSec: 412,
    schedule: null,
    owner: claude,
  },
  {
    id: 'job_2e44',
    name: 'pipeline-qualite-donnees',
    type: 'lowcode',
    status: 'succeeded',
    lastRunNumber: 842,
    lastRunAt: ago(3_300),
    durationSec: 188,
    schedule: '30 5 * * *',
    owner: hugo,
  },
  {
    id: 'job_9c13',
    name: 'export-parquet-curated',
    type: 'spark',
    status: 'retrying',
    lastRunNumber: 311,
    lastRunAt: ago(620),
    durationSec: 733,
    schedule: '0 7 * * *',
    owner: pipelineBot,
  },
  {
    id: 'job_5f6a',
    name: 'features-hebdomadaires',
    type: 'spark',
    status: 'queued',
    lastRunNumber: 47,
    lastRunAt: ago(30),
    durationSec: null,
    schedule: '0 2 * * 1',
    owner: ines,
  },
  {
    id: 'job_0d28',
    name: 'agregation-mensuelle',
    type: 'lowcode',
    status: 'succeeded',
    lastRunNumber: 19,
    lastRunAt: ago(86_400),
    durationSec: 1_104,
    schedule: '0 3 1 * *',
    owner: camille,
  },
  {
    id: 'job_c3b5',
    name: 'detection-anomalies',
    type: 'python',
    status: 'running',
    lastRunNumber: 205,
    lastRunAt: ago(410),
    durationSec: 410,
    schedule: '*/30 * * * *',
    owner: pipelineBot,
  },
  {
    id: 'job_e81f',
    name: 'prevision-j-plus-1',
    type: 'python',
    status: 'succeeded',
    lastRunNumber: 366,
    lastRunAt: ago(7_200),
    durationSec: 322,
    schedule: '0 18 * * *',
    owner: claude,
  },
  {
    id: 'job_3aa9',
    name: 'rafraichir-catalogue-trino',
    type: 'bash',
    status: 'succeeded',
    lastRunNumber: 1_542,
    lastRunAt: ago(900),
    durationSec: 12,
    schedule: '*/10 * * * *',
    owner: hugo,
  },
  {
    id: 'job_6d7c',
    name: 'nettoyage-donnees-brutes',
    type: 'bash',
    status: 'cancelled',
    lastRunNumber: 88,
    lastRunAt: ago(14_400),
    durationSec: 61,
    schedule: null,
    owner: hugo,
  },
  {
    id: 'job_b2f3',
    name: 'backfill-2023',
    type: 'spark',
    status: 'failed',
    lastRunNumber: 4,
    lastRunAt: ago(21_600),
    durationSec: 2_870,
    schedule: null,
    owner: camille,
  },
  {
    id: 'job_7e1d',
    name: 'sync-donnees-ouvertes',
    type: 'python',
    status: 'succeeded',
    lastRunNumber: 730,
    lastRunAt: ago(2_400),
    durationSec: 41,
    schedule: '15 * * * *',
    owner: pipelineBot,
  },
  {
    id: 'job_f90a',
    name: 'bilan-sites-industriels',
    type: 'lowcode',
    status: 'succeeded',
    lastRunNumber: 63,
    lastRunAt: ago(43_200),
    durationSec: 506,
    schedule: '0 4 * * *',
    owner: ines,
  },
  {
    id: 'job_12c8',
    name: 'purge-artefacts-temporaires',
    type: 'bash',
    status: 'skipped',
    lastRunNumber: 402,
    lastRunAt: ago(3_600),
    durationSec: 0,
    schedule: '0 * * * *',
    owner: hugo,
  },
  {
    id: 'job_d4e6',
    name: 'modele-pointe-hivernale',
    type: 'python',
    status: 'succeeded',
    lastRunNumber: 12,
    lastRunAt: ago(172_800),
    durationSec: 1_830,
    schedule: null,
    owner: claude,
  },
  {
    id: 'job_a5b0',
    name: 'tableau-bord-regions',
    type: 'lowcode',
    status: 'succeeded',
    lastRunNumber: 256,
    lastRunAt: ago(5_400),
    durationSec: 147,
    schedule: '0 8 * * 1-5',
    owner: camille,
  },
  {
    id: 'job_8c3d',
    name: 'controle-coherence-reseau',
    type: 'python',
    status: 'pending',
    lastRunNumber: 91,
    lastRunAt: ago(12),
    durationSec: null,
    schedule: '45 * * * *',
    owner: pipelineBot,
  },
  {
    id: 'job_0b7f',
    name: 'enrichissement-meteo',
    type: 'spark',
    status: 'succeeded',
    lastRunNumber: 540,
    lastRunAt: ago(10_800),
    durationSec: 958,
    schedule: '0 */3 * * *',
    owner: ines,
  },
  {
    id: 'job_e2a1',
    name: 'export-indicateurs-publics',
    type: 'python',
    status: 'succeeded',
    lastRunNumber: 77,
    lastRunAt: ago(259_200),
    durationSec: 233,
    schedule: '0 9 * * 1',
    owner: hugo,
  },
];

export const JOB_TOTAL = 142;

export const RUN: Run = {
  id: 'run_01J8Z6K4Q2',
  number: 1284,
  jobName: 'conso-regionale-daily',
  project: PROJECT,
  status: 'running',
  startedAt: ago(252),
  elapsedSec: 252,
  image: 'graal-runtime/spark-py:3.5',
  resources: '4 vCPU · 8 Gio',
  instanceType: 'standard-4',
  attempt: '1 / 3',
  schedule: '0 6 * * *',
  triggeredBy: claude,
};

export const AGENTS: AgentConnection[] = [
  {
    id: 'agt_1',
    name: 'Claude Code',
    client: 'claude-code',
    owner: 'Camille Martin',
    tokenHint: 'agt_…3f2a',
    scopes: ['read', 'write'],
    lastSeenAt: ago(12),
    online: true,
  },
  {
    id: 'agt_2',
    name: 'Pipeline bot',
    client: 'mcp-client',
    owner: 'Hugo Bernard',
    tokenHint: 'agt_…91c0',
    scopes: ['read', 'write'],
    lastSeenAt: ago(95),
    online: true,
  },
  {
    id: 'agt_3',
    name: 'Agent qualité',
    client: 'mcp-client',
    owner: 'Inès Moreau',
    tokenHint: 'agt_…07bd',
    scopes: ['read'],
    lastSeenAt: ago(5_400),
    online: false,
  },
];

export const AGENT_EVENTS: AgentEvent[] = [
  { id: 'ev_7', agent: 'Claude Code', tool: 'get_run_logs', target: 'run #1284', at: ago(14) },
  {
    id: 'ev_6',
    agent: 'Claude Code',
    tool: 'run_job',
    target: 'conso-regionale-daily',
    at: ago(252),
    status: 'running',
  },
  { id: 'ev_5', agent: 'Claude Code', tool: 'schedule_job', target: '0 6 * * *', at: ago(300) },
  { id: 'ev_4', agent: 'Claude Code', tool: 'create_job', target: 'conso-regionale-daily', at: ago(318) },
  { id: 'ev_3', agent: 'Claude Code', tool: 'upload_code', target: 'jobs/conso_regionale.py', at: ago(346) },
  { id: 'ev_2', agent: 'Pipeline bot', tool: 'get_costs', target: PROJECT, at: ago(620) },
  { id: 'ev_1', agent: 'Pipeline bot', tool: 'list_jobs', target: PROJECT, at: ago(660) },
];

export const NOTIFICATIONS: AppNotification[] = [
  {
    id: 'n1',
    kind: 'agent',
    title: 'Claude Code a lancé conso-regionale-daily',
    detail: 'run #1284 · via MCP',
    at: ago(252),
    unread: true,
  },
  {
    id: 'n2',
    kind: 'failure',
    title: 'regression-conso-temperature a échoué',
    detail: 'run #58 · ModuleNotFoundError: statsmodels',
    at: ago(1_980),
    unread: true,
  },
  {
    id: 'n3',
    kind: 'warning',
    title: 'Quota CPU du projet à 82 %',
    detail: 'conso-energie · 13 / 16 vCPU',
    at: ago(3_000),
    unread: true,
  },
  {
    id: 'n4',
    kind: 'success',
    title: 'pipeline-qualite-donnees a réussi',
    detail: 'run #842 · 3 min 8 s',
    at: ago(3_300),
    unread: false,
  },
];

export const RECENT: PaletteRecent[] = [
  { id: 'r1', label: 'run #1284', hint: 'conso-regionale-daily' },
  { id: 'r2', label: 'run #58', hint: 'regression-conso-temperature' },
  { id: 'r3', label: 's3://energie-demo/curated/', hint: 'bucket' },
];

// ---------------------------------------------------------------------------
// Logs : ~2 000 lignes déterministes (Spark + Python), couleurs ANSI par niveau.
// ---------------------------------------------------------------------------

const ESC = '\u001b';
const c = (code: string, text: string) => `${ESC}[${code}m${text}${ESC}[0m`;
const LEVEL = {
  INFO: c('32', 'INFO '),
  WARN: c('33', 'WARN '),
  ERROR: c('1;31', 'ERROR'),
  DEBUG: c('2', 'DEBUG'),
} as const;

function mulberry32(seed: number) {
  let a = seed;
  return () => {
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function generateLogs(count = 2_048, seed = 1284): LogLine[] {
  const rand = mulberry32(seed);
  const pick = <T>(items: readonly T[]): T => items[Math.floor(rand() * items.length)] as T;
  let time = new Date('2026-09-24T14:27:48.000+02:00').getTime();
  const lines: LogLine[] = [];
  const push = (level: keyof typeof LEVEL, logger: string, message: string) => {
    time += Math.floor(rand() * 180) + 4;
    const d = new Date(time);
    const ts = `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(d.getSeconds()).padStart(2, '0')}.${String(d.getMilliseconds()).padStart(3, '0')}`;
    lines.push({ ts, text: `${LEVEL[level]} ${c('36', logger.padEnd(18))} ${message}` });
  };

  push(
    'INFO',
    'graal.runner',
    `Démarrage du run #1284 · job ${c('1', 'conso-regionale-daily')} · image graal-runtime/spark-py:3.5`,
  );
  push(
    'INFO',
    'graal.runner',
    'Pod conso-regionale-daily-1284-driver planifié sur graal-run (PSA restricted, uid 10001)',
  );
  push(
    'INFO',
    'graal.secrets',
    '3 secrets montés en lecture seule : S3_ACCESS_KEY, S3_SECRET_KEY, TRINO_PASSWORD',
  );
  push('INFO', 'SparkContext', 'Running Spark version 3.5.1');
  push(
    'WARN',
    'NativeCodeLoader',
    'Unable to load native-hadoop library for your platform... using builtin-java classes',
  );
  push('INFO', 'SparkContext', 'Submitted application: conso-regionale-daily');
  push(
    'INFO',
    'ResourceProfile',
    'Default ResourceProfile created, executor resources: cores: 4, memory: 6144 MiB',
  );
  push(
    'INFO',
    'SparkUI',
    `Bound SparkUI to 0.0.0.0, and started at ${c('4', 'http://conso-regionale-daily-1284-driver:4040')}`,
  );

  const regions = [
    'Hauts-de-France',
    'Grand Est',
    'Normandie',
    'Bretagne',
    'Occitanie',
    'Nouvelle-Aquitaine',
    'Île-de-France',
    "Provence-Alpes-Côte d'Azur",
    'Auvergne-Rhône-Alpes',
    'Bourgogne-Franche-Comté',
    'Centre-Val de Loire',
    'Pays de la Loire',
  ];
  let stage = 0;
  let task = 0;
  let tid = 100;
  while (lines.length < count - 12) {
    const roll = rand();
    if (roll < 0.035) {
      stage++;
      task = 0;
      push(
        'INFO',
        'DAGScheduler',
        `Submitting ${c('1', `ResultStage ${stage}`)} (MapPartitionsRDD[${stage * 7}] at parquet at conso_regionale.py:${48 + stage * 3}), which has no missing parents`,
      );
    } else if (roll < 0.06) {
      const month = String(Math.floor(rand() * 12) + 1).padStart(2, '0');
      push(
        'INFO',
        'S3AFileSystem',
        `Opening s3a://energie-demo/raw/eco2mix/eco2mix-regional-2025-${month}.csv (${(rand() * 90 + 20).toFixed(1)} MiB)`,
      );
    } else if (roll < 0.075) {
      push(
        'INFO',
        'graal.quality',
        `Contrôle qualité ${pick(regions)} : ${Math.floor(rand() * 40)} valeurs manquantes sur consommation_mw, interpolation linéaire`,
      );
    } else if (roll < 0.083) {
      push(
        'WARN',
        'graal.quality',
        `${Math.floor(rand() * 60) + 5} lignes avec température hors plage [-25 °C, 45 °C] — écartées (${pick(regions)})`,
      );
    } else if (roll < 0.087) {
      push(
        'ERROR',
        'TaskSetManager',
        `Lost task ${task}.0 in stage ${stage}.0 (TID ${tid}): java.io.IOException: Connection reset by peer`,
      );
      push('WARN', 'TaskSetManager', `Retrying task ${task}.1 in stage ${stage}.0 (attempt 2 of 4)`);
    } else if (roll < 0.1) {
      push(
        'INFO',
        'MemoryStore',
        `Block broadcast_${tid % 97} stored as values in memory (estimated size ${(rand() * 900).toFixed(1)} KiB, free 3.1 GiB)`,
      );
    } else if (roll < 0.105) {
      push(
        'DEBUG',
        'graal.metrics',
        `cpu=${(rand() * 3.8).toFixed(2)} mem=${(rand() * 5 + 1).toFixed(2)}GiB io_read=${(rand() * 120).toFixed(0)}MiB/s`,
      );
    } else if (roll < 0.55) {
      tid++;
      push(
        'INFO',
        'TaskSetManager',
        `Starting task ${task}.0 in stage ${stage}.0 (TID ${tid}) (10.42.0.${17 + (tid % 5)}, executor driver, partition ${task}, PROCESS_LOCAL, 9186 bytes)`,
      );
    } else {
      push(
        'INFO',
        'TaskSetManager',
        `Finished task ${task}.0 in stage ${stage}.0 (TID ${tid}) in ${Math.floor(rand() * 1400) + 120} ms on 10.42.0.${17 + (tid % 5)} (executor driver) (${task + 1}/200)`,
      );
      task = (task + 1) % 200;
    }
  }
  push(
    'INFO',
    'graal.runner',
    `${c('32', '✔')} Étape agrégation terminée en 38,2 s · 12 régions · 1 216 488 lignes`,
  );
  push(
    'INFO',
    'S3AFileSystem',
    'Writing s3a://energie-demo/curated/conso_regionale/date=2026-09-24/part-00000.snappy.parquet',
  );
  while (lines.length < count) {
    tid++;
    push(
      'INFO',
      'TaskSetManager',
      `Starting task ${task}.0 in stage ${stage + 1}.0 (TID ${tid}) (10.42.0.18, executor driver, partition ${task}, PROCESS_LOCAL, 9186 bytes)`,
    );
    task++;
  }
  return lines;
}

// ---------------------------------------------------------------------------
// Éditeur : Lire S3 → Filtrer → Agréger → Écrire Parquet
// ---------------------------------------------------------------------------

export type FlowNodeKind = 'source' | 'transform' | 'sink';
export type FlowNodeData = {
  kind: FlowNodeKind;
  nodeType: 'readS3' | 'filter' | 'aggregate' | 'writeParquet';
  params: {
    key: 'path' | 'format' | 'condition' | 'groupBy' | 'aggregations' | 'mode' | 'partitionBy';
    value: string;
  }[];
  rows: number;
};

export const FLOW_NODES: { id: string; position: { x: number; y: number }; data: FlowNodeData }[] = [
  {
    id: 'read',
    position: { x: 0, y: 40 },
    data: {
      kind: 'source',
      nodeType: 'readS3',
      params: [
        { key: 'path', value: 's3://energie-demo/raw/eco2mix/*.csv' },
        { key: 'format', value: 'csv · ; · utf-8' },
      ],
      rows: 4_865_952,
    },
  },
  {
    id: 'filter',
    position: { x: 300, y: 150 },
    data: {
      kind: 'transform',
      nodeType: 'filter',
      params: [{ key: 'condition', value: "annee >= 2023 and region != 'France'" }],
      rows: 2_433_024,
    },
  },
  {
    id: 'aggregate',
    position: { x: 600, y: 40 },
    data: {
      kind: 'transform',
      nodeType: 'aggregate',
      params: [
        { key: 'groupBy', value: 'region, date' },
        { key: 'aggregations', value: 'sum(consommation_mw), avg(temperature)' },
      ],
      rows: 12_408,
    },
  },
  {
    id: 'write',
    position: { x: 900, y: 150 },
    data: {
      kind: 'sink',
      nodeType: 'writeParquet',
      params: [
        { key: 'path', value: 's3://energie-demo/curated/conso_regionale/' },
        { key: 'partitionBy', value: 'date' },
      ],
      rows: 12_408,
    },
  },
];

export const FLOW_EDGES = [
  { id: 'e1', source: 'read', target: 'filter' },
  { id: 'e2', source: 'filter', target: 'aggregate' },
  { id: 'e3', source: 'aggregate', target: 'write' },
];
