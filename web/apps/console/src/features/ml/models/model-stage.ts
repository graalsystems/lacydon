// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch, type JsonPatchOperation } from '@graal/api';
import type { ContractModelVersion } from './model-api';

/**
 * Étapes d'une version de modèle et run d'origine — **convention de la console**, faute de champ
 * au contrat. Fonctions pures, testées par `model-stage.test.ts`.
 *
 * Le contrat (`ModelVersion`) n'a ni étape ni lien vers un run : seulement un `metadata` libre
 * (`additionalProperties: object`). La façade MLflow y range déjà ses `tags`
 * (`/metadata/tags/<clé>`) et le modèle ses `aliases` (`/metadata/aliases/<alias>`,
 * `wrapper-mlflow/…/ModelHandler`). La console y range, sur le même modèle :
 *   - `metadata.stage` — l'étape, aux valeurs de MLflow (`None`, `Staging`, `Production`,
 *     `Archived`, `current_stage` de l'API REST MLflow) : la future `transition-stage` de la façade
 *     (revue DM-09) écrira les mêmes ;
 *   - `metadata.run_id`, `metadata.experiment_id`, `metadata.project_id` — le run d'expérience
 *     d'origine (MLflow porte `run_id` ; les deux autres permettent le lien vers l'écran du run) ;
 *   - `metadata.source` — l'URI de l'artefact (`source` de MLflow).
 * À inscrire au contrat par C14 (« lien version ↔ run d'expérience ») : la convention disparaît alors.
 */
export const MODEL_STAGES = ['None', 'Staging', 'Production', 'Archived'] as const;
export type ModelStage = (typeof MODEL_STAGES)[number];

export const isModelStage = (value: unknown): value is ModelStage =>
  typeof value === 'string' && (MODEL_STAGES as readonly string[]).includes(value);

/** Étape d'une version ; absente ou inconnue → `None` (MLflow crée ses versions à l'étape `None`). */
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

/** Run d'origine et source d'une version, tels que rangés dans `metadata`. */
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

/** Le run d'origine est-il assez décrit pour ouvrir son écran ? */
export const hasRunLink = (
  origin: VersionOrigin,
): origin is VersionOrigin & { runId: string; experimentId: string; projectId: string } =>
  Boolean(origin.runId && origin.experimentId && origin.projectId);

/** Une version remise dans son état, avec l'étape `stage` : l'objet complet que diffe `toJsonPatch`. */
export const withStage = (version: ContractModelVersion, stage: ModelStage): ContractModelVersion => ({
  ...version,
  metadata: { ...version.metadata, stage },
});

export type StagePatch = { versionId: string; operations: JsonPatchOperation[] };

/**
 * JSON Patch d'un changement d'étape. Passer une version en `Production` peut **archiver** les
 * autres versions en production (`archive_existing_versions` de MLflow) : un modèle n'a alors
 * qu'une version servie. La version visée passe en premier ; une version déjà à la bonne étape
 * n'émet rien.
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

/** Nom de la prochaine version : le plus grand numéro + 1, comme la façade MLflow ; sinon `1`. */
export function nextVersionName(versions: readonly ContractModelVersion[]): string {
  const numbers = versions
    .map((version) => version.name ?? '')
    .filter((name) => /^\d+$/u.test(name))
    .map(Number);
  return String(numbers.length === 0 ? 1 : Math.max(...numbers) + 1);
}

/** Version en production d'un modèle (la plus récente s'il y en a plusieurs), s'il y en a une. */
export function productionVersion(
  versions: readonly ContractModelVersion[],
): ContractModelVersion | undefined {
  return versions
    .filter((version) => versionStage(version) === 'Production')
    .sort((a, b) => (b.created ?? '').localeCompare(a.created ?? ''))[0];
}
