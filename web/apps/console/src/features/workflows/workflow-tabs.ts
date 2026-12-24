// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of the detail view of a workflow ("Backfills" since 2026-10-10, "History" of definitions
 * since 2026-11-04, ADR 0102 §6).
 * The legacy (`workflow-details.component.html`) has no separate Definition tab — steps and
 * schedule live in the summary. The active tab lives in the URL (`?tab=`).
 */
export const WORKFLOW_TABS = [
  'summary',
  'runs',
  'history',
  'backfills',
  'notifications',
  'costs',
  'permissions',
] as const;
export type WorkflowTab = (typeof WORKFLOW_TABS)[number];

export const isWorkflowTab = (value: unknown): value is WorkflowTab =>
  typeof value === 'string' && (WORKFLOW_TABS as readonly string[]).includes(value);
