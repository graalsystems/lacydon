// SPDX-License-Identifier: Apache-2.0
/**
 * États d'une ressource d'exécution du lot L5 (espace de travail, endpoint, runtime, construction).
 * Le contrat les laisse en `string` libre : on reconnaît ceux que le backend et le mock émettent,
 * et une valeur inconnue s'affiche TELLE QUELLE en ton neutre — jamais maquillée en « en cours ».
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
