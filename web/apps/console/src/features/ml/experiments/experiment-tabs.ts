// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of an experiment's detail (brief `experiences.md`: Summary, Runs, Permissions) and of a
 * run's detail (brief `experiment-run-detail.md`). The active tab lives in the URL (`?tab=`).
 * The run list comes first: it is what one opens an experiment to see.
 */
export const EXPERIMENT_TABS = ['runs', 'summary', 'definition', 'permissions'] as const;
export type ExperimentTab = (typeof EXPERIMENT_TABS)[number];

export const isExperimentTab = (value: unknown): value is ExperimentTab =>
  typeof value === 'string' && (EXPERIMENT_TABS as readonly string[]).includes(value);

export const RUN_TABS = ['metrics', 'params', 'summary'] as const;
export type ExperimentRunTab = (typeof RUN_TABS)[number];

export const isExperimentRunTab = (value: unknown): value is ExperimentRunTab =>
  typeof value === 'string' && (RUN_TABS as readonly string[]).includes(value);
