// SPDX-License-Identifier: Apache-2.0
/**
 * Les outils que la suite live (`live.test.ts`) éprouve contre le VRAI `graal-api` : les 12
 * d'origine (ADR 0012, moins `search` retiré par l'ADR 0026), qui portent l'acte 7 de la démo. Les outils ajoutés par l'ADR 0022 ne sont
 * éprouvés que contre le faux (`tools-more.test.ts`) — ils ne sont donc PAS comptés ici, et la
 * suite live ne peut pas les prétendre verts.
 */
export const LIVE_TOOLS = [
  'list_projects',
  'list_jobs',
  'get_job',
  'get_run',
  'get_run_logs',
  'list_catalog',
  'list_bucket_files',
  'get_costs',
  'upload_code',
  'create_job',
  'run_job',
  'schedule_job',
] as const;
