// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch, type JsonPatchOperation } from '@graal/api';
import type { ContractModelVersion } from './model-api';

/**
 * Stages of a model version and source run — **console convention**, for lack of a field
 * in the contract. Pure functions, tested by `model-stage.test.ts`.
 *
 * The contract (`ModelVersion`) has neither a stage nor a link to a run: only a free-form `metadata`
 * (`additionalProperties: object`). The MLflow façade already stores its `tags` there
 * (`/metadata/tags/<key>`) and the model its `aliases` (`/metadata/aliases/<alias>`,
 * `wrapper-mlflow/…/ModelHandler`). The console stores there, on the same pattern:
 *   - `metadata.stage` — the stage, with MLflow's values (`None`, `Staging`, `Production`,
 *     `Archived`, `current_stage` of the MLflow REST API): the façade's future `transition-stage`
 *     (review DM-09) will write the same ones;
 *   - `metadata.run_id`, `metadata.experiment_id`, `metadata.project_id` — the source experiment
 *     run (MLflow carries `run_id`; the other two allow the link to the run screen);
 *   - `metadata.source` — the artifact URI (MLflow's `source`).
 * To be added to the contract by C14 ("version ↔ experiment run link"): the convention then goes away.
 */
export const MODEL_STAGES = ['None', 'Staging', 'Production', 'Archived'] as const;
export type ModelStage = (typeof MODEL_STAGES)[number];

export const isModelStage = (value: unknown): value is ModelStage =>
  typeof value === 'string' && (MODEL_STAGES as readonly string[]).includes(value);

/** Stage of a version; absent or unknown → `None` (MLflow creates its versions at stage `None`). */
export function versionStage(version: ContractModelVersion | undefined): ModelStage {
  const raw = version?.metadata?.['stage'];
  if (typeof raw !== 'string') return 'None';
  return MODEL_STAGES.find((stage) => stage.toLowerCase() === raw.toLowerCase()) ?? 'None';
}

export type VersionOrigin = {
  runId?: string;
  experimentId?: string;
  projectId?: string;
  source?: string;
};

const text = (value: unknown): string | undefined =>
  typeof value === 'string' && value.trim() !== '' ? value : undefined;

/** Source run and source of a version, as stored in `metadata`. */
export function versionOrigin(version: ContractModelVersion | undefined): VersionOrigin {
  const metadata = version?.metadata ?? {};
  const origin: VersionOrigin = {};
  const runId = text(metadata['run_id']);
  const experimentId = text(metadata['experiment_id']);
  const projectId = text(metadata['project_id']);
  const source = text(metadata['source']);
  if (runId) origin.runId = runId;
  if (experimentId) origin.experimentId = experimentId;
  if (projectId) origin.projectId = projectId;
  if (source) origin.source = source;
  return origin;
}

/** Is the source run described well enough to open its screen? */
export const hasRunLink = (
  origin: VersionOrigin,
): origin is VersionOrigin & { runId: string; experimentId: string; projectId: string } =>
  Boolean(origin.runId && origin.experimentId && origin.projectId);

/** A version put back in its state, with stage `stage`: the complete object that `toJsonPatch` diffs. */
export const withStage = (version: ContractModelVersion, stage: ModelStage): ContractModelVersion => ({
  ...version,
  metadata: { ...version.metadata, stage },
});

export type StagePatch = { versionId: string; operations: JsonPatchOperation[] };

/**
 * JSON Patch of a stage change. Moving a version to `Production` can **archive** the other
 * versions in production (MLflow's `archive_existing_versions`): a model then has only one
 * served version. The targeted version goes first; a version already at the right stage
 * emits nothing.
 */
export function stageTransition(
  versions: readonly ContractModelVersion[],
  versionId: string,
  target: ModelStage,
  archiveExisting: boolean,
): StagePatch[] {
  const version = versions.find((candidate) => candidate.id === versionId);
  if (!version) return [];
  const patches: StagePatch[] = [];
  const own = toJsonPatch(version, withStage(version, target));
  if (own.length > 0) patches.push({ versionId, operations: own });
  if (target === 'Production' && archiveExisting) {
    for (const other of versions) {
      if (!other.id || other.id === versionId || versionStage(other) !== 'Production') continue;
      patches.push({ versionId: other.id, operations: toJsonPatch(other, withStage(other, 'Archived')) });
    }
  }
  return patches;
}

/** Name of the next version: highest number + 1, like the MLflow façade; otherwise `1`. */
export function nextVersionName(versions: readonly ContractModelVersion[]): string {
  const numbers = versions
    .map((version) => version.name ?? '')
    .filter((name) => /^\d+$/u.test(name))
    .map(Number);
  return String(numbers.length === 0 ? 1 : Math.max(...numbers) + 1);
}

/** Production version of a model (the most recent if there are several), if there is one. */
export function productionVersion(
  versions: readonly ContractModelVersion[],
): ContractModelVersion | undefined {
  return versions
    .filter((version) => versionStage(version) === 'Production')
    .sort((a, b) => (b.created ?? '').localeCompare(a.created ?? ''))[0];
}
