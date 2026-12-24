// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of the detail view of a job run — the five of the legacy (`run-details.component.html`), in
 * its order: the log first, that is what one comes to see, then the execution report that the run
 * declared (lot L4, `GET …/report`, any tool); then, lot L07, quality (report of
 * the "Quality checks" task) and lineage (OpenLineage events of the run). The active tab lives in the URL
 * (`?tab=`): a screenshot or a link points to a precise tab.
 */
export const RUN_TABS = [
  'logs',
  'report',
  'events',
  'measures',
  'metrics',
  'files',
  'parameters',
  'quality',
  'lineage',
] as const;
export type RunTab = (typeof RUN_TABS)[number];

export const isRunTab = (value: unknown): value is RunTab =>
  typeof value === 'string' && (RUN_TABS as readonly string[]).includes(value);

/**
 * Series read by the Metrics tab: those graal-api has served since ADR 0053 (readings of
 * `metrics.k8s.io`), `cpu` in cores and `memory` in MiB. The legacy disk and network series
 * (`fs.*`, `net.*`, VictoriaMetrics) are no longer served — the backend refuses them with 400.
 */
export const RUN_METRICS = ['cpu', 'memory'] as const;
export type RunMetric = (typeof RUN_METRICS)[number];

/** i18n key of each series: i18next reads the dot as a separator, `fs.reads` is not one. */
export const RUN_METRIC_LABEL_KEYS = {
  cpu: 'cpu',
  memory: 'memory',
} as const satisfies Record<RunMetric, string>;
