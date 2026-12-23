// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of the **ML** area: experiments and their runs (metrics, parameters), model registry
 * (models, versions, stages). Same principle as `db.ts` and `data-db.ts`: shapes of the backend
 * contract (`backend/protocol/src/main/resources/merged.yaml`), validated by
 * `handlers.contract.test.ts`.
 *
 * The names follow the demo seed (`dev/seed/graal_seed/steps.py`, `ExperimentStep`):
 * experiment `previsions-conso` of the demo project, runs `regression-lineaire` (rmse 412.7;
 * r2 0.81) and `gradient-boosting` (rmse 358.2; r2 0.86), plus a third run IN PROGRESS — act 6
 * launches the third live. The `conso-temperature` model has two versions, one of them in
 * production (`metadata.stage` convention of `features/ml/models/model-stage.ts`).
 *
 * Three shapes follow the BACKEND and not the contract, because that is what the console will receive; the
 * deviations are declared (and kept) in `handlers.contract.test.ts`:
 *   - `RunMetric.timestamp` in milliseconds (`RunMetric.java`: `Long timestamp`);
 *   - `RunParam.value` as a string (`RunParam.java`: `String value`);
 *   - `BlobMetadata.size` as a number (`BlobMetadata.java`: `Long size`).
 */
import { NOW } from '@/features/design-lab/fixtures';
import { applyPatch, EMPTY_TENANTS, MOCK_PROJECT_ID, page, type ContractPage } from './db';

// --- contract shapes ------------------------------------------------------

export type MockExperiment = {
  id: string;
  name: string;
  description?: string;
  owner: string;
  project_id: string;
  created: string;
  updated: string;
  labels?: Record<string, string>;
};
export type MockExperimentRun = {
  id: string;
  name: string;
  description?: string;
  experiment_id: string;
  project_id: string;
  owner: string;
  status: string;
  start: string;
  end?: string;
  update: string;
  artifact_uri: string;
  labels?: Record<string, string>;
};
/** `timestamp` in milliseconds: backend shape (declared deviation). */
export type MockRunMetric = { key: string; value: number; step: number; timestamp: number };
/** `value` as a string: backend shape (declared deviation). */
export type MockRunParam = { key: string; value: string };
export type MockModel = {
  id: string;
  name: string;
  /** The project of the model (ADR 0042): the creation of an endpoint offers only those of ITS project. */
  project_id?: string;
  description?: string;
  created: string;
  updated: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};
export type MockModelVersion = {
  id: string;
  name: string;
  description?: string;
  created: string;
  updated: string;
  metadata?: Record<string, unknown>;
};
/** `BlobMetadata`: `size` as a number, backend shape (declared deviation). */
export type MockBlobMetadata = {
  key: string;
  filename: string;
  size: number;
  content_type: string;
  last_modified: string;
};

// --- graine -----------------------------------------------------------------

const DAY = 86_400_000;
const MINUTE = 60_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();
const OWNER = 'Camille Martin';

export const MOCK_EXPERIMENT_ID = 'exp_previsions_conso';
export const MOCK_MODEL_ID = 'mdl_conso_temperature';

const artifactUri = (experimentId: string, runId: string) =>
  `mlflow_artifact:/${MOCK_PROJECT_ID}/${experimentId}/${runId}/`;

function seedExperiments(): MockExperiment[] {
  return [
    {
      id: MOCK_EXPERIMENT_ID,
      name: 'previsions-conso',
      description: 'Regression: regional consumption as a function of temperature (thermal sensitivity).',
      owner: OWNER,
      project_id: MOCK_PROJECT_ID,
      created: at(-12 * DAY),
      updated: at(-4 * MINUTE),
      labels: { domain: 'energie', act: '6' },
    },
    {
      id: 'exp_detection_anomalies',
      name: 'detection-anomalies',
      description: 'Meters whose load curve departs from the expected profile.',
      owner: 'Yanis Benali',
      project_id: MOCK_PROJECT_ID,
      created: at(-3 * DAY),
      updated: at(-3 * DAY),
    },
  ];
}

type RunSeed = {
  id: string;
  name: string;
  status: string;
  startOffset: number;
  durationMs?: number;
  description: string;
  params: Record<string, string>;
  /** Steps (iterations) and curves: `rmse`, `r2`, `mae` as a function of the step. */
  steps: number[];
  curve: (progress: number) => { rmse: number; r2: number; mae: number };
};

/** A learning curve that converges to `end`: value = end + (start − end) · (1 − p)². */
const converge = (start: number, end: number, progress: number) =>
  Number((end + (start - end) * (1 - progress) ** 2).toFixed(4));

const RUN_SEEDS: RunSeed[] = [
  {
    id: 'run_reglin',
    name: 'regression-lineaire',
    status: 'FINISHED',
    startOffset: -2 * DAY,
    durationMs: 38_000,
    description: 'Seeded run: LinearRegression on the average temperature.',
    params: { modelName: 'LinearRegression', features: 'tmoy', fit_intercept: 'true' },
    // A linear model does not iterate: a single point per metric, at step 0 (like the seed).
    steps: [0],
    curve: () => ({ rmse: 412.7, r2: 0.81, mae: 318.6 }),
  },
  {
    id: 'run_gbr',
    name: 'gradient-boosting',
    status: 'FINISHED',
    startOffset: -1 * DAY,
    durationMs: 44_000,
    description: 'Seeded run: GradientBoosting on tmoy, tmin and tmax.',
    params: {
      modelName: 'GradientBoostingRegressor',
      features: 'tmoy,tmin,tmax',
      n_estimators: '200',
      learning_rate: '0.05',
      max_depth: '3',
    },
    steps: Array.from({ length: 20 }, (_, index) => (index + 1) * 10),
    curve: (p) => ({
      rmse: converge(521.4, 358.2, p),
      r2: converge(0.62, 0.86, p),
      mae: converge(409.8, 271.3, p),
    }),
  },
  {
    id: 'run_rf',
    name: 'random-forest',
    status: 'RUNNING',
    startOffset: -4 * MINUTE,
    description: 'Launched live during act 6.',
    params: {
      modelName: 'RandomForestRegressor',
      features: 'tmoy,tmin,tmax',
      n_estimators: '300',
      max_depth: '8',
    },
    // In progress: 6 points out of the 12 expected (300 trees, one point every 25).
    steps: [25, 50, 75, 100, 125, 150],
    curve: (p) => ({
      rmse: converge(452.3, 371.9, p),
      r2: converge(0.71, 0.845, p),
      mae: converge(351.2, 283.4, p),
    }),
  },
];

/**
 * Time origin of a run: the frozen clock of the screenshots (`NOW`), except for the run IN PROGRESS,
 * dated from the real clock — otherwise it would show "running for 4 days" from the next day.
 */
const originOf = (seed: RunSeed) => (seed.status === 'RUNNING' ? Date.now() : NOW.getTime());
const stamp = (seed: RunSeed, offsetMs: number) => new Date(originOf(seed) + offsetMs).toISOString();

function seedRuns(): MockExperimentRun[] {
  return RUN_SEEDS.map((seed) => ({
    id: seed.id,
    name: seed.name,
    description: seed.description,
    experiment_id: MOCK_EXPERIMENT_ID,
    project_id: MOCK_PROJECT_ID,
    owner: OWNER,
    status: seed.status,
    start: stamp(seed, seed.startOffset),
    ...(seed.durationMs ? { end: stamp(seed, seed.startOffset + seed.durationMs) } : {}),
    update: stamp(seed, seed.startOffset + (seed.durationMs ?? 3 * MINUTE)),
    artifact_uri: artifactUri(MOCK_EXPERIMENT_ID, seed.id),
  }));
}

function seedMetrics(): Record<string, MockRunMetric[]> {
  return Object.fromEntries(
    RUN_SEEDS.map((seed) => {
      const last = seed.steps.at(-1) ?? 0;
      // The running run is only halfway through its curve (150 trees out of 300).
      const horizon = seed.status === 'RUNNING' ? last * 2 : last;
      const points = seed.steps.flatMap((step, index) => {
        const values = seed.curve(horizon === 0 ? 1 : step / horizon);
        const timestamp = originOf(seed) + seed.startOffset + (index + 1) * 1_800;
        return (['rmse', 'r2', 'mae'] as const).map((key) => ({ key, value: values[key], step, timestamp }));
      });
      return [seed.id, points];
    }),
  );
}

function seedParams(): Record<string, MockRunParam[]> {
  return Object.fromEntries(
    RUN_SEEDS.map((seed) => [seed.id, Object.entries(seed.params).map(([key, value]) => ({ key, value }))]),
  );
}

function seedModels(): MockModel[] {
  return [
    {
      id: MOCK_MODEL_ID,
      name: 'conso-temperature',
      project_id: MOCK_PROJECT_ID,
      description: 'Regional consumption as a function of temperature — serves the D+1 forecasts.',
      created: at(-20 * DAY),
      updated: at(-1 * DAY + 2 * MINUTE),
      labels: { domain: 'energie' },
    },
    {
      id: 'mdl_anomalies',
      name: 'detection-anomalies-counters',
      description: 'Isolation Forest on meter load curves.',
      created: at(-3 * DAY),
      updated: at(-3 * DAY),
    },
  ];
}

const versionOf = (
  id: string,
  name: string,
  runId: string,
  stage: string,
  offset: number,
  description: string,
): MockModelVersion => ({
  id,
  name,
  description,
  created: at(offset),
  updated: at(offset),
  metadata: {
    stage,
    run_id: runId,
    experiment_id: MOCK_EXPERIMENT_ID,
    project_id: MOCK_PROJECT_ID,
    source: `${artifactUri(MOCK_EXPERIMENT_ID, runId)}model/`,
  },
});

function seedVersions(): Record<string, MockModelVersion[]> {
  return {
    [MOCK_MODEL_ID]: [
      versionOf(
        'mv_conso_1',
        '1',
        'run_reglin',
        'Archived',
        -2 * DAY + 2 * MINUTE,
        'Linear regression, average temperature only.',
      ),
      versionOf(
        'mv_conso_2',
        '2',
        'run_gbr',
        'Production',
        -1 * DAY + 2 * MINUTE,
        'Gradient boosting on tmoy, tmin and tmax.',
      ),
    ],
    mdl_anomalies: [],
  };
}

type State = {
  experiments: MockExperiment[];
  runs: MockExperimentRun[];
  metrics: Record<string, MockRunMetric[]>;
  params: Record<string, MockRunParam[]>;
  models: MockModel[];
  versions: Record<string, MockModelVersion[]>;
};

function freshState(): State {
  return {
    experiments: seedExperiments(),
    runs: seedRuns(),
    metrics: seedMetrics(),
    params: seedParams(),
    models: seedModels(),
    versions: seedVersions(),
  };
}

let state = freshState();
let sequence = 0;

export function resetMlDb(): void {
  state = freshState();
  sequence = 0;
}

const empty = (tenant?: string | null) => Boolean(tenant && EMPTY_TENANTS.includes(tenant));
const newId = (prefix: string) => `${prefix}_${String(++sequence).padStart(4, '0')}`;
type Operations = { op: string; path: string; value?: unknown }[];

function patched<T extends { updated?: string; update?: string }>(entry: T, operations: Operations): T {
  for (const operation of operations) applyPatch(entry as unknown as Record<string, unknown>, operation);
  if ('update' in entry) entry.update = new Date().toISOString();
  else entry.updated = new Date().toISOString();
  return entry;
}

export const mlDb = {
  // --- experiments -----------------------------------------------------------
  experiments: (projectId: string, pageNumber: number, size: number): ContractPage<MockExperiment> =>
    page(
      state.experiments.filter((experiment) => experiment.project_id === projectId),
      pageNumber,
      size,
    ),
  experiment: (projectId: string, experimentId: string) =>
    state.experiments.find((entry) => entry.id === experimentId && entry.project_id === projectId),
  createExperiment: (projectId: string, input: Record<string, unknown>): MockExperiment => {
    const now = new Date().toISOString();
    const experiment: MockExperiment = {
      id: newId('exp'),
      name: String(input['name']),
      ...(typeof input['description'] === 'string' ? { description: input['description'] } : {}),
      ...(input['labels'] ? { labels: input['labels'] as Record<string, string> } : {}),
      owner: OWNER,
      project_id: projectId,
      created: now,
      updated: now,
    };
    state.experiments.push(experiment);
    return experiment;
  },
  patchExperiment: (experiment: MockExperiment, operations: Operations) => patched(experiment, operations),
  deleteExperiment: (experiment: MockExperiment) => {
    const runs = state.runs.filter((run) => run.experiment_id === experiment.id).map((run) => run.id);
    state.experiments = state.experiments.filter((entry) => entry.id !== experiment.id);
    state.runs = state.runs.filter((run) => run.experiment_id !== experiment.id);
    for (const runId of runs) {
      delete state.metrics[runId];
      delete state.params[runId];
    }
  },
  /** `getExperimentMetrics`: the points of all runs — WITHOUT the source run (the contract has none). */
  experimentMetrics: (experiment: MockExperiment): MockRunMetric[] =>
    state.runs
      .filter((run) => run.experiment_id === experiment.id)
      .flatMap((run) => state.metrics[run.id] ?? []),

  // --- experiment runs -------------------------------------------------------
  runs: (experiment: MockExperiment, pageNumber: number, size: number): ContractPage<MockExperimentRun> =>
    page(
      state.runs
        .filter((run) => run.experiment_id === experiment.id)
        .sort((a, b) => b.start.localeCompare(a.start)),
      pageNumber,
      size,
    ),
  run: (experiment: MockExperiment, runId: string) =>
    state.runs.find((run) => run.id === runId && run.experiment_id === experiment.id),
  deleteRun: (run: MockExperimentRun) => {
    state.runs = state.runs.filter((entry) => entry.id !== run.id);
    delete state.metrics[run.id];
    delete state.params[run.id];
  },
  runMetrics: (run: MockExperimentRun): MockRunMetric[] => state.metrics[run.id] ?? [],
  runParams: (run: MockExperimentRun): MockRunParam[] => state.params[run.id] ?? [],

  // --- model registry --------------------------------------------------------
  models: (tenant: string | null, pageNumber: number, size: number, name?: string | null) =>
    page(
      empty(tenant) ? [] : state.models.filter((model) => !name || model.name.includes(name)),
      pageNumber,
      size,
    ),
  model: (modelId: string) => state.models.find((model) => model.id === modelId),
  createModel: (input: Record<string, unknown>): MockModel => {
    const now = new Date().toISOString();
    const model: MockModel = {
      id: newId('mdl'),
      name: String(input['name']),
      ...(typeof input['description'] === 'string' ? { description: input['description'] } : {}),
      ...(input['labels'] ? { labels: input['labels'] as Record<string, string> } : {}),
      created: now,
      updated: now,
    };
    state.models.push(model);
    state.versions[model.id] = [];
    return model;
  },
  patchModel: (model: MockModel, operations: Operations) => patched(model, operations),
  deleteModel: (model: MockModel) => {
    state.models = state.models.filter((entry) => entry.id !== model.id);
    delete state.versions[model.id];
  },
  versions: (model: MockModel, pageNumber: number, size: number): ContractPage<MockModelVersion> =>
    page(
      [...(state.versions[model.id] ?? [])].sort((a, b) => b.created.localeCompare(a.created)),
      pageNumber,
      size,
    ),
  version: (model: MockModel, versionId: string) =>
    (state.versions[model.id] ?? []).find((version) => version.id === versionId),
  createVersion: (model: MockModel, input: Record<string, unknown>): MockModelVersion => {
    const now = new Date().toISOString();
    const version: MockModelVersion = {
      id: newId('mv'),
      name: String(input['name']),
      ...(typeof input['description'] === 'string' ? { description: input['description'] } : {}),
      ...(input['metadata'] ? { metadata: input['metadata'] as Record<string, unknown> } : {}),
      created: now,
      updated: now,
    };
    state.versions[model.id] = [...(state.versions[model.id] ?? []), version];
    model.updated = now;
    return version;
  },
  patchVersion: (version: MockModelVersion, operations: Operations) => patched(version, operations),
  deleteVersion: (model: MockModel, version: MockModelVersion) => {
    state.versions[model.id] = (state.versions[model.id] ?? []).filter((entry) => entry.id !== version.id);
  },
  /** Metadata of a version's artifact (`findModelVersionMetadata`): a scikit-learn pickle. */
  versionMetadata: (model: MockModel, version: MockModelVersion): MockBlobMetadata => ({
    key: `models/${model.id}/${version.name}/model.pkl`,
    filename: 'model.pkl',
    size: 18_432 + Number(version.name.replace(/\D/gu, '') || 0) * 1_024,
    content_type: 'application/octet-stream',
    last_modified: version.created,
  }),
};
