// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of a job's detail (6 like the legacy, plus "Backfills" since the orchestration of
 * 2026-10-10, and "Preview" for a low-code job since lot L07). The active tab lives in the URL (`?tab=`).
 */
export const JOB_TABS = [
  'summary',
  'definition',
  'runs',
  'backfills',
  'costs',
  'notifications',
  'permissions',
  'preview',
] as const;
export type JobTab = (typeof JOB_TABS)[number];

export const isJobTab = (value: unknown): value is JobTab =>
  typeof value === 'string' && (JOB_TABS as readonly string[]).includes(value);
