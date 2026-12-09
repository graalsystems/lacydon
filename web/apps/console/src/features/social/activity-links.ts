// SPDX-License-Identifier: Apache-2.0
import type { ActivityData } from './social-api';

/**
 * Où mène une activité : l'écran de sa cible, rangé sous son projet (`/$tenant/projects/$p/…`), et,
 * pour un run de job, l'écran du run. Une ressource SUPPRIMÉE (`*deletion`) ou sans projet connu ne
 * mène nulle part : un lien vers un 404 serait pire qu'un nom en clair. Pur, testé.
 */
export function targetHref(tenantId: string, data: ActivityData | undefined): string | undefined {
  const target = data?.target;
  if (!target?.id || !target.type || (data?.verb ?? '').endsWith('deletion')) return undefined;
  const project = data?.parent?.type === 'project' ? data.parent.id : undefined;
  const base = `/${tenantId}/projects`;
  switch (target.type) {
    case 'project':
      return `${base}/${target.id}`;
    case 'job':
      return project ? `${base}/${project}/jobs/${target.id}` : undefined;
    case 'workflow':
      return project ? `${base}/${project}/workflows/${target.id}` : undefined;
    case 'experiment':
      return project ? `${base}/${project}/experiments/${target.id}` : undefined;
    case 'endpoint':
      return project ? `${base}/${project}/endpoints/${target.id}` : undefined;
    default:
      return undefined;
  }
}

/** Le run d'un `jobrun` (le seul écran de run joignable par son seul identifiant de job). */
export function runHref(tenantId: string, data: ActivityData | undefined): string | undefined {
  const project = data?.parent?.type === 'project' ? data.parent.id : undefined;
  if (data?.verb !== 'jobrun' || !project || !data.target?.id || !data.run?.id) return undefined;
  return `/${tenantId}/projects/${project}/jobs/${data.target.id}/runs/${data.run.id}`;
}
