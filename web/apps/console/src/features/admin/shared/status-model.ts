// SPDX-License-Identifier: Apache-2.0
/**
 * States of a lot L5 execution resource (workspace, endpoint, runtime, build).
 * The contract leaves them as free `string`: we recognize those the backend and the mock emit,
 * and an unknown value is displayed AS IS in a neutral tone — never disguised as "in progress".
 */
export const RESOURCE_STATUSES = [
  'running',
  'starting',
  'pending',
  'queued',
  'stopped',
  'failed',
  'succeeded',
  'available',
  'draft',
] as const;
export type ResourceStatus = (typeof RESOURCE_STATUSES)[number];

export const STATUS_TONE: Record<
  ResourceStatus,
  'success' | 'info' | 'secondary' | 'destructive' | 'warning' | 'scheduled'
> = {
  running: 'success',
  starting: 'info',
  pending: 'scheduled',
  queued: 'scheduled',
  stopped: 'secondary',
  failed: 'destructive',
  succeeded: 'success',
  available: 'success',
  draft: 'warning',
};

export const resourceStatus = (value: string | undefined): ResourceStatus | undefined =>
  RESOURCE_STATUSES.find((status) => status === value?.toLowerCase());
