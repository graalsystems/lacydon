// SPDX-License-Identifier: Apache-2.0
/** Tabs of the detail view of a model and of a version. The active tab lives in the URL (`?tab=`). */
export const MODEL_TABS = ['versions', 'summary', 'definition'] as const;
export type ModelTab = (typeof MODEL_TABS)[number];

export const isModelTab = (value: unknown): value is ModelTab =>
  typeof value === 'string' && (MODEL_TABS as readonly string[]).includes(value);

export const VERSION_TABS = ['summary', 'artifact'] as const;
export type VersionTab = (typeof VERSION_TABS)[number];

export const isVersionTab = (value: unknown): value is VersionTab =>
  typeof value === 'string' && (VERSION_TABS as readonly string[]).includes(value);
